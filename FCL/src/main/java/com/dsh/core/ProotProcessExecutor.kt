package com.dsh.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * [ProotExecutor] 的真机实现：用打包在 App 里的 proot + rootfs 执行 rootfs 内的脚本
 * （"跑到结束"的语义；长驻进程见 [ProotRunner]）。
 *
 * 与 FCL 的运行时差异：FCL 用 native dlopen libjvm 在同进程跑；dsh 是外部进程，走 ProcessBuilder + proot。
 * proot 二进制随 APK 打包在 nativeLibraryDir（以 lib*.so 命名规避安卓对可执行文件的限制）。
 *
 * 命令构造已抽到 [ProotCommand]（原来安装/启动两处各写一份，已经漂移）。
 * 超时：给"跑到结束"的任务加看门狗，避免 npm 卡住导致状态永远停在 INSTALLING。
 */
class ProotProcessExecutor(
    private val context: Context,
    /** rootfs 在安卓文件系统里的宿主目录（解压后的 Ubuntu/Alpine arm64） */
    private val rootfsDir: String = DshPaths.ROOTFS_DIR
) : ProotExecutor {

    companion object {
        /** 看门狗超时后的约定退出码（调用方拿它翻译成\"安装超时\"等可读文案） */
        const val TIMEOUT_EXIT_CODE = -2

        /**
         * ★ round31 / slice-04 eh-01：安全投递一行给 `onLine` —— **回调抛异常不许穿出去**。
         *
         * [run] 的返回类型是 `Int`，而预检失败行与顶层 catch 过去裸调 `onLine`：回调一抛，异常就从
         * `run()` 穿出（finally 只做登记表清理后继续上抛），`: Int` 契约当场作废。同函数内另外三处
         * （读循环 / 收口诊断 / `onPidResolved`）都包了 `runCatching` —— "回调可能抛"是本文件已知前提。
         *
         * @return true = 回调抛了异常（调用方据此决定是否补诊断；预检/失败路径不补 —— 它们本来就在打诊断）
         */
        @JvmStatic
        fun notifyLine(onLine: (String) -> Unit, line: String): Boolean =
            runCatching { onLine(line) }.isFailure

        /**
         * ★ eh-01：顶层 catch 的诊断文案。`InterruptedException.message` 通常是 **null**，
         * 旧写法会打出 `[proot] 执行失败: null`（看不出失败类别）—— message 缺失时回落成异常类名。
         */
        @JvmStatic
        fun describeRunFailure(e: Exception): String =
            "[proot] 执行失败: " + (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.name)

        /**
         * ★ eh-01：`run()` 顶层 catch 的唯一出口 —— ①`InterruptedException` **恢复中断标志**
         * （旧实现当普通异常吞掉，调用方的取消信号就此丢失）②安全投递诊断（回调再抛也不穿出）
         * ③恒返回 `-1`（失败码口径**不变**：调用方只区分 0/非0 与 [TIMEOUT_EXIT_CODE]）。
         */
        @JvmStatic
        fun reportRunFailure(e: Exception, onLine: (String) -> Unit): Int {
            // 顺序：先恢复标志（即便后面回调抛异常也不能丢），再投递诊断（notifyLine 自身不抛）
            if (e is InterruptedException) Thread.currentThread().interrupt()
            notifyLine(onLine, describeRunFailure(e))
            return -1
        }

        /**
         * 诊断行的**唯一出口**：写日志失败不许反过来毁掉调用方。
         *
         * 为什么需要它：本文件的诊断全在信号/强杀路径上，而那些调用点分布在
         * [ProotProcessExecutor.terminate]、[ProotProcessExecutor.destroyActive] 与 [ProotRunner.start]。
         * 其中**两处**原本裸调 [DshLogBus.append]（`terminate` 里 `SIGQUIT skipped` 与 `cancel: no pid`
         * 那两行）；另几处虽写成
         * `runCatching { … }.onFailure { append(...) }`，但那个 runCatching 兜的是
         * **sendSignal / destroy / destroyForcibly**，`onFailure` 的 lambda 本身没有任何保护 ——
         * 在 lambda 里再抛一次，异常照样穿出当前线程。
         * 复验"哪两处是裸的"（看修复前的整段 terminate，缩进自己判断：裸调不在任何 `.onFailure`
         * 体内）：`git show HEAD:FCL/src/main/java/com/dsh/core/ProotProcessExecutor.kt | sed -n '276,325p'`。
         *
         * 代价（这才是必须写下来的部分）：[ProotProcessExecutor.terminate] 是从
         * `dsh-proot-watchdog`（超时终止）与 `dsh-proot-kill`（升级强杀）两条守护线程里被调用的。
         * 线程上抛 = 未捕获异常 = `CrashReporter` 装的 default handler ⇒ `killCurrentProcess()`
         * ⇒ **整个 App 被终止**，代价远大于"这一次取消失败"。
         *
         * 局限（别把它当"消灭失败"）：[DshLogBus.append] 在当前实现下**不主动抛** ——
         * 该文件没有 `require` / `check` / `error`，append 路径是
         * `stamp(stamp = SimpleDateFormat(ThreadLocal) + escapeLineBreaks(sanitize))` +
         * `synchronized(lock) { 三个 ArrayList 追加 + 环形裁剪 }` + `scheduleFlush()`，
         * 没有显式抛点。所以这层保护**今天不会触发**；它防的是 OOM 类错误，以及将来有人往
         * append 里加断言后把整条终止链一起带崩。真实失败语义仍由各自的调用方表达
         * （[run] 的返回码 / 上层 stop 的存活复核）。
         * 复验"没有 require/check/error"（应为空输出）：
         * `grep -nE "require\\(|check\\(|error\\(" FCL/src/main/java/com/dsh/core/DshLogBus.kt`；
         * 复验 append 路径的加工链：`grep -n "fun append(\\|private fun stamp\\|private fun sanitize" FCL/src/main/java/com/dsh/core/DshLogBus.kt`。
         */
        @JvmStatic
        fun appendQuietly(line: String) {
            runCatching { DshLogBus.append(line) }
        }
    }

    override fun run(
        script: String,
        env: Map<String, String>,
        onLine: (String) -> Unit
    ): Int = run(
        script = script,
        argvEnv = env,
        secretEnv = emptyMap<String, String>(),
        onLine = onLine
    )

    /**
     * @param argvEnv 非敏感变量（进 argv）
     * @param secretEnv 敏感变量（只进进程环境，不进 argv）
     * @param timeoutMs 超时毫秒；<=0 表示不超时
     * @param tag 任务归属标记（用 instanceId）：[destroyActive] 只杀 tag 匹配的进程，
     *            避免同时装两个实例时"取消 A 把 B 一起杀了"
     * @param onPidResolved pid 解析成功（>0）后调用**一次**（默认 null = 不回调，行为与旧版完全一致）。
     *            安装路径（BL-041）用它把刚启动的 proot pid 立刻写成 pid 文件；拿不到 pid（-1）
     *            不回调 —— 宁可没有文件，也不写假 pid（下次清理会误杀）。
     */
    fun run(
        script: String,
        argvEnv: Map<String, String>,
        secretEnv: Map<String, String>,
        timeoutMs: Long = 0,
        tag: String? = null,
        onPidResolved: ((Long) -> Unit)? = null,
        onLine: (String) -> Unit
    ): Int {
        val pre = ProotCommand.preflight(context, rootfsDir, script)
        if (!pre.ok) {
            // ★ eh-01：过去裸调 onLine —— 回调一抛就从 run() 穿出，`: Int` 契约作废。
            notifyLine(onLine, "[proot] 预检失败: ${pre.reason}")
            return -1
        }
        val spec = ProotCommand.build(
            context = context,
            script = script,
            argvEnv = argvEnv,
            procEnv = secretEnv,
            rootfsDir = rootfsDir
        )
        // process 提到 try 外，便于 finally 里做\"登记表\"清理（见下）
        var process: Process? = null
        return try {
            // ★ K01 pid 捕获：先拍子进程快照、再 start —— start 后"新出现的子进程"就是我们这条 proot
            //   （复用 ProotRunner 做法）。拿到 pid 才能发 SIGQUIT；proot 对 SIGTERM 装死，唯 SIGQUIT
            //   会触发它的 kill_all_tracees 把 npm/node 一起带走。
            val preExisting = ProotRunner.snapshotChildPids()
            val p = spec.toProcessBuilder().start()
            process = p
            // BL-001：从不往子进程 stdin 写东西，start 后立即关掉写端 —— 否则 FD 泄漏到整个任务生命周期；
            //   且子进程若读 stdin 会看到 EOF 而不是永久阻塞。
            runCatching { p.outputStream.close() }
            // 进程身份标记（fix2）：argv 里现成的 `INSTANCE_DIR=<实例路径>` 整项，供全扫的
            // cmdline 身份匹配用；拿不到返回空串。
            val identityMarker = ProotRunner.identityMarkerFromArgv(spec.argv)
            val pid = runCatching {
                ProotRunner.Handle(p, preExisting, identityMarker).pid()
            }.getOrDefault(-1L)
            // ★ fix12（C-12）：身份标记随 Active 记下来 —— [terminate] 发 SIGQUIT 前要用它复核目标。
            //   这里存**空串转 null**：null 明确表示"没有身份标记"（自检 probe.sh 路径），
            //   而 terminate 对 null 的处理是"无法复核 ⇒ 不发 SIGQUIT"（见那里）。
            val active = Active(tag, p, pid, identityMarker.takeIf { it.isNotBlank() })
            synchronized(this) { actives += active }
            // fix2 / BL-041 接口（W1C 用）：pid 解析成功（>0）时向调用方回报一次 —— 安装路径拿它
            // 立刻写 pid 文件。-1 不回调：宁可没有文件，也不写假 pid（下次清理会误杀）。
            // 放在登记之后：回调再慢，取消/超时也已能找到这条进程。
            // 回调异常不许带崩本次运行（与 onLine 回调同一防御原则）；失败留一条英文诊断。
            if (pid > 0) {
                runCatching { onPidResolved?.invoke(pid) }.onFailure {
                    runCatching { onLine("[proot] onPidResolved callback threw; pid=$pid (continuing)") }
                }
            }
            // 跨线程可见：看门狗线程写、当前线程读，必须用 Atomic/volatile，否则可能读到旧值把超时误判为正常退出。
            val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val watchdog = if (timeoutMs > 0) {
                Thread {
                    try {
                        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                            timedOut.set(true)
                            // R-LOG：英文诊断行（原为中文）。
                            runCatching { onLine("[proot] timeout after ${timeoutMs / 1000}s, terminating task") }
                            // K01：先 SIGQUIT（proot 忽略 SIGTERM）让 proot 收掉 npm/node，再强杀兜底，超时不留孤儿。
                            terminate(active)
                        }
                    } catch (_: InterruptedException) {
                        // ★ R49 / W1-C-2：与本文件顶层 catch（见 Companion.reportRunFailure）同一规范 ——
                        //   吞掉 InterruptedException 必须**恢复中断标志**，否则"本线程被要求退出"这条
                        //   事实就此消失（Java 并发约定的硬要求）。当前这条线程跑一次就退出、恢复与否
                        //   都不改变行为，但留下一个裸 `catch { }` 会让后来者以为"不恢复是允许的"。
                        Thread.currentThread().interrupt()
                    } catch (t: Throwable) {
                        // ★ T-40：这条线程上抛 = 未捕获异常 = CrashReporter 的 default handler
                        //   ⇒ killCurrentProcess() ⇒ **整个 App 被终止**。terminate 里唯一已知的
                        //   抛点是末尾 `Thread{}.start()`（OOM，见 destroyActive 的注释）：后果从
                        //   "这一次超时没杀掉"升级成"用户正在用的 App 消失"。
                        //
                        //   兜 `Throwable` 而不是 `Exception`：OOM 正是这里预期的抛点类型。
                        //   顺序是 **先** InterruptedException **再** Throwable：中断语义要单独留一条，
                        //   否则它会被下面这条一起吞掉、连同"恢复标志"这条规范一起消失。
                        //
                        //   代价（不写下来就成了"过度防御"）：这里吞掉了本可以传给主线程的异常。
                        //   所以**必须留痕**且不能声称结果 —— 只记录"超时已判定、终止没走完"，
                        //   超时结论仍按 [TIMEOUT_EXIT_CODE] 返回（DshInstaller 依赖这个值翻译文案）。
                        //   也不在这里补一次同步 destroyForcibly：首个信号（SIGQUIT 或 destroy）在
                        //   [terminate] 开头就已发出，这里缺的只是"等宽限后强杀"的升级；补同步强杀
                        //   会改掉"先礼后兵"的时序，那是另一张单的事。
                        appendQuietly(
                            "[proot] watchdog: terminate threw (pid=${active.pid}, " +
                                "tag=${active.tag ?: "<none>"}): ${t.javaClass.simpleName}: ${t.message}; " +
                                "termination did NOT complete, timeout result still $TIMEOUT_EXIT_CODE"
                        )
                    }
                }.apply { isDaemon = true; name = "dsh-proot-watchdog"; start() }
            } else null

            var callbackFailed = false
            BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    // BL-002：单行回调抛异常不能毁掉整个读循环（那会停止抽干管道、让进程卡住变孤儿）。
                    //         吞掉单行异常、继续读，把进程读到自然退出。
                    if (runCatching { onLine(line!!) }.isFailure) callbackFailed = true
                }
            }
            if (callbackFailed) {
                // best-effort、英文（R-LOG）；再套 runCatching，免得还在抛的回调把收尾也带崩。
                runCatching { onLine("[proot] output callback threw; drained remaining output and continued") }
            }
            val code = p.waitFor()
            // 让看门狗线程结束（进程已退出时它自然返回）
            watchdog?.interrupt()
            if (timedOut.get()) TIMEOUT_EXIT_CODE else code
        } catch (e: Exception) {
            // ★ eh-01：恢复中断标志 + 安全投递诊断 + message 为 null 时不打裸 null（详见 Companion）。
            reportRunFailure(e, onLine)
        } finally {
            // ★ 原来只在正常路径清理 actives：读输出时抛异常（例如进程被外部杀掉、管道断裂）
            // 会在 actives 里永久留下一条死进程记录（后续 destroyActive 遍历它纯属空转）。
            // 这里在 finally 里补一次清理，但**只清已经退出的** —— 还活着的进程必须留在表里，
            // 否则\"取消安装\"就再也找不到它（那才是真正的孤儿 npm）。
            val p = process
            if (p != null) {
                // 只清已退出的（见 [ProotTermination.shouldReapOnFinally]）：还活着的要留在表里，
                // 否则后续 destroyActive 再也找不到它去杀，那才是真正的孤儿 npm。
                //
                // ★ round31 / slice-04 eh-02：判据改走 [ProotTermination.shouldReapAfterRun]。
                //   旧写法先用 `runCatching { p.isAlive }.getOrDefault(false)` 折成一个 Boolean 再交给
                //   [ProotTermination.shouldReapOnFinally]：读不到存活 ⇒ `false`（= 已退出）⇒ 摘表 ⇒
                //   destroyActive 永久失联。那是 fail-open，与上面三行注释声明的安全方向相反：
                //   **无法确定存活**必须归到"可能还活着"那一侧。
                if (ProotTermination.shouldReapAfterRun(p)) {
                    synchronized(this) { actives.removeAll { it.process === p } }
                }
            }
        }
    }

    /**
     * 终止正在跑的子进程（安装取消 / App 退出清理用）。
     * @param tag 传 instanceId 时只杀属于该实例的进程；传 null 表示"不管是谁，全部杀掉"。
     *
     * ★ 第五轮修复：原来只记一个 `active` 槽位——同时装两个实例时，后启动的那个会把前一个覆盖掉，
     * 于是"取消 A"根本找不到 A 的进程（什么都不杀，A 的 npm 继续写 node_modules），
     * 日志里还会出现"取消了但还在装"的怪象。现在按 tag 记录**所有**在跑的子进程。
     */
    fun destroyActive(tag: String? = null) {
        // 取快照本身也保住"destroyActive 永不抛出"（旧实现里它在 runCatching 范围内）。
        val snapshot = runCatching { synchronized(this) { actives.toList() } }.getOrElse { e ->
            appendQuietly("[proot] destroyActive: snapshot failed: ${e.message}")
            return
        }
        // ★ round31 / slice-04 eh-05：异常边界从"整轮循环之外"挪到"每条进程之内"。
        //   旧实现是一个 runCatching 罩住整个 forEach：第 N 条 terminate 抛错时 forEach 立即中止，
        //   **第 N+1 条及之后一条都不会被终止** —— "取消全部"退化成"取消了一部分"，而用户侧看到的是"已取消"。
        //   现在每条各自兜底、循环照常走完（见 [ProotTermination.forEachIsolated]）。
        //   ⚠️ [terminate] 的抛点：`ProcessUtil.cmdline` / `canSendQuitSignal` 实测都不抛
        //   （前者内部 runCatching 折 null、后者是纯布尔），但同函数末尾的
        //   `Thread { … }.apply { …; start() }` **不在**任何 runCatching 内 —— 资源耗尽时
        //   `start()` 抛 `OutOfMemoryError` 就是一条真实路径。故遍历器捕 `Throwable`（非 `Exception`）。
        ProotTermination.forEachIsolated(
            items = snapshot,
            onItemFailure = { a, e ->
                // fix12（C-11 留痕）的延续：异常仍被吞（取消是 best-effort，**不返回结论** ——
                // "返回时进程是否已死"在这里是未知，给出取值就是伪造结论）。但归因必须带 pid 与 tag：
                // 旧的一行 `destroyActive failed` 无法定位是哪条炸的、哪几条被跳过。
                appendQuietly(
                    "[proot] destroyActive: terminate failed for pid=${a.pid} " +
                        "tag=${a.tag ?: "<none>"}: ${e.message}; continuing with remaining processes"
                )
            }
        ) { a ->
            // tag 过滤语义不变（见 [ProotTermination.tagMatches]）：传 null 杀全部，传 instanceId 只杀它。
            if (ProotTermination.tagMatches(tag, a.tag)) terminate(a)
        }
    }

    /**
     * 真正终止一条 proot：**SIGQUIT → 等 → destroyForcibly 兜底**。
     *
     * ★ K01：原来只发 `destroy()`（=SIGTERM），而 proot 的事件循环把 SIGTERM 装成 SIG_IGN —— 根本
     * 杀不动它，npm/node 变孤儿继续占端口（EADDRINUSE 根因之一）。有 pid 就先 SIGQUIT（proot 唯一会
     * 响应、且会顺手 kill 掉所有 tracee 的信号），等一会儿还活着再 destroyForcibly；拿不到 pid 时退化
     * 为 `destroy()` → 等 → forcibly（与改动前同量级，只是少了 SIGQUIT 的收尾）。
     *
     * 非阻塞：首个信号就地发；"等待 + 强杀"的升级放到短命守护线程，避免阻塞调用方（取消/超时可能在主线程）。
     */
    private fun terminate(active: Active) {
        val p = active.process
        when (ProotTermination.firstStopSignal(active.pid)) {
            // SIGQUIT 让 proot 走 kill_all_tracees：先把 npm/node 全 SIGKILL，再自己退出。
            //
            // ★ fix12（C-12）：发之前必须复核**目标身份**。pid 是会被系统复用的，而这个 pid 来自
            //   "启动后 /proc 差集/全扫"的重解析 —— 在 pid 解析不可用的机型上它可能是自检的
            //   proot、甚至另一实例的 proot。SIGQUIT 对 proot 意味着"带走全部 tracee 再退出"，
            //   发错就是把别人的整条任务连根拔掉。
            //   身份来源是 `spec.argv` 的 `INSTANCE_DIR=` 标记（[Active.identityMarker]），
            //   **不是 tag**：自检路径不传 tag（E3 C-12 的反证第 1 条）。
            ProotTermination.StopSignal.SIGQUIT -> {
                // cmdline 读不到 → orEmpty() → 不匹配任何标记 ⇒ 下面 ok=false（"不确定就不发"）
                val cmd = ProcessUtil.cmdline(active.pid).orEmpty()
                val marker = active.identityMarker
                // marker == null（自检路径没有 INSTANCE_DIR）同样**不发**：无法复核身份。
                // 判据复用 DshRuntime.kt 的顶层纯函数 canSendQuitSignal（pid>0 ∧ 含 proot ∧ 含标记）。
                val ok = marker != null && canSendQuitSignal(active.pid, cmd, marker)
                if (ok) {
                    runCatching { android.os.Process.sendSignal(active.pid.toInt(), ProotTermination.SIGQUIT) }
                        .onFailure { e ->
                            // ★ fix12（E3-N-6）：发不出去不许静默 —— 否则"取消成功"只是个假象。
                            //   ⚠️ 这个 lambda 本身在 runCatching 之外 ⇒ 必须走 appendQuietly（见它的注释：
                            //   这里是 dsh-proot-kill / dsh-proot-watchdog 线程，抛出去会杀整个 App）。
                            appendQuietly(
                                "[proot] sendSignal(SIGQUIT) failed for pid=${active.pid}: ${e.message}; " +
                                    "falling back to destroyForcibly"
                            )
                        }
                } else {
                    // 复核不过（没有标记 / cmdline 读不到 / 标记不匹配）：不发 SIGQUIT，退化为 destroy()。
                    runCatching { p.destroy() }.onFailure { e ->
                        appendQuietly(
                            "[proot] destroy() failed for pid=${active.pid}: ${e.message}"
                        )
                    }
                    appendQuietly(
                        "[proot] SIGQUIT skipped for pid=${active.pid}: identity unverified; degrade to destroy()"
                    )
                }
            }
            // 拿不到 pid：只剩 Process.destroy() 这个把手（对 proot 无效，但没有别的办法了）。
            ProotTermination.StopSignal.DESTROY -> {
                // ★ fix12（E3-N-6 / C-11）：这一支过去完全无痕 —— 而它恰恰是真机常态
                //   （pid 解析三条路全失败）。`destroy()` 对 proot 装死，所以必须留一行，
                //   让"取消了但 npm 还在写盘"有据可查。S9 的验收文案就是这一行。
                appendQuietly("[proot] cancel: no pid, degrade to destroy()")
                runCatching { p.destroy() }.onFailure { e ->
                    appendQuietly("[proot] destroy() failed (no pid): ${e.message}")
                }
            }
        }
        Thread {
            try {
                val exited = runCatching { p.waitFor(ProotTermination.TERMINATION_GRACE_MS, TimeUnit.MILLISECONDS) }
                    .getOrDefault(false)
                // ★ C-13 本轮**不做**：`getOrDefault(false)` 保持原样（E3 第五节已否决"默认改 true"）。
                if (!exited && ProotTermination.shouldForceKill(runCatching { p.isAlive }.getOrDefault(false))) {
                    // 最后手段 destroyForcibly()=SIGKILL。proot 被 SIGKILL 时来不及 kill_all_tracees，
                    // rootfs 内的 node 可能存活 —— 那条按 pid 文件收 node 的兜底在 DshRuntime（本文件管不到）。
                    runCatching { p.destroyForcibly() }.onFailure { e ->
                        // ★ fix12（C-11）：守护线程里的失败过去同样无痕（E3 第三节倒数第二行）。
                        //   ⚠️ 这条线程（dsh-proot-kill）上抛同样是"整个 App 被 CrashReporter 杀掉"，
                        //   所以 lambda 内必须走 appendQuietly（理由见它的 KDoc）。
                        appendQuietly(
                            "[proot] destroyForcibly() failed for pid=${active.pid}: ${e.message}"
                        )
                    }
                }
            } catch (_: InterruptedException) {
                // ★ R49 / W1-C-2：同 [dsh-proot-watchdog] —— 恢复中断标志（规范一致性，见那里的说明）。
                Thread.currentThread().interrupt()
            }
        }.apply { isDaemon = true; name = "dsh-proot-kill"; start() }
    }

    /**
     * 当前活跃子进程（含归属标记与 pid；pid<=0 表示没解析到，[terminate] 会退化为 destroy()）。
     *
     * ★ fix12（C-12）：[identityMarker] = argv 里 `INSTANCE_DIR=<实例路径>` 那一项（整项，含前缀）；
     *   null = argv 里没有（自检 probe.sh 路径）⇒ [terminate] 不发 SIGQUIT。空串在构造时已折成 null。
     */
    private class Active(
        val tag: String?,
        val process: Process,
        val pid: Long,
        val identityMarker: String?
    )

    /** 所有在跑的子进程（CopyOnWriteArrayList：读多写少，且要能在并发下安全遍历） */
    private val actives = java.util.concurrent.CopyOnWriteArrayList<Active>()
}

