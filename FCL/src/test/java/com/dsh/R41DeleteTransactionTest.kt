package com.dsh

import com.dsh.core.DshInstance
import com.dsh.core.DshInstances
import com.dsh.core.DshPaths
import com.dsh.core.DshRuntime
import com.dsh.core.DshTasks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

/**
 * **SP-04 的证伪条件**：`delete()` 必须保证「一个 id 一个事务」这个不变量。
 *
 * ## 缺陷本体（HEAD `790b35f`）
 * 闸门（旧 `:1069`）只看 `pendingDeletes`，而 `pendingDeletes` 的语义是"磁盘上还没落这一笔" ——
 * 它在 `commitPendingDelete`（清单落盘成功那一刻）就把 id 摘掉了。真正耗时的收尾
 * （`deleteRecursively`、删实例日志、`_deleting` 清理、终态上报）全在**提交之后**，那段没有保护：
 *
 * 1. 第二个 `delete(id)` 能长驱直入 → 两条事务抢同一棵目录树、各上报一条 `delete:<id>` 的 DONE 行；
 * 2. 两条事务共用同一个 `_deleting` 元素，先收尾的那个会在终态上报前把它摘掉，
 *    替还没跑完的另一条宣布"删除结束"；
 * 3. `byId(id) == null`（删不在清单里的 id）时根本不进 `pendingDeletes`，闸门对该 id **恒为假**
 *    ⇒ 可无限次进入，每次都走完全流程再留一条幻影 DONE 行。
 *
 * ## 可达性（别把严重性说大）
 * **极低**。两个 UI 入口都在主线程的模态确认框之后：Android 输入派发是主线程串行的，
 * 第一次 `ACTION_UP → performClick → onClick → dismiss()` 在同一条消息里跑完、窗口同步拆除，
 * 第二次点按打不到已经摘掉的按钮；`delete()` 又已同步把实例摘出 `_instances`，卡片当帧消失。
 * ⇒ 今天**用户基本触发不到**。价值在于补上核心不变量：任何非模态入口（通知栏动作、快捷方式、
 * 自动化调用、将来的批量删除）会立刻踩中。顺带用 `finally` 堵掉一个**既有**的窄风险 ——
 * 事务体里任一处未被 `runCatching` 包住的调用抛出，`_deleting` 就永久残留（卡片永远"删除中"）。
 *
 * ## 用例与它钉住的东西
 * - [t1_secondDeleteInsideTheCommitWindowIsRejected] —— T1（**主证伪用例**）：在 `onFinished` 回调内部
 *   （提交已完成、收尾未完成）发起第二次 `delete(id)`，必须被拒；任务区只有一条删除终态行。
 * - [t1b_secondDeleteBeforeCommitIsAlsoRejected] —— T1b：提交**之前**的重复调用同样被拒
 *   （钉既有契约 fix-r31-104，**HEAD 上就绿**，不是本缺陷的证伪用例）。
 * - [t2_ghostIdDeleteIsAlsoGuarded] —— T2：`byId == null` 的 ghost id 也被闸门挡住
 *   （**HEAD 上红**：旧实现可无限次进入，这是最小、零 flaky 的证伪用例）。
 * - [t3_gateIsReleasedWhenTheTransactionThrows] —— T3：异常路径下闸门必须释放（不能永久卡住），
 *   同时 `_deleting` 也必须被兜底清掉。用 `dirFsync` seam 注入一个"写完就抛"的替身，
 *   走的是**真实生产路径**（`writeNow → writeManifest → dirFsync`），不靠调度运气。
 * - [t4_transactionGateIsInsideAffinallyBlock] —— T4：源码形状钉子（`launch` 体里有 `finally`）。
 * - [t6_abortBeforeManifestWriteRollsBackThePendingRegistration] —— T6（**P1 的行为钉**）：
 *   事务在「已登记待删、还没落盘」之间中止时，登记必须被撤销**且实例必须回到内存**
 *   （只撤登记会让实例凭空消失，冷启被收养成 name=id 的空壳）。HEAD 上红。
 * - [t7_abortBeforeManifestWriteDoesNotFreezeTheStaleSnapshotIntoTheManifest] —— T7（P1 的副作用钉）：
 *   中止后的一次**普通**写盘不得把那份陈旧快照盖回清单（否则改名/改配置在盘上静默回退）。
 * - [t8_finallyRollsBackThePendingRegistrationBeforeReleasingTheGate] —— T8（P1 的形状钉）：
 *   补偿必须在 `_deleting -= id` 之后、`endDeleteTransaction` 之前，且必须是"回滚"而非裸 remove。
 *
 * ## 怎么把窗口钉成确定的（不靠概率、不靠高频采样）
 * `delete()` 的异步段固定在 [com.dsh.core.DshAppScope]（`SupervisorJob + Dispatchers.IO`），
 * 没有可注入的 dispatcher。所以这里用 `DshRuntime._state = Starting(id)` 把等待循环
 * （`DELETE_WAIT_TIMEOUT_MS` = 8s）钉住 —— 与 `DshInstancesPersistenceTest.secondDeleteOnSameIdStillReceivesItsCallback`
 * 同一手法，路径全是真实生产代码。
 * 选 `Starting` 而不是 `Running` 是**故意**的：`stopIf` 的判据是 `runningInstanceId()`
 * （Starting 也算），但它 `stop()` 的是"当前运行的那个"，这里唯一的副作用是状态机多走一步；
 * 本用例只在需要时用，ghost 用例甚至不需要它（见 T2 的注释）。
 */
class R41DeleteTransactionTest {
    // --- T1：提交之后、收尾未完那一段必须仍被挡住（缺陷本体） ------------------