/**
 * 纯逻辑的终止决策（无副作用），单独抽出来是为了**能单测**：真机信号
 * (`android.os.Process.sendSignal`) 与 `Process.destroy()` 在 JVM 单测里没有真进程、或只是 android.jar
 * 的桩，没法直接验；但"有 pid 该不该 SIGQUIT""tag 该不该匹配""finally 该不该清表""还活着才强杀"
 * 这些**判断**是纯函数，可以钉成断言。见 ProotTerminationTest。
 */
object ProotTermination {
    /**
     * SIGQUIT (3)。proot 的事件循环对除 SIGQUIT/SIGILL/SIGABRT/SIGFPE/SIGSEGV 以外的信号全部
     * SIG_IGN，所以 `Process.destroy()`（SIGTERM）对它完全无效。SIGQUIT 会驱动 proot 的
     * kill_all_tracees()：先把每个 tracee（npm/node 整棵树）SIGKILL，再退出 —— 唯一能"父进程死时
     * 把子进程一起带走"的信号。
     */
    const val SIGQUIT = 3

    /** 首个停止信号发出后、升级到 destroyForcibly() 之前，留给它生效的宽限时间（毫秒）。 */
    const val TERMINATION_GRACE_MS = 3000L

    /** 首次停止用的机制。 */
    enum class StopSignal { SIGQUIT, DESTROY }

    /**
     * 首个停止机制：解析到 proot pid 就发 SIGQUIT（proot 唯一会响应的信号）；拿不到 pid
     * （pid<=0：桌面反射不可用、且 /proc 兜底也失败）就退化为 `Process.destroy()` —— 对 proot 无效，
     * 但那是仅剩的把手。
     */
    @JvmStatic
    fun firstStopSignal(pid: Long): StopSignal =
        if (pid > 0) StopSignal.SIGQUIT else StopSignal.DESTROY

    /**
     * 终止请求的归属（tag 过滤契约）：请求 tag 为 null 杀所有在跑的子进程；指定 tag 只匹配登记在同一
     * instanceId 下的那条（"取消 A 绝不能杀 B"）。
     */
    @JvmStatic
    fun tagMatches(requested: String?, activeTag: String?): Boolean =
        requested == null || activeTag == requested

    /**
     * finally 清表规则：只有真正退出的进程才从登记表摘掉。还活着的必须留着，否则后续 destroyActive
     * 再也找不到它去杀 —— 那正是 npm/node 孤儿逃逸的方式。
     */
    @JvmStatic
    fun shouldReapOnFinally(stillAlive: Boolean): Boolean = !stillAlive

    /**
     * ★ round31 / slice-04 eh-02：`run()` 的 finally 该不该把这条进程从登记表摘掉。
     *
     * 与 [shouldReapOnFinally] 的区别只在一件事：**读不到存活状态时怎么办**。
     * 旧实现是 `shouldReapOnFinally(runCatching { p.isAlive }.getOrDefault(false))` —— `isAlive`
     * 一抛异常，默认值 `false` 就表示"已退出"，于是摘表；此后 [ProotProcessExecutor.destroyActive]
     * 再也找不到这条进程。那是 fail-open，方向与 finally 处注释声明的策略（"还活着必须留在表里"）
     * 相反：**无法确定存活**应归到"可能还活着"这一侧。
     *
     * ⚠️ 这条**不是** C-13（`kill` 升级路径的 `getOrDefault(false)`，E3 已显式否决"默认改 true"
     *    并推迟本轮）。两者判据不同：那边是"宽限后是否还要强杀"（默认 false = 不强杀的保守侧），
     *    这边是"要不要把进程从**唯一能杀它的登记表**里摘掉"（默认 false 即摘表 = 永久失联，
     *    没有任何下游能补）。故本条独立成立，且不触碰 C-13。
     *
     * @param probe 存活探针（默认就是 `Process.isAlive`）；做成参数便于单测喂"会抛的探针"。
     * @return true = 确知已退出（可以摘表）；false = 还活着**或无法确定**（必须留着）
     */
    @JvmStatic
    fun shouldReapAfterRun(process: Process, probe: (Process) -> Boolean = { p -> p.isAlive }): Boolean =
        runCatching { probe(process) }.getOrDefault(true).not()