    /**
     * **缺陷窗口**：清单已落盘（`commitPendingDelete` 已把 id 摘出 `pendingDeletes`）、但事务还**没有
     * 走完**（协程体的 `finally` 还没放闸）。此刻第二次 `delete(id)` **必须**被拒绝。
     *
     * ## 为什么第二次调用放在 `onFinished` 回调里 —— 这是**确定的**锚点，不是概率采样
     * 正常成功出口的顺序是：写盘 → `commitPendingDelete`（提交）→ 删目录 → 删日志 → `_deleting -= id`
     * → `DshTasks.report(DONE)` → `onFinished(ok)` → **`finally`（放闸）**。
     * 所以回调**内部**这一瞬：提交早已完成（`pendingDeletes` 里已无该 id）、终态已上报，
     * 但闸门尚未释放 —— 正落在"闸门覆盖范围就是事务全程"这件事的**最外侧尾巴**上。
     * 于是这一条在 HEAD（旧闸门只看 `pendingDeletes`）上会得到 `true`，修好后是 `false`。
     * 不需要造大树、不需要轮询抢窗口、不依赖调度运气。
     *
     * ⚠️ 这里**不能**用「`_deleting` 仍含该 id」当窗口判据：`_deleting` 的移除发生在终态上报
     * 与回调**之前**（既有顺序，见源码那段顺序注释），到回调时它早就空了。计划文档里写的
     * 「`pendingDeletes` 无、`deleting` 有」那个中间窗口确实存在，但它夹在协程体内部
     * （提交与 `_deleting` 移除之间），只能靠"造大树 + 高频轮询"去撞 —— 那正是本仓库明令
     * 禁止的概率型断言。本用例改用回调这个确定锚点，钉的是同一个不变量的**外沿**；
     * 闸门既然要求"事务全程占着"，它自然也覆盖了那个更靠里的窗口。
     *
     * ⚠️ 旧版 T1 把第一次事务钉在等待循环里再调第二次 —— 那种写法在 HEAD 上**也是绿的**
     * （那时 id 还在 `pendingDeletes` 里，旧闸门照样拒），钉不住本缺陷。已改成现在这样。
     *
     * 断言：
     * 1. 前置：这一刻 `pendingDeletes` 已无该 id，且终态行已上报（确认真的坐在窗口里）；
     * 2. 第二次 `delete()` 返回 false 且回调 false；
     * 3. 任务区只有**一条** `delete:<id>` 终态行（缺陷态下两条事务各报一条）；
     * 4. `deleting` 最终为空。
     */
    @Test
    fun t1_secondDeleteInsideTheCommitWindowIsRejected() {
        withInstancesDir("dsh-sp04-commit-window") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            DshInstances.loadFrom(File(root, "instances.json"))
            assertTrue("前置：应能先移走清单文件（让这次写盘能成功）", File(root, "instances.json").delete())

            val secondAccepted = AtomicReference<Boolean?>(null)
            val secondCb = AtomicReference<Boolean?>(null)
            val sawWindow = AtomicReference<Boolean?>(null)
            val firstCb = AtomicReference<Boolean?>(null)

            assertTrue(
                "前置：第一次 delete 应受理",
                DshInstances.delete(id) { ok ->
                    firstCb.set(ok)
                    // ★ 窗口：提交已发生（待删表里没它了）+ 终态已上报，而 finally 还没跑。
                    sawWindow.set(
                        !pendingDeletesMap().containsKey(id) &&
                            DshTasks.finished.value.any { it.id == DshTasks.deleteTaskId(id) }
                    )
                    secondAccepted.set(DshInstances.delete(id) { secondCb.set(it) })
                }
            )

            assertTrue("前置：第一次 delete 的回调必须到达", awaitValue(firstCb, 30_000) != null)
            assertEquals("前置：删除目录成功时应回调 true", true, firstCb.get())
            awaitDeletingEmpty(id, 30_000)
            // 第二次调用的回调是同步触发的（拒绝路径里直接 invoke），这里再等一次以防万一。
            awaitValue(secondCb, 5_000)

            assertEquals(
                "前置：第二次调用必须发生在「已提交、已上报、但闸门未释放」的缺陷窗口里" +
                    "（否则本用例没打到缺陷，sawWindow=${sawWindow.get()}）",
                true,
                sawWindow.get()
            )
            assertEquals(
                "★ 证伪条件：窗口内的第二次 delete() 必须被拒绝（HEAD 上会是 true）",
                false,
                secondAccepted.get()
            )
            assertEquals("第二次回调必须给 false（本次没有执行删除）", false, secondCb.get())

            val rows = DshTasks.finished.value.filter { it.id == DshTasks.deleteTaskId(id) }
            assertEquals(
                "★ 任务区只允许**一条** delete:$id 终态行（实际 ${rows.size} 条：${rows.map { it.stage }}）",
                1,
                rows.size
            )
            assertTrue("deleting 最终必须为空", DshInstances.deleting.value.isEmpty())
        }
    }

    /**
     * 在途期（**提交之前**）的重复调用同样被拒 —— 这条钉的是既有契约 fix-r31-104，不是本缺陷的
     * 证伪用例（HEAD 上就是绿的：那时 id 还在 `pendingDeletes` 里，旧闸门也拒）。
     *
     * 保留它是因为它对**返回值 + 回调**两条契约一起把关：拒绝必须 `return false` **并且**
     * 用 `false` 回调（旧写法 `return true` 却永不回调是要防的回归）。
     */
    @Test
    fun t1b_secondDeleteBeforeCommitIsAlsoRejected() {
        withInstancesDir("dsh-sp04-inflight") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            DshInstances.loadFrom(File(root, "instances.json"))

            // 把第一次事务钉在等待循环里：整段"提交之前"的窗口都是确定的。
            holdRuntimeInStartingState(id)
            // JVM-Windows 的 renameTo 不覆盖同名目标：先移走清单文件，让第一次事务自己的写盘能成功。
            assertTrue("前置：应能先移走清单文件", File(root, "instances.json").delete())

            val firstCb = AtomicReference<Boolean?>(null)
            val secondCb = AtomicReference<Boolean?>(null)
            assertTrue("前置：第一次 delete 应受理", DshInstances.delete(id) { firstCb.set(it) })
            assertTrue(
                "前置：第一次事务必须已把它登记进待删表（否则打得不是「提交之前」这段）",
                pendingDeletesMap().containsKey(id)
            )

            val accepted = DshInstances.delete(id) { secondCb.set(it) }

            releaseRuntimeState()
            assertTrue("前置：第一次 delete 的回调必须到达", awaitValue(firstCb, 30_000) != null)
            awaitDeletingEmpty(id, 30_000)

            assertFalse("★ 第二次 delete() 必须被拒绝（一个 id 一个事务）", accepted)
            assertEquals("第二次回调必须给 false（本次没有执行删除）", false, secondCb.get())
            assertEquals("第一次事务自己照常回调 ok", true, firstCb.get())

            val rows = DshTasks.finished.value.filter { it.id == DshTasks.deleteTaskId(id) }
            assertEquals(
                "★ 任务区只允许**一条** delete:$id 终态行（实际 ${rows.size} 条：${rows.map { it.stage }}）",
                1,
                rows.size
            )
            assertTrue("deleting 最终必须为空", DshInstances.deleting.value.isEmpty())
        }
    }

    // --- T2：ghost id（byId == null）也必须被闸门挡住 ------------------------

    /**
     * 删一个**不在清单里**的 id：同样只允许一个事务。
     *
     * 旧实现的洞：`inst == null` 时走 `?: _instances.update { filterNot }`，**不登记** `pendingDeletes`，
     * 于是闸门（查 `pendingDeletes`）对该 id 恒为假 —— 每次调用都完整走一遍流程，
     * 每次都留一条幻影 `delete:<id>` DONE 行。
     *
     * ## 为什么这条**不需要** `holdRuntimeInStartingState`
     * 第二次 `delete()` 是在第一次的**同步段之后、协程体之前/之间**调用的：此刻
     * `deleteInFlight` 已经含该 id（新实现），旧实现则既不占闸门也不进待删表 —— 两种实现下
     * 第二次调用的判据都不依赖协程调度。为了让用例不依赖"协程还没跑完"这个时序，这里额外用
     * `Starting` 把第一次钉住（同一手法，零 flaky），并断言 `deleting` 最终为空。
     */
    @Test
    fun t2_ghostIdDeleteIsAlsoGuarded() {
        withInstancesDir("dsh-sp04-ghost") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            // 清单里只有 id，而我们要删的是 ghostId（不在清单里 ⇒ byId == null）。
            DshInstances.loadFrom(File(root, "instances.json"))
            val ghostId = "inst-sp04-ghost-not-in-manifest"
            assertNull("前置：ghost id 必须不在内存里", DshInstances.byId(ghostId))

            holdRuntimeInStartingState(ghostId)
            // 同 T1：JVM-Windows 的 renameTo 不覆盖同名目标，先移走清单文件，
            // 让第一次 ghost 事务自己的写盘能成功（否则它走回滚出口，收尾那一段就测不到了）。
            assertTrue("前置：应能先移走清单文件", File(root, "instances.json").delete())
            val firstCb = AtomicReference<Boolean?>(null)
            val secondCb = AtomicReference<Boolean?>(null)
            assertTrue("第一次 delete(ghost) 应受理（行为不变：不拒绝 ghost id）", DshInstances.delete(ghostId) { firstCb.set(it) })
            assertFalse(
                "前置：ghost id 不进待删表（这正是旧实现漏掉的那一段）",
                pendingDeletesMap().containsKey(ghostId)
            )

            val accepted = DshInstances.delete(ghostId) { secondCb.set(it) }

            releaseRuntimeState()
            assertTrue("前置：第一次 ghost 事务的回调必须到达", awaitValue(firstCb, 30_000) != null)
            awaitDeletingEmpty(ghostId, 30_000)

            assertFalse(
                "★ 证伪条件：ghost id 的第二次 delete 也必须被拒绝（HEAD 上会是 true —— 旧闸门对它恒为假）",
                accepted
            )
            assertEquals("ghost id 的第二次回调必须给 false", false, secondCb.get())
            assertEquals("第一次 ghost 事务照常回调 true（目录不存在时 deleteRecursively 返回 true）", true, firstCb.get())

            val rows = DshTasks.finished.value.filter { it.id == DshTasks.deleteTaskId(ghostId) }
            assertEquals("★ 只允许一条 delete:$ghostId 终态行（HEAD 上会是 2 条幻影行）", 1, rows.size)
            assertTrue("deleting 最终必须为空", DshInstances.deleting.value.isEmpty())
        }
    }

    // --- T3：异常路径下闸门必须释放（不能永久卡住） ---------------------------

    /**
     * 事务体抛出时，`finally` 必须释放闸门，且 `_deleting` 不能永久残留。
     *
     * ## 怎么让异常路径成为**确定的**
     * 用 `delete()` 自己的 `onFinished` 回调**抛出**：`onFinished?.invoke(ok)` 是事务体（`try` 内）
     * 的最后一个语句，`delete()` 的 KDoc 也明确写着回调跑在"主线程/IO 线程不定"、调用方自负其责 ——
     * 一个会抛的回调是真实存在的失败模式（界面回调里访问已销毁的 View 就会这样）。
     * 它天然打在**异常发生之前所有收尾都已完成**的位置（目录删了、日志删了、`_deleting` 减了、
     * 终态上报了），所以：
     * - 没有 `finally` 时，`deleteInFlight` 会永久残留 ⇒ 该 id 从此再也删不掉（硬死锁）；
     * - `_deleting` 由 `finally` 兜底，仍然为空。
     *
     * ⚠️ 不能用 `dirFsync` seam 注入：它被 `runCatching` 包住（只记日志），抛不出去。
     *
     * 断言：
     * 1. 回调确实被调用过（否则用例是空转，什么都不证明）；
     * 2. `deleting` 最终为空；
     * 3. 同一个 id **可以再次 delete** —— 这是闸门确实被释放的直接证据。
     *    "占闸但不 finally" 的形态下这里会永远 false。
     */
    @Test
    fun t3_gateIsReleasedWhenTheTransactionThrows() {
        withInstancesDir("dsh-sp04-finally") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            DshInstances.loadFrom(File(root, "instances.json"))
            assertNotNull("前置：实例应在内存里", DshInstances.byId(id))
            assertTrue("前置：应能先移走清单文件（让写盘能成功，走到收尾那一段）", File(root, "instances.json").delete())

            val callbackCalls =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            assertTrue(
                "第一次 delete 应受理",
                DshInstances.delete(id) {
                    callbackCalls.incrementAndGet()
                    throw IllegalStateException("SP-04 injected: onFinished throws inside the delete transaction")
                }
            )

            val returnedToEmpty = awaitDeletingEmpty(id, 30_000)
            // ★ 判据修正（与 t5 同一个坑）：必须先等**回调真的到达**，再断言它被调用过。
            //   原来直接 `callbackCalls.get() == 1`，而 awaitDeletingEmpty 可能在协程开始跑
            //   之前就看到 `_deleting` 不含该 id（它还没被加进去）而立刻返回 —— 那时回调当然
            //   还没执行，于是偶发红「回调确实被调用过」。
            //   这里显式轮询回调计数，把"等"和"断言"分开。
            var waited = 0L
            while (callbackCalls.get() == 0 && waited < 30_000) {
                Thread.sleep(5)
                waited += 5
            }
            assertEquals("前置：回调必须恰好被调用一次（否则本用例是空转）", 1, callbackCalls.get())
            assertTrue(
                "★ 证伪条件（前半）：异常后 deleting 必须被 finally 兜底清空（否则卡片永远「删除中」）",
                returnedToEmpty
            )

            // ★ 证伪条件（后半）：闸门必须已释放 —— 同一个 id 还能再删一次。
            assertNotNull(
                "前置：能再删一次的前提是实例仍在清单里（清单文件已被本次事务删掉，重读即空清单）",
                rebuildInstance(root, id)
            )
            assertTrue(
                "★ 证伪条件（后半）：闸门必须已释放 —— 同一个 id 必须能再删一次" +
                    "（不释放的话这里会永远 false，即「该 id 永久不可再删」）",
                DshInstances.delete(id) { }
            )
            awaitDeletingEmpty(id, 30_000)
        }
    }

    /**
     * 把实例 [id] 造回**内存与目录**，让"再删一次"有对象。
     *
     * ⚠️ **不能用 `resetForTest()`**：它会把 `deleteInFlight` 一起清掉，于是本用例想验证的
     * "闸门是否已被 finally 释放"就被测试自己替实现做掉了（变异 b 会因此假绿）。
     * 所以这里只把实例塞回 `_instances`（生产里等价于"用户在删除失败后重新建了同名实例"），
     * 闸门与 `_deleting` 一概不动。
     */
    private fun rebuildInstance(root: File, id: String): DshInstance? {
        File(root, "instances").let { assertTrue("应能建出 instances 目录", it.isDirectory || it.mkdirs()) }
        val dir = File(root, "instances/$id")
        assertTrue("应能建出实例目录", dir.isDirectory || dir.mkdirs())
        val inst =
            DshInstance(
                id = id,
                name = "SP-04 重建的实例",
                dshVersion = "0.1.6",
                profile = "web",
                port = 0,
                model = DshInstance.MODEL_FLASH,
                createdAt = 1,
                updatedAt = 2,
                state = DshInstance.State.READY
            )
        memoryFlow().update { list -> if (list.any { it.id == id }) list else list + inst }
        return DshInstances.byId(id)
    }

    /** `DshInstances._instances`（内存列表的 StateFlow）。 */
    @Suppress("UNCHECKED_CAST")
    private fun memoryFlow(): MutableStateFlow<List<DshInstance>> {
        val f = DshInstances::class.java.getDeclaredField("_instances")
        f.isAccessible = true
        return f.get(DshInstances) as MutableStateFlow<List<DshInstance>>
    }

    // --- T4：源码形状钉子 ----------------------------------------------------

    /**
     * `delete()` 的协程体必须有 `finally`。
     *
     * 为什么值得钉：闸门只能在"所有收尾做完"之后释放，而收尾里有多处未被 `runCatching` 包住的
     * 调用（`DshLogBus.append` / `DshLogBus.removeStream` / `getString`）—— 没有 `finally` 就
     * 会变成"该 id 永久不可再删"。这是一个只在异常路径上出现、跑测试很难凑出来的形态，
     * 所以钉住源码形状：`delete()` 的 `launch {` 与 `return true` 之间必须出现 `try {` 与 `} finally {`。
     */
    @Test
    fun t4_transactionGateIsInsideAFinallyBlock() {
        val src = resolveUnder("FCL/src/main/java/com/dsh/core/DshInstances.kt")
        assertNotNull("必须能找到 DshInstances.kt（cwd=${File(".").absolutePath}）", src)
        val text = src!!.readText()

        // 先从函数签名找起（签名在文件里只出现一次），再在它**之后**找第一个 launch。
        val deleteAt = text.indexOf("fun delete(id: String, onFinished: ((Boolean) -> Unit)? = null): Boolean {")
        assertTrue("必须能定位 delete() 的定义", deleteAt >= 0)
        val launchAt = text.indexOf("DshAppScope.scope.launch {", deleteAt)
        assertTrue("debug: deleteAt=$deleteAt launchAt=$launchAt", launchAt > deleteAt)
        val body = text.substring(launchAt)

        val tryAt = body.indexOf("try {")
        val finallyAt = body.indexOf("} finally {")
        assertTrue("★ delete() 的协程体必须包 try（闸门释放点的前提）", tryAt in 0 until finallyAt)
        assertTrue("★ delete() 的协程体必须包 finally（闸门/`_deleting` 的唯一兜底释放点）", finallyAt > tryAt)

        // finally 块本身：从 `} finally {` 到它自己的 `}`（12 空格缩进那一行）。
        val finallyEnd =
            body.indexOf("\n            }\n", finallyAt).let {
                if (it < 0) body.length else it
            }
        val finallyBody = body.substring(finallyAt, finallyEnd)
        assertTrue(
            "★ finally 里必须调 endDeleteTransaction(id) —— 这是闸门的唯一释放点",
            finallyBody.contains("endDeleteTransaction(id)")
        )
        assertTrue(
            "★ finally 里必须先幂等移除 _deleting 再放闸（保证第二次 delete 进来时 UI 收尾痕迹已清）",
            finallyBody.indexOf("_deleting.update { it - id }") in 0 until finallyBody.indexOf("endDeleteTransaction(id)")
        )
        assertEquals(
            "★ 释放点只允许一处：一处占闸（beginDeleteTransaction）+ 一处放闸，防止有人在各出口又塞一处",
            1,
            text.split("endDeleteTransaction(id)").size - 1
        )
    }

    // --- 夹具 ---------------------------------------------------------------

    /** 建一个临时 root：`instances/<id>/` 存在、`instances.json` 含一条该 id 的记录。 */
    private inline fun withInstancesDir(name: String, block: (root: File, id: String) -> Unit) {
        val root = Files.createTempDirectory(name).toFile()
        val id = "inst-sp04-1"
        try {
            assertTrue("前置：应能建出 instances 目录", File(root, "instances/$id").mkdirs())
            File(root, "instances.json").writeText("""{"instances":[${entry(id, "SP-04 的实例")}],"selectedId":null}""")
            block(root, id)
        } finally {
            releaseRuntimeState()
            DshInstances.dirFsync = null
            // ★ 进程级全局 seam：漏复原会让**下一条**用例的 delete 在写盘前被注入的替身打中
            //   （症状是"单跑绿、整批红"）。t6/t7 各自的 finally 里也复了一次，这里是最后一道。
            DshInstances.deleteBeforeManifestWriteHook = null
            restorePaths()
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            DshInstances.dirFsync = null
            DshInstances.deleteBeforeManifestWriteHook = null
            root.deleteRecursively()
        }
    }

    private fun entry(id: String, name: String = id): String =
        """{"id":"$id","name":"$name","dshVersion":"0.1.6","profile":"web",""" +
            """"port":0,"model":"deepseek-flash","createdAt":1,"updatedAt":2,"lastError":null,"state":"READY"}"""

    /** 轮询到 `deleting` 不含 [id] 为止。返回 false = 超时（无 finally 的那版会走这里）。 */
    private fun awaitDeletingEmpty(id: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!DshInstances.deleting.value.contains(id)) return true
            Thread.sleep(5)
        }
        return !DshInstances.deleting.value.contains(id)
    }

    /**
     * 轮询到「该 id 的删除事务闸门已释放」为止。
     *
     * ★ 为什么不能复用 [awaitDeletingEmpty]：`_deleting` 在 `finally` 里**先于**
     *   `endDeleteTransaction` 移除（见 `DshInstances.delete` 的 finally 注释：
     *   "闸门最后释放：必须在 `_deleting` 之后"）。所以"`_deleting` 空了"**不代表**
     *   "闸门已释放" —— 两者之间有微秒级窗口。
     *
     *   本轮就踩了这个：t5 用 `awaitDeletingEmpty` 之后立刻断言 `deleteInFlight` 为空，
     *   整批跑时偶发红（协程还没走到 `endDeleteTransaction`）。
     *   这不是产品缺陷，是**测试判据不足**。
     */
    private fun awaitTransactionGateReleased(id: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!deleteInFlightSet().contains(id)) return true
            Thread.sleep(5)
        }
        return !deleteInFlightSet().contains(id)
    }

    /** 轮询到 [ref] 被赋值为止（回调到达）。返回 null = 超时。 */
    private fun <T> awaitValue(ref: AtomicReference<T?>, timeoutMs: Long): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ref.get()?.let { return it }
            Thread.sleep(5)
        }
        return ref.get()
    }

    /**
     * 读回清单原文。
     *
     * ★ 必须容 `.tmp`：`writeManifest` 在 rename 失败时**保留 `.tmp`**（里面是完整的新清单，
     *   可人工找回），而 JVM-Windows 的 `renameTo` 不覆盖同名目标。两个平台读到的都是同一次写的
     *   内容 —— 与 `DshInstancesPersistenceTest.awaitManifestText` 同一口径。
     */
    private fun manifestText(root: File): String {
        val target = File(root, "instances.json")
        if (target.isFile) return target.readText()
        val tmp = File(root, "instances.json.tmp")
        return if (tmp.isFile) tmp.readText() else ""
    }

    private fun holdRuntimeInStartingState(id: String) {
        runtimeStateFlow().value = DshRuntime.State.Starting(id, "held by R41DeleteTransactionTest")
    }

    private fun releaseRuntimeState() {
        runCatching { runtimeStateFlow().value = DshRuntime.State.Idle }
    }

    @Suppress("UNCHECKED_CAST")
    private fun runtimeStateFlow(): MutableStateFlow<DshRuntime.State> {
        val f = DshRuntime::class.java.getDeclaredField("_state")
        f.isAccessible = true
        return f.get(DshRuntime) as MutableStateFlow<DshRuntime.State>
    }

    /** `DshInstances.pendingDeletes`（id → 待删记录）。 */
    @Suppress("UNCHECKED_CAST")
    private fun pendingDeletesMap(): MutableMap<String, DshInstance> {
        val f = DshInstances::class.java.getDeclaredField("pendingDeletes")
        f.isAccessible = true
        return f.get(DshInstances) as MutableMap<String, DshInstance>
    }

    /**
     * 把 [DshPaths] 指到临时目录（反射，理由同 `DshInstancesPersistenceTest.setUpPathsForAdoptionTest`：
     * 路径字段是 `lateinit var ... private set`，只有 `loadPaths(Context)` 能写，而 JVM 单测没有 Context）。
     * 收尾必须复原 —— `DshPaths` 是进程级单例，漏了会把**后面**的用例带红。
     */
    private fun setUpPaths(root: File) {
        savedPaths =
            DshPaths::class.java.declaredFields.associateWith { f ->
                f.isAccessible = true
                runCatching { f.get(DshPaths) }.getOrNull()
            }

        fun set(name: String, value: Any) {
            val f = DshPaths::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(DshPaths, value)
        }
        set("ROOT_DIR", root.absolutePath)
        set("ROOTFS_DIR", File(root, "rootfs").absolutePath)
        set("INSTANCES_DIR", File(root, "instances").absolutePath)
        set("INSTANCES_MANIFEST", File(root, "instances.json").absolutePath)
        set("SCRIPTS_DIR", File(root, "scripts").absolutePath)
        set("NPM_CACHE_DIR", File(root, "npm-cache").absolutePath)
        set("LOG_FILE", File(root, "logs/runtime.log").absolutePath)
        set("TARBALL_CACHE_DIR", File(root, "tarballs").absolutePath)
        set("TMP_DIR", File(root, "tmp").absolutePath)
        set("isLoaded", true)
    }

    private var savedPaths: Map<Field, Any?> = emptyMap()

    private fun restorePaths() {
        savedPaths.forEach { (f, v) ->
            f.isAccessible = true
            runCatching { f.set(DshPaths, v) }
        }
        savedPaths = emptyMap()
    }

    /** 从 cwd 向上找 `FCL/src/main/java/com/dsh/<rel>`（与 R28/R31 各测试同款）。 */
    private fun resolveUnder(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return null
            listOf(File(d, rel), File(d, "FCL/$rel"), File(d, "dsh-fcl-android-launcher/$rel"))
                .firstOrNull { it.isFile }
                ?.let { return it }
            dir = d.parentFile
        }
        return null
    }

    /** 反射调私有方法（变异验证/直接观察闸门状态时用；正常断言走公开 API）。 */
    private fun invokePrivate(method: String, vararg args: Any?): Any? {
        val types = args.map { it?.javaClass ?: Any::class.java }.toTypedArray()
        val m =
            DshInstances::class.java.declaredMethods.first {
                it.name == method && it.parameterCount == args.size
            }
        m.isAccessible = true
        return try {
            m.invoke(DshInstances, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun deleteInFlightSet(): MutableSet<String> {
        val f = DshInstances::class.java.getDeclaredField("deleteInFlight")
        f.isAccessible = true
        return f.get(DshInstances) as MutableSet<String>
    }

    /** T1 的附加观察点（不单独成用例）：公开 API 之外，闸门集合本身也该是空的。 */
    @Test
    fun t5_deleteInFlightIsEmptyAfterEveryCase() {
        withInstancesDir("dsh-sp04-gate-empty") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshInstances.loadFrom(File(root, "instances.json"))
            assertTrue("前置：应能先移走清单文件", File(root, "instances.json").delete())

            assertTrue(DshInstances.delete(id) { })
            // ★ 必须等**闸门**释放，不能只等 _deleting 清空 —— 后者在 finally 里先移除，
            //   两者之间有窗口（见 awaitTransactionGateReleased 的 KDoc）。
            assertTrue(
                "前置：删除事务必须收尾（闸门释放）",
                awaitTransactionGateReleased(id, 30_000)
            )
            assertEquals(
                "收尾之后 deleteInFlight 必须为空（否则该 id 永久不可再删）",
                emptySet<String>(),
                deleteInFlightSet().toSet()
            )
            // 幂等：直接调两次 endDeleteTransaction 不得抛、也不得留下东西。
            invokePrivate("endDeleteTransaction", id)
            invokePrivate("endDeleteTransaction", id)
            assertEquals("endDeleteTransaction 必须幂等", emptySet<String>(), deleteInFlightSet().toSet())
        }
    }

    // --- T6/T7：提交**之前**中止时，待删登记必须被撤销（P1 pendingDeletes 泄漏）---

    /**
     * **P1 的证伪条件（行为钉）**：删除事务在「已摘内存 + 已登记待删」之后、
     * 「清单落盘」之前中止时，待删登记必须被撤销、实例必须按原位回到内存。
     *
     * ## 缺陷本体
     * `delete()` 的协程体只有 `finally` 这一个兜底收尾点，而它原来只做两件事：
     * `_deleting -= id` 与 `endDeleteTransaction(id)`（后者 KDoc 自己写明"只清
     * `deleteInFlight`，**不碰** `pendingDeletes`"）。撤销待删登记的两个出口
     * （`commitPendingDelete` / 写盘失败分支的 `rollbackPendingDelete`）都在 `try` 体内、
     * 都在抛点之后才可达 ⇒ 在这两者之间抛出时，条目永久留在 `pendingDeletes` 里。后果两个：
     * 1. `beginDeleteTransaction` 的 `pendingDeletes.containsKey(id)` 恒真 ⇒ 该 id 在本进程内
     *    再也删不掉；
     * 2. 此后每一次**普通**写盘（`saveAsync` → `writeNow()`，不带 excludeId）都把这份**陈旧快照**
     *    合并进清单，命中 `at >= 0 -> out[at] = pending` ⇒ 内存里改名/改配置的新值被它覆盖。
     *
     * ## 为什么不能用「注入一个必抛的 Context」来复现
     * 那要 `Unsafe.allocateInstance` 造一个假 `Context` 塞进 `DshAppContextHolder`，而 `delete()`
     * 会顺手 `DshServices.installer(fakeCtx)` 把 `installerRef` 永久绑在假 Context 上 ——
     * 它没有重置入口，MiniRunner 在同一个 JVM 里跑全部测试类，后面的用例会拿到绑着假 Context
     * 的安装器（"单跑绿、整批红"）。所以用 [`DshInstances.deleteBeforeManifestWriteHook`] ——
     * 与同文件的 `dirFsync` / 本仓的 `writeFilePermissionHook` 同一手法：null = 生产行为。
     *
     * ## 断言为什么是"回滚"而不是"只撤登记"
     * 登记发生在 `holdPendingDelete`，那一步已经把实例摘出 `_instances`。所以中止时若只
     * `pendingDeletes.remove(id)`，实例在内存与待删表里**都没有了**，而目录还在盘上 ——
     * 下次冷启 `adoptOrphanInstanceDirs` 会把它收养成 `name = id` 的 NOT_INSTALLED 空壳。
     * 正确语义是"这次删除没发生、实例原样回来"，与写盘失败出口完全一致。本用例连这条一起钉：
     * 断言实例**名字**也回来了（收编空壳的 name 会等于 id，那是可区分的）。
     */
    @Test
    fun t6_abortBeforeManifestWriteRollsBackThePendingRegistration() {
        withInstancesDir("dsh-p1-pending-leak") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            DshInstances.loadFrom(File(root, "instances.json"))
            val originalName = DshInstances.byId(id)?.name
            assertNotNull("前置：实例应在内存里", originalName)

            // ★ 让事务确定地中止在"摘完内存、还没落盘"这一刻：抛点之后没有任何撤销出口可达。
            //
            //   为什么在钩子里就把窗口状态记下来：begin → 落盘之间只隔着 cancel / stopIf / 一次性
            //   日志（运行时为空时几毫秒），轮询去撞这个窗口是概率型的。钩子**就在窗口里**同步执行，
            //   所以"窗口确实坐进去了"这件事在这里是确定的，不是采样出来的。
            val sawWindow = AtomicReference<Boolean?>(null)
            DshInstances.deleteBeforeManifestWriteHook = { hookedId ->
                sawWindow.set(
                    hookedId == id &&
                        DshInstances.byId(id) == null &&
                        pendingDeletesMap().containsKey(id)
                )
                throw IllegalStateException("P1 injected: abort before the manifest write")
            }
            try {
                assertTrue(
                    "前置：delete 必须在**同步段**受理（真实中止发生在协程里）",
                    DshInstances.delete(id) { }
                )
                // 收尾（finally）必然发生：闸门释放是它的最后一句。
                assertTrue("前置：事务必须收尾（闸门释放）", awaitTransactionGateReleased(id, 30_000))
                assertEquals(
                    "前置：中止必须发生在「实例已摘出内存 + 已登记待删」的窗口里" +
                        "（否则本用例没打到 P1 那条出路）",
                    true,
                    sawWindow.get()
                )

                assertEquals(
                    "★ 证伪条件 1：中止后待删登记必须被撤销" +
                        "（残留会让该 id 在本进程内再也删不掉：实际 ${pendingDeletesMap().keys}）",
                    emptySet<String>(),
                    pendingDeletesMap().keys.toSet()
                )
                assertEquals(
                    "★ 证伪条件 2：实例必须按原位**回到内存**（只撤登记会让它在内存与待删表里同时消失，" +
                        "下次冷启被 adopt 成 name=id 的空壳）",
                    listOf(id),
                    DshInstances.instances.value.map { it.id }
                )
                assertEquals(
                    "★ 证伪条件 3：回来的必须是**原来那一份**（名称不能被收编空壳的 name=id 顶替）",
                    originalName,
                    DshInstances.byId(id)?.name
                )
            } finally {
                DshInstances.deleteBeforeManifestWriteHook = null
            }

            // 证伪条件 4：该 id 必须能再删 —— 这是"登记确实被撤销"的直接证据。
            //
            // ★ 必须在**摘掉注入点之后**再删：留着钩子，第二次事务同样会中止在写盘之前，于是它
            //   走到的是"再中止一次"而不是"正常删一次"。
            // ★ 必须先移走 instances.json：JVM-Windows 的 `renameTo` 不覆盖同名目标，留着它这次写
            //   必然失败、走回滚出口（本文件其他用例同一手法）。回滚也不算失败——但那样就证明不了
            //   "第二次真的删成功了"，所以这里让它走成功出口。
            assertTrue("前置：应能先移走清单文件", File(root, "instances.json").delete())
            assertTrue(
                "★ 证伪条件 4：中止后同一个 id 必须还能再删（登记残留时这里恒为 false）",
                DshInstances.delete(id) { }
            )
            assertTrue("前置：第二次事务必须收尾", awaitTransactionGateReleased(id, 30_000))
            assertTrue(
                "前置：第二次（无注入的）事务必须真的删掉了它（登记残留时它连进都进不来）",
                awaitDeletingEmpty(id, 30_000) && DshInstances.byId(id) == null
            )
            assertEquals(
                "前置：收尾之后两张表都必须是干净的",
                emptySet<String>(),
                pendingDeletesMap().keys.toSet() + deleteInFlightSet()
            )
        }
    }

    /**
     * **P1 的证伪条件（副作用钉）**：中止之后的一次**普通写盘**不得把那份陈旧快照盖回清单。
     *
     * 为什么单独立一条：`pendingDeletes` 的语义是"磁盘上还没落这一笔"，`manifestSnapshot` 会把
     * 它合并进**任何**一次写盘的快照里。残留之后，`saveAsync()` → `writeNow()`（不带 excludeId）
     * 会命中 `at >= 0 -> out[at] = pending`：重读回来的实例**被删除发起那一刻的旧值替换**，
     * 于是此后改名/改配置全部写不进盘 —— 界面（读内存）一切正常，只有冷启后才发现改动丢了。
     * 这条比"该 id 删不掉"更难查，所以单独钉一次落盘内容。
     *
     * ⚠️ 不测"delete 自己那次写会把它写回盘" —— 那是**假的**：`excludeId` 生效
     * （`manifestSnapshot` 里 `pending.id == excludeId` 分支把它剔除），实测落盘清单里不含它。
     */
    @Test
    fun t7_abortBeforeManifestWriteDoesNotFreezeTheStaleSnapshotIntoTheManifest() {
        withInstancesDir("dsh-p1-stale-snapshot") { root, id ->
            setUpPaths(root)
            DshInstances.resetForTest()
            DshTasks.clearFinishedForTest()
            DshInstances.loadFrom(File(root, "instances.json"))
            assertNotNull("前置：实例应在内存里", DshInstances.byId(id))

            // 同 t6：窗口状态在钩子内部（窗口里）同步记下，不靠轮询去撞。
            val sawWindow = AtomicReference<Boolean?>(null)
            DshInstances.deleteBeforeManifestWriteHook = {
                sawWindow.set(
                    DshInstances.byId(id) == null && pendingDeletesMap().containsKey(id)
                )
                throw IllegalStateException("P1 injected: abort before the manifest write")
            }
            try {
                assertTrue("前置：delete 应受理", DshInstances.delete(id) { })
                assertTrue("前置：事务必须收尾", awaitTransactionGateReleased(id, 30_000))
                assertEquals(
                    "前置：中止必须发生在「已摘内存 + 已登记待删」的窗口里（否则没打到 P1）",
                    true,
                    sawWindow.get()
                )
            } finally {
                DshInstances.deleteBeforeManifestWriteHook = null
            }

            // 中止之后在**内存里**改名，再走一次**普通**写盘。
            //
            // ★ 为什么不走 `updateConfig(id, name = …)`：它内部会 `saveAsync()`，那个协程与下面
            //   这次同步 `writeNow()` 会撞同一份 `.tmp` + rename（Windows 上 rename 不覆盖目标），
            //   偶发红的原因会是测试自己的写竞争，而不是被测语义。这里只需要"内存里是新值、
            //   接下来的一次普通写盘"这两件事，所以直接改内存流（本文件 `rebuildInstance` 同一手法），
            //   写盘路径仍然是生产的 `writeNow()`。
            memoryFlow().update { list ->
                list.map { if (it.id == id) it.copy(name = "中止后改的新名字") else it }
            }
            assertEquals(
                "前置：内存里必须已是新名字（若这里为空，说明中止后实例没回到内存 —— 见 t6）",
                "中止后改的新名字",
                DshInstances.byId(id)?.name
            )
            assertTrue(
                "前置：先移走清单文件（JVM-Windows 的 renameTo 不覆盖同名目标）",
                File(root, "instances.json").delete()
            )
            DshInstances.writeNow()

            val written = manifestText(root)
            assertTrue("前置：写盘必须真的落下了内容（实际：$written）", written.isNotEmpty())
            assertTrue(
                "★ 证伪条件：落盘清单必须是**中止后**的值（残留登记会让它冻结成删除发起那一刻的旧值；" +
                    "实际：$written）",
                written.contains("中止后改的新名字")
            )
            assertFalse(
                "★ 证伪条件（反面）：清单里不得出现删除发起那一刻的旧名字" +
                    "（出现即为「陈旧快照覆盖新值」，实际：$written）",
                written.contains("SP-04 的实例")
            )
            assertEquals(
                "★ 证伪条件：清单里该实例必须恰好一份（残留登记合并时会产生重复项）",
                1,
                Regex("\"id\"\\s*:\\s*\"$id\"").findAll(written).count()
            )
        }
    }

    /**
     * **结构性不变量钉**：`delete()` 的 `finally` 必须在放闸**之前**撤销待删登记，
     * 且这条补偿必须走「回滚」（restore 在 remove 之前），不是裸 `remove`。
     *
     * 为什么要钉形状：这条补偿只在一条生产上**不可达**的出路（提交前抛出）上生效，
     * 行为用例能证明它今天有效，但证明不了"以后没人把它挪到放闸之后 / 改成裸 remove"。
     * 两个判据都是**语义性**的，不是格式性的：
     * - 顺序：`endDeleteTransaction` 一放闸，`beginDeleteTransaction` 就允许下一次删除 ⟹
     *   补偿若排在它之后，就存在"闸门已放、登记还没撤"的窗口，第二次 delete 会被残留登记拒掉；
     * - 回滚而非裸删：`rollbackPendingDelete` 里的 `restore()` 是"实例回到内存"的唯一保证
     *   （裸 `pendingDeletes.remove` 会让实例凭空消失，见 t6 的 KDoc）。
     */
    @Test
    fun t8_finallyRollsBackThePendingRegistrationBeforeReleasingTheGate() {
        val src = resolveUnder("FCL/src/main/java/com/dsh/core/DshInstances.kt")
        assertNotNull("必须能找到 DshInstances.kt（cwd=${File(".").absolutePath}）", src)
        // ★ 先剥掉**整行注释**再检查形状。
        //   为什么必须剥：这条用例最容易的"假通过"就是把调用注释掉 —— 注释里的同一段字面量
        //   仍然会被 indexOf 找到，于是"修复被禁用"而形状钉依然绿（本轮实测过：注掉那一行后
        //   t8 仍 PASS）。剥注释让判据只认真的会执行的代码。
        val text =
            src!!
                .readText()
                .lineSequence()
                .filterNot { line ->
                    val t = line.trimStart()
                    t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
                }.joinToString("\n")

        val deleteAt = text.indexOf("fun delete(id: String, onFinished: ((Boolean) -> Unit)? = null): Boolean {")
        assertTrue("必须能定位 delete() 的定义", deleteAt >= 0)
        val launchAt = text.indexOf("DshAppScope.scope.launch {", deleteAt)
        assertTrue("debug: deleteAt=$deleteAt launchAt=$launchAt", launchAt > deleteAt)
        val body = text.substring(launchAt)

        val finallyAt = body.indexOf("} finally {")
        assertTrue("delete() 的协程体必须有 finally（闸门与补偿的唯一兜底点）", finallyAt > 0)
        val finallyEnd =
            body.indexOf("\n            }\n", finallyAt).let {
                if (it < 0) body.length else it
            }
        val finallyBody = body.substring(finallyAt, finallyEnd)

        val rollbackAt = finallyBody.indexOf("rollbackDeleteIfStillPending(id")
        val deletingAt = finallyBody.indexOf("_deleting.update { it - id }")
        val endAt = finallyBody.indexOf("endDeleteTransaction(id)")

        assertTrue("★ finally 里必须撤销待删登记（否则提交前中止会永久残留）", rollbackAt >= 0)
        assertTrue(
            "★ 补偿必须在 `_deleting -= id` 之后（UI 收尾痕迹先清，与既有顺序一致）",
            deletingAt in 0 until rollbackAt
        )
        assertTrue(
            "★ 补偿必须在 `endDeleteTransaction(id)` **之前** —— 放闸后再撤登记会留下" +
                "「闸门已开、登记还在」的窗口，第二次 delete 被残留登记拒掉",
            rollbackAt < endAt
        )

        // 补偿本身必须是"回滚"（同一临界区内先 restore 再撤登记），不是裸 remove。
        val helperAt = text.indexOf("private fun rollbackDeleteIfStillPending(")
        assertTrue("必须能定位补偿函数", helperAt >= 0)
        val helperBody = text.substring(helperAt, minOf(text.length, helperAt + 2000))
        val callAt = helperBody.indexOf("rollbackPendingDelete(")
        assertTrue("★ 补偿必须复用 rollbackPendingDelete（restore 与撤登记同一临界区）", callAt >= 0)
        // ⚠️ 判据是"这一行里同时出现 restoreInstanceInPlace"：调用处写成
        //   `rollbackPendingDelete(id) { restoreInstanceInPlace(...) }`，restore 在**尾随 lambda 里**
        //   —— 用裸 indexOf 比两个字符串会得出"restore 在下标更大的位置"，那是写法造成的假红。
        val callLine =
            helperBody.substring(callAt).lineSequence().first() +
                helperBody
                    .substring(callAt)
                    .lineSequence()
                    .drop(1)
                    .first()
        assertTrue(
            "★ 补偿必须把实例放回内存（restoreInstanceInPlace）—— 只撤登记会让实例凭空消失，" +
                "下次冷启被收养空壳。实际调用行：$callLine",
            callLine.contains("restoreInstanceInPlace(id")
        )
        assertTrue(
            "★ 纯 `pendingDeletes.remove` 不算补偿（它不恢复内存），补偿必须走 rollbackPendingDelete",
            !helperBody.substring(0, callAt + callLine.length).contains("pendingDeletes.remove")
        )

        // 放闸点全文唯一（一处占闸 + 一处放闸），与 t4 同一口径。
        assertEquals(
            "★ 释放点只允许一处",
            1,
            text.split("endDeleteTransaction(id)").size - 1
        )
    }
}