    /**
     * ★ round31 / slice-04 eh-05：**每条一个异常边界**的遍历器（异常仍被吞，只是不再连带放弃其余项）。
     *
     * 旧实现在 `destroyActive` 把 `runCatching` 罩在整轮 `forEach` 之外：第 N 项抛错 → 第 N+1 项起
     * 全被跳过。对"取消全部"来说那就是退化成"取消了一部分"。
     *
     * 捕 `Throwable` 而不是 `Exception`：与 `runCatching` 的口径一致（它捕 Throwable），保住
     * "destroyActive 永不抛出"这条既有契约 —— 极端资源耗尽时 `Thread.start()` 会抛 `OutOfMemoryError`，
     * 那也只该让**这一条**没杀掉，不该让后面的全都逃掉。
     *
     * @param onItemFailure 归因回调；**它自己也被包一层** —— "为失败加的诊断"不许成为新的崩溃点。
     */
    @JvmStatic
    fun <T> forEachIsolated(
        items: List<T>,
        onItemFailure: (T, Throwable) -> Unit,
        action: (T) -> Unit
    ) {
        for (item in items) {
            try {
                action(item)
            } catch (t: Throwable) {
                runCatching { onItemFailure(item, t) }
            }
        }
    }

    /** 首个信号 + 宽限后仍存活，才升级到 destroyForcibly()。 */
    @JvmStatic
    fun shouldForceKill(stillAlive: Boolean): Boolean = stillAlive
}

/**
 * 长驻进程工具：启动一个 proot 进程，把 stdout 逐行喂给回调，并在退出时回调。
 * 安装器与运行时都复用它，避免各写一套 readLine 循环。
 */
object ProotRunner {

    /**
     * 把反射/`Number` 里拿到的 pid 统一成 `Long`，拿不到返回 **-1**。
     *
     * ★ 这就是 B10 的根因所在，所以单独抽成纯函数、单独上单测：
     * 反射调用返回的是**装箱对象**。`Process.pid()` 若声明为 `int`，`Method.invoke` 交回来的是
     * `java.lang.Integer`，而 `Integer as Long` 在 Kotlin 里**不是**"转成 Long"，是**类型断言**——
     * 必然抛 `ClassCastException`。旧写法 `m.invoke(process) as Long` 正是这样：
     * 异常被外层 `runCatching` 吞掉 → **永远返回 -1** → `dsh.pid` 从来没写出来过 →
     * 孤儿认领/清理这条路径**从未生效**（真机日志里那条"无法取得 proot 进程 pid"警告）。
     *
     * 为什么必须用 `Number` 而不是逐个 `is Int`/`is Long`：Kotlin 的 `Number` 覆盖了
     * `Integer`/`Long`/`Short`/`Byte`，一次收全，不会再漏掉某种装箱类型。
     * 负值/0 **原样透出**，不"修正"成正数：调用方是 `if (pid > 0) 写文件 else 打警告`，
     * 悄悄改成 1 会写出假 pid，下次清理时误杀别人的进程。
     */
    @JvmStatic
    fun toPid(raw: Any?): Long = (raw as? Number)?.toLong() ?: -1L

    /**
     * 列出"当前进程此刻的所有直接子进程 pid"（所有线程的并集）。
     *
     * 用途：`start()` 之前先拍一张快照，作为 [findChildPidFromProc] / [Handle] 全扫的排除集。
     * 为什么不直接用"第一个子进程"：启动器可以**同时**有别的子进程 ——
     * 例如正在跑自检的 `runOnce`、或另一个实例的 proot。不排除就会认错进程，
     * 进而写出假 pid，下次清理时误杀无辜（`killBlocking` 的 cmdline 校验是最后一道防线，
     * 但不该指望它兜住"一开始就选错"）。
     *
     * fix2 / BL-027：children 文件一路在"内核未开 CONFIG_PROC_CHILDREN"的机型上**全失败**
     * （真机确诊 `childrenFilesPresent=0`）—— 收出空集时回退 [scanProcChildren] 全表扫描，
     * 按同一"ppid == 本进程"口径收快照。做成"空集才回退"而非无条件合并：children 文件能读时
     * 它就是权威口径（与 [Handle] 的第二路径成对使用），两条口径混用会让排除集算错。
     *
     * @param myPid 本进程 pid；null = 内部自取（`android.os.Process.myPid()`）。做成参数是为了
     *              单测能喂假 /proc 目录（测试环境 android.jar 的该方法只是抛异常的桩）。
     */
    @JvmStatic
    fun snapshotChildPids(procRoot: String = "/proc", myPid: Int? = null): Set<Long> {
        val selfTask = File(procRoot, "self/task")
        val tids = runCatching { selfTask.listFiles()?.mapNotNull { it.name.toLongOrNull() } }.getOrNull()
        val out = HashSet<Long>()
        if (tids != null) {
            for (tid in tids) {
                val text = runCatching { File(selfTask, "$tid/children").readText() }.getOrNull() ?: continue
                text.split(' ', '\n', '\t').mapNotNullTo(out) { it.trim().toLongOrNull() }
            }
        }
        if (out.isEmpty()) {
            val self = myPid ?: runCatching { android.os.Process.myPid() }.getOrNull() ?: return out
            if (self > 0) {
                runCatching { scanProcChildren(procRoot, self) }.getOrNull()?.forEach { out.add(it.pid) }
            }
        }
        return out
    }

    /**
     * 从 `/proc` 里找一个进程的子进程 pid（**B10 的第二层兜底**）。
     *
     * 为什么需要它：`api-versions.xml`（android-35）里 `java/lang/Process` 只有
     * `destroy`/`exitValue`/`isAlive`/`waitFor`…，**没有 `pid()`** —— 那是 Java 9+ 的 API。
     * `android.jar` 里能编过只是编译期假象（android.jar 是全量 API 存根），
     * 运行期 `getMethod("pid")` 抛 `NoSuchMethodException`。所以光修装箱 bug 还不够：
     * 真机上那条反射路径**根本不会成功**。
     *
     * 原理：Linux 的 `/proc/<pid>/task/<tid>/children` 是该线程的**直接子进程**列表
     * （空格分隔，内核 `CONFIG_PROC_CHILDREN` 打开时才有；旧注释假设"Android 内核有"已被
     * R13-V7 真机确诊推翻 —— 该机 children 文件全缺失（`childrenFilesPresent=0`），此法恒空。
     * 该机型靠 [scanProcChildren] 全表扫描（[Handle.pid] 的第三路径）。）
     * 我们刚 start 的 proot 就是我们进程的子进程 → 与启动前快照求差集即得。
     *
     * ⚠️ 本函数**不改**为自动回退全扫（[snapshotChildPids] 有，这没有）：它取的是无身份的
     * "第一个新子进程"，全扫回退会与 [Handle] 第三路径重复扫描、且把"身份匹配"的职责
     * 悄悄漏到这里。第三路径在 [Handle.pid] 里，身份匹配由 [selectProotPid] 独占。
     *
     * @param procRoot    `/proc` 根目录。做成参数是为了**能用假目录喂单测**（/proc 没法在测试里造）
     * @param excludePids 启动前已存在的子进程 pid（见 [snapshotChildPids]）
     * @return 新出现的子进程 pid；取不到返回 -1
     */
    @JvmStatic
    fun findChildPidFromProc(procRoot: String = "/proc", excludePids: Set<Long> = emptySet()): Long {
        val selfTask = File(procRoot, "self/task")
        val tids = selfTask.listFiles()?.mapNotNull { it.name.toLongOrNull() } ?: return -1L
        // LinkedHashSet：保持 tid 顺序稳定（同一 tid 多次出现的 pid 不重排），让结果可复现
        val children = LinkedHashSet<Long>()
        for (tid in tids) {
            val text = runCatching { File(selfTask, "$tid/children").readText() }.getOrNull() ?: continue
            text.split(' ', '\n', '\t')
                .mapNotNull { it.trim().toLongOrNull() }
                .forEach { children.add(it) }
        }
        return children.firstOrNull { it > 0 && it !in excludePids } ?: -1L
    }

    /**
     * fix2 / BL-027 方案 A：从一行 `/proc/<pid>/stat` 里解析 ppid。
     *
     * stat 的字段布局（proc(5)）：`pid (comm) state ppid pgrp session ...`。
     * ⚠️ comm 是**进程名**且可能含空格、括号（内核原样输出、不转义）——
     * 所以不能按第一个空格或第一个 `)` 切分，必须以**最后一个 `)`** 为界：
     * 其后的字段依次是 state、ppid、…，ppid 即其后**第 2 个**字段。
     *
     * @return ppid；行不合式（没有 `)`、`)` 后不足 2 个字段、ppid 非数字）返回 null，
     *         绝不抛异常 —— 调用方在扫描循环里，一行垃圾不该中断整轮扫描。
     */
    @JvmStatic
    fun parsePpidFromStat(statContent: String): Int? {
        val close = statContent.lastIndexOf(')')
        if (close < 0) return null
        val fields = statContent.substring(close + 1)
            .split(' ', '\t', '\n').filter { it.isNotEmpty() }
        return fields.getOrNull(1)?.toIntOrNull()
    }

    /** 全扫候选项：一条"ppid == 本进程"的直接子进程记录（[cmdline] 为 NUL→空格处理后的 argv 全文）。 */
    data class Candidate(val pid: Long, val cmdline: String)

    /**
     * fix2 / BL-027 方案 A：全表扫描 [procRoot] 下的纯数字目录，收集"ppid == [myPid] 的
     * 直接子进程"候选（附 cmdline，身份匹配用）。
     *
     * 为什么要它：真机确诊（R13-V7）该设备内核**没有** children 文件
     * （`CONFIG_PROC_CHILDREN` 未开，[findChildPidFromProc] 恒空），而反射路径在任意
     * Android 上结构必然失败（`java.lang.Process` 无 `pid()` 方法）—— 两条老路都死，
     * 全扫是唯一还活着的路。
     *
     * 静默降级（契约）：SELinux 挡目录列举、个别进程的 stat/cmdline 读不到（不同 UID 的
     * 系统进程是常态）都只是"跳过这一项"，绝不抛异常；整体失败返回空表。
     * 一次启动只扫 1~2 次（几百个 pid × 两个小文件，毫秒级），不做缓存 —— 调用点本身就是
     * "解析现场"，缓存反而把新鲜度搞坏。
     *
     * @param myPid 本进程 pid（ppid 匹配基准）。调用方传 `android.os.Process.myPid()`；
     *              做成参数是为了单测能喂假 procRoot + 固定 myPid（测试环境 android.jar 是桩）。
     */
    @JvmStatic
    fun scanProcChildren(procRoot: String = "/proc", myPid: Int): List<Candidate> {
        if (myPid <= 0) return emptyList()
        val dirs = runCatching { File(procRoot).listFiles() }.getOrNull() ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (dir in dirs) {
            val pid = dir.name.toLongOrNull() ?: continue
            if (pid <= 0) continue
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
            if (parsePpidFromStat(stat) != myPid) continue
            // cmdline = argv 逐项、NUL 分隔；转空格便于子串匹配。读不到（权限）就当空串 ——
            // 空串不会匹配 proot/标记，等于该项直接出局，不需要单独分支。
            val cmdline = runCatching { File(dir, "cmdline").readText() }.getOrNull().orEmpty()
                .split(0.toChar()).joinToString(" ").trim()
            out.add(Candidate(pid, cmdline))
        }
        return out
    }

    /**
     * fix2 / BL-027：候选的匹配判据（[selectProotPid] 与诊断计数 [prootMatchCount] 共用同一谓词，
     * 保证"诊断说有几个匹配"与"选择器会怎么挑"永远一致）。
     *
     * 三条判据，缺一不可：
     * 1. `cmdline` 含 `proot` —— 认的是宿主侧 fork/exec 出来的那条 proot（路径里含 libproot.so）。
     * 2. `cmdline` 含 [marker]（argv 里现成的 `INSTANCE_DIR=<实例路径>` 项，见
     *    [identityMarkerFromArgv]）—— **防 pid 复用/认错兄弟进程的核心防线**：pid 号会被内核
     *    复用，光"ppid==我们 + 名字像 proot"挡不住"自检的 proot / 另一个实例的 proot"；
     *    INSTANCE_DIR 逐实例唯一（含实例 id）。marker 为空串（自检 probe.sh 的 argv 里没有
     *    INSTANCE_DIR）时退化为只按第 1 条匹配 —— 仍有排除集兜底。
     * 3. 不在 [excludePids]（启动前快照）里、也不等于本进程 —— 排除"本来就存在"和"自己"。
     */
    private fun isProotMatch(c: Candidate, myPid: Int, marker: String, excludePids: Set<Long>): Boolean =
        c.pid > 0 && c.pid != myPid.toLong() && c.pid !in excludePids &&
            c.cmdline.contains("proot") &&
            (marker.isBlank() || c.cmdline.contains(marker))

    /**
     * fix2 / BL-027：从全扫候选里选出"我们刚启动的 proot"的 pid；选不出返回 null（调用方折成 -1）。
     *
     * 多候选（同标记重复）的设计决策：取 **pid 最大者**。同标记重复只发生在"秒启竞态"
     * （同实例停后秒启、新旧两条 proot 短暂并存）——Linux 的 pid 分配单调递增（回绕除外），
     * 刚 start 的那条就是最新、pid 最大；而我们解析的**恰恰是刚 start 的那条**，所以
     * "取最大"是"取最新"的合理代理。取错时仍有下行防线：写 pid 文件前、发信号前还有
     * cmdline 身份复核（见 DshRuntime 的 killBlocking 与 BL-040 的复核要求），不盲信一个 pid。
     */
    @JvmStatic
    fun selectProotPid(
        candidates: List<Candidate>,
        myPid: Int,
        marker: String,
        excludePids: Set<Long>
    ): Long? = candidates.filter { isProotMatch(it, myPid, marker, excludePids) }
        .maxByOrNull { it.pid }?.pid

    /** 与 [selectProotPid] 同判据的命中计数 —— 只给失败诊断用（describePidFailure 的全扫字段）。 */
    @JvmStatic
    fun prootMatchCount(
        candidates: List<Candidate>,
        myPid: Int,
        marker: String,
        excludePids: Set<Long>
    ): Int = candidates.count { isProotMatch(it, myPid, marker, excludePids) }

    /**
     * fix2 / BL-027：从 proot 的 argv 里取身份标记 —— 现成的 `INSTANCE_DIR=<实例路径>` 项
     * （[ProotCommand.build] 把 argvEnv 逐项加进 argv；启动（DshRuntime）与安装（DshInstaller）
     * 两个注入点都带 INSTANCE_DIR）。
     * 返回**整项**（含 `INSTANCE_DIR=` 前缀）而不是裸路径：前缀让匹配更严（裸路径可能出现在
     * 别的参数里，整项则不会）。
     *
     * @return 找到的项；argv 里没有（如自检 probe.sh 路径）返回空串 —— 全扫退化为只按 proot 名匹配。
     */
    @JvmStatic
    fun identityMarkerFromArgv(argv: List<String>): String =
        argv.firstOrNull { it.startsWith("INSTANCE_DIR=") } ?: ""

    /** 启动后的句柄 */
    class Handle(
        val process: Process,
        /** 启动前的子进程快照 —— `/proc` 兜底要拿它做差集 */
        private val preExistingChildren: Set<Long> = emptySet(),
        /**
         * fix2 / BL-027 身份标记：argv 里现成的 `INSTANCE_DIR=<实例路径>` 整项
         * （见 [identityMarkerFromArgv]）。全扫（第三路径）的 cmdline 身份匹配用；
         * 空串 = 退化为只按 `proot` 名匹配（自检路径）。参数顺序保证既有调用
         * （`Handle(p, preExisting)`）行为完全不变。
         */
        private val identityMarker: String = ""
    ) {
        /**
         * 进程 pid。**三条路径**：先反射（桌面 JVM 有 `pid()`），失败走 children 差集
         * （内核开了 CONFIG_PROC_CHILDREN 时可靠），再失败走 `/proc` 全表扫描（真机确诊后
         * 新增的第三路径，见 [pidViaFullScan]）。
         *
         * 缓存成功值：pid 不会变，而兜底路径要扫 /proc，不该每次调用都扫。
         * **不缓存 -1**：进程刚 start 时 `/proc` 目录可能还没建好，缓存了 -1 就永远拿不到了。
         *
         * BL-027：返回 -1 表示三条路都失败 —— 此时打一条英文诊断行（见 [logPidFailureOnce]），
         * 每个 Handle 只打一次；返回值契约不变（拿不到 = -1）。
         */
        @Volatile
        private var cachedPid: Long = 0

        fun pid(): Long {
            val c = cachedPid
            if (c > 0) return c
            val resolved = pidViaReflection() ?: pidViaProc().takeIf { it > 0 } ?: pidViaFullScan()
            if (resolved > 0) cachedPid = resolved
            // ★ 只加诊断、不改逻辑：-1 意味着三条路都死了（真机两次启动全 -1，
            //   光看返回值分不清是 tids 扫不到、children 读不到、还是差集为空）。
            if (resolved <= 0) logPidFailureOnce()
            return resolved
        }

        /** 路径一：反射 `Process.pid()`（桌面 JVM 有；真机大概率 `NoSuchMethodException`） */
        private fun pidViaReflection(): Long? = runCatching {
            Process::class.java.getMethod("pid").invoke(process)
        }.getOrNull()?.let { raw -> toPid(raw).takeIf { it > 0 } }

        /** 路径二：children 差集（内核开 CONFIG_PROC_CHILDREN 的机型可靠；未开的机型恒空） */
        private fun pidViaProc(): Long = runCatching {
            findChildPidFromProc(excludePids = preExistingChildren)
        }.getOrDefault(-1L)

        /**
         * 路径三（fix2 / BL-027 方案 A）：`/proc` 全表扫描 —— ppid == 本 App 进程 pid 的候选，
         * 再用 cmdline（含 `proot` + 本实例的 INSTANCE_DIR 标记）与排除集做身份匹配。
         *
         * 为什么是它：老真机上两条老路都结构性死（见 R13-V7：`childrenFilesPresent=0` +
         * `java.lang.Process` 无 `pid()`），全扫是唯一还活着的路。 扫描/匹配的完整语义见
         * [scanProcChildren] / [selectProotPid]；本函数只负责取参数、静默降级、折成 -1/null。
         *
         * @param procRoot `/proc` 根。默认真机路径；做成参数只是为了将来单测可喂假目录。
         */
        private fun pidViaFullScan(procRoot: String = "/proc"): Long {
            val mine = runCatching { android.os.Process.myPid() }.getOrNull() ?: return -1L
            val candidates = runCatching { scanProcChildren(procRoot, mine) }.getOrNull() ?: return -1L
            return runCatching {
                // 排除集里也塞进本进程自身：静态/假进程中 myPid 可能测不出真值，防自杀。
                selectProotPid(candidates, mine, identityMarker, preExistingChildren + mine.toLong()) ?: -1L
            }.getOrDefault(-1L)
        }

        /**
         * BL-027：pid 解析失败的诊断开关（每个 Handle 只打一次）。
         *
         * 为什么要"只一次"而不是"每次 -1 都打"：[pid] 不缓存 -1（见上），调用方（DshRuntime 的启动/
         * 停止/巡检）在 pid 拿不到期间会反复调它；每次都打会把一次启动的失败刷成几十上百行。
         * 直接子进程集合在两次失败之间也基本不变 —— 第一条诊断已足够定位，后面的全是噪音。
         *
         * 本次打点是拍"失败当时"的现场：tids 数、children 是否存在、可读几个、
         * 差集结果。长驻路径的 `prootPid<=0 → 跳过 verify`（见 DshRuntime.verifyProotGone）
         * 逻辑不变。
         */
        private val pidFailureLogged = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * 在 pid 解析失败时打一条英文诊断行（R-LOG），包在 runCatching 里：诊断本身不许抛异常，
         * 否则"为失败加的诊断"反而把调用方（启动/停止路径）带崩。
         *
         * ★ R49 / W1-C-1：可见性从 `private` 放宽到 `internal` —— [ProotRunner.start] 在**预解析**
         *   那一步的 `runCatching { handle.pid() }.onFailure { … }` 里要调它（Kotlin 的外层 object
         *   够不到嵌套类的 `private` 成员，实测编译器报 `cannot access ... it is private in`）。
         *   用 internal 而不是 public：只在模块内可见，不扩大对外 API。
         *
         * 为什么预解析的失败回调也要调它：[pid] 内部只在**解析结果为 -1** 时打诊断；若 [pid] 整个
         * 抛了出去（今天不会 —— 三条路径各自包了 `runCatching`，但那条防线是**结构性的**、不是
         * 不变式，将来新加代码或改坏守卫都可能让异常穿出），那行诊断**不会**出现，而
         * [ProotRunner.start] 又把这个异常 `runCatching` 掉了 —— 于是 pid 静默为 -1、日志里一条
         * 原因都没有。本处是**防御性接线**，不是修一个正在发生的 bug。
         * 幂等：内部 `pidFailureLogged` 保证每个 Handle 只打一次，与 [pid] 自己那次互不重复。
         *
         * @param cause 让 [pid] 抛出去的那个异常（null = 只是解析结果为 -1，不是异常路径）。
         *              有它时行尾追加 `thrown=<类名>: <message>` —— 否则只看 /proc 现场（tids/children/
         *              差集）根本分不清"三条路都失败"与"某处抛了个 IllegalArgumentException"。
         */
        internal fun logPidFailureOnce(cause: Throwable? = null) {
            if (!pidFailureLogged.compareAndSet(false, true)) return
            runCatching {
                val thrown = cause?.let {
                    "; thrown=" + it.javaClass.name + ": " + (it.message ?: "<no message>")
                }.orEmpty()
                DshLogBus.append("[proot] " + describePidFailure() + thrown)
            }
        }

        /**
         * 拼出 pid 解析失败的现场：tids 数、`children` 文件是否存在、可读几个、读到什么、
         * 当前子进程集合与启动前快照的差集结果 —— 对应前两条老路（BL-027 "三个死因"）；
         * fix2 追加**全扫试算**字段（第 0 步诊断）：`directChildrenCount`（全扫看到几个
         * ppid==本进程的目录）与 `prootMatchCount`（其中几个过了 proot+INSTANCE_DIR 身份匹配）
         * —— 下次真机日志直接验证方案 A 的读权限与匹配数。
         *
         * ★ 只读诊断，不参与解析：真正的解析仍是 [pidViaReflection]/[pidViaProc]/[pidViaFullScan]
         * 那三条路，这里只是把"失败当时"的 /proc 现场拍下来。输出英文（R-LOG），写进全局流。
         *
         * 输出形状示例（成功时根本不会打）：
         * `pid resolution failed (reflection + /proc both failed); tids=12,
         *  childrenFilesPresent=12, readable=12; rawChildren=[1234 1235]; currentChildren=2,
         *  preExistingSnapshotSize=1, newAfterDiff=0; directChildrenCount=3, prootMatchCount=0`
         *
         * 怎么读它：
         * - `cannot list …/self/task` → task 目录本身扫不到（SELinux 挡或内核无该节点）；
         * - `childrenFilesPresent=0` → 内核无 CONFIG_PROC_CHILDREN（"Android 内核有"只是旧注释的假设）；
         * - `readable=0` → 文件在但读不到（权限）；
         * - `rawChildren=[]` → 读到了但全是空（刚 start 的 proot 还没成为我们的子进程，或已退出）；
         * - `newAfterDiff=0` → 差集为空（快照拍晚了把 proot 自己含进去，或它已经死了）；
         * - `directChildrenCount` → 全扫 ppid==本进程的目录数；>=1 = 读权限 OK；-1 = 扫描不可用
         *   （myPid 取不到或 /proc 列举被挡 —— 方案 A 在此环境走不通，转 D 回退）；
         * - `prootMatchCount` → 过身份匹配的候选数；>=1 而解析仍失败 = 竞态（进程已退/标记不匹配
         *   之外的时序问题）；0 且 directChildrenCount>=1 = cmdline 读不到或标记不匹配。
         *
         * @param procRoot `/proc` 根。默认真机路径；做成参数只是为了将来单测可喂假目录。
         */
        private fun describePidFailure(procRoot: String = "/proc"): String {
            val scanCounts = fullScanCounts(procRoot)
            val selfTask = File(procRoot, "self/task")
            val entries = runCatching { selfTask.listFiles() }.getOrNull()
            if (entries == null) {
                val exists = runCatching { selfTask.exists() }.getOrDefault(false)
                return "pid resolution failed (reflection + /proc both failed); " +
                    "cannot list $procRoot/self/task (exists=$exists); " +
                    "preExistingSnapshotSize=${preExistingChildren.size}; " +
                    "directChildrenCount=${scanCounts.first}, prootMatchCount=${scanCounts.second}"
            }
            val tids = entries.mapNotNull { it.name.toLongOrNull() }
            var childrenFiles = 0
            var readable = 0
            // 各 tid 的 children 内容通常相同（LinkedHashSet 去重），只留前几个样本，行长可控。
            val raws = LinkedHashSet<String>()
            val children = LinkedHashSet<Long>()
            for (tid in tids) {
                val f = File(selfTask, "$tid/children")
                if (runCatching { f.exists() }.getOrDefault(false)) childrenFiles++
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                readable++
                val trimmed = text.trim()
                if (trimmed.isNotEmpty() && raws.size < 4) raws.add(trimmed.take(48))
                text.split(' ', '\n', '\t').mapNotNullTo(children) { it.trim().toLongOrNull() }
            }
            // 差集口径与 [findChildPidFromProc] 一致（>0 且不在启动前快照里），只计数、不返回 pid。
            val fresh = children.count { it > 0 && it !in preExistingChildren }
            return "pid resolution failed (reflection + /proc both failed); " +
                "tids=${tids.size}, childrenFilesPresent=$childrenFiles, readable=$readable; " +
                "rawChildren=[${raws.joinToString("|")}]; " +
                "currentChildren=${children.size}, " +
                "preExistingSnapshotSize=${preExistingChildren.size}, newAfterDiff=$fresh; " +
                "directChildrenCount=${scanCounts.first}, prootMatchCount=${scanCounts.second}"
        }

        /**
         * fix2 第 0 步诊断：全扫试算，只计数不返回 pid。
         * @return `(directChildrenCount, prootMatchCount)`；`(-1, -1)` = 扫描本身不可用
         *         （myPid 取不到 / /proc 列举被 SELinux 挡）—— 诊断字段直接用这两个值表达。
         *         匹配口径与 [pidViaFullScan] 完全一致（同排除集含本进程）。
         */
        private fun fullScanCounts(procRoot: String): Pair<Int, Int> {
            val mine = runCatching { android.os.Process.myPid() }.getOrNull()?.takeIf { it > 0 }
                ?: return -1 to -1
            // 目录列举失败（SELinux 挡）要报 -1 而不是 0：0 会被读成"权限 OK、就是没儿子"，
            // 而 -1 明确表达"方案 A 在此环境测不出来" —— 诊断字段的语义差别就在这里。
            if (runCatching { File(procRoot).listFiles() }.getOrNull() == null) return -1 to -1
            val candidates = runCatching { scanProcChildren(procRoot, mine) }.getOrNull()
                ?: return -1 to -1
            val matches = runCatching {
                prootMatchCount(candidates, mine, identityMarker, preExistingChildren + mine.toLong())
            }.getOrDefault(-1)
            return candidates.size to matches
        }

        fun isAlive(): Boolean = runCatching { process.isAlive }.getOrDefault(false)

        /**
         * 优雅停止：TERM → 等 [graceMillis] → KILL。
         *
         * ★ round31 / slice-04 eh-03：本条只修**两件事**，语义与返回值都不动（仍是 best-effort、
         *   仍返回 `Unit`、仍不承诺"返回时已死"）：
         *
         * 1) 入口早退判据从 `!isAlive()` 改成"**确知已死**才 return"。旧写法复用 [isAlive] 的
         *    `getOrDefault(false)` —— 读状态一抛就当成"已退出"，于是**连 `destroy()` 都不发**，
         *    整段 teardown 被静默跳过（fail-open）。判据改走 [isAliveTriState]：`false` 才早退，
         *    `null`（读不到）= 照常尝试杀。
         * 2) 三处失败不再零诊断：`destroy()` / `waitFor` / `destroyForcibly()` 任一失败都往全局日志
         *    留一行带 pid 的英文诊断。对照 [ProotProcessExecutor.terminate]（fix12 已按同一口径跟改，
         *    见那里的 `destroy() failed` / `sendSignal(SIGQUIT) failed`），本函数是同一缺陷类在
         *    本文件里**尚未**跟改的最后一处。
         *
         * 注意：`waitFor(...)` 返回 `false`（宽限超时）**不是异常**，不记日志 —— 那是正常升级路径，
         * 由下面的 `destroyForcibly()` 接手。
         */
        suspend fun terminate(graceMillis: Long = 5000) = withContext(Dispatchers.IO) {
            // null = 读不到存活状态 ⇒ 不确定，照常走 teardown（宁可多发一次信号，也不要漏杀）
            if (isAliveTriState() == false) return@withContext
            runCatching { process.destroy() }.onFailure { e ->
                logTerminateFailure("destroy()", e)
            }
            val exited = runCatching { process.waitFor(graceMillis, TimeUnit.MILLISECONDS) }
                .onFailure { e -> logTerminateFailure("waitFor($graceMillis ms)", e) }
                .getOrDefault(false)
            // 三态判据同入口：读不到存活 ≠ 已退出 ⇒ 该发的强杀照发
            // （旧写法 `!exited && isAlive()` 在"读不到"时得到 false，导致**漏强杀**）
            if (!exited && isAliveTriState() != false) {
                runCatching { process.destroyForcibly() }.onFailure { e ->
                    logTerminateFailure("destroyForcibly()", e)
                }
            }
        }

        /**
         * 存活三态（eh-03 的判据载体）：`true` = 活着、`false` = **确知**已退出、`null` = 读不到。
         *
         * 为什么必须与 [isAlive] 分开：`isAlive` 的契约是"拿不准就当死"（给"能否复用现有 run"之类的
         * 判据用，见 DshRuntime 的 `canJoinExistingRunLocked`）；而停止路径的方向相反 —— 拿不准应当
         * **继续尝试终止**，否则 teardown 会被静默跳过。两个方向都对，只是不能共用一个函数。
         */
        private fun isAliveTriState(): Boolean? = runCatching { process.isAlive }.getOrNull()

        /** 终止链上的一处失败：带 pid 留一行（pid 未知时写 `<unknown>`，免得日志出现空白归因）。 */
        private fun logTerminateFailure(op: String, e: Throwable) {
            // 诊断自身不许抛（否则"为失败加的诊断"反而把调用方带崩）
            runCatching {
                val pid = safePid()
                DshLogBus.append(
                    "[proot] handle.terminate: $op failed for pid=" +
                        (if (pid > 0) pid.toString() else "<unknown>") + ": ${e.message}"
                )
            }
        }

        /**
         * 诊断用的 pid，**取不到返回 -1**：走 [pid] 那三条路径（反射 → children 差集 → /proc 全扫），
         * 而不是直接调 `process.pid()`。
         *
         * 为什么必须走 [pid] 而不是反射：`java.lang.Process.pid()` 是 Java 9+ 的 API，android.jar 里有
         * （编译期假象），真机运行期 `getMethod("pid")` 抛 `NoSuchMethodException` —— 若这里只靠反射，
         * 真机上归因永远是 `<unknown>`，等于没归因。而 [pid] 已经为此做了两层 /proc 兜底，且成功值
         * 带缓存（启动路径早已调过一次），失败时也只在内部 runCatching 里静默折 -1 —— 绝不因为
         * "打日志"把终止路径弄出新失败点。
         */
        private fun safePid(): Long = runCatching { pid() }.getOrDefault(-1L)
    }

    /**
     * BL-045：长驻路径的读循环内核 —— 逐行喂回调，**单行回调抛异常跳过该行、继续排空管道**。
     *
     * 为什么不能让异常跳出循环：读循环就是管道排空器；跳出后 child 的 stdout 写满缓冲区
     * 就会阻塞在 write 上（进程"挂死"，且 onExit 永远不会来）。这是一次性路径 BL-002 修过的
     * 坑，长驻路径此前仍是裸调（R12-A2-5），这里抽成内核供 [start] 使用、并**可被单测钉住**
     * （喂 StringReader + 抛异常的回调，验证后续行仍被读到）。
     * 一次性路径的循环形态与本函数同款但**未合并**：BL-002 是已修的稳定区域，不为去重触碰它。
     *
     * @return true = 至少有一行回调抛过异常（调用方据此在循环结束后补一条诊断；
     *         诊断行本身也要防御性包裹，免得"还在抛"的回调把收尾也带崩）
     */
    @JvmStatic
    fun drainLines(reader: BufferedReader, onLine: (String) -> Unit): Boolean {
        var callbackFailed = false
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            if (runCatching { onLine(line!!) }.isFailure) callbackFailed = true
        }
        return callbackFailed
    }

    /**
     * 启动并开始读取输出（读取在 IO 线程）。
     * @param onLine 每行输出
     * @param onExit 进程退出时回调（退出码；-1 表示异常）
     */
    fun start(
        spec: ProotCommand.Spec,
        scope: CoroutineScope,
        onLine: (String) -> Unit,
        onExit: (Int) -> Unit
    ): Handle {
        // ★ 顺序很重要：**先拍子进程快照，再 start**。
        //   `/proc` 兜底靠"新出现的子进程 = 我们刚启动的 proot"来认人；快照在 start 之后拍的话，
        //   proot 自己已经在集合里了，差集永远为空 → 又回到拿不到 pid 的老问题。
        val preExisting = snapshotChildPids()
        val process = spec.toProcessBuilder().start()
        // ★ T-40：与一次性路径的 BL-001（见 [run] 里 `runCatching { p.outputStream.close() }`）
        //   对齐 —— 这里过去**不关子进程 stdin**，于是 ProcessBuilder 默认给的 PIPE 写端被本进程
        //   一直握着，直到这条长驻进程退出（可能是一整天）。两个后果：
        //
        //   1. **子进程永远看不到 stdin 的 EOF**。实测（JDK ProcessBuilder，子进程 `sh -c 'read line; …'`
        //      阻塞在 read(0)）：不关写端 → 3 秒超时后**仍阻塞**、被杀；start 后立刻 close →
        //      子进程当轮就读到 EOF 并退出（`read` 返回非 0），耗时从"永不返回"变成"秒内返回"。
        //      复验：用同样的 ProcessBuilder 跑上面两条分支，看 3 秒内 waitFor 是否返回。
        //      rootfs 内的 `start-dsh.sh` 把 node 的 stdout/stderr 重定向进日志文件，**stdin 没有
        //      重定向** ⇒ node（以及它 fork 的任何子进程）继承 proot 的 stdin，也就是这条永不关闭的
        //      管道。同仓库 `setup-node-dsh.sh` 的注释记着这个形态在 apt 上的代价："waits for stdin
        //      that never comes，整条安装挂住直到 30 分钟看门狗来杀"（那里只靠
        //      `DEBIAN_FRONTEND=noninteractive` 兜着；而 run() 那条路径早已用 BL-001 从根上换掉这个前提）。
        //      代价说清楚：关掉写端后，任何真的读 stdin 的 guest 进程会从"永久挂住"变成"立刻拿到 EOF"。
        //      方向是对的（挂住 = 用户只看到超时、没有任何线索），但这是行为改变，不是纯净化。
        //   2. 一个管道写端 FD 泄漏到任务生命周期末（运行路径无上限）。
        //
        //   为什么是 runCatching 而不是裸调：close() 会 flush/写系统调用，管道对端已死时可能抛
        //   IOException；而这条路径的唯一职责是"把子进程启动起来"，一个关闭写端的失败不该让
        //   上层（DshRuntime 的 try/catch → State.Failed）误判成"proot 启动失败"。失败留一行诊断。
        runCatching { process.outputStream.close() }.onFailure { e ->
            // appendQuietly 在 ProotProcessExecutor 的 companion 里（同一份"诊断不许反过来把
            // 调用方带崩"的规范），本 object 够不到未限定的名字，必须写全。
            ProotProcessExecutor.appendQuietly(
                "[proot] start: closing child stdin failed: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
        // fix2 / BL-027：身份标记取 spec.argv 里现成的 INSTANCE_DIR 项，供全扫路径做 cmdline
        // 身份匹配（启动路径的 argvEnv 由 DshRuntime 注入 INSTANCE_DIR；自检路径没有 → 空串退化）。
        val handle = Handle(process, preExisting, identityMarkerFromArgv(spec.argv))
        // 立刻解析一次 pid 并缓存：此刻进程一定还活着、/proc 目录一定在。
        // 拖到调用方（DshRuntime 写 dsh.pid）再解析也行，但那时进程可能已经退出，白扫一遍。
        // ★ R49 / W1-C-1：这里过去是**裸** `runCatching { handle.pid() }` —— 一旦 pid() 整体抛出
        //   （三条路径内部的 runCatching 之外的意外），异常被吞、pid 静默为 -1，而
        //   `Handle.pid()` 自己的诊断（`if (resolved <= 0) logPidFailureOnce()`）根本没机会跑。
        //   上层只剩一句"无法取得 proot 进程 pid"，看不出**为什么**（反射不可用？/proc 差集为空？
        //   还是别的东西炸了）。这里补一次现场快照，与 [Handle.logPidFailureOnce] 同源（幂等，
        //   不会与 pid() 内部那次重复）。
        runCatching { handle.pid() }.onFailure { handle.logPidFailureOnce(it) }
        scope.launch(Dispatchers.IO) {
            // BL-045：与一次性路径（BL-002）同款 —— 单行 onLine 回调抛异常**不许跳出读循环**
            // （跳出会停止排空管道，child 写满 stdout 就憋在那里、onExit 也永远不来）。
            // 吞掉单行异常、继续读，循环结束后补一条英文诊断；内核见 [drainLines]。
            var callbackFailed = false
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    callbackFailed = drainLines(reader, onLine)
                }
            } catch (e: Exception) {
                // 读取失败也是同样的防御面：回调若持续抛，"读取输出失败"这行诊断自身不能反过来
                // 把协程带崩（否则下面的 onExit 被跳过，退出回调整条丢失）。
                runCatching { onLine("[proot] 读取输出失败: ${e.message}") }
            }
            if (callbackFailed) {
                // 与一次性路径同款的收口提示；再套 runCatching，免得还在抛的回调把收尾也带崩。
                runCatching { onLine("[proot] output callback threw; drained remaining output and continued") }
            }
            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            // onExit 是调用方（DshRuntime）的状态推进回调：它若抛出且不拦，未捕获异常会打到
            // 协程全局 handler（Android 上可能直接崩 App）。拦住、留一条英文诊断，控制流不变。
            runCatching { onExit(code) }.onFailure { ex ->
                runCatching { DshLogBus.append("[proot] onExit callback threw (code=$code): ${ex.message}") }
            }
        }
        return handle
    }

    /** 在 rootfs 内跑一条短命令并返回输出行（自检用） */
    suspend fun runOnce(
        context: Context,
        script: String,
        argvEnv: Map<String, String> = emptyMap(),
        secretEnv: Map<String, String> = emptyMap(),
        timeoutMs: Long = 60_000
    ): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val code = ProotProcessExecutor(context).run(
            script = script,
            argvEnv = argvEnv,
            secretEnv = secretEnv,
            timeoutMs = timeoutMs
        ) { lines += it }
        code to lines.toList()
    }
}
