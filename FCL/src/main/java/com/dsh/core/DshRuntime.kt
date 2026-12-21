package com.dsh.core

import android.app.ActivityManager
import android.content.Context
import com.dsh.fcl.androidlauncher.R
import com.tungsten.fclcore.util.gson.JsonUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * ★ fix12（C-07 / C-08）：启动时刻**真正会跑哪一份 dsh 包** —— [resolveLaunchTarget] 的结果。
 *
 * 为什么是启动时刻的推导值、而不是持久化的状态：它回答的是"这一次 fork 会跑哪份包、和用户
 * 要的版本是否一致"，随磁盘（rootfs 重解压 / 实例目录被删）随时变化。写进清单会过期，
 * 且回滚 APK 时不可恢复（同 E1 §5 对 `DEGRADED` 枚举的否决理由）。
 *
 * 四个分支与脚本侧 `start-dsh.sh` 的 `DSH_SRC` 一一对应，宿主通过 `DSH_LAUNCH_TARGET`
 * 把结论**下发**给脚本（见 [DshRuntime.startLocked] 的 argvEnv）—— 两边不再各判一套。
 */
sealed interface LaunchTarget {
    /** 跑实例自己的包（`<instance>/node_modules/@deepseek-ai/dsh`） */
    data class Instance(val version: String?) : LaunchTarget

    /** 跑 rootfs 预装的包（实例目录里没有自己的包，且预装与请求版本相符/未指定版本） */
    data class Preinstalled(val version: String?) : LaunchTarget

    /**
     * 会跑预装，但预装版本 ≠ 实例请求的版本（`expected` = 用户要的，`actual` = 实际会跑的）。
     * 这是 C-07 的真实可达路径：旧实现会在用户点启动后**静默**跑起预装 0.1.6。
     */
    data class Degraded(
        val expected: String?,
        val actual: String?,
        val preinstalled: Boolean
    ) : LaunchTarget

    /**
     * 没有可跑的包。`hasPackageJson` 区分两种现场，只用于文案：
     * - `true`：实例里有 `package.json` 但缺 `lib/bin.js`（半棵树）⇒ 让用户**重装**；
     * - `false`：实例和预装都没有包 ⇒ 让用户先**安装**。
     * 两条文案在 [DshRuntime.startLocked] 里分别对应 `dsh_reason_missing_entry` / `dsh_reason_not_installed`。
     */
    data class MissingEntry(val hasPackageJson: Boolean) : LaunchTarget

    /**
     * 磁盘**读不出来**（`package.json` 或 `lib/bin.js` 的 stat 能成功，但读内容抛异常：
     * EIO / 权限 / SELinux 一时挡住）。
     *
     * ★ R2b-A1-1（fix12 收尾）：这一态必须与 [MissingEntry] 分开，因为 `planRepair` 对同一个
     *   输入走的是 `keepAsIs`（**保留原状态、不改写 dshVersion**），如果启动口把它当"半棵树 ⇒
     *   请重装"，就出现"卡片写着就绪、点启动却让人重下 500MB"——把一个**可恢复的读故障**
     *   变成了破坏性建议。所以这里单独给文案（[R.string.dsh_reason_disk_unreadable]），
     *   只让用户稍后重试 / 查日志。
     *
     * `preinstalled = true` 表示预装那份也读不出来（通常是 rootfs 正在被替换），文案里可区分。
     */
    data class Unreadable(val preinstalled: Boolean) : LaunchTarget
}

/**
 * ★ fix12（C-08）：[LaunchTarget] 的判定内核（纯函数，JVM 可测）。
 *
 * 判定顺序与 `DshInstances.planRepair` 的修复判据**严格同口径**（同一台实例在卡片与启动口
 * 给出同一结论）：
 * 1. 实例自己的 `package.json` 在 ⇒ 只看实例这棵树：`lib/bin.js` 在 = [LaunchTarget.Instance]，
 *    不在 = [LaunchTarget.MissingEntry] —— **不回退预装**（半棵树时跑预装，就是"卡片说未安装、
 *    点启动却跑起来"的那个谎；与 `effectiveDshDir` 的回退判据刻意不同）。
 * 2. 实例没有自己的包、预装的 `package.json` + `lib/bin.js` 都在 ⇒ 比对版本：请求的版本
 *    （非空、非 `"latest"`）与预装不符 = [LaunchTarget.Degraded]，否则 [LaunchTarget.Preinstalled]。
 * 3. 其余 = [LaunchTarget.MissingEntry]。
 *
 * @param readVersion 读一份 `package.json` 的 `version`。做成**必填参数**而不是直接调
 *   `DshInstaller.readVersionFromPackageJson`：生产调用点传它即可，JVM 单测则能注入假实现
 *   （`DshInstaller` 本身要 Context，测试里构造不出来）。该 lambda **不应抛异常**
 *   （`DshInstaller.readVersionFromPackageJson` 内部已 runCatching，读不到返回 null）。
 */
fun resolveLaunchTarget(
    instanceDir: File,
    rootfsDir: File,
    dshVersion: String?,
    readVersion: (File) -> String?,
    /** 读 package.json 的那一刻是否**抛了异常**（区别于"文件不存在/内容坏"）。默认恒 false，便于旧测试。 */
    readFailed: (File) -> Boolean = { false }
): LaunchTarget {
    // 实例自己那份包的相对路径：与 [DshPaths.ownDshDir] 共用同一个常量（fix12 / C6），
    // 不再各自抄字面量。不收 instanceId 而收目录，是为了让本函数不依赖 DshPaths 的静态状态、
    // 能直接用假目录单测。
    val own = File(instanceDir, DshPaths.INSTANCE_DSH_REL)
    val ownPkg = File(own, "package.json")
    if (ownPkg.isFile) {
        if (File(own, "lib/bin.js").isFile) {
            val ownVersion = readVersion(ownPkg)
            // ★ V1 §5-8（fix12 收尾）：有 bin.js 但 package.json **读不出版本**（坏 JSON / 缺 version）
            //   不能当"完整包"放行 —— planRepair 的 complete = version != null && hasBinJs 在这里
            //   为 false，判 NOT_INSTALLED；若这里仍返回 Instance(null)，就会出现"卡片说未安装、
            //   点启动却 fork 出去"，脚本读不出 DSH_VER 但照样跑 bin.js（dsh 自己可能崩在内部）。
            //   两个判据必须逐序等价，所以这里落 MissingEntry(true)（"像装了但树不可信"）。
            //
            // ★ R2b-A1-1：但"读不出来"与"内容坏"要分开 —— 前者 planRepair 走 keepAsIs
            //   （保留原状态），这里就不能建议重装（那是把一个可恢复的读故障变成破坏性动作）。
            if (ownVersion == null) {
                return if (readFailed(ownPkg)) LaunchTarget.Unreadable(preinstalled = false)
                else LaunchTarget.MissingEntry(hasPackageJson = true)
            }
            return LaunchTarget.Instance(ownVersion)
        }
        // 半棵树（有 package.json、缺入口）：判定"没装完"，且**绝不**拿预装兜底。
        return LaunchTarget.MissingEntry(hasPackageJson = true)
    }

    val pre = File(rootfsDir, DshPaths.PREINSTALLED_DSH_REL)
    val prePkg = File(pre, "package.json")
    if (prePkg.isFile && File(pre, "lib/bin.js").isFile) {
        val actual = readVersion(prePkg)
        // ★ R2b-A1-2（fix12 收尾）：直接复用 [versionMatches]，不再自己写一遍 takeIf。
        //   原来 `dshVersion = ""`（脏值）在这里被 isNotBlank 判成"没有请求 ⇒ 放行预装"，
        //   而 planRepair 的 versionMatches 判"不匹配 ⇒ NOT_INSTALLED" —— 卡片说未安装、
        //   点启动却跑起来。两套判据共用同一个函数才谈得上"逐序等价"。
        if (actual == null && readFailed(prePkg)) {
            return LaunchTarget.Unreadable(preinstalled = true)
        }
        if (!versionMatches(dshVersion, actual)) {
            return LaunchTarget.Degraded(
                expected = dshVersion,
                actual = actual,
                preinstalled = true
            )
        }
        return LaunchTarget.Preinstalled(actual)
    }
    return LaunchTarget.MissingEntry(hasPackageJson = false)
}

/**
 * ★ R26（DESIGN-A §1.4）：`startLocked` 在 fork 之前的**决策结论**（三态）。
 *
 * 为什么需要第三态 [Reuse]：现码里"同一实例已在跑"走的是 `return StartOutcome.Started`，
 * 与"拒绝启动"和"应当 fork"都不同 —— 被压进 Refuse 会让界面报一个假失败，被压进 Proceed
 * 会让 seccomp 重试**永不 fork**（H1 的成因，见 [canJoinExistingRun]）。所以必须显式建模。
 */
sealed interface StartDecision {
    /** 前置判据都满足，应当 fork（调用点必须保证 Proceed 之后紧接着就是 fork） */
    object Proceed : StartDecision

    /** 拒绝启动，[reason] 是已本地化的原因（调用方直接落 `StartOutcome.NotReady`） */
    data class Refuse(val reason: String) : StartDecision

    /** 同一实例已有**活**的 run —— 复用现有进程，**不 fork**（调用方直接落 `StartOutcome.Started`） */
    object Reuse : StartDecision
}

/**
 * ★ R26：启动路径的**决策内核**（纯函数，JVM 可直测）。
 *
 * 输入全部是"已经读好的事实"，不碰文件系统、不碰 `Context`：
 * - `preflightOk` / `preflightReason`：[ProotCommand.preflight] 的结果（文案的最后一层兜底在这里）；
 * - `launchTarget`：[resolveLaunchTarget] 的结果（它本身也是纯函数）；
 * - `canJoinExisting`：[DshRuntime.canJoinExistingRunLocked] 的结果。
 *
 * 调用点：[DshRuntime.beginStart]（R50 拆出锁外准备段之后，`planStart` 是在
 * `synchronized(this)` 里被调的那一段；[DshRuntime.startLocked] 不再自己判，只做重判闸门）。
 *
 * 判定顺序与旧 `startLocked` 的 if 链**逐条一致**（顺序本身是契约）：
 * 1. 预检不过 ⇒ Refuse —— 预检是"环境根本不能用"，任何"复用在跑实例"的判据都排它之后；
 * 2. [LaunchTarget.Degraded] ⇒ Refuse（会跑预装、但不是用户要的版本：不许静默降级）；
 * 3. [LaunchTarget.MissingEntry] ⇒ Refuse（有 package.json = 半棵树，提示重装；没有 = 未安装）；
 * 4. [LaunchTarget.Unreadable] ⇒ Refuse（磁盘一时读不出来，不能建议重装，见该类型的说明）；
 * 5. `canJoinExisting` ⇒ Reuse（**必须**在三段 launchTarget 判定之后，与现码 `:661` 一致：
 *    包都不可信时不许因为"状态看着在跑"就放行）；
 * 6. 其余 ⇒ Proceed。
 *
 * 第 5 步的位置是 R26 的重点：seccomp 重试时状态仍是 `Starting` 但句柄已被清，
 * [DshRuntime.canJoinExistingRunLocked] 因此为 false ⇒ Proceed ⇒ 真的 fork。
 */
fun planStart(
    preflightOk: Boolean,
    preflightReason: String?,
    launchTarget: LaunchTarget,
    canJoinExisting: Boolean,
    degradedMessage: String,
    missingEntryMessage: String,
    notInstalledMessage: String,
    unreadableMessage: String
): StartDecision {
    // 兜底与旧实现同款：pre.reason 为空时才用这句。本地化文案（dsh_start_not_ready）由调用点先取，
    // 这里保留纯函数能给出的最后一层字面量 —— 否则纯函数就得依赖 Context。
    if (!preflightOk) return StartDecision.Refuse(preflightReason ?: "runtime not ready")
    return when {
        launchTarget is LaunchTarget.Degraded -> StartDecision.Refuse(degradedMessage)
        // 两条文案的区分保留（现场不同、用户该做的事也不同）：
        // 有 package.json = 装了一半（重装），连 package.json 都没有 = 没装（先装）。
        launchTarget is LaunchTarget.MissingEntry ->
            StartDecision.Refuse(
                if (launchTarget.hasPackageJson) missingEntryMessage else notInstalledMessage
            )
        launchTarget is LaunchTarget.Unreadable -> StartDecision.Refuse(unreadableMessage)
        canJoinExisting -> StartDecision.Reuse
        else -> StartDecision.Proceed
    }
}

/**
 * dsh 运行时管理器：在 proot 里启动/停止 `dsh web` 长驻进程，并捕获它打印的
 * `http://127.0.0.1:<port>/?token=XXXX`，供 WebView 加载。
 *
 * 与 [DshInstaller] 的区别：Installer 是一次性任务；Runtime 是长驻进程，所以自己管进程生命周期。
 *
 * ## 本次加固（对应审查发现的问题）
 * 1. **启动有超时、有失败出口**：原来只要 `Process.start()` 不抛异常就返回 true，之后 URL 抓不到就永远
 *    转圈。现在有 [STARTUP_TIMEOUT_MS] 看门狗 + 进程早退检测，失败会给出原因（并自动回收进程）。
 * 2. **端口不再硬编码冲突**：`port = 0` 时交给系统分配，从 dsh 输出的 URL 里回读真实端口并写回实例。
 * 3. **启动器不碰凭据**：既不从磁盘读、也不向子进程注入 API key —— Key 与模型都归 dsh 自己的
 *    设置管（原因见启动段那段注释：注入会让 dsh 模型页的写入被**拒绝**）。
 *    启动 token 会注册到 [DshLogBus] 做脱敏，不泄漏进日志。
 * 4. **孤儿进程处理**：写 `dsh.pid`；App 冷启时会**认领**（adopt）上次被系统杀掉时仍在跑的实例
 *    （端口活着就直接复用，不重启 300MB 进程），认不领就杀掉，避免"端口被旧进程占着，新实例起不来"。
 * 5. **停止可靠**：TERM → 等 5s → KILL，并清理 pid 文件；进程退出后自动让前台服务收尾（不再残留通知）。
 * 6. **崩溃可见**：进程意外退出会进入 [State.Exited]/[State.Failed]，界面据此提示而不是无声无息。
 */
object DshRuntime {

    /** 启动后等待"就绪"的最长时间（首次启动要加载大量插件，给足；脚本侧会提前 15s 放弃并给出原因） */
    const val STARTUP_TIMEOUT_MS = 180_000L

    /** 认领来的进程存活巡检间隔（见 [watchAdopted]） */
    private const val ADOPT_POLL_INTERVAL_MS = 10_000L

    /** 停止时，按 pid 终止 rootfs 内 node 的宽限时间（TERM 后等这么久再 KILL，毫秒） */
    private const val NODE_KILL_GRACE_MS = 2_000L

    /**
     * 「等一个正在跑的实例彻底停稳」的时间预算上限（毫秒）—— **[stopAndWait] 与
     * `DshInstances.delete` 共用这一个值**。
     *
     * ★ BL-226：原来两处各写一个把字面量（这里 13_000、删除那边 8_000），删除侧的注释还
     *   自称"与 stopAndWait 的预算一致"—— 实际差 5 秒。后果是"删除正在运行的实例"在
     *   8s 处判超时、对仍在写 node_modules 的 proot 调 `deleteRecursively()`，留下 300MB
     *   级残留，下次冷启被 `adoptOrphanInstanceDirs` 收养成幽灵空壳。
     *   现在只有这一个常量，两边谁也不可能再漂开。
     *
     * 数值依据见 [stopAndWait] 的 KDoc：收尾链最坏 ≈12s（2 + 2.5 + 2.5 + 5），留 1s 余量。
     */
    const val STOP_SETTLE_BUDGET_MS = 13_000L

    /**
     * 停止时，等 proot 响应 SIGQUIT / 确认它已经退出的宽限时间（毫秒）。
     *
     * ★ R16/fix4（BL-138）：两段式 —— 先总时长 [PROOT_EXIT_GRACE_MS]，仍在则以
     * [PROOT_EXIT_GRACE_EXTENDED_MS] 为增量再等（总上限 = 两段之和）。依据（bebug (2)，
     * `reports/round16/V4-orphan-proot.md`）：SIGQUIT → proot 的 `kill_all_tracees()` 要先把
     * node 的**整棵子进程树**逐个 SIGKILL 再自己退出，收整棵树可能 >1s —— 旧实现单段 1s 到期
     * 即打"停止后 proot 仍存活"警告（01:49:21 pid=13662 即该窗口产物），把正常收尾误报成异常。
     * 两段式让"1 秒外退出"不再触发警告；真残留（两段全过仍活）照样被抓到。
     */
    private const val PROOT_EXIT_GRACE_MS = 1_000L

    /** 停止校验的第二段宽限（毫秒）：第一段未退出时的增量等待，见 [PROOT_EXIT_GRACE_MS] */
    private const val PROOT_EXIT_GRACE_EXTENDED_MS = 4_000L

    /** 脚本打印 node 真实 pid 的行：`[start-dsh] node pid: 12345`（与 start-dsh.sh 的格式一致） */
    private val NODE_PID_LINE = Regex("""\[start-dsh]\s*node\s*pid:\s*(\d+)""")

    sealed class State {
        object Idle : State()
        data class Starting(val instanceId: String, val name: String) : State()
        data class Running(
            val instanceId: String,
            val name: String,
            val url: String?,
            val port: Int,
            /** 是否是从上一进程"认领"的（没有 Process 句柄，靠 pid 管理） */
            val adopted: Boolean = false
        ) : State()

        data class Stopping(val instanceId: String, val name: String) : State()
        data class Failed(val instanceId: String, val name: String, val reason: String) : State()
        data class Exited(val instanceId: String, val name: String, val code: Int) : State()
    }

    /** 启动请求的结果（同步预检阶段） */
    sealed class StartOutcome {
        object Started : StartOutcome()
        data class NotReady(val reason: String) : StartOutcome()
        data class Failed(val reason: String) : StartOutcome()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 兼容旧界面：[running] 仅在 [State.Running]/[State.Starting] 时非空 */
    data class Running(val instanceId: String, val port: Int, val url: String?)

    private val _running = MutableStateFlow<Running?>(null)
    val running: StateFlow<Running?> = _running.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 启动串行化锁（K02）。[start] 是 `suspend`，不能用 `@Synchronized`（会把宿主线程锁跨越挂起点）。
     * 用协程 [Mutex] 把"停旧实例 → 等它退干净 → 清孤儿 → 起新 proot"整段串起来：
     * 两次并发 [start] 不会交错，新旧 proot 也就不会同时抢同一个端口。它只保护 [start]，不碰
     * `@Synchronized` 的那把对象锁（[startLocked]/[stop] 用的仍是对象监视器），所以不会与停止协程
     * 里的 `synchronized(this)` 互相死锁。
     */
    private val startMutex = Mutex()

    /** 启动看门狗：新一次启动前先取消上一次，避免"重试"时两个看门狗同时计时（会让重试的实例提前被判超时） */
    private var watchdogJob: Job? = null

    /** 认领来的进程的存活巡检（见 [watchAdopted]） */
    private var adoptWatcher: Job? = null

    /**
     * 已经用过 `PROOT_NO_SECCOMP` 兜底重试的实例。
     * 每次**用户主动启动**（[start]）都会清掉，于是"一次用户操作最多重试一次"，不会形成重试风暴。
     */
    private val seccompFallbackUsed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 状态当前归属于哪个实例（Idle 表示没有归属）。用于"迟到的回调不许改别人的状态" */
    private fun ownerOf(st: State): String? = ownerOfState(st)

    /** 仅当"当前状态仍属于该实例"时才写入新状态，避免覆盖掉已经启动的另一个实例 */
    private fun setStateIfOwned(instanceId: String, next: () -> State) {
        synchronized(this) {
            if (ownerOf(_state.value) == instanceId) _state.value = next()
        }
    }

    /**
     * 进程句柄抽象：真实 Process 或"按 pid 管"的孤儿进程。
     *
     * ★ R24 / A8：从 `private` 提到 `internal` —— 测试需要能声明这个类型才能注入 fake handle
     *   （E5 实测：`private interface` 在 JVM 侧是 package-private，测试类无法引用，
     *   于是"可测的 fork 点"这段 seam 根本写不出来）。只改可见性，方法签名一字未动。
     */
    internal interface Handle {
        val pid: Long
        fun isAlive(): Boolean

        /**
         * ★ Round24 N-3：活着 **且** 身份仍是本实例的 proot —— 只给"能否复用现有 run"
         * （[canJoinExistingRunLocked]）这一条判据用。
         *
         * 为什么单开一个判据，而不是把身份校验塞进 [isAlive]：
         * 1) [isAlive] 还是 terminate 的第一步（`if (!isAlive()) return`）。若那里也要求 cmdline 可读，
         *    一旦设备/SELinux 一时读不到 `/proc/<pid>/cmdline`，"停止"就退化成什么都不做 —— 真孤儿
         *    比"误判可复用"更糟（后者最坏只是多 fork 一次，有端口避让兜底）。停止侧的身份校验
         *    本来就另有 canSendQuitSignal 把门，不靠这个判据。
         * 2) 两个场景的失败方向相反（PLAN D-1b）：复用不确定时应判"死"（宁可多 fork），
         *    停止不确定时应"不要动"（宁可留一行诊断）。
         *
         * 默认 = [isAlive]：[ProcessHandle] 背后是真实 `Process`，pid 不会被系统复用。
         */
        fun isAliveAndOwned(): Boolean = isAlive()

        /**
         * ★ R34/RE-01：**停止之后**判"这个 proot 到底还在不在"，与 [isAlive] 分开。
         *
         * 为什么不能复用 [isAlive]：两个实现的事实来源在停止之后都可能偏"活"，偏的方式还不一样 ——
         * - [ProcessHandle.isAlive] 读 `Process.isAlive`（JVM 侧状态，Android 上是 `ProcessImpl`）；
         *   真机 DT-07 采样 13/13 次 `/proc/<pid>` 在 1~2 秒内消失，而 App 侧两段宽限（1s+4s）后
         *   仍判"存活"（`verifyProotGone` 的警告与 `stop incomplete` 是同一条结论）。
         * - [PidHandle.isAlive] 读 `ProcessUtil.isAlive(pid)`（`/proc/<pid>` 存在 ∨ `sendSignal(pid, 0)`）。
         *   pid 会被系统复用：原 proot 死了、号被别的进程用掉，这条就恒真。
         *
         * 停止路径对"活"的判断是**结论性**的（`!alive` ⇒ 宣布已停止、删 pid 文件、丢句柄），
         * 所以必须有**证据**才说活：pid 还在，**且** cmdline 里仍含本实例的标识
         * （`proot` + instanceId，口径同 [canSendQuitSignal]）。
         *
         * @return `true` = 仍在且确属本实例的 proot；`false` = 没有证据表明它还在（已退出 /
         *   cmdline 读不到 / 身份已不符）。读不到取 `false` 是**刻意**的：进程退出后
         *   `/proc/<pid>/cmdline` 立即消失，读不到正是"它已经走了"的常态。
         *
         * 与 [isAlive] 的方向差异（同一个布尔在两处取值相反）正是它必须独立存在的原因：terminate
         * 入口需要"读不到也照杀"（宁可多发一次信号），停止收尾需要"没证据就算走"（否则永远停不成功）。
         * 见 PLAN D-1b。
         */
        fun isStillTheSameProotAfterStop(): Boolean = isAlive()

        suspend fun terminate(graceMillis: Long)
    }

    /** 当前实例的 node pid（rootfs 内的 node，宿主上是 proot 的子进程）。0 = 未知 */
    @Volatile
    private var nodePid: Long = 0

    /**
     * 给 proot 发 SIGQUIT —— 这是 proot **唯一**会响应并顺手清理子进程的信号。
     *
     * proot 的 event loop 把除 `SIGQUIT/SIGILL/SIGABRT/SIGFPE/SIGSEGV` 之外的所有信号都装成
     * SIG_IGN（proot 源码 `src/tracee/event.c`："Ignore all other signals, including
     * terminating ones (^C for instance)"），所以 **SIGTERM 对 proot 完全无效** ——
     * 这也是真机日志里"停止 → 5s 后已停止"看着像成功了、其实只是等到 SIGKILL 的原因。
     * 而 SIGKILL 不可捕获：proot 的 `atexit(kill_all_tracees)` 与 `--kill-on-exit` 的清理逻辑
     * 都要求"proot 还活着、还在事件循环里"，被 KILL 时全来不及跑 → rootfs 内的 node 变孤儿、
     * 继续占着端口，下次启动就是 EADDRINUSE。
     *
     * SIGQUIT 走的正是那条清理路径（proot 源码 `kill_all_tracees2`）：先
     * `kill_all_tracees()`（对每个 tracee 发 SIGKILL）再退出事件循环。所以"先 SIGQUIT、
     * 等一会儿、不行再 SIGKILL"能让 proot 在死之前把 node 一起带走。
     *
     * @param logInstanceId 日志归属（这个 SIGQUIT 是为哪个实例发的）；null = 全局流。
     *                     失败日志不该丢，但归属对了排障时才不用翻全局流找。
     * @return true 表示信号已发出（pid 可用）；false 表示拿不到 pid，只能靠按 pid 终止 node
     */
    private fun signalProotQuit(pid: Long, logInstanceId: String? = null): Boolean {
        if (pid <= 0) return false
        // BL-046：原实现整段静默 runCatching —— 发信号失败（权限/SELinux）会让停止悄悄退化为
        // TERM/KILL 兜底，日志里没有任何线索。现在失败留一行英文诊断（R-LOG），控制流不变。
        return runCatching {
            android.os.Process.sendSignal(pid.toInt(), 3) // SIGQUIT
            true
        }.getOrElse { e ->
            val line = "[runtime] sendSignal(SIGQUIT) failed for pid=$pid: ${e.message}; falling back to TERM/KILL"
            if (logInstanceId == null) DshLogBus.append(line) else DshLogBus.appendFor(logInstanceId, line)
            false
        }
    }

    private class ProcessHandle(
        private val handle: ProotRunner.Handle,
        /** BL-040：本句柄所属实例 —— SIGQUIT 前的 cmdline 身份复核要拿它比对 */
        private val instanceId: String
    ) : Handle {
        override val pid: Long get() = handle.pid()
        override fun isAlive(): Boolean = handle.isAlive()

        /**
         * ★ R34/RE-01：停止后的存活判据 —— **不**复用 [isAlive]（JVM 侧 `Process.isAlive`）。
         *
         * 见 [Handle.isStillTheSameProotAfterStop] 的 KDoc。刻意不看 `process.isAlive`，只看两个
         * **可独立复核**的宿主事实：`pid > 0` 且 `/proc/<pid>/cmdline` 里仍有 `proot` + instanceId
         * （口径同在用的 [canSendQuitSignal]）。读不到 cmdline 也算"不在" —— 进程退出后
         * `/proc/<pid>` 立刻消失，读不到正是它已经走了的常态；pid 被复用时 cmdline 里没有这两个词，
         * 也不会误判成"活"。
         */
        override fun isStillTheSameProotAfterStop(): Boolean =
            prootStillOwnsPid(pid, ProcessUtil.cmdline(pid), instanceId)

        /**
         * 停止 proot：**SIGQUIT → 等 → 原来的 TERM/KILL 兜底**（理由见 [signalProotQuit]）。
         *
         * 预算按对半分：一半等 SIGQUIT 生效，剩下的一半留给 [ProotRunner.Handle.terminate]，
         * 所以"停止"的最坏耗时仍与改动前同量级（不会因为多了一次 SIGQUIT 而翻倍）。
         */
        override suspend fun terminate(graceMillis: Long) = withContext(Dispatchers.IO) {
            if (!isAlive()) return@withContext
            val p = pid
            // ★ BL-040：发 SIGQUIT 前先复核目标身份。pid 不缓存失败值（见 [ProotRunner.Handle.pid]），
            //   在"pid 解析失败"的设备上 terminate 现场会重新扫 /proc 差集——差集里"新出现的子进程"
            //   未必是本实例的 proot（可能是自检 runOnce、或另一实例的 proot）。SIGQUIT 对 proot
            //   意味着"带走全部 tracee 再退出"（kill_all_tracees），杀错就是整条任务连根消失。
            //   身份不符（或 cmdline 读不到）时不发 SIGQUIT，落原来的 TERM/KILL 兜底路径并记一行。
            //   pid<=0（拿不到 pid）走原有路径，不新增日志（真机常态，避免每次停止都刷一行）。
            if (p > 0 && !canSendQuitSignal(p, ProcessUtil.cmdline(p).orEmpty(), instanceId)) {
                DshLogBus.appendFor(
                    instanceId,
                    "[runtime] SIGQUIT skipped for pid=$p: could not verify it is this instance's proot " +
                        "(cmdline missing or mismatched); falling back to TERM/KILL"
                )
                handle.terminate(graceMillis)
                return@withContext
            }
            if (signalProotQuit(p, instanceId)) {
                val quitBudget = (graceMillis / 2).coerceAtLeast(500)
                val startedAt = System.currentTimeMillis()
                val deadline = startedAt + quitBudget
                while (System.currentTimeMillis() < deadline && isAlive()) {
                    kotlinx.coroutines.delay(100)
                }
                if (!isAlive()) return@withContext
                handle.terminate((graceMillis - (System.currentTimeMillis() - startedAt)).coerceAtLeast(500))
                return@withContext
            }
            // 拿不到 pid（Android 的 java.lang.Process 没有 pid()）：退化为原来的 TERM→KILL。
            // 此时"带走 node"完全依赖 [terminateNodeProcess] 那条按 pid 终止的路径。
            handle.terminate(graceMillis)
        }
    }

    /**
     * 认领来的 proot（没有 Process 句柄，只能按 pid 操作）：同样先 SIGQUIT 再 TERM/KILL。
     * [instanceId] 参与进程操作前的身份校验与日志归属。
     *
     * ★ R14-V2A F3：SIGQUIT 前的 cmdline 复核与 [ProcessHandle] 口径**对称**。PidHandle 的 pid
     *   来自认领时的 pid 文件，虽然认领当场做过 cmdline 校验，但"认领 → 停止"之间隔着任意长的
     *   时间——pid 可能已被系统复用给别的 proot。SIGQUIT 对 proot 意味着"带走全部 tracee 再退出"
     *   （kill_all_tracees），杀错就是整条任务连根消失，发信号前必须复核身份。cmdline 读不到
     *   同样不发（不确定即不发）；不匹配则落 TERM/KILL 兜底（那条路径不会误伤别的进程）。
     */
    private class PidHandle(override val pid: Long, private val instanceId: String) : Handle {
        override fun isAlive(): Boolean = ProcessUtil.isAlive(pid)

        /**
         * ★ Round24 N-3：pid 活 **且** cmdline 仍含 `proot` + 本实例 instanceId。
         *
         * 为什么必须查身份：A1a 把 [canJoinExistingRunLocked] 的"进程还活着"判据抬成了
         * "能否复用现有 run"的唯一 gates。认领态（[DshRuntime.adoptOrphan] 造的 [PidHandle]）
         * 的 pid 来自 pid 文件，而 pid 会被系统复用 —— 原 proot 已死、pid 被任何进程（甚至别的
         * 实例的 proot）用掉时，只看 `/proc/<pid>` 存在 ⇒ 每次点启动都命中"已在运行，复用现有进程"，
         * **永远不 fork**，要等 [DshRuntime.watchAdopted] 的 10s 巡检同时确认"pid 不在 且 端口关"
         * 才自愈；若端口恰被另一个 dsh 占着，两个条件永不成立 ⇒ 永久卡住（E4-N-3）。
         *
         * 口径复用 [canSendQuitSignal]（顶层纯函数，pid>0 ∧ cmdline 含 proot ∧ 含 instanceId）。
         * 它对"cmdline 读不到"取**严**（判 false）：这里不确定 = 不复用 = 走 fork，
         * 与 PLAN D-1b 的默认方向一致（宁可多 fork 一次，也不要界面空转 180 秒）。
         */
        override fun isAliveAndOwned(): Boolean =
            isAlive() && canSendQuitSignal(pid, ProcessUtil.cmdline(pid).orEmpty(), instanceId)

        /**
         * ★ R34/RE-01：[PidHandle] 的停止后存活判据 —— 必须带身份证，不能只看 `/proc/<pid>`。
         *
         * [isAlive]（`/proc/<pid>` 存在 ∨ `sendSignal(pid, 0)`）在停止路径上是**朝"永远活着"偏**的：
         * pid 被系统复用给任何进程之后它恒真，而认领态（本类）恰恰只有 pid 一个把手。停止收尾用
         * `!alive` 判"gone"，偏真就等于"每次停止都失败"（RE-01 的另一半 —— 审计只看了 `stopSucceeded`
         * 那一行，没看这条判据本身的偏置）。
         *
         * 判据与 [isAliveAndOwned] 相同（这个 pid 上还是不是本实例的 proot），但**故意各自实现**：
         * 一个回答"能否复用现有 run"，一个回答"停止是否已经生效"，将来可能分叉；直接互相调用会把
         * 下一次改动的方向绑在另一个用途上。共用的是下面 [prootStillOwnsPid] 那一条**判据**，
         * 不是这两个方法本身。
         */
        override fun isStillTheSameProotAfterStop(): Boolean =
            prootStillOwnsPid(pid, ProcessUtil.cmdline(pid), instanceId)

        override suspend fun terminate(graceMillis: Long) = withContext(Dispatchers.IO) {
            if (!isAlive()) return@withContext
            if (pid > 0) {
                // R14-V2A F3：身份复核（与 ProcessHandle 同款判据，public 纯函数，见 canSendQuitSignal）
                if (canSendQuitSignal(pid, ProcessUtil.cmdline(pid).orEmpty(), instanceId)) {
                    // BL-046：与 signalProotQuit 同款 —— 发信号失败不许静默（否则停止悄悄退化
                    // 为 TERM/KILL 兜底却查无实据）。控制流不变，仅补英文诊断。
                    runCatching { android.os.Process.sendSignal(pid.toInt(), 3) } // SIGQUIT
                        .onFailure { e ->
                            DshLogBus.appendFor(
                                instanceId,
                                "[runtime] sendSignal(SIGQUIT) failed for pid=$pid (PidHandle): ${e.message}; " +
                                    "falling back to TERM/KILL"
                            )
                        }
                } else {
                    DshLogBus.appendFor(
                        instanceId,
                        "[runtime] SIGQUIT skipped for pid=$pid (PidHandle): cmdline missing or mismatched; " +
                            "falling back to TERM/KILL"
                    )
                }
                val quitBudget = (graceMillis / 2).coerceAtLeast(500)
                val startedAt = System.currentTimeMillis()
                val deadline = startedAt + quitBudget
                while (System.currentTimeMillis() < deadline && isAlive()) {
                    kotlinx.coroutines.delay(100)
                }
                if (!isAlive()) return@withContext
                ProcessUtil.kill(
                    pid,
                    (graceMillis - (System.currentTimeMillis() - startedAt)).coerceAtLeast(500),
                    logInstanceId = instanceId
                )
                return@withContext
            }
            ProcessUtil.kill(pid, graceMillis, logInstanceId = instanceId)
        }
    }

    @Volatile
    private var handle: Handle? = null

    @Volatile
    private var appContext: Context? = null

    /** 记录用：实例 id → 名称（多线程读写：start/stop/onProcessExit/adopt 各在不同协程） */
    private val nameOf = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 最近一次"主动停止"针对的实例 id。
     * 用来区分"用户/系统主动停"与"进程自己崩了"：主动停止时进程被 SIGTERM 杀死也会触发
     * [onProcessExit]（退出码 143），若不加区分就会被误报成"意外退出 code=143"，
     * WebView 也会显示成错误而不是"已停止"。start() 会清掉它，开始新的生命周期。
     */
    @Volatile
    private var stopRequestedFor: String? = null

    /**
     * BL-038 世代号（run generation）：每**真正启动一个新进程**（[startLocked] 走到 fork 那一步）递增一。
     *
     * 为什么需要它："停后秒启"（同实例）时旧进程的收尾是异步的 —— 旧 run 通过
     * [ProotRunner.start] 注册的 onLine/onExit 回调、以及它留下的看门狗，都可能在**新 run 已经
     * 接管现场之后**才触发。没有世代隔离时，旧 onExit 会把新 run 的 `handle`/`nodePid` 清掉
     * （进程从此停不掉的"半孤儿"），退出码 137 这类值还会去烧新 run 的 seccomp 兜底机会。
     * 回调闭包捕获自己这一代的号（构造 [ProotRunner.start] 时传入），触发时与本字段比对：
     * 不符 = 旧世代的迟到事件，只允许做无副作用清理（pid 文件 compare-and-delete）并打英文日志。
     *
     * 注意两点：
     * 1. 只在**真正 fork 新进程**的那一步递增 —— [startLocked] 的"复用早退"（同实例已在跑）
     *    绝不能碰它，否则会把还活着的当前 run 的回调一次性打成 stale。
     * 2. 只在 startLocked（持对象监视器）里自增；回调侧按 @Volatile 读取，够用。
     */
    @Volatile
    private var runGen: Long = 0

    /**
     * BL-038：上一次"stale 世代输出"提示打过哪个 gen。旧进程退出前可能刷多行输出，
     * 逐行都打"已忽略"会把实例日志刷满 —— 每个 stale 世代只提示一次（退出回调那次另有日志）。
     */
    private val staleGenNoted = java.util.concurrent.atomic.AtomicLong(-1L)

    /**
     * ★ N3（round32）：上一次"候选 URL 全被 host/scheme 门拒绝"提示打过哪个 gen。
     *
     * 与 [staleGenNoted] 同样的理由：伪造行可能被大量刷入，逐行都记会让实例日志被
     * 攻击者可控的内容淹没（既费空间，也把真正有用的行挤掉）。每代只提示一次。
     */
    private val rejectedUrlNoted = java.util.concurrent.atomic.AtomicLong(-1L)

    /**
     * ★ R49/H-1（审计 S-04）：本次 run 里**脚本亲自报出的监听端口**，0 = 还没拿到可信值。
     *
     * 为什么要这个字段：`onProcessLine` 的端口门基准原来是 [startLocked] 的 `launchPort`，
     * 而 `launchPort == 0`（= 默认配置：新实例端口 0，或配置端口被占后避让为 0）时端口这一维
     * **整维弃权**（见 [webUiUrlAllowed] 的 KDoc）。而 `port == 0` 是**默认值**
     * （[DshInstance.port]），所以绝大多数用户实际只有 host + scheme 两道门。
     *
     * 取值的来源是脚本自己那一行 `[start-dsh] READY port=<n>`
     * （`start-dsh.sh` 在就绪收尾处打印；PORT=0 时它从真实 token URL 里解出内核挑中的端口，
     * 该脚本 :833-848 的 K35 注释）。**必须先 `Probe.isPortOpen(n)` 通过才采信** —— 这一条是
     * 本字段唯一的把关，理由见下。
     *
     * ## 诚实登记：这是"收窄"，不是"闭合"
     * 这一行和 `dsh web: …` 走的是**同一条输出流**（脚本 `flush_new` 原样透传 node 的 stdout），
     * 所以 rootfs 内有执行能力的代码**也能伪造它**。真正不可伪造的判据是"这个端口由我们自己的
     * 脚本/node 绑定"，而在 proot **没有网络隔离**（`ProotCommand` 的 argv 里没有 `--net`）的
     * 前提下，宿主无法区分"node 监听的端口"和"rootfs 内攻击者监听的端口"——
     * 这一条既有 KDoc 里已经写过（[webUiUrlAllowed] 的"代价"段），本轮没有、也不可能在
     * Kotlin 这一层解决它（要 `docs/PLAN-SANDBOX.md` 的沙箱）。
     *
     * 那补这一维换来的是什么：攻击者要从"只要往 stdout 写一行任意端口的 URL"升级成
     * ① 还得在 rootfs 内**真的 bind 那个端口**（[Probe.isPortOpen] 会拒掉不存在的端口）+
     * ② 还得伪造脚本的协约行 `READY port=`。这与"端口不匹配即拒"在**固定端口档**上的效果一致，
     * 只是多了一个可伪造的来源；它挡住的是"顺手写一行 `http://127.0.0.1:40404/…`"这类
     * 成本最低的形态，**挡不住**已经能在 node 进程里跑代码的插件（那种能力本来就是完整的）。
     *
     * ## 为什么不"首值锁定"
     * 允许后续 `READY port=` 覆盖（而不是只认第一个）：脚本一次 run 只打印一行（就绪收尾处），
     * 所以正常路径没有覆盖；而万一攻击者在 READY 之前先塞了一个（此时 [Probe.isPortOpen]
     * 可通过，因为他能在 rootfs 里 bind），随后的**真实** READY 行能把锚点纠正回来，
     * 真实 URL 仍能被采信 —— 避免把一次投毒变成"实例永远起不来"的自伤。
     *
     * 清空时机：每**真正 fork 新进程**那一刻（`++runGen` 旁），与 [runGen] 同一条纪律 ——
     * 旧 run 的端口一格都不许带进新 run。写入侧也要求 `gen == runGen`（stale 行只进日志）。
     *
     * 只在 `launchPort <= 0` 时被 [onProcessLine] 采信：固定端口档的基准是**宿主自己选的**、
     * 由 [resolveLaunchPort] 的预检唯一决定，比任何回读值都可信，不许被这里覆盖。
     */
    @Volatile
    private var verifiedScriptPort: Int = 0

    // --- 启动 ---------------------------------------------------------------

    fun runningInstanceId(): String? = (_state.value as? State.Running)?.instanceId
        ?: (_state.value as? State.Starting)?.instanceId

    /**
     * ★ BL-036：含 Stopping 的"运行时通道占用者"——当前状态是 Starting/Running/Stopping 时返回其
     * instanceId，否则（Idle/Failed/Exited）返回 null。
     *
     * 与 [runningInstanceId] 的分工（两者都保留，别互相替换）：
     * - [runningInstanceId]（不含 Stopping）回答"现在还能对着它做停止/打开界面吗"——Stopping 期再发
     *   停止是空转（[stop] 里已按 BL-036a 显式 no-op），所以它不算"在跑"。
     * - 本函数回答"运行时通道是否仍被这个实例占着、进程是否还没收尾完"——删除实例、等进程退干净
     *   这类场景必须用它：Stopping 窗口里用 [runningInstanceId] 判"没在跑"，就会把进程还活着的
     *   实例目录直接删掉（BL-036 的后半）。
     */
    fun activeInstanceId(): String? = activeOwnerOf(_state.value)

    fun currentState(): State = _state.value

    /**
     * 启动某实例的 dsh web。已有运行实例时先停掉（单实例策略：避免多个 300MB 进程压垮手机）。
     *
     * ## K02 / BL-007：先停到位、再起；阻塞清理移出同步块
     * 本方法是 `suspend`，用 [startMutex] 把整条启动路径串行化（两处入口几乎同时进来时，第二个会
     * 排队，而不是两边都看到"没实例在跑"从而同时起两个 300MB 的 node）。关键改动：
     * - **先停到位再起**：旧实现对"别的实例在跑"走的是**异步** `stop(...)`，不等旧进程真的退出就
     *   去 fork 新 proot —— 新旧两个 proot 会短暂并存、抢同一个端口（EADDRINUSE）。现在改成在
     *   进入 [startLocked] 之前先 [stopAndWait]，确保旧实例真正离开 Stopping 才继续。
     * - **阻塞清理移出同步块**：清孤儿（[ProcessUtil.killStale]）与按 pid 收掉上一轮 node
     *   （[terminateNodeProcess]，内部可能 sleep 到秒级）都放在这里（**不持对象监视器**）做，
     *   不再卡住 `@Synchronized` 的 [startLocked]/[stopIf]/[stop]。真正需要原子的"落 Starting →
     *   fork → 落 handle/pid → `++runGen`"仍在 [startLocked] 的监视器里。
     *
     * ★ R50 / ANR-01：**整个启动准备**（[ProotCommand.preflight] / `mkdirs` / patch overlay /
     *   `sessions/` 扫描 / 端口探测 / [nodeHeapMb] 的 ActivityManager 调用）也已移出对象监视器
     *   （见 [prepareLaunch]）—— 旧实现从 preflight 一路持锁到 fork，把主线程的 `stop()` 挡在锁外
     *   几百毫秒到几秒（[stop] 有主线程调用点）。
     *
     *   ⚠️ 剩下的**不是**"判据 + 落状态 + fork 这一小段"：fork/exec、子进程快照与 pid 解析的
     *   `/proc` 扫描、pid 文件的一次 `fd.sync()`、四条 `DshLogBus.appendFor` 仍在 [startLocked]
     *   的监视器里（逐项清单与"为什么不挪"见 [startLocked] 的"锁内到底还剩什么"）。这次改动
     *   把 ANR 窗口**显著缩小**了，但没有关死 —— 别照"锁内只剩一小段"估算它。
     *
     * 为什么 stopAndWait 放在监视器**之外**：停止协程收尾时自己要 `synchronized(this)`，若在持锁时
     * 阻塞等它，就会死锁。[startMutex] 是协程锁、不占对象监视器，二者不冲突。
     */
    suspend fun start(context: Context, instance: DshInstance): StartOutcome = startMutex.withLock {
        // ★ BL-036/038：判据用 activeInstanceId()（含 Stopping）。旧实现只看 runningInstanceId()，
        //   于是"停后秒启"（同实例，上一轮 stop 的收尾协程还在跑 TERM→KILL 链、_state 仍是 Stopping）
        //   时这里看到的 current==null —— 不等待、直接 killStale + startLocked，旧 proot 还没死透
        //   就 fork 新 proot：两个 proot 短暂并存（抢端口），旧 onExit 迟到还会清掉新 run 的句柄。
        //   现在：Stopping(同 id) 同样走 stopAndWait 等到位（stop() 对 Stopping 已按 BL-036a no-op，
        //   不会重复发停止；旧进程的退出由 in-flight 收尾协程负责推进状态）。
        val current = activeInstanceId()
        if (current == instance.id) {
            val st = _state.value
            if (st is State.Stopping) {
                // 同实例还在停（"停后秒启"）：等到位再起 —— 旧实现此时 current==null（只看
                // runningInstanceId），直接走下面的 killStale + fork：旧 proot 被 SIGKILL（跳过
                // SIGQUIT 的 kill_all_tracees）、rootfs 内 node 变孤儿占着端口，且旧 onExit 迟到
                // 还会清掉新 run 的句柄（BL-038）。stopAndWait 到位后旧进程已收尾，无需再清理。
                if (stopAndWait(reason = stopReasonDefault())) {
                    return@withLock beginStart(context, instance, noSeccomp = false)
                }
                // 超时（★ Round24 N-1：13s 上限，见 stopAndWait 的 KDoc —— 它比 stop() 最坏
                // 耗时 ≈12s 略高；旧注释写的 8s 与四段常量矛盾，是"停后秒启走兜底分支"的成因）：
                // 旧进程可能还活着。保持与改动前同款的兜底清理再启动（killStale / terminateNodeProcess
                // 都带 pid 文件 + cmdline 身份校验，是窄口径清理，不会误伤别的进程）。
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] previous stop of ${instance.name} did not finish within grace; " +
                        "running stale cleanup before starting anyway"
                )
            } else {
                // 同实例已在跑（Running/Starting）：交给 beginStart 的"复用"快路径；
                // 绝不能 killStale（那会杀掉活着的它）。
                return@withLock beginStart(context, instance, noSeccomp = false)
            }
        }
        // K02：别的实例在跑——先停掉并**等它真的退出**（离开 Stopping），再起新 proot。
        if (current != null && current != instance.id) {
            if (!stopAndWait(stopReasonDefault())) {
                // 超时也继续（已给足宽限期）；留一行英文诊断（R-LOG）。
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] previous instance did not stop within grace; starting ${instance.name} anyway"
                )
            }
        }
        // BL-007：把阻塞的孤儿清理放在对象监视器**之外**（这里在 IO 线程、未持 @Synchronized 锁）。
        // 先清干净再启动的语义不变：killStale 收上一轮残留 proot、terminateNodeProcess 按 pid 收上一轮
        // node（proot 被 SIGKILL 时来不及带走它，会占着端口）。
        //
        // ★ BL-047 判定（R15 批 B；读全调用链后**有意保留在 startMutex 之内**，只补此注释）：
        //   R12-A1-5 建议把本段挪到 withLock 之外"以竞态复检换延迟"，评估后否决，原因是挪出会引入
        //   一个**破坏级**窗口而无互补手段可封：
        //   1) 本段按 instance.id 操作（killStale 读 dsh.pid、terminateNodeProcess 读 dsh-node.pid），
        //      而并发 start(同实例) 的窗口真实存在（DshLauncher.startInstance 被实例页/详情页/右面板/
        //      WebView 重试四处复用，UI 无启动防重）。
        //   2) 挪出后，B 的锁外清理可与 A 的持锁 fork 并发：A fork 后立刻 writePidFile、脚本写
        //      dsh-node.pid；B 的 killStale 若在新文件落盘后读文件，cmdline 身份校验（proot +
        //      instanceId）对**新生进程同样成立**（它本来就是本实例的 proot），B 会 SIGKILL 掉 A 刚
        //      起来的进程；terminateNodeProcess 对新生 node 同理。杀完 B 进锁、复检见"同实例在跑"
        //      还会走复用分支 —— 复检拦得住状态覆写，拦不住**已发出的信号**。
        //   3) 收益面很小：清理只针对"上次收尾失败留下的残留"（正常路径下两个 pid 文件已删，本段
        //      是两次文件读的 no-op）；"A 运行中 → 启动 B" 的 2s 级等待来自上面 stopAndWait 的正确性
        //      等待（R12-A1-5 原文也认定可接受），不来自本段。
        //   故：宁可让残留边角启动多等 ≤2s（有界、且端口避让 `resolveLaunchPort` 兜底），也不换
        //   一个能杀掉新生进程的窗口。
        withContext(Dispatchers.IO) {
            ProcessUtil.killStale(instance.id)
            terminateNodeProcess(instance.id, 0)
        }
        // ★ R50 / ANR-01：注意这两个入口现在调的是 [beginStart]（判据锁内 → 准备锁外 → fork 锁内），
        //   不是旧的"整段持锁" [startLocked]。锁协议与阻塞边界的说明见 [beginStart] 的 KDoc。
        beginStart(context, instance, noSeccomp = false)
    }

    /**
     * ★ Round24 A1a：能否复用"已经在跑的这一次"（H1 / BL-012 修复）。
     *
     * **为什么不是 [runningInstanceId]**：它只看状态，**不看进程是否还活着**。seccomp 重试
     * （[retryIfSeccompLooksGuilty]）在 [onProcessExit] 已清 `handle` 之后调进来，状态仍是
     * `Starting(A)` ⇒ 旧判据打"已在运行，复用现有进程"直接返回 ⇒ 新 proot 从未 fork
     * ⇒ 界面空转 180 秒报超时（E4 已用独立模型在 fix10 上跑红复现）。
     *
     * 三元组：状态属于本实例 ∧ 状态是 `Starting`/`Running` ∧ 有**活**句柄。
     * - 不带 gen 校验：（E1-05）`Handle` 接口不暴露 owner，A 版无法校验归属；但
     *   [onProcessExit] 先清 `handle`、后进重试 ⇒ 重试路径必然读到 null。
     * - isAlive 的失败方向：取"偏死"（不确定 = 不复用 = 走 fork）—— 复用错了的后果是界面空转
     *   180 秒 + 孤儿；fork 错了只是短暂两个 proot，有端口避让（`resolveLaunchPort`）和
     *   SIGQUIT 清理兜底，可恢复性更好（PLAN D-1b）。
     *   ⚠️ 这与 terminate 里的用法方向相反（那里 `!isAlive()` 早退意味着"停止什么都不做"），
     *   所以身份校验另开了 [Handle.isAliveAndOwned]，没有塞进 [Handle.isAlive]（见那里的注释）。
     *
     * 判据本体在顶层纯函数 [canJoinExistingRun] 里（JVM 单测直接钉，不依赖 android）。
     */
    @Synchronized
    private fun canJoinExistingRunLocked(instanceId: String): Boolean {
        val st = _state.value
        // 先做两条零代价判据（归属/状态）：[Handle.isAliveAndOwned] 对 PidHandle 要读
        // /proc/<pid>/cmdline，而本函数在对象监视器里被调用 —— 不该为"状态本来就不匹配"的
        // 绝大多数情形去读文件。判据本体仍是顶层纯函数（这里只是它的短路形式）。
        if (!runStateAllowsJoin(instanceId, st)) return false
        val h = handle ?: return false
        // runCatching 默认 false：判活本身抛异常（SELinux 挡 /proc 等）时按"死"处理 ——
        // 宁可多 fork 一次，也不要把状态机永远钉在"复用"上（PLAN D-1b 的默认方向）。
        return runCatching { h.isAliveAndOwned() }.getOrDefault(false)
    }

    /**
     * ★ R50 / ANR-01：`startLocked` 在**锁外**那段阻塞准备的产出（见 [prepareLaunch]）。
     *
     * 只带两样东西：fork 之后**还要用**的那个端口，以及构造好的 proot 命令行。
     * 其余中间量（`instancePathInRootfs` / `homeGuest` / `argvEnv`…）都是准备的本地细节，
     * 出了准备函数就没人再读 —— 故意不塞进来，免得下一个人以为它们能跨两段用。
     *
     * 为什么端口必须带出来：它既是 `_running.value` 的初值，也是 [onProcessLine] 的端口门基准
     * （`expectedPort`），两者都发生在锁内那一段。
     */
    private data class StartPrep(
        val launchPort: Int,
        val spec: ProotCommand.Spec,
    )

    /**
     * 启动编排：**判据（锁内）→ 阻塞准备（锁外）→ 落状态 + fork（锁内）**。
     *
     * [StartOutcome] 的三条出口（Started / NotReady / Failed）语义不变；真正 fork 的那一段仍在
     * [startLocked]（仍然是 `@Synchronized`，也仍然是"每真正启动一个新进程就 `++runGen`"的唯一处）。
     *
     * ## ★ R50 / ANR-01：为什么要把"准备"搬出对象监视器（缺陷本体）
     *
     * 旧实现整个启动体是 `@Synchronized` 的：从 [ProotCommand.preflight] 一路到
     * `ProotRunner.start` 都持有 [DshRuntime] 的对象监视器。而 [stop] / [stopIf] 用的是**同一把**
     * 监视器，且 `stop()` 有**主线程**调用点（`DshWebViewActivity` 的停止按钮、
     * `DshRuntimeService.onStartCommand` / `onDestroy`）。启动慢时主线程会卡在这把锁上。
     *
     * 当年那把锁里的阻塞项，以及它们**现在**在哪（★ 这张表就是"ANR 窗口还剩多少"的答案）：
     *
     * | 阻塞项 | 旧位置 | 现在 |
     * |---|---|---|
     * | [ProotCommand.preflight]（含同步 DNS 解析） | 锁内 | **锁外**（[beginStart]，早于 `planStart`） |
     * | `mkdirs` / 日志轮转 / patch overlay 的 `fsync` | 锁内 | **锁外**（[prepareLaunch]） |
     * | `sessions/` 树递归（会话锁清理） | 锁内 | **锁外**（[prepareLaunch]） |
     * | 端口探测（[Probe.isPortOpen]，被占时 300ms） | 锁内 | **锁外**（[prepareLaunch]） |
     * | [nodeHeapMb] 的 ActivityManager 调用 | 锁内 | **锁外**（[prepareLaunch]） |
     * | `fork+exec`（`spec.toProcessBuilder().start()`） | 锁内 | **仍在锁内** —— 见 [startLocked] |
     * | pid 解析的 `/proc` 全表扫描（[ProotRunner.start] 里第三路径） | 锁内 | **仍在锁内** —— 见 [startLocked] |
     * | pid 文件写入的一次 `fd.sync()` | 锁内 | **仍在锁内** —— 见 [startLocked] |
     *
     * 也就是说：这次改动把**毫秒到秒级的那几项**（预检 / 树递归 / 端口探测 / overlay 的 fsync）
     * 搬走了，但 fork/exec、`/proc` 扫描、pid 文件的 fsync 这类"必须与状态配对"的动作还在里面。
     * 和旧实现相比是**缩小**，不是**关闭** —— [startLocked] 的"锁内到底还剩什么"逐项解释了
     * 为什么它们挪不动。
     *
     * ## 拆分的边界（哪一段必须留在锁里，依据是什么）
     *
     * 状态机的硬不变式只有一条：**"落 `State.Starting` → fork → 落 `handle` → `++runGen`"必须原子**
     * （这是**四步同处一个临界区**的意思，不是书写顺序 —— 代码里 `++runGen` 排在 fork 之前，
     * 因为 onLine/onExit 闭包要用它，见 [startLocked]）。
     * 判据在 [canJoinExistingRunLocked]（状态是本实例的 Starting/Running **且**有**活**句柄）——
     * 若在 `Starting` 与 `handle` 之间放开锁，第二个入口会看到"Starting 但没有句柄"⇒ 判不可复用
     * ⇒ 再 fork 一个 proot，两个 300MB 进程抢同一个端口（H1 家族的老现场）。所以那一段整体留在
     * [startLocked] 里。注意：那个监视器里除了这四步，还夹着几件"一旦挪出去就会破坏它们"的动作
     * （pid 文件的 fsync、`/proc` 扫描、几条 `appendFor`），清单与理由同样见 [startLocked]。
     *
     * fork **之前**的准备不参与状态判定：它们的产出是"事实"（预检结论 / 树是否完整 / 端口是否空闲）
     * 或"磁盘副作用"（`mkdirs` / 日志轮转 / patch overlay / 会话锁清理），谁在什么时刻做都不会
     * 写 `_state`。所以全部放到锁外（[prepareLaunch]），**顺序一字未改**。
     *
     * ## 代价：判据会过期 ⇒ 落锁后必须**重判**（这是拆分的前提，不是防御性代码）
     *
     * 锁外那段里世界会变（认领 / seccomp 兜底重试 / 并发 start 都可能插进来，后者绕开
     * [startMutex]）。旧实现靠"整段持锁"天然屏蔽了这些，现在由 [startLocked] 入口那道
     * [canJoinExistingRunLocked] 闸门补回来 —— 见那里的说明，别把它当冗余删掉。
     *
     * ## 还剩什么代价（如实记，别当成"没有代价"）
     *
     * 1. **"准备期间点停止"会丢一次**：那一刻本实例的 `Starting` 还没落，状态是
     *    Idle/Failed/Exited（若上一轮停止在 [stopAndWait] 里超时，也可能仍是 Stopping —— 那时
     *    [stop] 按 BL-036a 直接 no-op，更是什么都不做）。于是 [stop] 走"没有在跑"的分支 ⇒
     *    本次启动照旧 fork。旧实现里 `stop()` 会被监视器挡到 fork 之后，于是那次"停止"能停掉
     *    刚起来的进程。差别是"旧的赢、新的丢一次"；窗口 = 准备时长，且用户看到的是
     *    "实例起来了"（可见、可再点一次停止），不是静默丢状态。
     *
     *    但"状态是 Idle/Failed/Exited"的那种 [stop] **不是纯 no-op** —— 它会做三件事，都是
     *    **既定语义**、在这里只是如实登记，不是要改（Stopping 那支则是真 no-op，只留一行日志）：
     *    - `adoptWatcher?.cancel(); adoptWatcher = null`：取消认领巡检。这两行在 [stop] 里排在
     *      `instanceId == null` 判断**之前** —— 只要没被开头那道 Stopping 早退拦下（BL-036a 的
     *      真 no-op），任何一次 [stop] 都会走到它们。此刻状态属 Idle/Failed/Exited
     *      （`Starting` 还没落），巡检本来就该失效，取消是对的。
     *    - 该分支末尾照旧 `_state.value = State.Idle` / `_running.value = null`（复位语义不变）。
     *      对本次启动无害：[startLocked] 随后会用自己的 `Starting` 覆盖掉，且它的重判读到的
     *      "Idle" 恰好就是"可以起"的结论。
     *    - 若 `handle` 上还留着上一轮"停止没成功"的句柄（Round24 N-2 的保留逻辑），
     *      `instanceId == null` 分支会 `scope.launch { … leftover.terminate(5000) … }`
     *      真的去终止那个进程。
     *      危害低：那个句柄按 N-2 的语义本就该被收掉，且协程内用 `handle === leftover`
     *      引用校验兜住"期间新 run 已换句柄"的情形（换了就一个都不动）。
     *      唯一要记住的后果：这次"准备期间的停止"**可能真的杀掉一个还活着的旧 proot**，
     *      而本次启动仍然照常 fork —— 也就是"停了一个别人、没停到这一次"。
     * 2. **放弃分支上副作用已经发生**（[startLocked] 重判为"别处已经起起来了"时）：`mkdirs` /
     *    端口探测 / 会话锁清理都是幂等的；唯一的代价是那次 patch overlay 重写会让 dsh-hmr 多做
     *    一次 recompose。只在"准备期间恰好有别的入口把同一实例起起来"的窄窗口里出现。
     * 3. **Reuse 出口不再执行四个生命周期复位**（有意的，别当成漏了）：旧实现在 `planStart`
     *    判定**之前**就做这四个动作（`stopRequestedFor` 按 [shouldClearStopRequested] 清 /
     *    `adoptWatcher?.cancel()` / `seccompFallbackUsed.remove` / `nodePid = 0`），然后
     *    `planStart` 仍可能回 Reuse —— 那条路径上四个动作照样生效。现在它们下沉到
     *    [startLocked] 入口（重判之后），而 Reuse 出口在 [beginStart] 里就
     *    `return StartOutcome.Started`、**根本不进** [startLocked]，于是复用活实例时这四件事
     *    整体不做了。
     *    旧行为为什么是坏的：复用意味着"这个实例本来就在好好跑"，此时 `nodePid = 0` 会打掉
     *    **正在跑的那个** node pid（[stop] 于是只能退化成读 `dsh-node.pid` 文件），
     *    `adoptWatcher?.cancel()` 会取消认领巡检（认领来的进程从此没人看着它死没死）——
     *    正是"复用一个活实例反而把它弄坏"。所以新行为是正确的，**故意的**。
     *
     * @param noSeccomp true 时额外注入 `PROOT_NO_SECCOMP=1`（部分设备内核对 proot 的
     *   ptrace/seccomp 加速不兼容，rootfs 内的进程一启动就被杀）。同一次"用户主动启动"里
     *   最多自动兜底一次，见 [seccompFallbackUsed]。
     */
    private fun beginStart(context: Context, instance: DshInstance, noSeccomp: Boolean): StartOutcome {
        // 这两行不需要监视器：appContext 是 @Volatile 标量，nameOf 是 ConcurrentHashMap。
        // （旧实现里它们只是"顺手写在了锁内"，不是任何不变式的一部分。）
        appContext = context.applicationContext
        nameOf[instance.id] = instance.name
        // ★ R50 / ANR-01：四个"生命周期复位"（清 stopRequestedFor / 取消认领巡检 /
        //   放回 seccomp 兜底机会 / `nodePid = 0`）已下沉到 [startLocked] 的**入口**——
        //   它们改的是**全局字段**，只有在"这一轮确实要 fork"时才能动。放在这里（锁外、且早于
        //   任何判据）会踩一条新的坏路径：若锁外准备期间别的入口把同一实例起起来了，
        //   [startLocked] 的重判会放弃本次启动 —— 那时 `nodePid = 0` 已经打掉了**对方的** node pid，
        //   对方的 stop 就只能退化成读 pid 文件。复位必须在"确认要 fork"之后、同一临界区里做。

        // 预检失败**不在这里早退**：它的结论要和 launchTarget 一起进 [planStart] 才能保证
        // "判定顺序只有一份"。顺序上它仍是第一条（见 planStart 的文档），这里只取事实。
        val pre = ProotCommand.preflight(
            context, DshPaths.ROOTFS_DIR,
            "${ProotCommand.GUEST_ROOT}/scripts/start-dsh.sh"
        )

        // 真正校验\"装好了\"：状态字段可能是过期的，以磁盘为准。
        // ★ fix12（C-08）：判据从"两次 isFile"换成 [resolveLaunchTarget] 的**单一纯函数** ——
        //   旧实现只看 `package.json` + `lib/bin.js` 在不在于 effectiveDshDir（会回退预装），
        //   于是"实例里没有自己的包、预装有"时静默跑起预装，用户要的版本与实际跑的版本可以
        //   完全不同而宿主零察觉。新判据与卡片（planRepair）同口径，且把结论下发脚本。
        val launchTarget = resolveLaunchTarget(
            DshPaths.instanceDir(instance.id),
            File(DshPaths.ROOTFS_DIR),
            instance.dshVersion,
            { f -> DshInstaller.readVersionFromPackageJson(f) },
            // ★ R2b-A1-1：把"读一键抛异常"这条**独立事实**也传进去，与 planRepair 的 readError 同源。
            //   只靠 readVersion 返回 null 分不清"文件不存在/坏 JSON"（该建议重装）与
            //   "这次读不出来"（该让用户稍后重试）—— 两者混为一谈会把可恢复故障变成重下 500MB。
            { f -> f.isFile && runCatching { f.readText() }.isFailure }
        )
        // 目标类型同时决定两件事：能不能启动、以及 fork 时下发给脚本的 DSH_LAUNCH_TARGET。
        // ★ R26：Degraded / MissingEntry / Unreadable 不再在这里 return —— 它们的结论统一由
        //   [planStart] 给（判定顺序只有一份）。这里只留 fork 能走到的两支；其余给空串占位
        //   （不可达：Refuse 分支已经在用之前返回）。
        val targetKind = when (launchTarget) {
            is LaunchTarget.Instance -> "instance"
            is LaunchTarget.Preinstalled -> "preinstalled"
            is LaunchTarget.Degraded -> ""
            is LaunchTarget.MissingEntry -> ""
            is LaunchTarget.Unreadable -> ""
        }
        // 拒绝文案也在这里先算好：planStart 是纯函数，不能自己去取 Context。
        // Degraded 要带 expected/actual 两个参数（会跑预装、但预装版本不是用户要的那个：
        // **拒绝启动并说清两个版本**；旧行为是放行后由脚本静默 fallback，用户只看到"起来了"）。
        val degradedMessage = when (launchTarget) {
            is LaunchTarget.Degraded -> context.getString(
                R.string.dsh_start_degraded,
                launchTarget.expected ?: "?",
                launchTarget.actual ?: "?"
            )
            else -> ""
        }
        // 预检原因：保持旧实现的兜底链（pre.reason → 本地化 dsh_start_not_ready → planStart 里的
        // "runtime not ready" 字面量）。前两层依赖 Context，只能在这里取。
        //
        // ★ 三条拒绝文案也在这里先取好（planStart 是纯函数，取不了 Context）。取词走资源表解析，
        //   一律留在**监视器之外** —— 与本文件其余临界区同一条纪律（监视器里只做状态/句柄的
        //   配对写，见 `onProcessExit` 的 settle 段与 `stop` 的 `weOwnedTheStop` 段）。
        val preflightReason = pre.reason ?: appContext?.getString(R.string.dsh_start_not_ready)
        val missingEntryMessage = context.getString(R.string.dsh_reason_missing_entry)
        val notInstalledMessage = context.getString(R.string.dsh_reason_not_installed)
        // ★ R2b-A1-1：磁盘一时读不出来。**不能**套用"请重装"——那把一个可恢复的读故障
        //   （EIO / SELinux / 文件正被替换）变成让用户重下 500MB。文案只说"稍后重试"。
        val unreadableMessage = context.getString(R.string.dsh_reason_disk_unreadable)
        //
        // ★ R50 / ANR-01：`planStart` 本身是纯函数（没有 IO），但它唯一的"活判据"
        //   [canJoinExistingRunLocked] 要读 `_state` + `handle`，且可能读 `/proc/<pid>/cmdline`。
        //   这两样必须与下面的"落 Starting"看到同一个现场 —— 否则判据是在跟一个已经变过的世界
        //   赛跑（H1 的老现场：读到"没在跑"、fork 之后才发现别人已经起起来了）。
        //   所以判据仍留在监视器里，**只把准备搬到锁外**。这里拿锁的时间是微秒级：
        //   一次 `_state` 读 + 一次 `handle` 活判（绝大多数情形被 `runStateAllowsJoin` 短路掉）。
        val decision = synchronized(this) {
            planStart(
                preflightOk = pre.ok,
                preflightReason = preflightReason,
                launchTarget = launchTarget,
                // 同一实例已经在跑：直接复用
                // ★ Round24 A1a：判据从 runningInstanceId() 换成三元组（见 [canJoinExistingRunLocked]）。
                //   旧判据只看状态不看进程死没死 —— 正是 H1（seccomp 重试永不 fork）的成因。
                canJoinExisting = canJoinExistingRunLocked(instance.id),
                degradedMessage = degradedMessage,
                // 没有可跑的包。两条文案的区分保留（现场不同、用户该做的事也不同）：
                // 有 package.json = 装了一半（重装），连 package.json 都没有 = 没装（先装）。
                missingEntryMessage = missingEntryMessage,
                notInstalledMessage = notInstalledMessage,
                unreadableMessage = unreadableMessage
            )
        }
        when (decision) {
            is StartDecision.Refuse -> {
                // 旧实现里 Unreadable 分支有一行取证日志，保留在同一位置（只对这一态打）。
                if (launchTarget is LaunchTarget.Unreadable) {
                    DshLogBus.appendFor(
                        instance.id,
                        "[runtime] cannot read package.json (preinstalled=${launchTarget.preinstalled}); " +
                            "refusing to start without touching instance state"
                    )
                }
                // 兜底重试阶段连判据都过不去，说明这次重试也没戏：把状态落到 Failed，
                // 否则状态会永远停在 Starting（界面上是"启动中"转圈不动）。
                // ★ 两条拒绝来源（预检 / launchTarget）都要 failRetry —— 换到统一分支后不能少。
                if (noSeccomp) failRetry(instance, decision.reason)
                return StartOutcome.NotReady(decision.reason)
            }
            is StartDecision.Reuse -> {
                // 实例级：讲的是"这个实例自己已经在跑"，属于它本次生命周期的一部分
                DshLogBus.appendFor(instance.id, "[runtime] ${instance.name} 已在运行，复用现有进程")
                // ★ R50：这条出口**不进** [startLocked]，所以"四个生命周期复位"（清
                //   `stopRequestedFor` / 取消认领巡检 / 放回 seccomp 兜底机会 / `nodePid = 0`）
                //   在"复用活实例"这条路径上**整体不执行** —— 有意为之（旧实现在 `planStart`
                //   判定**之前**就做这四个动作，复用时会把正在跑的 node pid 清成 0、把认领巡检
                //   取消掉），理由见本函数的 KDoc"还剩什么代价 3"。
                return StartOutcome.Started
            }
            is StartDecision.Proceed -> Unit   // ↓ 紧接着就是准备（锁外）与 fork（锁内），见下文
        }
        // 实例级：把"这次到底跑哪份包"钉在日志里。启动后从 `ps` 看不出走了哪支，只有这行能与
        // 脚本的 `[start-dsh] dsh src/ver` 两行对上 —— C-07 之所以长期隐形，就是因为没有这行。
        val targetVersion = when (launchTarget) {
            is LaunchTarget.Instance -> launchTarget.version
            is LaunchTarget.Preinstalled -> launchTarget.version
            // Degraded / MissingEntry / Unreadable 已由 [planStart] 拒绝（Refuse 分支已 return），
            // 这里是编译器要求的穷举补位。
            is LaunchTarget.Degraded -> null
            is LaunchTarget.MissingEntry -> null
            is LaunchTarget.Unreadable -> null
        }
        DshLogBus.appendFor(
            instance.id,
            "[runtime] launch target=$targetKind version=${targetVersion ?: "?"}"
        )
        // ★ R50 / ANR-01：**从这里到 [startLocked] 的调用之间不持有对象监视器。**
        //   这一段全是阻塞 IO（`mkdirs` / preflight 的 DNS 同步 / 日志轮转 / patch overlay 的
        //   fsync / 会话锁树的 walkTopDown / 端口探测），也正是旧实现把主线程 `stop()` 挡在
        //   锁外几百毫秒到几秒的**全部原因**。它们没有一件写 `_state`。
        //
        //   注意：预检（[ProotCommand.preflight]）与 [resolveLaunchTarget] 在上面、也已经在锁外
        //   （它们早于 `planStart`，而 `planStart` 只短暂持锁读判据）—— 顺序与旧实现逐条相同。
        // ★ R50：只下发 `targetKind`（`DSH_LAUNCH_TARGET` 用的那个字符串），**不**把
        //   `launchTarget` 对象整个传进去 —— 准备段不按目标类型分叉，见 [prepareLaunch] 的说明。
        val prep = prepareLaunch(context, instance, targetKind, noSeccomp)
        return startLocked(context, instance, noSeccomp, prep)
    }

    /**
     * [beginStart] 的锁外阻塞准备段（★ R50 / ANR-01 拆出来的）。
     *
     * ## 为什么这一整段可以离开对象监视器
     *
     * 逐项检查过，**没有一项参与状态判定**，也就是说没有一项的读者是 `_state` / `handle`：
     * - `mkdirs` / 日志轮转 / patch overlay / 会话锁清理：纯磁盘副作用；
     * - [resolveLaunchPort]：产出的是"这次该绑哪个端口"这个**事实**（并被 [onProcessLine] 当
     *   端口门基准用），不读也不写运行时状态；
     * - `argvEnv` / [ProotCommand.build] / [nodeHeapMb]：构造 fork 用的不可变 [ProotCommand.Spec]。
     *
     * 唯一的交叉点是会话锁清理里的 `hasLiveDshProcess = activeInstanceId() != null`：它是**锁外读**，
     * 可能读到比落锁时更旧的快照。方向是安全的 —— [planStaleSessionLockCleanup] 拿 true 时
     * **一个都不删**（宁可不修，绝不在活会话上放弃互斥），所以偏差只会让这次少删。
     *
     * ⚠️ **别把"读到 false"当成已被证明的**：脏读窗口（别人已经 fork 但状态还没落）在这段锁外
     *    准备期里理论上存在。旧实现靠整段持锁把它关死，现在关不死 —— 但**实际可达性极低**：
     *    唯一不持 [startMutex] 的启动入口是 seccomp 兜底重试，它只在本实例 `Starting` 时才跑，
     *    而同一实例的会话锁正是那次 run 自己刚建立/正在用的；即便撞上，本函数删的是一个
     *    **此刻无主**的锁文件，而下一次启动（`startLocked` 的重判会走复用或重起）仍会重新清理。
     *    登记为已知残余风险，不在这里假装"证明过了"。
     *
     * ## 顺序是契约，别调换
     *
     * 与旧实现**逐条相同**，包括两处看起来可以合并的地方：
     * - 端口探测（[resolveLaunchPort]）在 `mkdirs` 之后、overlay 写入之前；
     * - 会话锁清理在 overlay 写入之后（`R47SessionLockCleanupTest` 用 overlay 调用点做锚点，
     *   断言"清理必须在写 overlay 之后、fork 之前"，见 `productionStartPathActuallyCallsTheCleanup`）。
     *
     * ## ⚠️ `instancePathInRootfs` 与 `homeGuest` 只在本函数内有效
     *
     * `homeGuest` 算出来后被 `ProotCommand.build(homeRootfs = homeGuest)` **当次**就用掉了
     * （"建了 A 目录、HOME 指 B"那次事故的教训：两处各算一次就会漂）。锁内那一段不需要它，
     * 所以不给 [StartPrep] 带出去 —— 带出去只会诱使下一个人在锁内再算一遍。
     *
     * ## 形参只有 `targetKind`，没有 `launchTarget`
     *
     * 本函数只用到 [LaunchTarget] 的**下发形态**（`targetKind` 字符串 → `DSH_LAUNCH_TARGET`），
     * 不按 Instance / Preinstalled / Degraded 分支做任何事 —— 那些判定只在 [planStart] 里。
     * 所以不把 `launchTarget` 整个对象传进来：与本条"不给 [StartPrep] 带用不上的东西"同一个口径，
     * 避免下一个人以为准备段要按目标类型分叉。
     */
    private fun prepareLaunch(
        context: Context,
        instance: DshInstance,
        targetKind: String,
        noSeccomp: Boolean,
    ): StartPrep {

        // K02 / BL-007：停掉别的实例并等它退出、以及清掉上一轮孤儿/残留 node 这些**阻塞步骤**，
        // 已经在 [start] 里（对象监视器之外）做完了，这里不再做 —— 既不等旧进程、也不在持锁时 sleep。
        // 走到这里时按单实例策略应当已无别的实例在跑；仍残留的极端情况（stopAndWait 超时）下面的
        // `_state.value = Starting` 会把归属切到本实例，旧实例的迟到回调会被 ownerOf 校验挡住。

        DshPaths.instanceWorkspace(instance.id).mkdirs()
        DshPaths.instanceHome(instance.id).mkdirs()
        File(DshPaths.NPM_CACHE_DIR).mkdirs()
        File(DshPaths.TMP_DIR).mkdirs()

        // ★ BL-149：起进程前轮转清理 dsh-start-*.log（**明文 token** 启动日志，见
        //   [ProcessUtil.pruneStartLogs] 的完整语义）。放在这里的理由：
        //   1) 脚本只在正常退出路径自删该文件，App/进程被 SIGKILL 后会残留 —— 宿主侧必须有
        //      第二删除方，否则明文 token 无上限堆积；
        //   2) 轮转的"最新 keep 份永不动"天然保护**正在写**的日志：本行之后 fork 的新进程
        //      写出的日志必然是全场最新，下轮清理也只会留下它；
        //   3) 清理是锦上添花，绝不许把启动带崩 —— runCatching 全包，失败只记英文诊断。
        runCatching {
            val pruned = ProcessUtil.pruneStartLogs(File(DshPaths.TMP_DIR), DshPaths.instanceDir(instance.id))
            if (pruned > 0) {
                DshLogBus.append(
                    "[runtime] pruned $pruned stale dsh-start-*.log file(s) (token-bearing startup logs)"
                )
            }
        }.onFailure { e ->
            DshLogBus.append("[runtime] start-log pruning failed: ${e.message}; stale token logs will accumulate")
        }

        // ★ 端口预检（B10 的第二半："端口被占时不要直接失败"）：实例端口是上次成功后回写的
        // 固定值，一旦被占（旧 node 还没退干净 / 别的 App 占了），node 起来就报 EADDRINUSE 然后
        // 整个失败。这里探测一次，被占就本次改用自动端口（0），并明确告诉用户为什么。
        // 代价：使用者手工指定的端口在这种情况下会被换成系统分配的端口（日志与实例配置都会
        // 显示新端口）。换来的是"能起来"，而不是一句无信息的失败。脚本侧还有一道同样的预检，
        // 两道互相独立：即便这里的探测判定"空闲"，脚本启动瞬间端口仍可能被别人抢走。
        val launchPort = resolveLaunchPort(instance)

        val instancePathInRootfs = DshPaths.instanceGuestDir(instance.id)

        // ★ R28（锐评 C2-5）：用户自定义的「启动目录」若不存在，**在这里建出来**。
        //
        // dsh 的 picker 打开时会对 `homedir()` 做 `opendir`；目录不存在 ⇒
        // `DirectoryPickerError("directory-unreadable")` ⇒ 前端只显示一行 12px 的小字
        // （`DirectoryBrowser.module.css:279-288`），用户看到的还是"空框" ——
        // 也就是同一个坑的第三次。设置页没法做这个校验（那时拿不到 guest 视图），
        // 但启动时我们知道完整的映射关系，所以在这里补齐。
        //
        // 只对落在 `$GUEST_ROOT` 下的路径生效（那一段在宿主侧有真实对应）；
        // rootfs 内部的路径交给 rootfs 自己（我们不往解压出来的 rootfs 里写东西）。
        //
        // ★ R28 / C2-B-1：判定内核抽成纯函数 [planHomeDirCreation]（JVM 可测）。
        //   最要防的一条：**绝不在 `instances/` 下建新目录** ——
        //   `adoptOrphanInstanceDirs()` 会把"存在但不在清单里"的目录收编成幽灵实例
        //   （`DshInstances.rebuildMissingInstances:1421-1428`，每个冷启成功出口都跑）。
        //
        // ★ 这里算出的 `homeGuest` 在下面 fork 时**复用**（`homeRootfs = homeGuest`），
        //   不会再算一遍 —— 两次调用之间任何"就地修正"都会漂成"建了 A 目录、HOME 指 B"。
        val homeGuest = resolveHomeRootfs(instancePathInRootfs, instance.homeDir)
        when (val plan = planHomeDirCreation(
            homeGuest = homeGuest,
            hostRootDir = File(DshPaths.ROOT_DIR),
            guestRoot = ProotCommand.GUEST_ROOT,
            instancesHostDir = File(DshPaths.INSTANCES_DIR),
            exists = { it.isDirectory }
        )) {
            is HomeDirPlan.Create -> {
                // mkdirs() 失败时**返回 false 而不是抛异常**（C2-B-2），所以必须判返回值 ——
                // 原来写的是 `runCatching {…}.onFailure{}`，那行日志几乎永不执行。
                if (!runCatching { plan.dir.mkdirs() }.getOrDefault(false)) {
                    DshLogBus.appendFor(
                        instance.id,
                        "[runtime] cannot create custom HOME ${plan.dir.absolutePath}"
                    )
                } else {
                    // ★ R28 / C1-C5(b)：刚建出来的一定是**空目录**。
                    //
                    // dsh 的 picker 对空目录返回 200 + `entries: []`，前端**没有空态文案** ——
                    // 用户看到的是一个"能打开、但什么都没有"的框，和"加载失败"几乎无法区分，
                    // 而且**没有任何报错**（原来 `opendir` 失败至少还有一行红字）。
                    //
                    // 所以这里必须留一条能对上号的日志：用户/我排查时能立刻判断
                    // "是目录空"还是"是请求失败"。这是 typo 检测的唯一线索。
                    DshLogBus.appendFor(
                        instance.id,
                        "[runtime] created custom HOME ${plan.dir.absolutePath} (empty until you add " +
                            "files there; if this path looks like a typo, fix it in instance settings)"
                    )
                }
            }
            is HomeDirPlan.RefusePhantom -> {
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] custom HOME ${plan.dir.absolutePath} is under instances/ but does not " +
                        "exist; refusing to create it (it would be adopted as a phantom instance)"
                )
            }
            is HomeDirPlan.OutsideGuestRoot -> {
                // ★ BL-239：这条分支原来是 `-> Unit`（和 AlreadyExists 合并在一起），
                //   于是"启动目录指向 rootfs 之外 / 指向 `/`"这件事**完全静默**：不建目录、
                //   不告警、日志里一个字都没有。真机实测（v0.1.6-SNAPSHOT-fix22）：
                //   用户填 `/` → 保存成功、`instances.json` 里 `"homeDir": "/"`、
                //   设置页照原样显示 `/`（因 homeDir 非空，连"（默认）"都不标）——
                //   界面上看不出任何异常，而 dsh 的目录选择器起点会变成 rootfs 根
                //   （列 bin/ boot/ dev/ …）。事后翻日志也没有痕迹，无法诊断。
                //
                //   UI 层现在会在保存时拦 `/`（见 DshInstanceSettingPage 的 HomeDirPlan 注释），
                //   但那拦不住**已经存进去的旧值**（升级上来的实例、手改 instances.json）。
                //   所以运行期必须留一条能对上号的日志。只告警、不改行为 —— 生效的 HOME
                //   仍是 resolveHomeRootfs 的结果，我们不去替用户改写他存的值。
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] custom HOME '$homeGuest' is outside the guest root " +
                        "${ProotCommand.GUEST_ROOT}; leaving it as-is and creating nothing. " +
                        "dsh will start in a directory the launcher does not manage " +
                        "(fix it in instance settings if this looks wrong)"
                )
            }
            HomeDirPlan.AlreadyExists -> Unit
        }

        // ★ R28 / C3-D：**自动判据** —— 生效的 HOME 里必须有至少 1 个子目录，否则打 WARN。
        //
        // 为什么需要它（这个坑已经踩了三次）：
        // - `HOME=/root`：rootfs 的 /root 只有 `.profile`/`.bashrc`，零子目录；
        // - fix15 改成 `workspace`：那个目录是 `mkdirs()` 建的空壳，零子目录；
        // - fix18 的自定义目录不存在：建出来也是空目录。
        // 三次的症状**完全一样**：用户打开「选择工作区目录」看到一个空框，且**没有任何报错**
        // （dsh 的 picker 对空目录返回 200 + `entries: []`，前端无空态文案）。
        //
        // 三次都是靠人盯着截图猜出来的。而这是一个**构造性可判的事实**：
        // dsh 的 picker 只列目录（`directory-picker-browse/src/index.ts:259`），
        // 所以"HOME 里没有子目录" ⇔ "用户必然看到空框"。
        //
        // 一行统计 + 一行为 WARN，就能让这个问题在下一次自动暴露在日志里，
        // 而不是等用户截图。注意：**只告警、不改行为** —— 用户可能是故意指向一个空目录
        // （准备往里建东西），我们不能替他改。
        hostPathForGuestDir(homeGuest, File(DshPaths.ROOT_DIR), ProotCommand.GUEST_ROOT)?.let { dir ->
            if (dir.isDirectory) {
                val subdirs = runCatching {
                    dir.listFiles()?.count { it.isDirectory } ?: 0
                }.getOrDefault(0)
                if (subdirs == 0) {
                    DshLogBus.appendFor(
                        instance.id,
                        "[runtime] WARN home-has-no-subdir path=$homeGuest —— dsh 的目录选择器只列目录，" +
                            "空目录会让「选择工作区目录」显示成一个空框（无任何报错）。" +
                            "如果你看到对话框是空的，原因就在这里。"
                    )
                }
            }
        }

        // ★ 启动器不再向子进程注入 DEEPSEEK_API_KEY / DEEPSEEK_DEFAULT_MODEL（批次 5）。
        //
        // 硬理由不是"优先级低"，而是"注入之后用户在 App 内根本改不掉"：
        // dsh 的凭据提供者 dsh/packages/credentials/credentials-local 的文件头把继承来的进程
        // 环境排在**最高**优先级（"inherited process environment (read-only, wins)"），并且
        // 写入路径上有一道 assertUnshadowed()：环境里已经有这个引用时，写入会直接抛错
        // "supplied read-only by the launching environment, so set would be shadowed"。
        // 也就是说：启动器一旦注入，用户在 dsh「设置 → 模型」里填 Key 会**吃一个报错**，
        // 既不是"改了没用"，也不是静默覆盖 —— 在 App 内无论如何都配不成。
        // 去掉注入后，$DSH_HOME/.credentials.yaml 是唯一可写来源，改完立刻生效。
        //
        // 顺带：不再有 App 侧的明文 key，也就无需在日志里为它注册脱敏。
        // "没配 Key"不再是启动器要判断的事 —— 那是 dsh 自己的状态，UI 能起就照常起。

        // ★ BL-222：写启动器自己的 patch overlay（`--patch`，优先级最高的一层）。
        //
        // 内容见 [launcherPatchOverlayJson]：给 `/assets/*` 补缓存头 + 把 client-hmr 的
        // stat 轮询从 500ms 拉到 5000ms。两条都是"加法"，最坏情况是那一行不生效，
        // 不会让 dsh 起不来（实测：插件 import 失败只打一行 warning，服务照常启动）。
        //
        // 写在**启动之前**，而且只写不删：
        // - 必须在进程起来之前写完 —— dsh-hmr 会 watch 若干配置文件，运行期改写会触发
        //   一次整树 recompose（等于给用户的运行中实例来一次重启级抖动）；
        // - 只写不删：如果哪天不想要了，启动脚本按"文件不存在就不传 --patch"处理，
        //   所以删文件也是安全的；但删的时机必须在 dsh 不跑的时候，这里不做。
        //
        // ⚠ 写失败**不能**让启动失败：overlay 是优化项，不是必需品。
        //   `writeLauncherPatchOverlay` 返回 null 时脚本不会传 `--patch`，一切照旧。
        runCatching { writeLauncherPatchOverlay(instancePathInRootfs) }
            .onFailure {
                DshLogBus.appendFor(instance.id, "[runtime] launcher patch overlay 写入失败（不影响启动）：$it")
            }

        // ★ BL-247：清掉**无主**的会话写锁。
        //
        // ## 为什么必须在这里做
        // 真机上出现过：发消息报 `session "…" is already owned by an active write handle`，
        // **停止 → 重启实例也不恢复**（同一个 session id、同一条错）。查上游 `lease.ts` 后
        // 定位到 POSIX 路径在 flock 成功后还要校验 `handle.stat()` 与 `stat(path)` 的
        // `ino`/`dev` 一致，3 次不匹配就抛 SessionAlreadyOwnedError —— proot 虚拟化
        // inode/dev 时两次 stat 可能对不上，于是**误报占用**，而根本没有持有者。
        //
        // 用户唯一的出路是删掉那个 session.lock，而非 debuggable 包连 `files/` 都读不到
        // （实测：`run-as` 报 "package not debuggable"，adb shell 报 Permission denied）。
        // 所以只能由启动器在**安全的时刻**代劳。
        //
        // ## 为什么这个时刻是安全的（硬约束，别挪）
        // 走到这里时 [start] 已经 stopAndWait 过别的实例（单实例策略），本 App 没有任何 dsh
        // 进程在跑 ⇒ 那些锁不可能有活的持有者 ⇒ 删掉不会放弃任何互斥。
        // 上游注释原话：*Removing a live session's lock file therefore forfeits exclusion on POSIX*。
        // 所以这里的 hasLiveDshProcess 传的是"状态机里还有活跃实例吗"——
        // 真为 true 时计划会退化成"一个都不删"，代价只是这次不修，绝不会误删。
        //
        // ⚠ 清理失败**不能**让启动失败：它只是修复一个可能不存在的问题。
        runCatching {
            val homeHost = hostPathForGuestDir(
                "$instancePathInRootfs/home",
                File(DshPaths.ROOT_DIR),
                ProotCommand.GUEST_ROOT
            )
            val sessionsRoot = homeHost?.let { File(it, "sessions") }
            if (sessionsRoot != null) {
                val plan = planStaleSessionLockCleanup(
                    sessionsRoot = sessionsRoot,
                    hasLiveDshProcess = activeInstanceId() != null
                )
                if (plan.removable.isNotEmpty()) {
                    var removed = 0
                    for (lock in plan.removable) {
                        if (runCatching { lock.delete() }.getOrDefault(false)) removed++
                    }
                    DshLogBus.appendFor(
                        instance.id,
                        "[runtime] cleared $removed stale session lock(s) before start " +
                            "(no dsh process was running, so no holder could exist)"
                    )
                }
                for ((file, why) in plan.skipped) {
                    DshLogBus.appendFor(
                        instance.id,
                        "[runtime] kept session lock ${file.name} at ${file.parentFile?.name}: $why"
                    )
                }
            }
        }.onFailure {
            DshLogBus.appendFor(
                instance.id,
                "[runtime] stale session lock cleanup failed (start continues): $it"
            )
        }

        val baseArgvEnv =
            mapOf(
                "INSTANCE_DIR" to instancePathInRootfs,
                "DSH_HOME" to "$instancePathInRootfs/home",
                "PORT" to launchPort.toString(), // 0 = 让 dsh 自己挑（端口被占时见 resolveLaunchPort）
                "HOST" to "127.0.0.1", // 只绑回环，不暴露局域网
                "PROFILE" to instance.profile,
                "NPM_CONFIG_CACHE" to "${ProotCommand.GUEST_ROOT}/npm-cache",
                // 脚本侧的就绪等待比启动器看门狗略短，保证脚本先给出 FAILED 的明确原因
                "READY_TIMEOUT" to (STARTUP_TIMEOUT_MS / 1000 - 15).toString(),
                "NODE_OPTIONS" to "--max-old-space-size=${nodeHeapMb(context)}",
                // ★ fix12（C-08）：把宿主算出的启动目标下发给脚本，脚本按它选 DSH_SRC ——
                //   彻底消除"宿主看 package.json、脚本看 lib/bin.js"的判据错位（E1 §4.2 第 3 行）。
                //   这里只可能是 instance / preinstalled：Degraded 与 MissingEntry 已在上面拒绝启动。
                "DSH_LAUNCH_TARGET" to targetKind
            )
        // ★ P0-1：无沙箱设备（verdict=none）上，只有用户在实例设置里二次确认过开关才下发
        //   DSH_PERMISSION_MODE=danger-full-access；开关默认 false / 结论非 NONE 时**一个都不加**，
        //   dsh 保持默认 workspace-write。判定是纯函数 sandboxPermissionModeEnv（JVM 单测钉边界）。
        //   这里现读一次探测缓存：启动前用户可能刚重探过，不用 start() 入参里的旧快照。
        val permissionEnv =
            sandboxPermissionModeEnv(instance.dangerFullAccess, readSandboxVerdict(instance.id).level)
        if (permissionEnv.isNotEmpty()) {
            DshLogBus.appendFor(
                instance.id,
                "[runtime] explicit opt-in: ${DSH_PERMISSION_MODE_KEY}=${DSH_PERMISSION_MODE_DANGER_FULL_ACCESS} " +
                    "(sandbox verdict=none; commands run unconfined as this app)"
            )
        }
        val argvEnv = baseArgvEnv + permissionEnv
        // 这里只放"启动参数"，不放任何凭据：Key 与模型都由 dsh 自己的设置决定。
        val secretEnv = HashMap<String, String>()
        if (noSeccomp) {
            // 部分内核上 proot 的 seccomp 加速会让 rootfs 内的进程直接被信号杀死（SIGSYS）：
            // 关掉它（只影响性能，不影响功能）。由 looksLikeSeccompTrouble() 触发的兜底重试使用。
            secretEnv["PROOT_NO_SECCOMP"] = "1"
        }

        val spec = ProotCommand.build(
            context = context,
            script = "${ProotCommand.GUEST_ROOT}/scripts/start-dsh.sh",
            argvEnv = argvEnv,
            procEnv = secretEnv,
            workDirRootfs = "$instancePathInRootfs/workspace",
            bindCacheAsTmp = true,
            // ★ R27 / P0-A2：`HOME` 指向**实例目录**（`instances/<id>/`），不是 workspace。
            //
            // ## 演进过程（两次都踩了同一个坑：目录"存在但为空"）
            //
            // dsh 的目录选择器（`dsh-host-directory-picker-browse`）打开对话框时用 `homedir()`
            // 当初始目录，而 `homedir()` 在 POSIX 上就读 `$HOME`；`list()` **只返回目录**
            // （`dirent.isDirectory() || isSymbolicLink()`），空目录 ⇒ 空列表 ⇒ 用户看到空框。
            //
            // - 最初 `HOME=/root`：rootfs 的 `/root` 只有 `.profile`/`.bashrc`，**零子目录** ⇒ 空框。
            // - fix15 改成 workspace：目录**确实是空的**（我们只 `mkdirs()` 建了壳，从没往里放过东西）
            //   ⇒ 依然是空框。真机截图确认：标题显示成「主目录」，说明 HOME 生效了，但列表还是空。
            // - 现在指向**实例目录本身**：它含 `home/`（DSH_HOME：会话/配置/cookie）与
            //   `workspace/`（agent 工作目录）两个子目录**恒存在**，用户自己装过 dsh 的还有
            //   `node_modules/` ⇒ 列表非空，且 `workspace/` 就在第一屏。
            //   ⚠️ 预装命中的实例（`dsh src : preinstalled`）**没有 `node_modules/`**，只有两项 ——
            //   "三个子目录"不是恒等式（R28 / C1-A3 更正）。
            //
            // ## 为什么不是 workspace 但预建几个子目录
            // 那等于替用户决定目录结构（`projects/`、`notes/`…），而用户完全可以有自己的组织方式。
            // 指向实例目录是"给出真实的、非空的、有意义的上下文"，不替他做决定。
            //
            // ## ⚠️ 安全：`home/` 里有 API Key，而 dsh 的文件 API **允许读工作区外的文件**
            //
            // 这一节原写"picker 只列目录 ⇒ `.credentials.yaml` 看不到 ⇒ 安全" —— **那句话是错的**
            // （R28 / C1-C3 实测推翻）。真实情况：
            // - `home/` 下确实有 `.credentials.yaml`（API Key）与 `settings.yaml`；
            // - dsh 的 `workspace-files.read` / `readBytes` 的文档明写
            //   "files outside it are allowed"（`dsh/packages/api/workspace-files/src/index.ts:226/251`），
            //   `confine()` 只挂在 `list`（`:345`）上；
            // - ⇒ 用户若把 `home/` 选成工作区，agent / 会话**可以读到 API Key**。
            //
            // 我们无法改 dsh 的这套语义（那是它的设计：agent 要能读任意文件）。能做的是：
            // ①让 picker 的默认落点远离 `home/`（实例目录的第一屏是 `workspace/` 与 `home/` 并列，
            //   用户点错的可能存在）；②在设置项的说明里写清"不要把 home 目录选成工作区"。
            // 后者已写进 `dsh_settings_desc_home` 的描述与发版说明。
            // 顺带更正另一处：`home/` 下**没有** `logs/` 目录（全仓 `dshHomePath('logs'` 零命中），
            // 实际是 `profiles/`、`storages/`、`sessions/`、`cache/` 与两个 yaml。
            //
            // ## 安全边界（沿 fix15 的核实结论；**fix17 起多了一条，见下**）
            // - dsh 的配置/凭据/cookie 在 `DSH_HOME`（脚本显式设为 `$INSTANCE_DIR/home`），
            //   不读 `$HOME/.dsh` ⇒ 配置不搬家；
            // - npm 缓存走显式的 `NPM_CONFIG_CACHE`（`<filesDir>/dsh/npm-cache`）
            //   ⇒ 不会因为 HOME 变了而重新下载依赖。
            //
            // ⚠️ **`HOME` 现在接受用户输入**（fix17 起的「启动目录」设置项）——
            //    原先这里写着"由本函数显式构造、不接受外部输入"，那句已经不成立，必须更正：
            //    · 输入经过 [resolveHomeRootfs] 清洗：只接受 guest 内绝对路径、拒绝 `..`/`.`、
            //      归一化尾斜杠，非法值一律回落默认；
            //    · 它只影响 `$HOME`（一个环境变量），不会改变 dsh 读配置的位置（那是 `DSH_HOME`）；
            //    · 唯一需要提防的副作用是"在 `instances/` 下建目录会被收编成幽灵实例"——
            //      已由 [planHomeDirCreation] 挡掉（见上面的说明和 `:863` 附近）。
            // 自定义 HOME 若有值就用它，否则用实例目录（判据见 [resolveHomeRootfs]）。
            // 复用上面算好的 homeGuest（C2-E-2）：两处各算一次的话，中间任何"就地修正"
            // 都会漂成"建了 A 目录、HOME 却指 B"。
            homeRootfs = homeGuest
        )

        // 准备好就返回。**这里一个字都不写 `_state` / `handle` / `runGen`** ——
        // 落状态与 fork 是 [startLocked] 的事（同一临界区，见那里的说明）。
        return StartPrep(launchPort = launchPort, spec = spec)
    }

    /**
     * 落状态 + fork + 落句柄/pid 文件 —— 启动路径上**唯一整段**持有对象监视器的地方
     * （★ R50 / ANR-01 之后；[beginStart] 里只为 `planStart` 的判据短暂持一次，见那里的注释）。
     *
     * ## 为什么这一段必须整体原子（别往里加锁外的前置步骤）
     *
     * `State.Starting` → `ProotRunner.start` → `handle =` → `++runGen` 四步之间只要开一道缝，
     * 第二个入口（认领 / seccomp 兜底重试 / 并发 start）就会看到"Starting 但没有活句柄"⇒
     * [canJoinExistingRunLocked] 判不可复用 ⇒ 再 fork 一个 proot，两个进程抢同一端口。
     * （实际书写顺序是"落 Starting / Running → `++runGen` → fork → 落 handle"：世代号必须在
     *  fork **之前**递增，因为传给 [ProotRunner.start] 的 onLine/onExit 闭包要用它；
     *  四步同处一个临界区这一点不变。）
     *
     * ## 锁内到底还剩什么（★ 逐项，别按"只剩判据 + 落状态 + fork"估算 ANR 窗口）
     *
     * R50 只搬走了**准备**（[prepareLaunch] 与 [beginStart] 里的 preflight）。下面这些**阻塞动作
     * 仍然**在本函数的监视器里同步执行，主线程的 [stop] 就挡在它们后面：
     *
     * 1. **[ProotRunner.start] 的子进程快照**（`snapshotChildPids`，fork 前一句）：读
     *    `proc/self/task/<tid>/children`；BL-027 真机 `childrenFilesPresent=0` ⇒ 收空集后回退
     *    `scanProcChildren` **全表扫描**。不能挪：它是"fork 前一刻的子进程集合"，差集口径要求
     *    它紧贴 `start()` 之前拍；而且它与 fork 同在 [ProotRunner.start] 一次调用里，
     *    拆开要动 ProotProcessExecutor.kt（本轮不动）。
     * 2. **`fork+exec`**（`spec.toProcessBuilder().start()`）：硬不变式的正中间 —— "落 Starting"
     *    与"落 handle"必须夹着它、且同一个临界区。**若在这里开一道缝**（下面两条是后果推演，
     *    不是现状）：并发入口会看到"Starting 但没有句柄"再 fork 一个 proot；而 [stop] 是
     *    `@Synchronized`，缝一开它就能挤进来 —— 它的判据 [runningInstanceId] 只认
     *    `State.Running`，此刻读到 null ⇒ 走 `instanceId == null` 分支把状态置 **Idle** 并返回。
     *    随后 fork 出来的进程于是处在自相矛盾的现场：状态说"没有实例在跑"
     *    （[activeInstanceId] 对 Idle 返回 null ⇒ 界面与任务区都不认为它在跑），而进程与端口都
     *    真实存在。它**不是**真的停不掉（下一次 [stop] 还能靠 Round24 N-2 的 leftover 分支去终止
     *    句柄），但那次停止是用户无从想象的"看不见的实例"，而这个矛盾状态本身就不该出现。
     * 3. **[ProotRunner.start] 里的 pid 预解析**（`runCatching { handle.pid() }`）：反射 →
     *    children 差集 → **`/proc` 全表扫描**；成功值缓存。
     * 4. **`val pid = h.pid()`**：预解析成功时是**缓存命中**（一次 volatile 读，不扫）；
     *    只有预解析失败（`-1` 按设计**不缓存**，见 `ProotRunner.Handle.pid` 的 KDoc）时，
     *    这里会把三条路径**再走一遍**（反射 → children 差集 → `/proc` 全表扫描）—— 也就是说
     *    "锁内扫两遍"只发生在**本来就拿不到 pid**（因而压根不写 pid 文件、孤儿保护已经不可用）
     *    的机型上。
     * 5. **pid 文件的一次真实 `fsync`**：[ProcessUtil.writePidFile] → [ProcessUtil.atomicWriteText]
     *    的 `FileOutputStream` + `write` + `flush` + **`out.fd.sync()`**，外加 3 次尝试、每次之间
     *    10ms 退避，以及同目录 `Files.move(ATOMIC_MOVE)`（在 `PID_FILE_LOCK` 里）。
     *    注意：这一条**不是本轮加进来的** —— 旧实现整段持锁时它本来就在锁内，R50 把它留在原位
     *    （理由见下一节）。它与 [stop] / [onProcessExit] 那两处"监视器里只做状态/句柄的配对写"
     *    的纪律**不矛盾**：那条纪律是针对"每次停止/退出都要走一遍"的收尾临界区（在那里多等一次
     *    落盘会直接拖慢停止），而这里是"每次启动只走一遍"，代价方向不同。
     * 6. **四条 [DshLogBus.appendFor]**：复用早退、fork 失败、启动 banner、拿不到 pid 的警告 ——
     *    每条都进 `DshLogBus` 的 `synchronized(lock)`（全局与实例两份环形缓冲各裁到 2000 行；
     *    若这一行是该实例的第一行，`streamFor` 还会新建一条流、必要时按 LRU 淘汰别人的流并把它
     *    待落盘的行入队）。写 pid 文件失败时还会多一条，来自 [ProcessUtil.writePidFile] 内部的
     *    `onFailure`。
     *    （看门狗协程体里那条"启动超时"**不在**本监视器里：`scope.launch` 只是提交，日志本身在
     *    协程里打，那时锁早已释放。）
     * 7. 失败分支的 `reportRuntime`（[DshTasks] 终态上报）与 `watchdogJob?.cancel()` /
     *    `scope.launch{}`：前者只在 fork 抛异常时发生，后者只是取消/提交，不阻塞等待。
     *
     * ## 为什么 `h.pid()` 与 pid 文件的 `fsync` **不挪**（认真评估过，结论：不挪）
     *
     * 先划边界：这两件事**不参与状态判定**，挪出去**不会**破坏上面那条硬不变式 —— `handle` 与
     * `++runGen` 都排在它们之前，锁放开后 [canJoinExistingRunLocked] 仍然读到"Starting/Running
     * 且有活句柄"。所以拦人的不是不变式本身，而是下面这条**顺序约束**：
     *
     * 这两步的产出（`launchedPid` 与磁盘上的 `dsh.pid`）正是进程退出时**结算**要用的东西：
     * onExit 闭包读 `launchedPid.get()` 并把它当 `exitedProotPid` 传给 [onProcessExit]，
     * 后者据此做 pid 文件的 K03 compare-and-delete（`pidFileMayBeDeleted` 要求"文件里的 pid
     * == 退出进程的 pid"才删；`Unreadable` 一律不删）。把它们挪到锁外，下面这些**测试里造不出来、
     * 但真机上会发生**的交错就成了可能：
     *
     * 1. **"先写后删"这个次序会丢**：退出结算段（[onProcessExit] 的
     *    `synchronized(this) { … planExitSettlement … }`）与本函数的临界区是**同一把监视器**，
     *    而 `removePidFile(instance.id, exitedProotPid)` 排在结算之后 —— 所以那条删除**必然**
     *    落在本临界区（含 pid 文件写入）结束之后，compare-and-delete 一定能看到刚写进去的 pid。
     *    （另一条更早的删除出口是 [onProcessExit] 顶部的"世代不符 / 归属不符"分支 —— 它确实在
     *    锁外删文件，而且**能**与本临界区交错。但它是按**旧 run 的 pid** 做 compare-and-delete：
     *    那时文件要么还不存在（Missing ⇒ 删除是 no-op），要么已经是**新** pid（不相等 ⇒ 不删），
     *    所以它不会动本轮要写的那份。这一点不构成本轮的安全论据之外的新风险，只是别把它读成
     *    "所有删除都在锁后"。）
     *    写入一旦挪到锁外，这个次序就没了：onExit 可以先结算（文件还不存在 ⇒ Missing ⇒ 删除是
     *    no-op），随后锁外那次写入把一份**死 pid** 重新写出来。
     *
     *    ⚠️ 如实登记一个**今天就存在**的窄洞（与本改动无关、也不是本次要修的）：如果子进程在
     *    `val pid = h.pid()` 返回之前就退出，onExit 读到的是 `launchedPid` 的初值 `0`，
     *    `pidFileMayBeDeleted(Present(<真 pid>), 0)` 恒 false ⇒ 删除不成立，随后写出的 pid 文件
     *    会留成"指向死 pid"的凭证。监视器**关不住**这一条（`launchedPid.get()` 本来就在锁外读），
     *    所以它不能拿来做"必须留锁内"的理由，只是别把它误当成已修。
     * 2. **`writePidFile` 与 [stop] 的收尾交叉**：`stop()` 是 `@Synchronized`，所以在当前写法下
     *    它**只能**在本函数整个临界区（含 pid 文件写入）结束之后才开始；它的收尾协程随后
     *    `removePidFile(instanceId, prootPid)` 删的就是那份真实存在、且 pid 对得上的文件。
     *    写入挪到锁外就没有这个次序了：读循环在 [ProotRunner.start] 里就起来了，子进程可能很快
     *    打出 READY ⇒ `onProcessLine` 把状态推到 `Running` ⇒ 一次 [stop] 走完整条停止链，
     *    而**锁外那次写入的时机不受任何约束**（线程调度说了算）—— 它完全可能排在
     *    `removePidFile` 之后，把一份指向已死进程的 pid 文件**重新创建**出来。
     *    代价：下次冷启 adoptOrphan 会按 BL-149b 收掉它，但它本不该出现。
     * 3. **收益与代价不成比例**：`h.pid()` 在正常路径上是缓存命中（一次 volatile 读，不扫 /proc）；
     *    `fd.sync()` 是一次几百字节文件的落盘。为省这两下而给 adoptOrphan / killStale / stop
     *    三族 compare-and-delete 各加一条今天不需要容忍的时序假设，不划算。
     *
     * 结论：**不挪**。真要挪，安全形态是"锁内只落 handle/gen/launchedPid，锁外补 pid 文件，
     * 并让 pid 文件的写与删除共用一条有序队列（或让 `launchedPid` 先于 fork 就可预知）" ——
     * 那是一次独立改动（还要配合 ProotProcessExecutor 的预解析契约），不该塞进一次"把注释改成
     * 实话"的提交里。宁可保守。
     *
     * ## R50 改了什么
     *
     * 1. **入口多了一道 [canJoinExistingRunLocked] 闸门**。锁外准备那段里世界会变，
     *    旧实现靠整段持锁天然屏蔽，现在必须显式重判 —— 这不是防御性代码，是拆分的前提。
     * 2. **生命周期复位下沉到这里**（`stopRequestedFor` / 认领巡检 / seccomp 兜底机会 /
     *    `nodePid = 0`）：它们改的是全局字段，只能在"确认这一轮真的要 fork"之后动。
     *    ⚠️ 副作用：`planStart` 判 Reuse 的路径**不进本函数**，那四个复位因此不再发生在"复用活实例"
     *    的时候 —— 有意的，理由见 [beginStart] 的"还剩什么代价 3"。
     * 3. **启动日志挪到 fork 之后**：`DshLogBus.appendFor` 是真实的锁竞争点（进
     *    `DshLogBus.lock` 拿实例环形缓冲，必要时还要新建/淘汰实例流），与"主线程 `stop()` 被挡
     *    多久"直接相关。内容语义没变 —— 实例页看到的仍是同一行。
     *    ⚠️ **顺序变了，别按"和以前完全一样"读**：[ProotRunner.start] 在返回前就
     *    `scope.launch(Dispatchers.IO)` 起了读循环，`onLine` → [onProcessLine] 的第一句就是
     *    `DshLogBus.appendFor` —— 它只抢 `DshLogBus.lock`、**不抢本对象监视器**，因此子进程的
     *    前几行输出**可能先于本行**落进同一个实例流。旧实现这行在 fork 之前打，不可能被抢先。
     *
     * @param prep 锁外准备段的产出，见 [StartPrep] / [prepareLaunch]。
     */
    @Synchronized
    private fun startLocked(
        context: Context,
        instance: DshInstance,
        noSeccomp: Boolean,
        prep: StartPrep,
    ): StartOutcome {
        val launchPort = prep.launchPort
        val spec = prep.spec
        // ★ R50：锁外准备期间别的入口可能已经把同一实例起起来了（认领 / seccomp 兜底重试 /
        //   并发 start —— 后者绕开 [startMutex]）。这里必须先重判再往下走，否则会 fork 第二个 proot。
        //
        //   判据与 [beginStart] 里那次**同一个纯函数**（[canJoinExistingRunLocked]），不是"再写一遍"。
        //   放弃时**什么都不写**：`_state` 归那一轮、`handle` 归那一轮，本次准备的磁盘副作用
        //   （`mkdirs` / 端口探测 / overlay / 会话锁清理）都是幂等的，见 [beginStart] 的
        //   "还剩什么代价 2"。
        if (canJoinExistingRunLocked(instance.id)) {
            DshLogBus.appendFor(
                instance.id,
                "[runtime] ${instance.name} 已在运行，复用现有进程（准备期间另一入口已把它起起来了）"
            )
            return StartOutcome.Started
        }
        // ★ Round24 A3（含 E4-N-4 的归属收紧）：只清**本实例**的"主动停止"标记（判据见纯函数
        //   [shouldClearStopRequested]）。旧实现无条件 `stopRequestedFor = null`："停 A → 立刻起 B"
        //   时会把 A 的标记偷走，于是 A 的进程随后退出（code=143）被当成"意外退出"上报
        //   （错误 Toast + 任务区 DONE）。反过来，本实例自己的旧标记必须清掉：不清的话，
        //   seccomp 重试/停后秒启起来的新 run 若是自己崩掉（而不是被停），onProcessExit 会读到
        //   一个过期的"主动停止"标记，把崩溃静默成"已停止"（E4 A3 CONFIRMED）。
        if (shouldClearStopRequested(stopRequestedFor, instance.id)) stopRequestedFor = null
        adoptWatcher?.cancel()  // 新一轮启动接管：旧的"认领巡检"立即失效
        if (!noSeccomp) seccompFallbackUsed.remove(instance.id) // 每次用户主动启动都重新给一次兜底机会
        // 新生命周期：清掉上一次记下的 node pid（那是上一个实例的，留着只会误导停止逻辑）
        nodePid = 0

        _state.value = State.Starting(instance.id, instance.name)
        _running.value = Running(instance.id, launchPort, null)

        // onExit 需要知道"是哪一个 proot pid 退出的"（K03 compare-and-delete 用它判断能否删 pid 文件）。
        // 用 AtomicLong 捕获：onExit 只会在进程退出时触发——那一定晚于下面的 launchedPid.set(...)。
        val launchedPid = java.util.concurrent.atomic.AtomicLong(0L)
        // ★ BL-038 世代隔离：在**真正 fork 新进程**的这一刻递增世代号（上面的"复用早退"走不到
        //   这里，所以它永远打不脏还活着的当前 run）；onLine/onExit 闭包各自捕获自己的 gen。
        val gen = ++runGen
        // ★ R49/H-1：上一个 run 回读到的可信端口一格都不许带进新 run（与 runGen 同一条纪律：
        //   "停后秒启"时旧 run 的迟到输出会被 gen 挡掉，这个字段也必须一起归零 ——
        //   否则新 run 在拿到自己的 READY 行之前，端口门会拿**旧进程的端口**当基准）。
        verifiedScriptPort = 0
        val h = try {
            ProotRunner.start(
                spec = spec,
                scope = scope,
                onLine = { line -> onProcessLine(instance, gen, line, launchPort) },
                onExit = { code -> onProcessExit(instance, gen, code, launchedPid.get()) }
            )
        } catch (e: Exception) {
            val reason = e.message ?: e.toString()
            // 实例级：启动失败归因给这个实例（"为什么它起不来"是这个实例页最该回答的问题）
            DshLogBus.appendFor(instance.id, "[runtime] 启动失败：$reason")
            _state.value = State.Failed(instance.id, instance.name, reason)
            _running.value = null
            // ★ BL-152（core）：置 Failed 后必须补**任务终态上报**。任务区那条"启动中"是
            //   [DshTasks.tasks] 对 State.Starting 的只读投影 —— 状态一落 Failed 它就从投影里
            //   **消失**；不上报终态的话用户只看到"行没了"，分不清是起来了还是崩了。姿态与
            //   本文件其余失败路径完全同款（[failAndCleanup]/[failRetry]/[onProcessExit] 都
            //   经 [reportRuntime] 报 FAILED，内部用具名参数构造 DshTask，不耦合字段顺序）。
            reportRuntime(instance.id, instance.name, DshTask.State.FAILED, reason, error = reason)
            return StartOutcome.Failed(reason)
        }
        handle = ProcessHandle(h, instance.id)
        // ★ R50 评估结论：**不把 pid 解析挪出监视器**（判据与代价见本函数的 KDoc
        //   "为什么 `h.pid()` 与 pid 文件的 `fsync` 不挪"）。要点：`launchedPid` 是 onExit
        //   做 pid 文件 K03 compare-and-delete 的唯一依据，而 monitor 在这里的作用是"让 fork 与
        //   落 handle/launchedPid 之间不出现别的启动或停止路径"，不是给回调上锁。
        //   预解析成功时这里是缓存命中（不扫 /proc）；只有预解析已经失败（-1 不缓存）才会再扫一次。
        val pid = h.pid()
        launchedPid.set(pid)
        // 实例级：本次启动的参数（版本/profile/端口）是"这个实例自己的运行记录"，
        // 用户点开它的日志页第一眼就该看到。
        // ★ R50 / ANR-01：位置从"落 Starting 之前"挪到**fork 之后** —— 这行日志要进
        //   `DshLogBus` 的 `synchronized(lock)`（实例流按需创建、缓冲裁到 2000 行、必要时按 LRU
        //   淘汰别的流），是这把监视器里少数真实的锁竞争点。内容语义不变：仍是"这一次启动"的记录。
        //   ⚠️ 但**顺序确实变了**：[ProotRunner.start] 返回前就已 `scope.launch(Dispatchers.IO)`
        //   起了读循环，`onLine` → [onProcessLine] 第一句就是 `DshLogBus.appendFor`，而它只抢
        //   `DshLogBus.lock`、不抢本对象监视器 ⇒ 子进程的**前几行输出可能先于本行**落进同一个
        //   实例流。旧实现本行在 fork 之前打，不可能被抢先。读实例页时别把"banner 不在第一行"
        //   当成丢日志。
        DshLogBus.appendFor(
            instance.id,
            "[runtime] 启动 ${instance.name}（dsh ${instance.dshVersion ?: "?"}，" +
                "profile=${instance.profile}，端口=${if (launchPort == 0) "自动" else launchPort.toString()}）"
        )
        // pid 文件只给"孤儿认领/清理"（冷启时按 cmdline 校验）用，所以这里记的是**proot 的 pid**；
        // node 的 pid 另有 dsh-node.pid（由脚本写，停止时用它精确终止，见 [terminateNodeProcess]）。
        //
        // ★ R50 评估结论：这一次写入（含 atomicWriteText 里的 `fd.sync()`）**留在监视器里** ——
        //   一旦挪出去，[stop] 可能先完成"终止 + removePidFile"，随后这次写入把一份**死 pid** 的
        //   文件重新创建出来。详见本函数 KDoc 的"为什么 `h.pid()` 与 pid 文件的 `fsync` 不挪"。
        if (pid > 0) {
            ProcessUtil.writePidFile(instance.id, pid, launchPort)
        } else {
            // 拿不到 pid 时（反射没有 pid() 且 /proc 兜底也失败 —— 真机两次启动全 -1 就是这条路，
            // 最可能是内核无 CONFIG_PROC_CHILDREN 或 SELinux 挡，细节见失败当时那条
            // "[proot] pid resolution failed …" 诊断行），孤儿进程无法被认领/清理，
            // 明确记一行，避免将来\"为什么后台有个 300MB 的 node 杀不掉\"无从查起。
            // 实例级：这条警告是"这个实例的后台残留将无法自动清理"，属于它的运行环境问题
            DshLogBus.appendFor(
                instance.id,
                "[runtime] 警告：无法取得 proot 进程 pid，孤儿进程自动清理/认领将不可用"
            )
        }

        // 启动超时看门狗。★ 先取消上一次：兜底重试会再走一遍这里，若不取消，
        // 第一个看门狗会在"第一次启动时刻 + 180s"就到期，把重试起来的进程提前判超时。
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val st = _state.value
                if (st !is State.Starting || st.instanceId != instance.id) return@launch
                kotlinx.coroutines.delay(500)
            }
            val st = _state.value
            // ★ BL-038：世代校验兜掉"取消迟到"的微小窗口 —— cancel() 是协作式的，若恰在 delay
            //   返回之后、本行之前有新 run 接管（同实例秒启后 gen 已递增），这个旧看门狗不许再对
            //   新 run 的 Starting 下手（那样会误把新进程判成"启动超时"并收掉它的句柄）。
            if (st is State.Starting && st.instanceId == instance.id && gen == runGen) {
                val reason = context.getString(R.string.dsh_reason_start_timeout, STARTUP_TIMEOUT_MS / 1000)
                // 实例级：超时是"这个实例起不来"，实例页要能看到原因
                DshLogBus.appendFor(instance.id, "[runtime] 启动超时：$reason")
                failAndCleanup(instance, reason)
            }
        }
        return StartOutcome.Started
    }

    /**
     * 冷启时尝试"认领"上一进程留下的实例（App 被系统杀、但 proot/node 还在跑）。
     * 成功返回 true，此时 [state] 直接是 Running，界面可以立刻加载。
     */
    fun adoptOrphan(context: Context, instance: DshInstance): Boolean {
        appContext = context.applicationContext
        val meta = ProcessUtil.readPidFile(instance.id) ?: return false
        if (!ProcessUtil.isAlive(meta.pid)) {
            // ★ BL-149(b)：三个早退分支里**唯一确定是残留**的一条 —— pid 文件在、但这个 pid 的
            //   进程已死。旧实现直接 return：死 pid 文件就此永久滞留（每次冷启白读、killStale
            //   再扫一遍），其配套 token 侧车是**死代次**的 token（留着只会让下次认领多探一个
            //   死候选、也在磁盘上多留一份明文凭据）。
            //   这里做 compare-and-delete（K03 家族同款口径）：**回读一次** pid 文件，仅当其中
            //   仍是认领时读到的这个 pid（没有被"停后秒启"的新进程覆盖）才删 —— 文件已变/
            //   已不存在，一个都不动。两处删除（pid 文件 + 侧车）由**同一个 latest** 判断 gate。
            //   故意不删 dsh-start-*.log：日志在共享 TMP_DIR 里、文件名不带实例身份，它可能是
            //   别的活实例的恢复源（token 进程级、只此一份）；明文日志的堆积由
            //   [ProcessUtil.pruneStartLogs] 的轮转规则统一处置。
            //   另两个早退分支（没有 pid 文件 / 端口不通）保持不动 —— 进程可能活着，
            //   删了会毁掉恢复源。
            val latest = ProcessUtil.readPidFileState(instance.id).map { it.pid }
            // ★ SP-01：改用三态判据（同一个 compare-and-delete 内核）。旧写法 `latest?.pid == meta.pid`
            //   在"读不出"时静默不删（方向偶然是对的），但它与 removePidFile 是两套口径；现在统一。
            //   —— 顺带修掉旧写法的一个真缺口：pid 文件**不存在**时（`latest == null`，例如清理竞态
            //   刚删过）旧代码 `null == meta.pid` 为 false ⇒ 侧车成了孤儿（pid 文件没了、token 侧车
            //   留在磁盘上）。三态判据对 Missing 返 true ⇒ 两者一起清干净。
            if (pidFileMayBeDeleted(latest, meta.pid)) {
                // 文件操作一律 runCatching（清理是旁路，绝不许把认领流程带崩；侧车删除内部已包）
                //
                // ★ R49 RELIABILITY P0-3：原来这两行是裸的，紧接着的日志却无条件宣布
                //   "removed stale pid file and token sidecar"。删除失败（SecurityException /
                //   文件被占用 / SELinux）时那行就是**在说谎** —— 文件还在，下次冷启会再读到
                //   同一个死 pid、再宣布一次"已清理"。现在按实际结果分别措辞。
                val pidGone = runCatching { DshPaths.instancePidFile(instance.id).delete() }.getOrDefault(false)
                val sidecarGone = ProcessUtil.deleteTokenUrlFile(instance.id)
                // ★ 保持全局：与认领族诊断同流（跨实例的冷启恢复动作，"这次冷启清理了什么"要在一起看）
                if (pidGone || sidecarGone) {
                    DshLogBus.append(
                        "[runtime] adoption skipped for ${instance.name}: pid ${meta.pid} is no longer alive; " +
                            "removed stale ${listOfNotNull(
                                "pid file".takeIf { pidGone },
                                "token sidecar".takeIf { sidecarGone }
                            ).joinToString(" and ")} (start logs left to rotation)"
                    )
                }
                if (!pidGone || !sidecarGone) {
                    DshLogBus.append(
                        "[runtime] adoption skipped for ${instance.name}: pid ${meta.pid} is no longer alive, " +
                            "but cleanup was INCOMPLETE " +
                            "(pid file deleted=$pidGone, token sidecar deleted=$sidecarGone). " +
                            "Next cold start may read the same dead pid again."
                    )
                }
            }
            return false
        }
        // 必须确认这个 pid 确实是"我们这个实例的 proot"，避免误杀/误认别的进程
        val cmdline = ProcessUtil.cmdline(meta.pid) ?: return false
        if (!cmdline.contains("proot") || !cmdline.contains(instance.id)) return false
        val port = meta.port
        if (port <= 0 || !Probe.isPortOpen(port)) return false
        // 认领是异步做的（读 /proc + 探端口都要时间）：这期间用户完全可能已经手动启动了别的实例，
        // 此时再无条件写 _state 会把新实例的状态覆盖掉（界面显示 A 在跑，实际 B 在跑）。
        //
        // ★ Round24 A4：判据从 `runningInstanceId() != null` 换成 `ownerOf(...) != null`（"无归属"）。
        //   旧判据有两个洞：
        //   a) runningInstanceId() 对 Failed/Exited 返回 null ⇒ 慢探活（三源各 2s）期间实例启动失败
        //      落了 Failed，这里照样放行：把**失败态**覆盖成 Running(adopted)、把 handle 换成
        //      PidHandle(死 pid)，用户看不到失败原因（F12）；
        //   b) 它对 Stopping 也返回 null ⇒ 停止窗口内重建实例页会走真实认领路径（E4 实证）。
        //   新判据：Idle 之外**任何**状态都占着运行时通道（Starting/Running/Stopping 有在途进程，
        //   Failed/Exited 有尚未被用户确认的失败结论），一律拒绝认领（纯函数 [adoptionAllowed]）。
        //   ⚠️ 这条只挡"认领提交"这一段，挡不住 F21 的锁外窗口（读判据 → 锁外阻塞段 → 取锁），
        //   A 版只缩小窗口、不消除，见 IMPL-PLAN 一/A4 与 PLAN F21。
        if (!adoptionAllowed(_state.value)) return false
        // ★ Round24 A3 同族：认领成功 = 新生命周期的开始。只清**本实例**的旧标记
        //   （与 startLocked 的清理同口径，理由见那里的注释；无条件清会偷走别的实例的"主动停止"）。
        if (shouldClearStopRequested(stopRequestedFor, instance.id)) stopRequestedFor = null

        // ★ BL-135（R16/fix4，401 主根因修复）：优先用 pid 文件里持久化的**带 token URL**。
        //   dsh 的 token 是进程级的（只在该进程启动时打过一次），认领时没有任何其他恢复途径；
        //   拿不到时才回落裸 URL（旧 pid 文件无 url 字段 / 该 URL 的 pid 代次已过时）。
        //   带 token URL 对应用内 WebView 无害（cookie 模式照常 200；token 同进程有效）；
        //   对外跳浏览器则是"首访即 303 → Set-Cookie → 200"与"首访必 401 原文"的区别。
        //
        // ★ R17（H1/H2/A1 根治）：**多源候选 + 三态探活**。三个候选源按可靠性排序：
        //   ① pid 文件 url 字段（fix4；依赖 pid 解析成功）；
        //   ② 侧车文件 `dsh-token-url.txt`（R17 新增；落 filesDir 系统不回收、**不依赖 pid 解析**）；
        //   ③ start-dsh.sh 实时日志扫描（fix2 起即有；cacheDir 可被回收但也覆盖历史代次）。
        //   每个候选经 `Probe.probeTokenUrl` 三态探活：3xx=live（立即采用）、4xx/5xx=dead（换下个）、
        //   超时=unknown（记下、若最终无 live 则作 tentative 采用——最坏与裸 URL 同效、
        //   最好直接救活；X4 红队 A5：超时不许与 401 同码处理）。
        //   采用后回写 pid 文件 + 侧车文件（下次认领直读）。
        //
        //   ★ 顺序纪律（R17 自查修正的 TOCTOU）：**探活/恢复是慢操作，必须
        //   全部做完再进入状态写入段** —— 恢复段结束后、写 `_state` 之前**再复核一次**。
        val persistedUrl = meta.url?.takeIf { UrlScanner.tokenOf(it) != null }
        var liveUrl: String? = null
        var tentativelyLiveUrl: String? = null

        /** 三态探活一个候选并归类（live 立即采用；unknown 记 tentative）。 */
        fun tryCandidate(candidate: String?): Boolean {
            if (candidate.isNullOrEmpty()) return false
            // ★ BL-176（R21-E）：端口一致性门 —— ①pid 文件 / ②侧车 的候选与 ③启动日志恢复
            //   （[ProcessUtil.recoverTokenUrlsFromStartLogs] 的 expectedPort 过滤）统一口径。
            //   比对基准就是上面解析出的 [port]（= [ProcessUtil.PidMeta.port]，且已通过
            //   [Probe.isPortOpen] 确认可达）—— 与 ③级传进去的 expectedPort 同一个值。
            //   不一致一律不采信：探活 3xx 只证明"该 URL 的端口上有个 dsh 受理这个 token"，
            //   不证明那个端口属于本实例（判据见 [adoptionPortMatches]）。
            //   ③级候选已按同一端口筛过，这里对它们是幂等的。
            if (!adoptionCandidateAllowed(candidate, port)) {
                // URL 明文（含 token）不落日志（沿用本函数既有的写回段纪律）：只记端口差与非回环事实。
                // ★ F2（R31）：**不打印主机名** —— 被污染候选里的主机串本身就是攻击者可控文本
                //   （会把伪造行写进日志/界面），只记"不是回环"这一事实。
                DshLogBus.append(
                    "[runtime] adopted ${instance.name}: adoption candidate rejected " +
                        "(port ${UrlScanner.portOf(candidate)} vs expected $port; " +
                        "loopback=${adoptionHostIsLoopback(candidate)}); candidate rejected"
                )
                return false
            }
            val code = Probe.probeTokenUrl(candidate)
            return when {
                code != null && code in 300..399 -> {
                    liveUrl = candidate
                    true
                }
                code == null -> {
                    // unknown（超时/连接异常）：不覆盖已记的 tentative（先到先得，新的先探）。
                    if (tentativelyLiveUrl == null) tentativelyLiveUrl = candidate
                    false
                }
                else -> false // 4xx/5xx：明确 dead，换下一个候选
            }
        }

        tryCandidate(persistedUrl)
        if (liveUrl == null && persistedUrl != null) {
            // ★ BL-176：此处不再只有"探活失败"一种成因 —— 端口不一致的候选同样走到这里
            //   （它根本没被探活），措辞按三种落空成因并列，避免把"被端口门拒绝"误读成"进程不在了"。
            DshLogBus.append(
                "[runtime] adopted ${instance.name}: persisted url not adopted " +
                    "(port mismatch, stale entry or probe timeout); searching other sources"
            )
        }
        if (liveUrl == null) {
            tryCandidate(ProcessUtil.readTokenUrlFile(instance.id))
        }
        if (liveUrl == null) {
            // 防御：TMP_DIR 是 lateinit（正常在 FCLApp.onCreate 已就绪）；整段包 runCatching，
            // 恢复是"锦上添花"，绝不许它把认领本身带崩（失败就回落裸 URL + 诊断）。
            runCatching {
                val candidates = ProcessUtil.recoverTokenUrlsFromStartLogs(
                    File(DshPaths.TMP_DIR), DshPaths.instanceDir(instance.id), port
                )
                for (candidate in candidates) {
                    if (candidate == persistedUrl) continue // 已探过（预算去重）
                    if (tryCandidate(candidate)) break
                }
                if (liveUrl == null && candidates.isNotEmpty()) {
                    DshLogBus.append(
                        "[runtime] adopted ${instance.name}: ${candidates.size} start-log candidate(s) " +
                            "probed, none confirmed live"
                    )
                }
            }.onFailure { e ->
                DshLogBus.append("[runtime] adopted ${instance.name}: start-log recovery failed: ${e.message}")
            }
        }
        // 全部源都没确认 live：unknown（超时）候选退而求其次（X4-A5：最坏与裸 URL 同效）。
        if (liveUrl == null && tentativelyLiveUrl != null) {
            liveUrl = tentativelyLiveUrl
            DshLogBus.append(
                "[runtime] adopted ${instance.name}: using tentative url after probe timeouts " +
                    "(may or may not carry a live token)"
            )
        }
        if (liveUrl != null) {
            // 回写双持久化源（下次认领直读，无需再扫日志）+ 注册脱敏。
            // 幂等：即便值来自 pid 文件本身，重写一遍也保证**侧车文件**从无到有补齐
            //（fix4→fix5 升级场景：pid 文件有 url、侧车还没建过）。
            // 日志只记"恢复了、写回成功"这个事实 —— URL 明文不落日志。
            val recovered = liveUrl
            if (recovered != null) {
                UrlScanner.tokenOf(recovered)?.let { DshLogBus.registerSecret(it) }
                // ★ BL-158（CAS）：探活/恢复是**秒级慢操作**，本回写段在锁外。窗口内用户完全可能
                //   已手动启动了本实例（startLocked 已 fork 新进程并写了自己的 pid 文件）——
                //   此时无条件回写会把**死 pid**（meta.pid）覆盖回新文件，孤儿保护失效
                //   （下次冷启按死 pid 认领会失败，或更糟：按 meta.pid 去"清理"一个已复用的 pid）。
                //   回写前重读一次 pid 文件做 compare-and-write（与 K03 家族同一判据口径）：
                //   仅当 文件不存在（null）/ 仍是认领时的 pid / pid==0（占位）才写；
                //   已被新进程接管（latest.pid 是别的值）→ 一个都不写，只记诊断。
                //   注意 writeTokenUrlFile 没有 pid 概念，但同样受"新进程已接管"影响（新 run 的
                //   侧车可能已被 onProcessLine 更新）——所以**一个 latest 判断同时 gate 两个写入**。
                //   ★ SP-01：判据改三态的 [pidFileAllowsAdoptionWriteBack]——"读不出"不再当成
                //   "文件不存在 ⇒ 可以覆盖"（那多半是新 run 正在写这份文件，覆盖它 = 毁掉它的孤儿保护）。
                val latest = ProcessUtil.readPidFileState(instance.id).map { it.pid }
                if (pidFileAllowsAdoptionWriteBack(latest, meta.pid)) {
                    ProcessUtil.writeTokenUrlFile(instance.id, recovered)
                    ProcessUtil.writePidFile(instance.id, meta.pid, port, recovered)
                    if (recovered != persistedUrl) {
                        DshLogBus.append(
                            "[runtime] adopted ${instance.name}: live token url recovered from fallback source; " +
                                "persisted to sidecar + pid file"
                        )
                    }
                } else {
                    // 三态在这里要如实区分：`readable=false` 说明文件正被（多半是新 run）写，
                    // 与"文件里是别的 pid"是两种现场 —— 混成一句话会让排障时看不出是哪一种。
                    val why = when (latest) {
                        PidFileRead.Unreadable -> "pid file unreadable (likely being written)"
                        else -> "pid file already replaced by a newer process (stored=${latest.storedPidOrNull()})"
                    }
                    DshLogBus.append(
                        "[runtime] adopted ${instance.name}: write-back skipped — $why, " +
                            "adopted=${meta.pid}; recovery persisted nothing"
                    )
                }
            }
        }
        // ★ R17（自查修正）：恢复（慢操作）结束后的**第二道归属复核** —— 探活窗口内用户完全
        //   可能已经启动了别的实例；此时再无条件写 _state/handle 会把新实例的状态覆盖掉
        //   （界面显示 A 在跑、实际 B 在跑）。与函数开头的早退同一判据、同一理由。
        //
        //   ★ 并且"复核 + 写入"必须**同一临界区**（与 stop/startLocked 共用对象监视器）：
        //   两个实例的认领（实例页重建可产生并行 maybeAdoptOrphan）各自走到这里时，
        //   无锁的 check-then-act 会让"后写覆盖前写"（与 R15-B #2 的 updateStatusIfOwned 同形）。
        //   ⚠️ 只锁这一小段 —— 上面的探活/恢复是秒级慢操作，绝不许持锁执行（会把 stop/start
        //   一起卡住）。探活失败重进的代价只是"再读一次 state"，可忽略。
        val adoptedUrl = liveUrl ?: "http://127.0.0.1:$port/"
        if (liveUrl == null) {
            DshLogBus.append(
                "[runtime] adopted instance ${instance.name}: no token url recovered from any source; " +
                    "falling back to bare url — external browser may 401"
            )
        }
        synchronized(this) {
            // ★ Round24 A4：与上面第一道判据同口径 —— 用"无归属"而不是 runningInstanceId()。
            //   复核必须在同一临界区里（下面马上要写 handle/_state，check-then-act 中间不许有缝）；
            //   这里比第一道严格一档是**有意**的：慢探活窗口里用户可能已经把实例启动起来了
            //   （Starting/Running），也可能刚点了停止（Stopping）—— 三种情况都不许抢。
            if (!adoptionAllowed(_state.value)) return false
            handle = PidHandle(meta.pid, instance.id)
            nameOf[instance.id] = instance.name
            // 认领来的实例同样要知道 node 的 pid：停止时要按它终止 rootfs 内的 node（B10）。
            nodePid = readNodePidFile(instance.id) ?: 0
            _state.value = State.Running(instance.id, instance.name, adoptedUrl, port, adopted = true)
            _running.value = Running(instance.id, port, adoptedUrl)
        }
        // ★ 保持全局：这是**认领巡检**（App 冷启时跨实例的恢复动作 —— "上次被系统杀掉时它还活着，
        // 直接复用"），不是某个实例自己跑出来的输出。归到全局才能看清"这次冷启到底认领/清理了什么"。
        DshLogBus.append("[runtime] 认领仍在运行的实例 ${instance.name}（pid=${meta.pid}，端口=$port）")
        watchAdopted(instance, meta.pid, port)
        // ★ BL-039：认领成功必须把前台服务一起拉起来。认领复用的 dsh 进程此刻只是"恰好还活着"——
        //   没有前台通知、没有保活，系统随时可以再把它（以及这个刚复活的会话）杀掉，认领等于白做。
        //   与 [DshLauncher.startInstance] 启动成功后调 DshRuntimeService.start 同一语义。
        //   放在这里（而不是让 UI 调用方补）是因为"认领成功"这个事实只有本函数知道；
        //   调用线程不保证是主线程（DshInstancesUI 在 IO 上调它），所以切到主线程调用
        //   （startForegroundService 的主线程要求 + 拿到主线程 Looper 的系统交互面）。
        //   极短窗口：若状态在我们切线程期间已经不是本实例的 Running，服务起来会自己按当前状态收尾
        //   （onStartCommand 里读状态发现无运行实例就立即 stopSelf，不会留僵尸通知）。
        val appCtx = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            // ★ fix12（E3-N-5）：失败不许静默。旧实现整段 runCatching 无 onFailure ——
            //   FGS 没起来时界面是"运行中"、通知栏空着，系统随时杀进程，日志里查无实据。
            //   与 [DshLauncher.startInstance] 同功能的调用点有这条日志，这里补齐。
            runCatching { DshRuntimeService.start(appCtx) }
                .onFailure { e ->
                    DshLogBus.append(
                        "[runtime] FGS start failed after adoption: ${e.message}; instance is not protected"
                    )
                }
        }
        return true
    }

    /**
     * 认领来的进程**没有 Process 句柄**，也就不会有 [onProcessExit] 回调：
     * 若它随后自己退出（agent 结束、被系统杀），状态会永远停在 Running，"运行中"的界面点开 WebView
     * 只会一片加载失败，用户只能靠"停止"来复位。
     *
     * 这里起一个低频存活巡检兜底（第五轮新增）。判定采取**双条件**（进程不存在 **且** 端口已关），
     * 避免误判把还活着的实例标成已退出（那会更糟：pid 文件被删掉后，它彻底变成无法认领的孤儿）。
     */
    private fun watchAdopted(instance: DshInstance, pid: Long, port: Int) {
        adoptWatcher?.cancel()
        adoptWatcher = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(ADOPT_POLL_INTERVAL_MS)
                val st = _state.value
                if (st !is State.Running || !st.adopted || st.instanceId != instance.id) return@launch
                if (ProcessUtil.isAlive(pid)) continue
                if (Probe.isPortOpen(port, 800)) continue
                // ★ 保持全局：同属**认领巡检**（上一行的同一条线索），跨实例的存活判定
                DshLogBus.append("[runtime] 认领的实例 ${instance.name} 已不再运行（pid=$pid 已退出，端口 $port 已关闭）")
                // K03 compare-and-delete：只有当 pid 文件仍记着这个已退出的 pid 时才删，
                // 别误删"停后秒启"时新进程刚写的 pid 文件。
                ProcessUtil.removePidFile(instance.id, pid)
                // ★ BL-038 同族（fix2 跟单）：handle/_running 的清理必须先复核状态归属 ——
                //   "状态检查（循环第一行）→ 写 handle=null"之间无锁，若新 run 已接管
                //   （用户同刻启新实例），无条件清句柄会把新 run 的 handle 抹掉（半孤儿）。
                //   与 onProcessExit 的归属+世代约定同款：只有状态仍属本认领实例才动句柄/状态。
                synchronized(this@DshRuntime) {
                    val cur = _state.value
                    if (cur is State.Running && cur.adopted && cur.instanceId == instance.id) {
                        handle = null
                        _running.value = null
                        _state.value = State.Exited(instance.id, instance.name, -1)
                    } else {
                        DshLogBus.append(
                            "[runtime] adopted-instance cleanup skipped: state no longer owned by " +
                                "${instance.name} (now ${cur::class.simpleName})"
                        )
                    }
                }
                stopServiceIfIdle()
                return@launch
            }
        }
    }

    /** 等待带 token 的 URL 就绪（界面用；超时返回 null） */
    suspend fun awaitUrl(timeoutMs: Long = STARTUP_TIMEOUT_MS): String? = withTimeoutOrNull(timeoutMs) {
        val s = state.first { it is State.Running || it is State.Failed || it is State.Exited }
        (s as? State.Running)?.url
    }

    // --- 停止 ---------------------------------------------------------------

    /**
     * 停止当前实例。
     *
     * @param reason 停止原因，用于**日志**与任务区那行的阶段文案。空串表示"调用方没给原因"，
     *   此时由 [stopReasonDefault] 填一句本地化的默认值（`"用户停止"` 这类词会显示给用户，
     *   所以不能写死在代码里）。
     *
     * ★ K02：加 `@Synchronized`——与 [startLocked]/[stopIf]/[setStateIfOwned] 以及停止协程里的
     *   `synchronized(this)` 用同一把对象监视器。旧实现里 start 侧已声明"同一把锁"，stop 却没加锁，
     *   注释与实现自相矛盾，并发时会留下窗口（句柄/状态读到一半被另一路改掉）。补齐同步后，
     *   "读取句柄/node pid、置 Stopping、起收尾协程"这段复合操作对其它入口是原子的。
     */
    @Synchronized
    fun stop(reason: String = "") {
        val resolvedReason = reason.ifBlank { stopReasonDefault() }
        // ★ BL-036a：停止中再点停止 = 空转。旧实现在这里把 Stopping 视作"没在跑"，立即置 Idle ——
        //   而进程还要数秒才真的退（TERM→5s→KILL 链上 node 可能还活着），界面/任务区于是"提前宣布
        //   停完"，还会放大"停后秒启"的竞态窗口（BL-038）。现在：识别 Stopping，保留状态、直接
        //   return，等 in-flight 的停止协程自然收尾（它会落 Idle 并打"已停止"）。
        //   对 Idle/Failed/Exited（下面 instanceId == null 的分支）的置 Idle 语义不变 —— 那些状态
        //   没有在途的进程收尾，置 Idle 是合理的复位。
        val curState = _state.value
        if (curState is State.Stopping) {
            DshLogBus.appendFor(
                curState.instanceId,
                "[runtime] stop ignored: ${curState.name} is already stopping (state=Stopping); " +
                    "in-flight stop will finish asynchronously (requested reason: $resolvedReason)"
            )
            return
        }
        val instanceId = runningInstanceId()
        adoptWatcher?.cancel()
        adoptWatcher = null
        if (instanceId == null) {
            // ★ Round24 N-2：没有"在跑"的实例，但句柄字段可能还留着一个**上一次停止没成功**的
            //   句柄（见下面收尾协程的保留逻辑）。这里补一次终止 —— 否则"失败后保留句柄以便重试"
            //   只是一句空话：状态已落 Idle/Failed，再没有任何入口会去用它。
            //   只在状态本来就没有归属时才走到这里，不会与在跑的 run 抢（新 run 的句柄是在
            //   Starting 之后才写入的，那时状态不是 Idle/Failed/Exited）。
            val leftover = handle
            if (leftover != null) {
                scope.launch {
                    // 再核一次"它还是当前句柄吗"：本协程是异步的，调度期间新 run 可能已经起来
                    // （startLocked 换了 handle）。那时这个 leftover 属于上一轮，绝不能对着它发信号
                    // （万一同实例的新 proot 恰好复用了同一个 pid，cmdline 身份校验也会通过）。
                    val stillCurrent = synchronized(this@DshRuntime) { handle === leftover }
                    if (!stillCurrent) return@launch
                    var leftoverFailed = false
                    runCatching { leftover.terminate(5000) }.onFailure { e ->
                        leftoverFailed = true
                        // 归属未知（状态已无归属，句柄是上一轮留下的）⇒ 宁可归全局，不要猜实例
                        DshLogBus.append(
                            "[runtime] retry terminate of leftover proot handle failed (pid=${leftover.pid}): ${e.message}"
                        )
                    }
                    val pid = leftover.pid
                    val gone = pid <= 0 || !ProcessUtil.isAlive(pid)
                    synchronized(this@DshRuntime) {
                        // 引用相等：期间若已有人换了句柄（新 run / 认领），一个都不许动。
                        if (handle === leftover && gone && !leftoverFailed) handle = null
                    }
                }
            }
            _state.value = State.Idle
            _running.value = null
            return
        }
        val name = nameOf[instanceId] ?: instanceId
        stopRequestedFor = instanceId // 标记：接下来的进程退出是"我们要它停"，不是崩溃
        _state.value = State.Stopping(instanceId, name)
        // 实例级：停止动作发生在该实例的生命周期里，实例页要能看到"谁在什么时候停了它"
        DshLogBus.appendFor(instanceId, "[runtime] 停止 $name（$resolvedReason）")
        // ★ Round24 N-2：这里**不再**同步 `handle = null`。旧实现"先丢句柄再终止"：终止一旦失败
        //   （terminate 抛异常 / proot 顽固），句柄已经没了 —— 而 Stopping 期的二次 stop 是 no-op
        //   （BL-036a），收尾协程随后又把状态落 Idle ⇒ 这个 proot 再也没有任何代码路径能拿到它，
        //   彻底变成杀不掉的孤儿（E4-N-2 CONFIRMED）。
        //   现在：句柄先留在字段里给收尾协程用，**确认进程已不在**之后才清（见协程末尾的
        //   `handle === h` 引用校验）；终止失败/进程仍活时保留句柄并留一行诊断。
        //   期间状态是 Stopping，[canJoinExistingRunLocked] 会因状态不匹配拒绝复用，
        //   所以"留着句柄"不会被误判成"还活着可复用"。
        val h = handle
        val np = nodePid
        nodePid = 0
        // proot 进程本身拿不到 pid 时，"孤儿认领/清理"这条路是断的（挂在 [ProotRunner.Handle.pid]：
        // 反射没有 pid() 且 /proc 兜底（task/<tid>/children 快照差集）也失败才返回 -1 ——
        // 真机两次全 -1，最可能是内核无 CONFIG_PROC_CHILDREN 或 SELinux 挡，
        // 细节见失败当时那条 "[proot] pid resolution failed …" 诊断行）。
        // 记一行是为了区分"系统起不到 pid"（只影响后台残留清理与状态巡检）与
        // "node pid 也拿不到"（那才是真的无法保证停止干净）。
        DshLogBus.appendFor(
            instanceId,
            "[runtime] 停止：proot pid=${h?.pid?.takeIf { it > 0 } ?: "不可用"}，" +
                "node pid=${np.takeIf { it > 0 } ?: "见 dsh-node.pid"}"
        )
        _running.value = null
        scope.launch {
            // ★ 顺序很重要（B10：停止后 rootfs 里的 node 必须真的死掉）：
            //   1) 先按 pid 终止 node —— 这是唯一**确定性**能带走 rootfs 内进程的办法。
            //      脚本把 node 的真实 pid 写在实例目录的 dsh-node.pid 里（proot 不伪造 getpid，
            //      见 start-dsh.sh 的"停止语义"注释），宿主 kill 这个 pid 就是 kill 到 node 本身。
            //   2) 再 terminate proot：它会先给 proot 发 SIGQUIT（proot 的 SIGQUIT 处理器会
            //      kill_all_tracees() 再退出，等于把还没退的 tracee 一起带走），等一小会儿，
            //      最后才 SIGKILL。
            //   为什么不能只靠 terminate(proot)：proot 把除 SIGQUIT/SIGILL/SIGABRT/SIGFPE/SIGSEGV
            //   以外的信号全装成 SIG_IGN，所以 SIGTERM 对它**完全无效**（这也是日志里
            //   "停止 → 5s 后已停止" 其实是 SIGKILL 收尾的原因）；而 SIGKILL 不可捕获，
            //   proot 的 atexit(kill_all_tracees) / --kill-on-exit 都来不及跑 → node 变孤儿。
            terminateNodeProcess(instanceId, np)
            val prootPid = h?.pid ?: 0
            // BL-046：terminate 失败原先静默 —— 停止链最关键的一步（SIGQUIT→TERM/KILL）若整体
            // 抛出，verifyProotGone 会给出"仍存活"的结论，但**为什么**失败查无实据。补英文诊断，
            // 控制流不变。
            var terminateFailed = false
            runCatching { h?.terminate(5000) }.onFailure { e ->
                terminateFailed = true
                DshLogBus.appendFor(instanceId, "[runtime] terminate of proot handle failed during stop (pid=$prootPid): ${e.message}")
            }
            // ★ R34/RE-01：判活改用 [Handle.isStillTheSameProotAfterStop]（带 cmdline 身份），
            //   不再用 `ProcessUtil.isAlive(prootPid)`。理由见那个方法的 KDoc：旧的 `isAlive` 只看
            //   `/proc/<pid>` 存在 ∨ `sendSignal(pid,0)`，pid 一被系统复用就恒真；而进程真退出后
            //   `/proc/<pid>` 立刻消失。两者叠加还会出现"同一事实被算两次、阈值不同"的裂缝
            //   （`verifyProotGone` 与这里各判一次）。
            //   `h == null`（没有句柄可问，例如 stop 前句柄已被别的路径清掉）：退回按 pid 判，
            //   且同样带身份 —— 拿不到 pid（<=0）按"已结束"处理（旧口径不变）。
            //
            // ★ R34/RE-01(b)：**先把判据定成一个 lambda，再让 verifyProotGone 与这里共用它** ——
            //   两段宽限结束后"活没活"必须与 `stopSucceeded` 是同一个答案。修复前
            //   verifyProotGone 用 `ProcessUtil.isAlive`（`/proc` 存在即算活）、这里用另一个表达式，
            //   于是同一份日志里能同时出现"仍存活"和"已停止"两句相反的话。
            val stillHereNow: (Long) -> Boolean = { pid ->
                h?.takeIf { it.pid == pid }?.isStillTheSameProotAfterStop()
                    ?: prootStillOwnsPid(pid, ProcessUtil.cmdline(pid), instanceId)
            }
            verifyProotGone(instanceId, prootPid, stillHereNow)
            // ★ Round24 N-2（同族）：停止没成功时**也不删 pid 文件** —— 它是下一次启动的
            //   `killStale`（带 cmdline 身份校验）唯一能定位到这个残留 proot 的线索。旧实现无条件删，
            //   于是"终止失败 + 句柄已丢 + pid 文件已删"三件套一起发生，这个 proot 就彻底失联了。
            //   成功与否的判据与下面清句柄用同一组（gone && !terminateFailed），保证两者不会分叉。
            val stillTheSameProot = prootPid > 0 && stillHereNow(prootPid)
            val gone = !stillTheSameProot
            val stopSucceeded = gone && !terminateFailed
            if (stopSucceeded) {
                // K03 compare-and-delete：只有当 pid 文件仍记着**我们正在停的这个** proot/node 时才删，
                // 否则"停后秒启"里新进程刚写好的 pid 文件会被这里的收尾误删 → 新进程失联成孤儿。
                ProcessUtil.removePidFile(instanceId, prootPid)
                deleteNodePidFile(instanceId, np)
            } else {
                DshLogBus.appendFor(
                    instanceId,
                    "[runtime] stop incomplete: pid files + handle kept (pid=$prootPid, " +
                        "terminateFailed=$terminateFailed, stillAlive=${stillTheSameProot}); " +
                        "the next start's stale cleanup (killStale, cmdline-checked) can still reach this proot"
                )
                // ★ R34：把"为什么判它还在"钉成可复核的事实，别再留一个未解之谜。
                //
                // 修复前的诊断只有 `stillAlive=true` 一个布尔，于是真机上"13/13 次说仍存活、而
                // /proc 早已消失"这件事无法归因（审计给了三个候选假设，一个都证不了）。
                // 现在判据是**两条**（`/proc` 存在 + cmdline 身份），那么把两条分开打印，
                // 下一次真机日志就能直接读出是哪一条成立：
                // - `procExists=true, cmdlineHasIdentity=false` ⇒ **pid 被复用给了别的进程**
                //   （H4：pid 来源选错，或我们停的那个早就走了而号被别人用掉）；
                // - `procExists=false` ⇒ 判"仍存活"是假阳（不该发生，出现即本判据有 bug）；
                // - `procExists=true, cmdlineHasIdentity=true` ⇒ 真的还活着（proot 顽固）；
                // - `cmdline=unreadable` ⇒ SELinux/权限挡住了 cmdline（判据只能退化为保守）。
                //
                // 只在**失败**分支打（成功时 /proc 已经不在，打这行只是噪音）。
                val procExists = ProcessUtil.isAlive(prootPid)
                val cmd = ProcessUtil.cmdline(prootPid)
                val cmdlineHasIdentity = prootStillOwnsPid(prootPid, cmd, instanceId)
                DshLogBus.appendFor(
                    instanceId,
                    "[runtime] stop-incomplete evidence: procExists=$procExists, " +
                        "cmdlineHasIdentity=$cmdlineHasIdentity, " +
                        "cmdline=" + (cmd?.take(120)?.replace('\u0000', ' ')?.let { "\"$it\"" } ?: "unreadable") +
                        " (procExists && !cmdlineHasIdentity = pid reused by another process)"
                )
            }
            // 关键：终止是异步的（最长 5s）。期间用户可能已经启动了新实例，
            // 只有当前状态仍停在这个实例上时才允许动状态，否则会把新实例的
            // Starting/Running 覆盖掉，并且误杀它的前台通知。
            // 注意：对"进程句柄"（ProcessHandle）而言，terminate 会触发 onProcessExit，
            // 那里已把状态落到 Idle；这里主要覆盖"孤儿进程句柄"（PidHandle）没有 onExit 回调的情况。
            //
            // ★ R34/RE-01：这里的判据从"无条件宣布已停止"改成 stopSucceeded 三态，但**分支的所有
            //   副作用（日志 / 上报 / 收服务）都排在锁外** —— 与 onProcessLine 就绪段同一条纪律：
            //   监视器里只做状态与句柄的配对写，别把 IO 拖进 stop 的等待里。
            //
            // 返回值：`null` = 状态已不属本实例的 Stopping（什么都不做、也不收服务）；
            // `false` = 本实例已停止（Idle）；`true` = 停止未完成（Failed + 原因见 failedReason）。
            var failedReason: String? = null
            // ★ R49/H-2（审计 P2-6）：停止未完成的文案取在此处（锁外）。
            //   为什么必须提前到这里：下面那个 `synchronized(this@DshRuntime)` 与 `startLocked`/
            //   `stop` 共用同一把对象监视器，而取词会走 `LocaleUtils.setLanguage` →
            //   `createConfigurationContext`（解析一份资源表）。虽无 IO，但纪律是"监视器里只做
            //   状态与句柄的配对写"（同段既有注释），别把取词也拖进去。
            //   用 [DshUiText] 而不是 `appContext.getString`：后者只跟随**系统**语言，不跟随用户在
            //   启动器设置里选的语言 —— 那正是这条文案要修的病灶（见 [DshUiText] 的 KDoc）。
            //   兜底串保持英文：改之前是英文，取不到资源时行为不变，不会更差。
            val stopIncompleteReason = DshUiText.getString(
                R.string.dsh_reason_stop_incomplete,
                "Stop incomplete: the dsh process may still be running. " +
                    "Start the instance again to clean it up."
            )
            val weOwnedTheStop: Boolean? = synchronized(this@DshRuntime) {
                // ★ Round24 N-2：句柄在这里才清 —— 且只在"仍是本次停的那个句柄"时清。
                //   ① 进程确实已不在（prootPid<=0 = 拿不到 pid，无从判活，按已结束处理）；
                //   ② 终止没抛异常。两条有一条不满足 = 本次停止没成功：**保留 handle**
                //   （旧实现先清句柄，终止失败后这个 proot 再也没有代码路径能拿到它 → 杀不掉的孤儿，E4-N-2）。
                //   用引用相等（handle === h）兜"停后秒启"：新 run 若已经换了句柄，这里一个都不许动。
                if (handle === h) {
                    if (h != null && stopSucceeded) handle = null
                }
                val cur = _state.value
                if (cur !is State.Stopping || cur.instanceId != instanceId) return@synchronized null
                // ★ R34/RE-01：**停止失败不许再宣布"已停止"**。
                //
                // 修复前这里完全不看 stopSucceeded：`stillAlive=true` 只变成上面一行日志，
                // 用户可见的结论依旧是 Idle + 「已停止」。审计 RE-01 记的真机现场就是这个：
                // 01:31:47 落 Idle/「已停止」，01:31:53 才打出「仍存活 / stop incomplete」。
                //
                // 语义选择（为什么落 Failed 而不是留在 Stopping / 落 Idle）：
                // 1) **不能留在 Stopping** —— [stopAndWait] 的 13s 判据只认"状态离开 Stopping"，
                //    留着会把下一次启动拖满 13 秒再走"超时后强行启动"兜底分支（Round24 N-1 刚
                //    修掉的坏路径）；二次 stop 对 Stopping 又是 no-op（BL-036a），用户点不出第二次停止。
                // 2) **不能落 Idle** —— Idle 断言"没有进程、通道空闲"（[activeInstanceId] 返回 null），
                //    而此刻进程可能还活着。
                // 3) 所以落 **Failed**：它就是本代码库表达"有结论的失败终态"的那一档
                //    （启动失败、认领失败都用它）。`ownerOfState` 保留归属，`activeInstanceId()` 为空
                //    ⇒ 下一次 start 走"没有在跑"的快路径，不白等 13s；句柄与 pid 文件都留着
                //    （上面 stopSucceeded 分支），`start()` 入口的 `killStale` + [terminateNodeProcess]
                //    能按 cmdline 身份收掉这个残留。
                // 4) 文案：★ R49/H-2（审计 P2-6）已改为**三语资源** [R.string.dsh_reason_stop_incomplete]。
                //    原来这里是内联英文字面量，中/繁界面下照样显示英文。
                //    取词放在**锁外**（见下面的 `stopIncompleteReason`）—— 这条临界区与
                //    `startLocked` / `stop` 共用同一个对象监视器，资源解析不该拖在里面。
                //    资源里不带占位符（`dsh_*` 里带 `%` 的必须登记进 `DshResourceFormatTest` 的
                //    callSites，那是另一个 agent 的文件，本轮不动它），pid 用语言中立的
                //    `(pid=N)` 后缀在锁内拼 —— 纯字符串拼接，没有 IO。
                if (stopSucceeded) {
                    _state.value = State.Idle
                    stopRequestedFor = null
                    false
                } else {
                    val reason = "$stopIncompleteReason (pid=$prootPid)"
                    _state.value = State.Failed(instanceId, name, reason)
                    // ★ stopRequestedFor **不清**：它表达"接下来那次进程退出是我们要的"，而这个 proot
                    //   还没走。清掉的话，它日后真退出时 onProcessExit 会把这次退出当意外崩溃上报
                    //   （错误 Toast + 任务区 DONE），与本次结论自相矛盾。它由 onProcessExit（同实例）
                    //   或下一次 startLocked 的 [shouldClearStopRequested] 收尾，不会永久滞留。
                    failedReason = reason
                    true
                }
            }
            when (weOwnedTheStop) {
                null -> Unit   // 状态已被别的 run 接管：什么都不做（也不收服务）
                false -> {
                    // 实例级：该实例生命周期的收尾（对应上面的"停止"），实例页要看到闭环
                    DshLogBus.appendFor(instanceId, "[runtime] $name 已停止")
                    stopServiceIfIdle()
                }
                true -> {
                    DshLogBus.appendFor(
                        instanceId,
                        "[runtime] $name 停止未完成：进程可能仍在运行（pid=$prootPid, " +
                            "terminateFailed=$terminateFailed）—— 句柄与 pid 文件保留给下次启动的残留清理"
                    )
                    // ★ 不调 stopServiceIfIdle()：真正要保住前台保活得让服务继续跑，但
                    //   DshRuntimeService 的观察者（`st !is Starting && !is Running` ⇒ stopSelfSafely）
                    //   在状态变 Failed 时必然退出，本文件改不动它（服务与 UI 不在本次范围）。
                    //   所以本分支只做"不再撒谎"：结论/文案/状态如实说"没停干净"，
                    //   前台保活仍会丢 —— 已登记为 residual risk。
                    val reason = failedReason
                    if (reason != null) {
                        reportRuntime(instanceId, name, DshTask.State.FAILED, reason, error = reason)
                    }
                }
            }
        }
        reportRuntimeCancelled(instanceId, name, resolvedReason)
    }

    /**
     * 只在"当前跑的确实是这个实例"时才停。
     *
     * ★ 为什么需要它（而不是让调用方先查 `runningInstanceId()` 再 `stop()`）：
     *   "查一下是谁在跑，然后停掉"是**两步**，中间没有锁，两处入口（任务行的"停止"按钮、
     *   通知栏、实例卡片）完全可能交错。真要原子，得把判据和停止放进同一个 `@Synchronized` 里 ——
     *   [stop] 本身就是 `@Synchronized` 的，所以把判定挪到**它内部**、由它自己决定停不停，
     *   才是真正没有窗口的做法（先查后停总会留一个 TOCTOU 缝）。
     *
     * 典型踩法：任务行渲染到用户点下按钮之间，运行状态可能已经换成了**另一个**实例
     * （单实例策略下"停 A 起 B"就会）。此时无条件 [stop] 等于"用户点的是 A 那一行，停掉的却是 B"。
     *
     * @return true = 已发起停止；false = 当前跑的不是它（或压根没在跑），**什么都没做**
     */
    @Synchronized
    fun stopIf(instanceId: String, reason: String = ""): Boolean {
        // 判据用 runningInstanceId()（Starting/Running 都算"当前跑的"）：
        // Stopping 已经不属于"还在跑"，对它再发一次停止是空转，返回 false 更诚实。
        if (runningInstanceId() != instanceId) return false
        stop(reason)
        return true
    }

    /**
     * 上报一条"运行任务被主动停止"的终态。
     *
     * ★ 放在 [stop] 里而不是放在 [stopIf] 里：只要"主动停止"发生了，无论从哪个入口进来
     *   （通知栏、前台服务被回收、WebView 返回、实例卡片、任务行），用户看到的都是同一件事 ——
     *   "这个实例被我停了"，任务区就该有一条 CANCELLED。放在 stopIf 里会让其余 5 个入口
     *   全部不上报（而它们才是大多数）。
     *
     * ★ 与 [onProcessExit] 里那条分支的关系：那边报的是"进程真退了"，这条报的是"用户要求停"。
     *   两者先后到达（停止是异步的，最长 5s），都会进 [DshTasks.finished] —— 这是**有意的**：
     *   finished 是事件列表而不是状态表，两件事确实都发生了。不做去重是因为去重需要额外的
     *   "这次退出是不是刚才那条停止引起的"状态，而那个状态本身就是 [stopRequestedFor] 已经在做的事，
     *   再复制一份到 DshTasks 只会多一个可能不同步的真值来源。
     */
    /**
     * 上报一条运行任务的终态（启动完成 / 启动失败 / 进程结束 / 被停止）。
     *
     * ★ 为什么要在这里上报：任务区（[DshTasks.tasks]）只投影"启动中 / 停止中"这类**过渡态**，
     *   进程一旦就绪或退出，那条任务行就从投影里消失了。没有终态上报的话，用户看到的永远是
     *   "行没了"，而"是起来了还是崩了"完全无从判断 —— 这正是本轮要补的那一维。
     *
     * ★ 为什么把 CANCELLED 的上报放在 [stop] 而不是 [stopIf]：见 [reportRuntimeCancelled]。
     *
     * @param name 实例名；调用点如果手里有更准的（[DshInstance.name]）就传进来
     */
    private fun reportRuntime(
        instanceId: String,
        name: String,
        state: DshTask.State,
        stage: String,
        error: String? = null
    ) {
        DshTasks.report(
            DshTask(
                id = DshTasks.runtimeTaskId(instanceId),
                kind = DshTask.Kind.RUNTIME,
                title = name,
                stage = stage,
                action = DshTask.Action.NONE,
                state = state,
                instanceId = instanceId,
                error = error
            )
        )
    }

    private fun reportRuntimeCancelled(instanceId: String, name: String, reason: String) {
        reportRuntime(instanceId, name, DshTask.State.CANCELLED, reason)
    }

    /**
     * 调用方没给停止原因时的默认文案。
     *
     * 为什么不在参数默认值里直接写 `"用户停止"`：这个字符串会**显示在任务区那一行**上
     * （`reportRuntimeCancelled` 把它当 stage），写死在代码里就等于"英文界面下也是中文"。
     * 默认值取空串，到这里再按当前语言补 —— 这样"没给原因"与"给了空原因"是同一条路径。
     */
    private fun stopReasonDefault(): String =
        appContext?.getString(R.string.dsh_reason_user_stop) ?: "stopped by user"

    /**
     * 读取 rootfs 内 node 的 pid 并终止它（B10 修复的主路径）。
     *
     * pid 文件由 start-dsh.sh 在 `node ... &` 之后立刻写入实例目录（`dsh-node.pid`，
     * 内容 `"<pid> <port>"`）：那是 rootfs 内 node 在**宿主上的真实 pid** ——
     * proot 不伪造 getpid，所以脚本里的 `$!` 就是宿主 pid，App 可以直接 kill。
     *
     * 身份校验与 [ProcessUtil.kill] 同源：pid 会被系统复用，杀掉"已经不是 dsh"的 pid 会误伤
     * 别的进程。node 的 cmdline 里必含 dsh 的 bin.js 路径（形如 `.../@deepseek-ai/dsh/lib/bin.js`），
     * 读不到 cmdline（权限/进程已退）时不做校验，交给 kill 自己的 isAlive 判断。
     *
     * @param nodePidHint 内存里记着的 node pid；传 0 表示只认 pid 文件（启动前清理用，
     *                    那时内存里的值可能属于另一个实例）
     */
    private fun terminateNodeProcess(instanceId: String, nodePidHint: Long) {
        val pid = readNodePidFile(instanceId) ?: nodePidHint
        if (pid <= 0) return
        if (!ProcessUtil.isAlive(pid)) {
            deleteNodePidFile(instanceId, pid)
            return
        }
        val cmd = ProcessUtil.cmdline(pid)
        if (cmd != null && !looksLikeNodeProcess(cmd)) {
            // pid 已被系统复用给别的进程：放手，交给 proot 侧收尾（绝不误杀）
            // 实例级：终止的是**这个实例的** node，"跳过终止"这条线索属于它（否则实例页上只会
            // 看到"停止"却没有下文，看不出停止其实没停干净）
            DshLogBus.appendFor(instanceId, "[runtime] pid=$pid 已不属于 dsh node（cmdline 不匹配），跳过按 pid 终止")
            deleteNodePidFile(instanceId, pid)
            return
        }
        DshLogBus.appendFor(instanceId, "[runtime] 终止实例 $instanceId 的 node（pid=$pid）")
        // 归属带上 instanceId：killBlocking 内部还有一次身份校验，那里"没杀成"的日志同样属于这个实例
        ProcessUtil.killBlocking(pid, NODE_KILL_GRACE_MS, expectNode = true, logInstanceId = instanceId)
        // K03 compare-and-delete：删前再核一次文件里仍是刚处理的这个 pid（秒启场景下脚本可能已经
        // 写入了新 node 的 pid 文件，别把它删了）。
        deleteNodePidFile(instanceId, pid)
    }

    /**
     * 这个 cmdline 是不是"我们的 node"。
     * 判据取两者之一即可：dsh 的 bin.js 路径（最精确），或 rootfs 内 node 可执行文件路径。
     * 用 `contains` 而不是精确匹配，是因为 cmdline 里带的是 rootfs 内的路径，
     * 而不同阶段的布局（实例目录 / 预装目录）都能命中 `@deepseek-ai/dsh`。
     */
    private fun looksLikeNodeProcess(cmdline: String): Boolean =
        cmdline.contains("@deepseek-ai/dsh") ||
            cmdline.contains("node22/bin/node") ||
            cmdline.contains("/node ")

    /** node pid 文件（与 start-dsh.sh 的 NODE_PID_FILE 默认值一致：$INSTANCE_DIR/dsh-node.pid） */
    private fun nodePidFile(instanceId: String): File = File(DshPaths.instanceDir(instanceId), "dsh-node.pid")

    /**
     * 读 node pid 文件。与 [ProcessUtil.readPidFileState] 同一三态口径（★ SP-01）：
     * 内容 `"<pid> <port>"`，pid 解析不出（含 0 字节/半截/非数字）一律 [PidFileRead.Unreadable]。
     */
    private fun readNodePidFileState(instanceId: String): PidFileRead<Long> =
        ProcessUtil.readStateOf(nodePidFile(instanceId)) { text ->
            text.trim().substringBefore(' ').toLongOrNull()?.takeIf { it > 0 }
        }

    /** 两态视图（[PidFileRead.Unreadable] 也折成 null）。只用于"读来当提示值"的地方，不用于删除判据。 */
    private fun readNodePidFile(instanceId: String): Long? =
        (readNodePidFileState(instanceId) as? PidFileRead.Present)?.value

    /**
     * 删除 node pid 文件（K03 compare-and-delete，★ SP-01 三态版）。
     *
     * 判据与 [ProcessUtil.removePidFile] 同源：只有 [PidFileRead.Missing] 或"文件里仍是
     * [expectedPid]"才删；[PidFileRead.Unreadable]（= 脚本正在写 `dsh-node.pid` 的瞬时态）**不删**。
     * 旧口径把"读不出"当成"不存在 ⇒ 可删"，于是在 `start-dsh.sh` 写 `"$NODE_PID" > "$NODE_PID_FILE"`
     * 的截断窗口里会删掉新 node 的那份 —— 后果比 pid 文件更直接：**停止时按 pid 精确终止 node 的
     * 唯一把手没了**（B10 的整个修复前提）。
     *
     * ★ R17：**侧车 token URL 文件与此成对清理**（同一判据守卫）——
     * 该 run 的 node 已经退出/被停，其 token 已失效，留着只会让下次认领多探一次死候选；
     * 而"停后秒启"时新 run 已写过自己的两份文件 → 判据为假 → 二者都不动
     *（不会误删新 run 的侧车）。expectedPid<=0（拿不到 pid）时不删——保守方向：
     * 侧车多留一会儿无害，下次认领的探活会拒绝死 token。
     */
    private fun deleteNodePidFile(instanceId: String, expectedPid: Long) {
        ProcessUtil.compareAndDelete(
            readState = { readNodePidFileState(instanceId) },
            expectedPid = expectedPid,
            onDelete = {
                nodePidFile(instanceId).delete()
                ProcessUtil.deleteTokenUrlFile(instanceId)
            },
        )
    }

    /**
     * 本次启动到底用哪个端口（B10 第二半："端口被占别直接失败"）。
     *
     * 实例的 `port` 是上次成功启动后回写的**固定值**（自动端口也会被回写），下次启动直接复用；
     * 一旦它还被占着（上一轮没退干净的 node、或别的 App），node 起来就报
     * `EADDRINUSE` 然后整个进程退出 —— 用户只看到一句"启动失败"。
     *
     * 这里的处置是**改用自动端口**（返回 0，交给系统挑一个空闲端口）并明确写入日志。
     * 为什么不"直接报错让用户改端口"：`PORT=0` 本来就是这个项目的设计（新实例默认 0），
     * 回写机制也现成（[onProcessLine] 会把真实端口写回实例配置），所以换端口是零成本的；
     * 而让用户去设置页改端口，等于把"系统能自己解决的事"推给人。
     * 代价：使用者手工指定的固定端口在这种情况下会变成随机端口（日志与界面显示新端口）。
     *
     * 注意：探测有 TOCTOU 窗口（探完到 node bind 之间端口可能被别人抢走），所以脚本侧
     * 还有一道同样的预检 + `FAILED reason=port-in-use` 归因，两道互相独立。
     */
    private fun resolveLaunchPort(instance: DshInstance): Int {
        val wanted = instance.port
        if (wanted <= 0) return 0
        if (!Probe.isPortOpen(wanted, 300)) return wanted
        // 实例级：被换掉的是**这个实例**的端口，用户需要在自己的实例页知道"端口为什么变了"
        DshLogBus.appendFor(
            instance.id,
            "[runtime] 端口 $wanted 已被占用（可能是上一轮没退干净的 node，或其它应用），" +
                "本次改用系统分配的端口；启动后端口会回写到实例配置"
        )
        return 0
    }

    /**
     * 停止之后校验 proot 是否真的走了（B10 的"可见性"那一半）。
     *
     * **为什么要显式校验**：真机日志里"已停止"这一行是 App 自己写的乐观结论 ——
     * 停止用的信号对 proot 无效（SIGTERM 被 SIG_IGN），只能靠 SIGKILL 收尾，
     * 而 SIGKILL 之后 rootfs 里的 node 未必跟着走。只报"已停止"就会出现
     * "启动 → 已停止 → 下次启动 EADDRINUSE"这种自相矛盾的现象。
     *
     * 这里做两件事：
     * 1. 给 proot 一小段宽限时间（SIGQUIT 那条清理路径需要时间跑完）；
     * 2. 仍然活着就**明说** —— 这行日志是"停止没停干净"的唯一线索，比事后猜"端口为什么被占"便宜得多。
     *
     * @param prootPid 停止前记下的 proot pid；<=0（拿不到 pid）时跳过校验 —— 那种情况下
     *                 "孤儿认领/清理"这条兜底本来也是断的，校验没有意义。
     * @param stillHere 可选的存活判据（缺省 = [ProcessUtil.isAlive]）。R34/RE-01 之后调用方传
     *                 [Handle.isStillTheSameProotAfterStop] —— 判"还在不在"必须与下面
     *                 `stopSucceeded` 用**同一个**判据，否则同一个事实在这里被算两次、结论可以打架
     *                 （审计 RE-01 的现场正是这样：本函数说"仍存活"，20 行后却宣布"已停止"）。
     */
    private suspend fun verifyProotGone(
        instanceId: String,
        prootPid: Long,
        stillHere: (Long) -> Boolean = { ProcessUtil.isAlive(it) }
    ) {
        if (prootPid <= 0) return
        // ★ R16/fix4（BL-138）：两段式宽限。第一段（PROOT_EXIT_GRACE_MS）覆盖常见收尾；
        //   仍在则以 PROOT_EXIT_GRACE_EXTENDED_MS 为增量再等第二段 —— SIGQUIT 的
        //   kill_all_tracees 收整棵 tracee 树可能 >1s，单段 1s 会把正常收尾误报成"仍存活"。
        //   只有两段全过仍活着才告警（此时才真正值得排障者注意）。
        var alive = waitProotExit(prootPid, PROOT_EXIT_GRACE_MS, stillHere)
        if (alive) alive = waitProotExit(prootPid, PROOT_EXIT_GRACE_EXTENDED_MS, stillHere)
        if (!alive) {
            // 实例级：这是"这个实例的 proot 确实走了"的结论，实例页要能看到（否则只有"停止"没有下文）
            DshLogBus.appendFor(instanceId, "[runtime] proot 已退出（pid=$prootPid）")
            return
        }
        // 实例级：这条"停止没停干净"的警告正是排障时要找的，必须出现在该实例自己的日志里。
        // BL-138：文案更新 —— 明确这是"两段宽限（1s+4s）过后仍存活"，取消"1 秒误报"的歧义。
        DshLogBus.appendFor(
            instanceId,
            "[runtime] 警告：停止后 proot 仍存活（pid=$prootPid，两段宽限后仍未退出）；" +
                "它可能还带着 rootfs 内的进程 —— 下次启动若端口被占，实例会自动改用其它端口"
        )
    }

    /**
     * R16/fix4（BL-138）：等 [pid] 退出最多 [budgetMs] 毫秒；期间每 100ms 轮询一次。
     * @param stillHere 存活判据（缺省 = [ProcessUtil.isAlive]，见 [verifyProotGone] 的同名参数）
     * @return true = 预算耗尽时仍存活；false = 已退出
     */
    private suspend fun waitProotExit(
        pid: Long,
        budgetMs: Long,
        stillHere: (Long) -> Boolean = { ProcessUtil.isAlive(it) }
    ): Boolean {
        val deadline = System.currentTimeMillis() + budgetMs
        while (System.currentTimeMillis() < deadline && stillHere(pid)) {
            kotlinx.coroutines.delay(100)
        }
        return stillHere(pid)
    }

    /**
     * [stop] 的同步版：等 [DshRuntime] 状态真正离开 Stopping 才返回。
     *
     * **为什么需要**：stop() 里进程的终止是异步的（TERM→等 5s→KILL，最长 5s），
     * stop() 返回时旧进程**可能还没死**。两个场景会踩到：
     * 1. 删除实例：调用方紧接着 `deleteRecursively()`，旧进程若还在写 node_modules，
     *    目录删不干净（残留 300MB 且界面无任何提示）。
     * 2. 启动新实例：旧 proot/node 还没退、新 node 又起来 → 短暂双 300MB 进程 + 端口抢占。
     *
     * 本方法轮询 [_state]，直到不再处于\"本实例的 Stopping\"（即进程已退出、状态已被
     * onProcessExit / stop 协程落到 Idle 或别的新状态）。超时返回 false，调用方自行决定
     * 是否继续（至少要避免\"删目录时进程还在写\"）。
     *
     * @return true 表示已离开 Stopping；false 表示 [timeoutMs] 内仍未停完。
     *
     * ★ Round24 N-1：默认值 8_000 → 13_000。旧注释说"8s 已远大于最坏耗时"是**错的**：
     * [stop] 的收尾链最坏耗时可到 ≈12s，四段构成（常量见本文件顶部）：
     * 1) 按 pid 终止 node：TERM → 等 [NODE_KILL_GRACE_MS]（2s）→ KILL，另有身份复核/文件 IO；
     * 2) proot SIGQUIT 后等一半宽限：`terminate(5000)` 里 `quitBudget = 5000/2` = 2.5s；
     * 3) 剩余宽限交给 TERM/KILL：同上 2.5s；
     * 4) [verifyProotGone] 两段宽限：1s + 4s = 5s。
     * 合计 2 + 2.5 + 2.5 + 5 ≈ 12s（单实例 stop 的 `terminate(5000)` 口径；[failAndCleanup]
     * 那条路径同量级）。8s 落在 2)~4) 中间 ⇒ "停后秒启"的兜底分支（超时后强行启动）**是常规路径**
     * 而不是边角，会把 Stopping 覆写成 Starting 并把 SIGKILL 打到正走 SIGQUIT 的 proot 上（E4-N-1）。
     * 13_000 比最坏值留 1s 余量；多等 5s 只发生在"proot 真的顽固"的设备上，正常收尾 <3s 就返回。
     *
     * ★ BL-226：默认值改为引用 [STOP_SETTLE_BUDGET_MS]，与 `DshInstances.delete` 的等待
     * 共用同一个常量（那边原来是独立的 8_000 字面量，两处已经漂开过一次）。
     */
    suspend fun stopAndWait(reason: String, timeoutMs: Long = STOP_SETTLE_BUDGET_MS): Boolean {
        // ★ BL-036：判据用 activeInstanceId()（含 Stopping）而不是 runningInstanceId()。
        //   旧实现在 Stopping 窗口进来时走"本来就没在跑"分支 → 立即 `_state.value = State.Idle`
        //   （二次停止秒置 Idle 的另一条出口，还把删除实例的等待条件整个跳过——进程还活着就删目录）。
        //   现在：Stopping 同实例时进下面的"等它离开 Stopping"循环；start() 里对"旧实例还在 Stopping"
        //   的 stopAndWait 调用同样因此等到位（stop() 对 Stopping 已按 BL-036a no-op，不会重复发停止）。
        // ★ R36/D-1：这里**不再**有"没在跑就裸写 Idle 然后 return true"的快路径。
        //
        // 删掉的那段是锁外的读-判-写：`activeInstanceId()` 读、`if (instanceId == null)` 判、
        // 然后**不持锁**写 `_state.value = State.Idle` / `_running.value = null`。判断与两次写之间
        // 没有任何保护，谁在这 200~300ns 里落了 `State.Starting`（唯一写点 [startLocked]，
        // 并发入口只有绕开 [startMutex] 的 seccomp 重试），那个 `Starting` 就会被无条件抹成 `Idle`。
        // 同一段写还顺带抹掉带 `reason` 的 `Failed`（`Failed → Idle` 会连带丢掉失败原因）。
        //
        // ## 为什么删掉是对的（等价性，不是"看起来像"）
        // `activeInstanceId() == null` ⇒ 状态 ∈ {Idle, Failed, Exited}
        //   ⇒ [runningInstanceId]（只看 Running/Starting）也为 null
        //   ⇒ 下面这个 [stop] 必走它的 `instanceId == null` 分支，而那个分支在 `@Synchronized` 的
        //     监视器里做的**正是**同一件事（`:1567 _state.value = State.Idle` /
        //     `:1568 _running.value = null`），并且额外收掉上一轮"停止失败保留的 leftover 句柄"
        //     （Round24 N-2 —— 快路径从来没有这一步）。
        // 判决性的反面前提：`stop()` 开头对 `State.Stopping` 是早退（BL-036a no-op）。它不会在这里
        // 被误命中 —— `Stopping` 的 `activeInstanceId()` 非 null，走不到"没在跑"的语境。
        //
        // ## 返回值语义（与旧代码同值，语义略严）
        // `stop()` 返回后的轮询循环：无并发时状态已是 `Idle` ⇒ `cur !is State.Stopping` ⇒ 第一次
        // 就 `return true`，与旧快路径的 `return true` 同值、且不再有窗口。
        // 若读判据之后、`stop()` 拿到监视器之前，别人落了 `Stopping(X)`：`stop()` 早退（不会像旧代码
        // 那样把 `Stopping(X)` 抹成 `Idle`），循环看到 `cur.instanceId != instanceId` 也返回 true。
        // 旧代码此时会**clobber 掉别人的 Stopping** —— 新代码严格更安全，不是行为回退。
        //
        // ## 不许在总结里说"状态机线程安全了"
        // 本轮只封死这一个具名点。`_state` 仍有别的锁外写点。
        val instanceId = activeInstanceId()
        stop(reason)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val cur = _state.value
            if (cur !is State.Stopping || cur.instanceId != instanceId) return true
            kotlinx.coroutines.delay(50)
        }
        val cur = _state.value
        return !(cur is State.Stopping && cur.instanceId == instanceId)
    }

    /** 只在确实没有实例在启动/运行时才收掉前台服务（避免误杀新实例的保活通知） */
    private fun stopServiceIfIdle() {
        val st = _state.value
        if (st is State.Starting || st is State.Running) return
        DshRuntimeService.stopQuietly(appContext)
    }

    /** 进程意外退出/启动失败后的收尾 */
    private fun failAndCleanup(instance: DshInstance, reason: String) {
        // K05：归属校验。看门狗/超时触发这里的那一刻，用户可能已经启动了新实例（状态已是新实例的
        // Starting/Running）。那样的话，这条**旧实例的** Failed 既不能覆盖新实例的状态，也不能去动
        // 新实例的句柄/pid 文件。只有当前状态仍属于本实例时，才做"落 Failed + 收进程"这套收尾。
        // （照 onProcessExit / onProcessLine 的 Running 分支"状态写回先校验 instanceId"的既有约定办。）
        synchronized(this) {
            val st = _state.value
            if (!stateOwnedBy(st, instance.id)) {
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] stale timeout/failure for ${instance.name} ignored (state now owned by another instance)"
                )
                return
            }
            // ★ BL-037：守卫再收紧一格 —— 当前状态是**本实例的 Stopping** 时同样拒绝。
            //   Stopping 属于"用户主动停止"路径（stop 的收尾协程正在跑 TERM→KILL 链），不属于
            //   "启动超时/失败"语义；旧守卫按 instanceId 放行 Stopping，看门狗恰在停止瞬间到期就会把
            //   Stopping 覆写成"启动超时失败"（弹窗出现的时机正好卡在用户点完停止之后），而 stop 的
            //   收尾协程见 cur != Stopping 又会跳过"已停止"落 Idle，状态机两头打架。
            //   其余合法失败路径（仍在 Starting 且本实例、超时前的启动异常等）行为不变。
            if (st is State.Stopping && st.instanceId == instance.id) {
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] failAndCleanup skipped: ${instance.name} is Stopping (owned by this instance); " +
                        "a user-initiated stop is in flight, timeout/failure must not override it"
                )
                return
            }
            val h = handle
            handle = null
            val np = nodePid
            nodePid = 0
            _running.value = null
            _state.value = State.Failed(instance.id, instance.name, reason)
            scope.launch {
                // 与 stop() 同源：先按 pid 收掉 rootfs 内的 node，再收 proot。
                // 这条路径覆盖"启动超时"——超时的进程仍然是活的 node，不收掉就会占着端口，
                // 下一次启动直接 EADDRINUSE（正是 B10 的现场）。
                terminateNodeProcess(instance.id, np)
                // BL-046：与 stop() 同款 —— terminate 失败补英文诊断（启动失败收尾到底收没收干净，
                // 事后只靠 pid 文件与端口反推太贵）。控制流不变（含 h?.pid 的求值时机）。
                runCatching { h?.terminate(3000) }.onFailure { e ->
                    DshLogBus.appendFor(instance.id, "[runtime] terminate of failed proot handle failed (pid=${h?.pid ?: 0}): ${e.message}")
                }
                // K03 compare-and-delete：只删仍属于这个失败 proot 的 pid 文件（别误删秒启后新进程的）。
                ProcessUtil.removePidFile(instance.id, h?.pid ?: 0)
            }
            stopServiceIfIdle()
            // 终态上报：失败原因进任务区（否则任务行随着 Starting 一起消失，用户只看到"行没了"）
            reportRuntime(instance.id, instance.name, DshTask.State.FAILED, reason, error = reason)
        }
    }

    /** 兜底重试内部失败时的收尾（不重复打日志到"失败原因"里，失败原因由调用方给出） */
    private fun failRetry(instance: DshInstance, reason: String) {
        // ★ BL-037 同族（fix2 跟单）：seccomp 兜底重试的失败收尾与 [failAndCleanup] 同险 ——
        //   用户恰在重试的 preflight 失败前点了停止时，Stopping 会被这行覆写成 Failed，
        //   而 stop 的收尾协程见 cur != Stopping 又会跳过"已停止"落 Idle，状态机两头打架。
        //   守卫与 [failAndCleanup] 完全同款：本实例的 Stopping 一律拒绝。
        synchronized(this) {
            val st = _state.value
            if (st is State.Stopping && st.instanceId == instance.id) {
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] failRetry skipped: ${instance.name} is Stopping (owned by this instance); " +
                        "a user-initiated stop is in flight, retry failure must not override it"
                )
                return
            }
            // 守卫与写入同处一个监视器（与 [failAndCleanup] 的原子性同款）：判完到写之间
            // 不允许 stop 插进来把状态拉到 Stopping。
            setStateIfOwned(instance.id) { State.Failed(instance.id, instance.name, reason) }
        }
        stopServiceIfIdle()
        reportRuntime(instance.id, instance.name, DshTask.State.FAILED, reason, error = reason)
    }

    /**
     * 某实例的最近若干行（去掉时间戳前缀），用于**该实例**的失败归因。
     *
     * ★ 为什么读实例流而不是全局流：seccomp 误判、`EADDRINUSE` 归因、失败原因里附的"最近输出"
     *   都是在判断"这个实例为什么起不来"。全局流里混着别的实例、别的安装、底座解压的输出，
     *   拿它做判据会把别人的行当成本实例的线索（例如别的一次安装里的 `Error: ...` 触发误判），
     *   附到错误提示里的"最近输出"也会是别人的东西 —— 与实例页看到的内容对不上。
     *
     * ★ R34 / 缺陷 A：**不能读 [DshLogBus.snapshotFor] 的 StateFlow**。
     *
     * 那个 `StateFlow` 只在 flush 时发布，而 [DshLogBus] 的合并刷新间隔是 **200ms**
     * （`FLUSH_INTERVAL_MS`）。本函数的两个调用点都在**进程刚退出**的路径上：
     * [DshRuntime.onProcessExit] 在 `drainLines` 读完 + `waitFor` 返回后**立即**调
     * `tailSaysPortInUse` / `retryIfSeccompLooksGuilty`，中间没有任何 sleep ——
     * 脚本临终打的 `[start-dsh] FAILED reason=port-in-use` 与 seccomp 关键词那几行，
     * 那一刻**几乎必然还没进快照**。
     *
     * 规划 Agent 的探针实测（`SNAP_COUNT=5` vs `LIVE_COUNT=7`；`appendFor` 之后立即读快照 = 0 行，
     * 而同一时刻 `export(id)` 已有 1 行）就是这个时间差。后果：round33 修的 `tailSaysPortInUse`
     * 在最常见的失败时序下从未生效，失败对话框里的"最近输出"引用的也是旧行。
     *
     * 改用 [DshLogBus.export]：它是 `@JvmStatic`，在 `synchronized(lock)` 里**直接读那个
     * `ArrayList` 缓冲**（不经 StateFlow、不等 flush），所以"刚 append 完就能读到"。
     * 行格式与快照逐字节相同（同一份 `stamp()` 产物），只是容器不同 —— 时间戳仍以
     * `"HH:mm:ss  "`（两个空格）分隔，所以 `substringAfter("  ")` 的剥法保持不变。
     *
     * ⚠️ 这里**不调 `flushNow()`** 换新鲜度：`flush()` 会顺带做落盘 IO（`drainFileWrites`），
     *   把它拉进"进程退出回调"这条路径等于用一次磁盘写换几行日志，而且并不能让读到的行更全
     *   （`export` 读的缓冲本来就是 append 的同一份内存）。
     */
    private fun recentLogTail(instanceId: String, count: Int = 25): List<String> =
        liveInstanceLines(instanceId).takeLast(count).map { it.substringAfter("  ") }

    /**
     * 该实例**此刻**的内存日志行（同步可见，不经 flush）。
     *
     * 为什么单独抽一个函数：缺陷 A 的同族有两处（[recentLogTail] 与 [appendLastLinesHint]），
     * 两处都必须走同一个"实时读"口径 —— 否则下一次有人只改一处，另一半又退回陈旧快照。
     *
     * 空串语义（[DshLogBus.export] 对"没有该实例"返回 `""`）在这里折成空列表：
     * `"".split('\n')` 是 `[""]`，直接用会凭空多出一行空行，污染"最近输出"文案与关键词判据。
     */
    private fun liveInstanceLines(instanceId: String): List<String> {
        val text = DshLogBus.export(instanceId)
        if (text.isEmpty()) return emptyList()
        return text.split('\n')
    }

    /**
     * 就绪前早期退出时，必要时安排一次 `PROOT_NO_SECCOMP=1` 的兜底重试。
     * @return true 表示已安排重试（此时**不要**落 Failed，状态维持在 Starting，界面不会闪一下失败）
     */
    private fun retryIfSeccompLooksGuilty(instance: DshInstance, code: Int): Boolean {
        val ctx = appContext ?: return false
        if (seccompFallbackUsed.contains(instance.id)) return false
        // 判据只看**本实例**的输出（见 [recentLogTail] 的说明），避免被别的实例的行带偏
        if (!looksLikeSeccompTrouble(code, recentLogTail(instance.id))) return false
        seccompFallbackUsed.add(instance.id)
        DshLogBus.appendFor(
            instance.id,
            "[runtime] ${instance.name} 在就绪前退出（code=$code），疑似 proot 与内核 seccomp/ptrace 不兼容；" +
                "自动带 PROOT_NO_SECCOMP=1 重试一次"
        )
        scope.launch {
            // ★ Round24 A1b（E1-01 / E2-3）：这条重试**绕过 startMutex**，而 onProcessExit 清的是
            //   **全局** handle —— 从"决定重试"到"真的进 beginStart"之间（调度延迟 + 日志 IO），
            //   用户完全可能已经启动了另一个实例（甚至同实例的新一次 run）。不复核的话，这次迟到
            //   的重试会带着 noSeccomp 把新 run 的句柄/状态整个覆盖掉（E1-01 🔴）。
            //   判据：我还拥有通道，且状态仍是我这次生命周期留下的 Starting。
            //   ⚠️ 不能改成走 start()：start() 不接 noSeccomp 参数，`PROOT_NO_SECCOMP=1` 会丢，
            //   重试等于没重试（E2-3）。
            val stillMine = synchronized(this@DshRuntime) {
                ownerOf(_state.value) == instance.id && _state.value is State.Starting
            }
            if (!stillMine) {
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] seccomp retry skipped: another run took over (owner/state changed)"
                )
                return@launch
            }
            runCatching { beginStart(ctx, instance, noSeccomp = true) }
                .onFailure {
                    DshLogBus.appendFor(instance.id, "[runtime] seccomp 兜底重试失败：${it.message}")
                }
        }
        return true
    }

    private fun onProcessLine(
        instance: DshInstance,
        gen: Long,
        line: String,
        expectedPort: Int
    ) {
        // 实例级：这是**该实例的进程**自己打印的 stdout/stderr（dsh 的 web 输出、start-dsh.sh 的
        // 就绪/失败标记）。"从开始到停止只显示这个实例发出的日志"要的就是这些行 —— 它们同时进
        // 全局流，所以排障时的"时间线全貌"不会丢（见 DshLogBus.appendFor 的说明）。
        DshLogBus.appendFor(instance.id, line)
        // ★ BL-038：世代校验放在任何"动 nodePid / 写状态 / 回写端口"之前。停后秒启时，旧 run 的
        //   迟到输出（SIGQUIT 收尾打印、node 退出瞬间的尾部几行）会在新 run 已接管现场后才到；
        //   不拦它就会用旧 run 的 node pid / URL / 端口污染**新** run 的状态。
        //   stale 行仍进实例日志（它就是该实例进程的真实输出，排障要看），但不再参与任何状态变更。
        //   token 脱敏照旧：不管这行来自哪一代，token 不允许泄漏进日志。
        // ★ BL-109（R15）：三级解析 —— ①dsh 自己打的带 token URL；②脚本 READY url=；
        //   ③脚本 READY port=<n>（兜底：端口可达但 20s 无 token URL 时脚本报的就绪标记，
        //   以裸 URL 走既有 cookie 路径 —— 应用内 WebView 有持久 cookie，与 loadBestUrl
        //   的无 token 分支同形态）。前两级拿不到 URL 时，用第③级合成 http://127.0.0.1:<port>/。
        // ★ N3（round32）：三级候选**逐个过 host 门**，被拒就降级到下一级。
        //   为什么是"降级"而不是"整体当没有 URL"：
        //   ③级是本地合成的 `http://127.0.0.1:<port>/`，天然通过 —— 若①②被伪造行占据、
        //   而同一行又带 `READY port=`，降级能让正常路径继续；没有③级时结果为 null，
        //   与"这行没有 URL"完全同义，不会把坏值漏下去。
        //   为什么不整行丢弃：这行仍要进实例日志（排障要看真实输出），只是不参与状态变更。
        // ★ R34：候选门补上**端口维度**（`webUiUrlAllowed(url, expectedPort)`）。round32 的 N3
        //   只挡了 host，认领路径（[adoptionCandidateAllowed]）却是"端口 + host"双判据 ——
        //   同一份 `state.url` 两套口径。漏网的正是"回环但端口不对"：
        //   `http://127.0.0.1:40404/?token=x` 在实例端口 3080 时被采信，而 proot 没有网络隔离，
        //   rootfs 内进程能监听 40404 ⇒ WebView 加载攻击者页面（同源，cookie 可被同源带走）。
        //   端口基准是 [launchPort]（本次真正让脚本绑定的值），**不是** `instance.port` ——
        //   配置端口被占时前者是 0、后者是旧值，用后者会把真实 URL 全判死。见
        //   [webUiUrlAllowed] 的 KDoc。
        // ★ R49/H-1（审计 S-04）：`expectedPort <= 0`（= 默认配置：新实例端口是 0，或配置端口被占
        //   后避让为 0）时端口这一维原来是**整维弃权**的，于是绝大多数用户实际只有 host + scheme
        //   两道门。现在补一个可信（至少是"脚本自述 + 端口真的在监听"的）基准。
        //
        //   两个来源，优先级从高到低：
        //   ① 固定端口档的 [launchBaselinePort]（= 形参 `expectedPort`，即宿主 `resolveLaunchPort`
        //      的预检结果）—— 由宿主自己选、由预检唯一决定，**任何回读值都不许覆盖它**；
        //   ② 本行自己带的 `READY port=<n>`（且回环 connect 成功）；
        //   ③ 之前那行记下的 [verifiedScriptPort]。
        //
        //   为什么要把②单独算一遍（而不是只靠③）：脚本的 `READY url=` 与 `READY port=` 是**相邻
        //   两行**（先 port 后 url），只靠③的话第一行 url 用不上自己的 port；而脚本在"端口通了但
        //   20s 没等到 token URL"的退化就绪路径上**只打 port 不打 url**（`start-dsh.sh` 的
        //   PORT_OPEN_SINCE 分支），那种情况下这一行必须是自带基准，否则整维又弃权。
        //   把②做成"本行局部"而不是直接写字段，是为了让**旧 run 的迟到输出改不了新 run 的锚点**：
        //   字段写入严格排在下面的世代校验之后（见那里的注释）。
        //
        //   ⚠️ 下面这行**故意**复用 `expectedPort` 这个名字做局部遮蔽：紧邻的门
        //   `webUiUrlAllowed(it, expectedPort)` 是本仓既有的回归锚（`R34PortGateTest` 按源码文本
        //   钉住"调用点必须走双参版"），改名会让那条锚失效，而它守的是一个真缺陷。
        val launchBaselinePort = expectedPort
        // 探测放在这里（世代校验之前）是有意的：它只读网络状态、不改任何字段 ——
        // 与上方 `registerSecret` 的同类处置一致。固定端口档不探（用不上，省 10ms/行）。
        val scriptPortThisLine = UrlScanner.findMarkerPort(line)
            ?.takeIf { launchBaselinePort <= 0 && Probe.isPortOpen(it) }
        val expectedPort = when {
            launchBaselinePort > 0 -> launchBaselinePort
            scriptPortThisLine != null -> scriptPortThisLine
            else -> verifiedScriptPort
        }
        val candidates = listOfNotNull(
            UrlScanner.findAuthenticatedUrl(line),
            UrlScanner.findMarkerUrl(line),
            UrlScanner.findMarkerPort(line)?.let { "http://127.0.0.1:$it/" }
        )
        // 端口基准仍不可知时（自动端口档、脚本的 READY 行还没到）退一步：要求候选的端口**真的在
        // 监听**（[autoPortCandidateIsLive]）。这一条与到达顺序无关，正好补上"伪造行比真 READY
        // 行先到"的那个窗口 —— 不这样做的话，先到的那行会以"端口不可知"为由被采信，端口维度
        // 等于没补。代价见 [verifiedScriptPort] 的 KDoc（挡得住"顺手写一行"，挡不住已能在
        // rootfs 内 bind 的代码）。
        val url = candidates.firstOrNull {
            webUiUrlAllowed(it, expectedPort) && (expectedPort > 0 || autoPortCandidateIsLive(it))
        }
        if (url == null && candidates.isNotEmpty() && rejectedUrlNoted.getAndSet(gen) != gen) {
            // 每代只记一次：攻击者刷行不应放大日志面。只记"有几个候选被拒"，**不打印主机名**
            // （打印主机名等于把伪造内容抄进日志，是二次污染）。
            rejectedUrlNoted.set(gen)
            DshLogBus.appendFor(
                instance.id,
                "[runtime] output contained ${candidates.size} candidate URL(s) rejected by the " +
                    "loopback/scheme/port gate (gen=$gen, expectedPort=$expectedPort); none written to state"
            )
        }
        // 先注册 token（若有）再判世代：旧 run 首次出现的 token 同样要脱敏
        url?.let { UrlScanner.tokenOf(it)?.let { t -> DshLogBus.registerSecret(t) } }
        if (gen != runGen) {
            if (staleGenNoted.getAndSet(gen) != gen) {
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] output from a stale run (gen=$gen, current=$runGen) logged only; " +
                        "node pid / state left untouched"
                )
            }
            return
        }
        // 脚本在 `node ... &` 之后立刻打印它，并在实例目录写下同一对值（见 start-dsh.sh）。
        // 记进内存是给"pid 文件被脚本收尾删掉、但进程还没死透"这种边角情况兜底的。
        NODE_PID_LINE.find(line)?.let { m ->
            m.groupValues[1].toLongOrNull()?.takeIf { it > 0 }?.let { nodePid = it }
        }
        // ★ R49/H-1（审计 S-04）：把本行探活过的脚本端口**持久化**成后续行的基准。
        //
        // 为什么放在**世代校验之后**：旧 run 的迟到输出不许改新 run 的锚点 —— 与 `nodePid` /
        // `_state` 完全同一条纪律。（探测本身在门之前做，但它只读不写，见那里的注释。）
        // 只写 `scriptPortThisLine`（已经过 `launchBaselinePort <= 0` + `Probe.isPortOpen` 两道关），
        // **不**在这里重新解析或重新探测 —— 一行只问一次网络。
        if (scriptPortThisLine != null && verifiedScriptPort != scriptPortThisLine) {
            verifiedScriptPort = scriptPortThisLine
            DshLogBus.appendFor(
                instance.id,
                "[runtime] script-reported port $scriptPortThisLine adopted as the port baseline " +
                    "for later lines (auto-port run; loopback connect to it succeeded)"
            )
        }
        // 1) dsh 自己打印的带 token URL（形如 dsh web: http://127.0.0.1:3080/?token=XXX）
        // 2) start-dsh.sh 的就绪标记（形如 [start-dsh] READY url=http://...）
        url ?: return

        val cur = _state.value
        if (cur !is State.Starting || cur.instanceId != instance.id) {
            // 已经 Running（dsh 重复打印 URL）时只刷新 url。
            // ★ 但必须确认"现在 Running 的仍是本实例"——否则被停掉的旧实例（终止是异步的，最长 5s）
            // 在退出前把 URL 打出来，就会把新实例的 url/port 覆盖成旧实例的，WebView 于是连到已经
            // 关掉的端口上。第三轮已把"状态跃迁先校验 instanceId"定成约定，这一处当时漏了。
            // ★ R35/RE-02：上面那句 `cur` 是**锁外快照**，只配用来决定"走不走这条分支"，
            //   绝不能拿它去判"现在还是不是 Running"、更不能拿它当写回的基础值。
            //   旧实现在这里 `_state.value = cur.copy(...)`：只要 stop()（@Synchronized，锁内置
            //   State.Stopping，见 :1573）插在"读 cur"与"写 state"之间，就会把 Stopping 覆盖回
            //   Running，`_running` 也被重新写活 ⇒ 两套 flow 互相矛盾，随后进程真退出时
            //   onProcessExit 又把它当"意外退出"上报。修法与紧邻的 A5 段（Round24）同一口径：
            //   **同一临界区 + 锁内重读 + 判定抽成纯函数 + 副作用留锁外**。
            val incomingPort = UrlScanner.portOf(url)
            val refresh = synchronized(this) {
                // 锁内重读 _state.value —— 不用上面的 cur（那是旧值，判了也白判）。
                // 返回 null（已是 Stopping / 别的实例 / 非 Running）= 一个字都不许动。
                val plan = planRunningRefresh(_state.value, instance.id, url, incomingPort)
                    ?: return@synchronized null
                // 锁内只做"配对写"，与 startLocked/stop 同一把对象监视器。
                _state.value = plan.state
                _running.value = plan.running
                plan
            } ?: return
            // ↓ 以下是**锁外**副作用（与 A5 段同样的理由：别把文件 IO 拖进 stop 的等待里）。
            //   ★ BL-136（R16/fix4）：无 token 的合成 URL 不许覆盖带 token 的 url —— 该判定
            //     已在 planRunningRefresh 内按**锁内重读的** current.url 做完；这里只看结果。
            //   ★ BL-135/R17：persistUrl 非 null ⇔ `tokenOf(url) != null && current.url != url`
            //     （逐字保留原条件，判定只做一遍）。
            val persistUrl = refresh.persistUrl ?: return
            // BL-135：重复打印/迟到的带 token URL 是 pid 文件里 url 字段的刷新机会
            //（首次写入若发生在③级裸 URL 行，writePidFile 会把 url 记为 null；
            // 此处把它补成带 token 的最终值）。
            handle?.pid?.takeIf { it > 0 }
                ?.let { ProcessUtil.writePidFile(instance.id, it, refresh.state.port, persistUrl) }
            // R17：侧车文件同刷（不依赖 pid 解析成功，见 onProcessLine 就绪段的注释）
            ProcessUtil.writeTokenUrlFile(instance.id, persistUrl)
            return
        }
        val port = UrlScanner.portOf(url) ?: instance.port
        // ★ Round24 A5（E2 实测：锁外读-判-写可被 stop() 插进来，把 Stopping 覆盖回 Running）：
        //   "判定 + 写状态"必须在同一个临界区（与 startLocked/stop 同一把对象监视器），且
        //   **锁内重读**状态 —— 不能闭包捕获上面锁外读到的 cur（那是旧值，判了也白判）。
        //   判据保持"仍是本实例的 Starting"：这是整段唯一想做的迁移（就绪）。
        //   锁内只做状态与 _running 的配对写；下面所有副作用（pid 文件、token 侧车、端口回写、
        //   日志、任务上报）全部留在锁外 —— E2 的实测前提之一，避免把 IO 拖进 stop 的等待里。
        val becameRunning = synchronized(this) {
            val cur = _state.value
            if (cur is State.Starting && cur.instanceId == instance.id) {
                _state.value = State.Running(instance.id, instance.name, url, port)
                _running.value = Running(instance.id, port, url)
                true
            } else {
                // 已是**本实例的** Running（另一条路径刚把同一迁移做完了）：迁移本身不再需要，
                // 但下面的副作用（token URL 落 pid 文件/侧车）仍是幂等且必须做的 —— 吞掉它们会
                // 丢掉"App 被杀后认领孤儿还能拿到 token"的唯一来源。除此之外（Stopping/Failed/
                // 别的实例）一律拒绝，连副作用也不做。
                cur is State.Running && cur.instanceId == instance.id
            }
        }
        if (!becameRunning) {
            // 锁外读到的 Starting 已被别人改写（典型：用户刚点了停止 → Stopping）。
            // 这条 URL 仍是该实例进程的真实输出（上面已进实例日志），但不再参与状态变更。
            DshLogBus.appendFor(
                instance.id,
                "[runtime] ready marker ignored: state changed before transition " +
                    "(now ${_state.value::class.simpleName}); not writing Running"
            )
            return
        }
        // ★ BL-135：把**就绪时的带 token URL** 连同 pid 一起落进 pid 文件 —— 它是"App 被杀后
        //   认领孤儿还能拿到 token"的唯一来源（token 进程级、日志已脱敏、dsh 自身不落盘）。
        //   仅当次解析出的 url 带 token 时才存（writePidFile 内部再校验一次；②级 READY url=
        //   与①级 dsh web: 都带 token，③级合成裸 URL 不带 → 不会把裸 URL 存进去）。
        handle?.pid?.takeIf { it > 0 }?.let { ProcessUtil.writePidFile(instance.id, it, port, url) }
        // ★ R17（H1/H2/A1）：侧车文件**不依赖 pid 解析成功**（真机 pid 曾长期拿不到 -1，
        //   那样 pid 文件的 url 字段整条写入路径都不执行）；带 token 才写、同源同值。
        if (UrlScanner.tokenOf(url) != null) {
            ProcessUtil.writeTokenUrlFile(instance.id, url)
        }
        // K04：只有当实例本来就是"自动端口"（port<=0）时，才把实际端口回写进配置。
        // 旧实现无条件回写，会把用户在设置里**手工固定**的端口在"端口被占→自动避让"后永久覆盖掉。
        // 用户固定过端口（instance.port>0）就尊重它，不改他的配置（见 [shouldPersistPort]）。
        if (shouldPersistPort(instance.port, port)) {
            DshInstances.updateConfig(instance.id, port = port)
        }
        // 实例级：就绪是本实例生命周期里最该被看见的一行（"什么时候开始能用"），
        // 端口也是它自己的
        DshLogBus.appendFor(instance.id, "[runtime] ${instance.name} 就绪：端口 $port")
        // 终态上报：任务区那条"启动中"到这里就该有个结局（成功）；不报的话它只是**消失**，
        // 用户看不出"起来了"还是"没起来"。
        reportRuntime(
            instance.id, instance.name, DshTask.State.DONE,
            // 阶段文案跟着界面语言（任务行会显示它）
            appContext?.getString(R.string.dsh_task_port, port) ?: "port $port"
        )
    }

    private fun onProcessExit(instance: DshInstance, gen: Long, code: Int, exitedProotPid: Long) {
        // ★ BL-038 世代校验：这个回调属于哪一次 run 的进程？启动闭包在 fork 那一刻捕获了 gen。
        //   停后秒启时旧 run 的退出（及其 137 之类的退出码）会迟到到新 run 已接管现场之后，
        //   绝不能让它清掉新 run 的 handle/nodePid（proot 会变停不掉的半孤儿）、或烧掉新 run 的
        //   seccomp 兜底机会 —— 所以把它并入下面的"无副作用清理"分支统一处理。
        //
        // ★ 归属校验（第五轮修复）：退出回调是异步的。用户"停 A 起 B"时，A 的退出回调完全可能
        // 在 B 已经 Starting/Running 之后才到；旧实现无条件 `handle = null` / `_running = null`，
        // 并把状态写成 Exited(A)，于是 B 的进程句柄被抹掉（[stop] 再也拿不到句柄，只能删 pid 文件，
        // B 的 proot 变成谁也停不掉的孤儿），界面也显示成"A 退出了"。
        // 现在：只有"当前仍属本实例且世代未过期"才允许动状态与句柄，否则只做无副作用的清理。
        //
        // ★ R36/D-2：下面这两个锁外读（`staleGen` / `earlyCur`）只配用来**尽早分流** ——
        //   绝大多数迟到回调都被 `staleGen` 挡在这条无副作用路径上，为一个已经确定的结果去抢
        //   监视器不值当。它们**不再是判据**：真正决定"动不动全局句柄"的判决与三次赋值在下面的
        //   `synchronized(this)` 里锁内重读（见 [planExitSettlement] 的 KDoc 讲后果链）。
        val staleGen = gen != runGen
        val earlyCur = _state.value
        if (staleGen || ownerOf(earlyCur) != instance.id) {
            // ★ BL-038：迟到的旧 run 回调走到这里，说明新 run 已经接管（gen 已递增）；此时
            //   `handle`/`nodePid`/`_state` 都归新 run，一个都不许碰。只做 compare-and-delete 的
            //   pid 文件清理（文件里若已是新进程的 pid 则不动，见 [ProcessUtil.removePidFile]）。
            if (staleGen) {
                // 实例级：说明的是"该实例的旧进程退出了"——实例页应能看到这个收尾事实
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] stale run exit (gen=$gen, current=$runGen, code=$code) ignored: " +
                        "handle / node pid / state belong to the current run; only pid file cleanup"
                )
            } else {
                // 实例级：说的仍是"A 的进程退出了"，A 的实例页应该看到自己的进程结束了；
                // 括号里那半句（状态已被别人接管）是跨实例竞态的线索，但主体事实属于 A。
                DshLogBus.appendFor(
                    instance.id,
                    "[runtime] ${instance.name} 的进程已退出（code=$code），" +
                        "但当前状态不属于它（现状：${earlyCur::class.simpleName}），仅清理 pid 文件"
                )
            }
            // K03 compare-and-delete：只有当 pid 文件仍记着**这个已退出的** proot 时才删；
            // 若 B（或本实例的新 run）已经把自己的 pid 写进了就别删。
            ProcessUtil.removePidFile(instance.id, exitedProotPid)
            return
        }

        // ★ R36/D-2：判决与三次赋值必须**同一个临界区**，且判据锁内**重读**。
        //
        // 为什么锁内重读而不是用上面那个 `earlyCur`：`earlyCur` 是锁外快照。从读它到下面写
        // `handle = null` 之间（实测自然窗口 ~186ns，但窗口宽度不是判据），`startLocked` 完全
        // 可能已经落了新的 `Starting` + 新 `handle` + `++runGen`。那时 `handle` / `nodePid` /
        // `_state` 全归新 run —— 无条件清空会让 `stop()` 拿不到 proot pid，于是它
        // `gone = true` ⇒ `stopSucceeded = true` ⇒ **落 Idle 并宣布"已停止"，而 proot 还活着**，
        // 连 `stop-incomplete evidence` 那行诊断都打不出来。
        //
        // 锁内纪律（别往里加东西）：一次 `_state.value` 读 + 一次 `runGen` 读 + 一次
        // `stopRequestedFor` 读 + 一次 `nodePid` 读 + 三个赋值，**仅此而已**。
        // 文件 IO（removePidFile / deleteNodePidFile / writePidFile）、DshLogBus.appendFor、
        // reportRuntime、recentLogTail、scope.launch、retryIfSeccompLooksGuilty —— 全部锁外。
        // [setStateIfOwned] 不在锁内调（它在下游分支里，自己再 `synchronized` 一次；monitor 可重入
        // 所以不会死锁，但把那两个分支整体拖进监视器没有必要）。
        val settle = synchronized(this) {
            val plan = planExitSettlement(
                current = _state.value,
                instanceId = instance.id,
                stopRequestedFor = stopRequestedFor,
                nodePid = nodePid,
                runGen = runGen,
                gen = gen,
            )
            if (plan != null) {
                handle = null
                // 进程已经退出：内存里的 node pid 作废（避免它被系统复用后误杀，见 ProcessUtil.kill 的身份校验）
                nodePid = 0
                _running.value = null
            }
            plan
        }
        if (settle == null) {
            // 锁外快照还属于本实例，但锁内重读发现已经易主（典型：这一瞬间 startLocked 落了新的
            // Starting + 新 handle + ++runGen）。此时 handle / nodePid / _state 全归新 run，
            // **一个都不许碰** —— 与上面 staleGen 早退分支同款的"无副作用清理"。
            // 这行只应在真机竞态里出现；它频繁出现就说明窗口仍在。
            DshLogBus.appendFor(
                instance.id,
                "[runtime] exit settlement skipped (code=$code): another run took over between the " +
                    "outer snapshot and the lock; handle / node pid / state left untouched"
            )
            ProcessUtil.removePidFile(instance.id, exitedProotPid)
            return
        }
        // ↓ 以下全部锁外。分支判据一律用 settle.state（**锁内重读值**），不用 earlyCur ——
        //   尤其 `cur is State.Starting` 那条会走到 retryIfSeccompLooksGuilty：拿旧快照判"是 Starting"
        //   而实际已是 Stopping 的话，会把一次用户主动停止当成"启动失败"再多起一次进程。
        val wasStopRequested = settle.wasStopRequested
        val exitedNodePid = settle.exitedNodePid
        val cur = settle.state
        // K03 compare-and-delete：删 pid / node pid 文件前核对仍是这个退出的进程写的，别误删秒启后新进程的。
        ProcessUtil.removePidFile(instance.id, exitedProotPid)
        deleteNodePidFile(instance.id, exitedNodePid)

        if (wasStopRequested) {
            // 主动停止导致的退出（SIGTERM→143 等）：这是预期内的，落到 Idle，不要报成崩溃。
            stopRequestedFor = null
            setStateIfOwned(instance.id) { State.Idle }
            // 实例级：退出码是**这个实例的**收尾事实
            DshLogBus.appendFor(instance.id, "[runtime] ${instance.name} 已停止（code=$code）")
            // ★ 这里**不再上报一次终态**：这次退出的起因是 [stop]，CANCELLED 已经由它在用户点下
            //   "停止"的那一刻报过了。再报一条"已停止"只会让任务区为同一次操作出现两行。
        } else if (cur is State.Failed) {
            // 失败后的收尾（例如启动超时已经把进程收掉）：保留失败状态与原因，别让"超时"被改写成"进程退出"
            DshLogBus.appendFor(instance.id, "[runtime] ${instance.name} 的失败进程已退出（code=$code），保留失败原因")
            // 终态同理已在 [failAndCleanup] 报过（FAILED），这里不重复。
        } else if (cur is State.Exited) {
            DshLogBus.appendFor(instance.id, "[runtime] ${instance.name} 的进程已退出（code=$code）")
        } else if (cur is State.Starting) {
            // 还没就绪就退了：先看是不是 proot/seccomp 不兼容，是的话自动兜底重试一次；
            // 否则把最后几行日志作为线索抛给界面。
            // ★ 端口被占（B10 的第二半）：脚本会打印 `FAILED reason=port-in-use`，node 也会打
            //   `Error: listen EADDRINUSE`。这种失败**不是** seccomp 问题，也不该只说一句
            //   "退出码 1"：必须让用户看到"端口被占"以及"下次会自动换端口"。
            //   （正常情况下脚本的预检已经把端口换掉了；能走到这里说明预检之后端口又被抢走 ——
            //   例如另一个 dsh 实例 / 别的应用在同一瞬间 bind 了同一个端口。）
            // ★ 只看本实例的输出：拿全局流判定会把别的实例/别的安装里的 EADDRINUSE 当成本实例的
            //   端口冲突（那会让一次无关的失败被归错因，重试也换不到端口）。
            // ★ R33：判据从「尾巴里出现 EADDRINUSE」换成「脚本自己打了 reason=port-in-use」。
            //   裸关键词匹配会被**任何**含该词的输出命中（依赖警告、用户贴的错误、上次运行的残留），
            //   把无关失败归错因。脚本的判定（grep 这次 node 的完整 LOGFILE）精确得多，
            //   且与"node 真的退出"这个事件绑定。见 [tailSaysPortInUse]。
            val portInUse = tailSaysPortInUse(recentLogTail(instance.id))
            if (portInUse) {
                // 文案不放进 strings.xml（本轮改动范围只允许三个文件）：直接给一句可操作的中文。
                // 文案跟着界面语言走（这条会显示在启动失败对话框里）。
                // 拿不到 Context 时回落到英文短句 —— 这是个不该发生的分支，但不能让它变成空字符串。
                val reason = appContext?.getString(R.string.dsh_start_port_in_use)
                    ?: "Port in use (EADDRINUSE). The next start will pick a free port automatically."
                setStateIfOwned(instance.id) { State.Failed(instance.id, instance.name, reason) }
                DshLogBus.appendFor(instance.id, "[runtime] 启动失败：$reason")
                reportRuntime(instance.id, instance.name, DshTask.State.FAILED, reason, error = reason)
            } else if (!retryIfSeccompLooksGuilty(instance, code)) {
                val reason = appendLastLinesHint(
                    instance.id,
                    appContext?.getString(R.string.dsh_reason_exited_early, code)
                        ?: "进程提前退出（code=$code）"
                )
                setStateIfOwned(instance.id) { State.Failed(instance.id, instance.name, reason) }
                DshLogBus.appendFor(instance.id, "[runtime] 启动失败：$reason")
                reportRuntime(instance.id, instance.name, DshTask.State.FAILED, reason, error = reason)
            }
            // ★ 走了 retryIfSeccompLooksGuilty 那条（返回 true）时**故意不报终态**：
            //   状态仍留在 Starting，兜底重试马上会再起一次 —— 此刻报"失败"是假失败，
            //   用户会看到一条根本不成立的"启动失败"，而下一次重试可能就成功了。
        } else {
            // 就绪后正常/异常结束（例如 agent 自己退出）
            DshLogBus.appendFor(instance.id, "[runtime] 进程退出，code=$code")
            setStateIfOwned(instance.id) { State.Exited(instance.id, instance.name, code) }
            // 终态上报：进程结束也是一件"有结局的事"，任务区要能说清它结束了（而不是行凭空消失）
            reportRuntime(
                instance.id, instance.name, DshTask.State.DONE,
                appContext?.getString(R.string.dsh_runtime_exited, code) ?: "进程已退出（code=$code）"
            )
        }
        stopServiceIfIdle()
    }

    /**
     * 把"最近几行输出"拼进失败原因。
     * ★ 取的是**该实例**的末尾几行（与实例页看到的一致）—— 用全局流末尾会出现"错误提示里引用了
     *   别的实例的输出"这种没法对照的怪现象。
     *
     * ★ R34 / 缺陷 A（同族第二处）：原来读 [DshLogBus.snapshotFor] 的 StateFlow，而它只在
     *   ~200ms 一次的合并 flush 时发布 —— 本函数的唯一调用点是 [onProcessExit] 的
     *   "启动失败"分支，恰好在进程刚退出、脚本临终那几行刚 append 完的瞬间。于是显示给用户的
     *   "最近输出"是**上一批**行，甚至可能是空的（`tail.isBlank()` ⇒ 干脆不附）。
     *   改走 [liveInstanceLines]（`DshLogBus.export`，锁内直读缓冲，同步可见），
     *   口径与 [recentLogTail] 一致。
     */
    private fun appendLastLinesHint(instanceId: String, base: String): String {
        val tail = liveInstanceLines(instanceId).takeLast(3)
            .joinToString(" / ") { it.substringAfter("  ") }
            .take(240)
        if (tail.isBlank()) return base
        // ★ R33/B1：连接语原来硬编码成 `"$base；最近输出：$tail"` —— 英文/繁体界面下会混进中文
        //   （`The dsh process exited...；最近输出：...`）。改走资源，三语齐全。
        //
        //   取词用 DshUiText.getString（而不是 appContext.getString）：后者在本类里是
        //   Application Context，只跟随**系统**语言，不跟随用户在启动器设置里选的语言。
        //   DshUiText 走 LocaleUtils.setLanguage 那条链，与界面其它文案同一口径。
        return DshUiText.getString(
            R.string.dsh_reason_with_recent_output,
            "$base ($tail)",      // 取不到资源时的兜底：退回英文形态，不混中文
            base,
            tail
        )
    }

    /**
     * 清空日志。
     * @param instanceId null（默认，行为与改造前一致）= 清全局流；给 id = 只清该实例的流
     *                   （实例详情页的"清空"按钮要的是这个：清掉别的实例或 App 级事件都不是它的语义）
     */
    fun clearLogs(instanceId: String? = null) {
        if (instanceId == null) DshLogBus.clear() else DshLogBus.clearFor(instanceId)
    }

    /**
     * 状态复位（界面确认过失败信息后调用）。
     *
     * ★ Round24 A6：加锁 + 只从终态复位。
     * - 旧实现是**无锁**的两次独立读（`!is Running && !is Starting` 各读一次 `_state.value`）：
     *   读到"非 Starting"之后、写 Idle 之前，并发的 startLocked 可能已经落了新的 Starting
     *   ⇒ 这次复位会把**刚起来的那个实例**抹成 Idle（F13(a)），界面显示"没在跑"而进程是真活的。
     * - 判据改成**显式白名单** Failed/Exited → Idle：只有"有明确终态结论、用户已看过"的状态才可
     *   复位。Stopping 不许复位（进程还在收尾，抹成 Idle 会让 stop 的收尾协程见 cur != Stopping
     *   而跳过"已停止"落点）；Idle 本身是幂等 no-op。
     * - 不复用 [setStateIfOwned]：它是"同归属任意→任意"的通行证（E4-N-7），用它等于把整张
     *   迁移约束绕过去；这里要的恰好是"只允许一条边"。
     * 三个调用点（DshLauncher 有归属守卫 / DshInstancesUI 无守卫 / Exited 后无条件）语义都不变：
     * 它们在 Running/Starting/Stopping 时本来就不该复位，现在只是从"靠调用方自觉"变成"结构拒绝"。
     */
    @Synchronized
    fun resetState() {
        val cur = _state.value
        if (cur is State.Failed || cur is State.Exited) {
            _state.value = State.Idle
            _running.value = null
        }
    }

    /**
     * node 堆上限：按设备总内存给一个保守值，避免被 Android 的 lowmemorykiller 直接干掉。
     * 放 NODE_OPTIONS 里（`--expose-internals` 不允许放这里，但 `--max-old-space-size` 可以）。
     */
    private fun nodeHeapMb(context: Context): Int = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val totalMb = (info.totalMem / (1024 * 1024)).toInt()
        (totalMb / 8).coerceIn(384, 2048)
    }.getOrDefault(768)
}

// --- 纯逻辑助手（抽出来便于单测；无状态、无 Android 依赖） ----------------------

/**
 * K05：某个状态归属于哪个实例（Idle = 无归属）。
 * 用于"迟到的回调/看门狗不许改别人的状态"的判定（见 [DshRuntime] 的 setStateIfOwned / failAndCleanup）。
 */
fun ownerOfState(state: DshRuntime.State): String? = when (state) {
    DshRuntime.State.Idle -> null
    is DshRuntime.State.Starting -> state.instanceId
    is DshRuntime.State.Running -> state.instanceId
    is DshRuntime.State.Stopping -> state.instanceId
    is DshRuntime.State.Failed -> state.instanceId
    is DshRuntime.State.Exited -> state.instanceId
}

/** K05：当前状态是否仍属于 [instanceId]（只有属于时才允许把它写成 Failed，避免覆盖已启动的新实例）。 */
fun stateOwnedBy(state: DshRuntime.State, instanceId: String): Boolean =
    ownerOfState(state) == instanceId

/**
 * ★ Round24 A1a：`startLocked` 的"复用现有 run"判据（纯函数，便于 JVM 单测）。
 *
 * 三元组：状态属于本实例 ∧ 状态是 `Starting`/`Running` ∧ 有**活**句柄。
 *
 * @param handleAlive 句柄是否活着。`null` = 根本没有句柄。两者都判 false，但语义分开表达，
 *   测试也分两条钉（"handle 已死" 与 "handle 为 null" 是两种不同的现场）。
 *   注意：对认领来的 [DshRuntime] 内部 `PidHandle`，调用方传的是 **活且身份匹配**
 *   （[DshRuntime] 内部的 `Handle.isAliveAndOwned`，见 N-3），不只是"/proc 里有个 pid"。
 *
 * 为什么必须是它（H1）：旧判据只有"状态同 id"，而 seccomp 重试恰在 `onProcessExit` 已清 handle
 * 之后调进来，状态仍是 `Starting(A)` ⇒ 旧判据直接"复用" ⇒ 新 proot 从未 fork ⇒ 界面空转 180 秒。
 *
 * 为什么 `Stopping` 不算（哪怕有活句柄）：停止中的进程马上就没了，复用等于把"正在拆的房子"当成
 * "可以住的房子"；`Failed`/`Exited` 同理（归属还在，但没有可复用的 run）。这条在 N-2 之后尤其重要：
 * 停止失败时句柄会**故意保留**在字段里给下次 stop 用。
 *
 * 写成顶层函数而不是 private：[DshRuntime] 是 object、依赖 android，单测 harness 只加载顶层
 * 静态方法（同 [ownerOfState] / [pidFileBelongsTo] 的惯例）。
 */
fun canJoinExistingRun(
    instanceId: String,
    state: DshRuntime.State,
    handleAlive: Boolean?
): Boolean = runStateAllowsJoin(instanceId, state) && handleAlive == true

/**
 * ★ Round24 A1a 的零代价前半：状态归属 + 状态种类允许复用（不碰句柄）。
 *
 * 单独抽出来给 [DshRuntime] 的 `canJoinExistingRunLocked` 做短路：句柄判活对认领态要读
 * `/proc/<pid>/cmdline`，而那条判据在对象监视器里被调用，不该为"状态本来就不匹配"的绝大多数
 * 情形读文件。语义与 [canJoinExistingRun] 的前两元完全相同（单测两边都钉）。
 */
fun runStateAllowsJoin(instanceId: String, state: DshRuntime.State): Boolean {
    if (ownerOfState(state) != instanceId) return false
    return state is DshRuntime.State.Starting || state is DshRuntime.State.Running
}

/**
 * ★ Round24 A3（含 E4-N-4）：这个"主动停止"标记该不该在**新生命周期开始**时清掉。
 *
 * 只清**本实例**的：无条件清会把别的实例的标记偷走 —— "停 A → 立刻起 B"时 A 的进程随后退出
 * （code=143）会被当成"意外退出"上报（错误 Toast + 任务区 DONE）。反过来，本实例自己的旧标记
 * 必须清掉：不清的话，重试/停后秒启起来的新 run 若自己崩掉，会读到一个过期的"主动停止"标记，
 * 把崩溃静默成"已停止"。
 */
fun shouldClearStopRequested(stopRequestedFor: String?, instanceId: String): Boolean =
    stopRequestedFor != null && stopRequestedFor == instanceId

/**
 * ★ Round24 A4：认领（adopt）只能在"运行时通道无归属"时进行。
 *
 * 与 [activeOwnerOf] 的差别是**有意**的：认领要挡的不只是"正在跑/正在停"（Starting/Running/Stopping
 * 都占通道），还包括 **Failed/Exited** —— 它们的归属仍在，代表一个有结论但用户尚未确认的失败
 * （[DshRuntime.resetState] 才把终态复位）。旧判据 `runningInstanceId() != null` 对
 * Failed/Exited 返回 null ⇒ 慢探活期间实例启动失败落了 Failed，认领提交段照样放行：
 * 把失败态覆盖成 Running(adopted)、把 handle 换成 PidHandle(死 pid)（F12）。
 */
fun adoptionAllowed(state: DshRuntime.State): Boolean = ownerOfState(state) == null

/**
 * K04：端口被自动避让后，是否应把实际端口回写进实例配置。
 * 仅当实例本来就是"自动端口"（[configuredPort] <= 0）时才回写；用户固定过端口（>0）就别覆盖他的配置。
 */
fun shouldPersistPort(configuredPort: Int, actualPort: Int): Boolean =
    configuredPort <= 0 && actualPort > 0 && actualPort != configuredPort

/**
 * K03：pid 文件是否可以删（compare-and-delete）。
 *
 * ★ SP-01（round37）：本函数只有**两态**输入（`Long?`），而 `null` 同时代表"文件不存在"与
 *   "文件存在但读不出"——后者恰恰是"另一个线程正在写这份文件"的瞬时态，把它当"不存在"就会
 *   删掉**新进程刚写的**那份。pid 文件的删除判据一律改用三态的 [pidFileMayBeDeleted]；
 *   本函数只保留给"读函数本身只能给出 `Long?`"的调用方（安装 pid 文件，见
 *   `DshInstaller.deleteInstallPidFile`），别给 pid 文件写新调用。
 */
fun pidFileBelongsTo(storedPid: Long?, expectedPid: Long): Boolean =
    storedPid == null || storedPid == expectedPid

/**
 * ★ SP-01（round37）：pid 文件的**三态**读取结果 —— 修掉"读不出被当成不存在"这个前提错误。
 *
 * 为什么必须是三态：`File.writeText` 是"开 → 截断到 0 字节 → 写 → 关"，中间存在"路径存在但
 * 内容为空/半截"的瞬时态（此时 `isFile` 仍为 true、JSON 解析必然失败）。旧读法把这三种情况一律
 * 折成 `null`，而旧判据 [pidFileBelongsTo] 把 `null` 解释成"文件不存在 ⇒ 删一下无妨" —— 于是
 * "新 run 正在写自己的 pid 文件"的那一刻，旧 run 的迟到收尾会判定可以删，**删掉的正是新进程
 * 那份**：新进程从此失联（孤儿认领失效 → 冷启找不到它 → 进程残留约 300MB）。
 *
 * 本类型只表达"读到了什么"，**不做决策**；决策在纯函数 [pidFileMayBeDeleted]（删）与
 * [pidFileAllowsAdoptionWriteBack]（覆盖）里，JVM 单测直接钉。
 */
sealed interface PidFileRead<out T> {
    /** 路径不存在（上级目录都没有也算）—— 删除是 no-op */
    data object Missing : PidFileRead<Nothing>

    /**
     * 路径存在，但**读不出可用内容**：0 字节 / 截断的 JSON / 不是普通文件 / IO 错。
     *
     * ★ 与 [Missing] 的区别是本修复的全部要点：这一态**不能**当成"没有文件"。它最常见的成因
     * 恰恰是"另一个线程正在写这份文件"（非原子的截断-写窗口内的瞬时态）。
     */
    data object Unreadable : PidFileRead<Nothing>

    /** 读到了，且内容可用 */
    data class Present<T>(val value: T) : PidFileRead<T>
}

/** 把 [PidFileRead] 里的值换个形状（`Missing`/`Unreadable` 原样传递，不吞语义） */
fun <T, R> PidFileRead<T>.map(transform: (T) -> R): PidFileRead<R> = when (this) {
    PidFileRead.Missing -> PidFileRead.Missing
    PidFileRead.Unreadable -> PidFileRead.Unreadable
    is PidFileRead.Present -> PidFileRead.Present(transform(value))
}

/**
 * 日志用：读到的 pid 值（[PidFileRead.Missing] / [PidFileRead.Unreadable] 都是 null）。
 *
 * 只给诊断文案用 —— 判据一律用三态（`null` 在这里同时代表两种现场，正是本次修复要消灭的歧义）。
 */
fun PidFileRead<Long>.storedPidOrNull(): Long? = (this as? PidFileRead.Present)?.value

/**
 * ★ SP-01：compare-and-delete 的**三态**判据（[pidFileBelongsTo] 的安全版）。
 *
 * | 磁盘真实状态 | 读结果 | 本函数 | 后果 |
 * |---|---|---|---|
 * | 文件不存在 | [PidFileRead.Missing] | `true` | `delete()` 是 no-op，无害 |
 * | 文件是我的 | [PidFileRead.Present] 且 pid 相等 | `true` | 按设计清掉 |
 * | 文件是新进程的 | [PidFileRead.Present] 且 pid 不等 | `false` | 不动（K03 的原始意图） |
 * | **文件正在被写** | [PidFileRead.Unreadable] | **`false`** | **保守不删**（旧实现删的就是这一格） |
 *
 * ## 为什么"读不出就不删"这个代价可以接受（删错 vs 不删）
 * 不删的代价：磁盘上多留一份读不出的 pid 文件。它有界且会自愈 ——
 * ① 下一次成功启动时 [ProcessUtil.writePidFile] 会把它**原子覆盖**掉（tmp+rename，目标路径直接换代）；
 * ② 它骗不到认领：`adoptOrphan` / `killStale` 的入口都读成 `null` ⇒ 只是"不认领 / 不清理"，
 *    不会拿一个错 pid 去认领或杀进程；
 * ③ 实例目录被删时随目录一起消失，不会跨实例累积。
 * 删错的代价：孤儿进程（约 300MB）+ 认领链断掉 + 只能靠"端口被占"反推。
 * 两者不对称，所以取"不确定就不删"。
 */
fun pidFileMayBeDeleted(read: PidFileRead<Long>, expectedPid: Long): Boolean = when (read) {
    PidFileRead.Missing -> true
    // ★ 修复点：读不出 ≠ 不存在。宁可留一份脏 pid 文件，也不删活进程的那份。
    PidFileRead.Unreadable -> false
    is PidFileRead.Present -> read.value == expectedPid
}

/**
 * ★ BL-158：认领恢复**回写**的 compare-and-write 判据（纯函数，便于单测）。
 *
 * 场景：认领的探活/恢复是秒级慢操作、回写段在锁外；窗口内用户完全可能手动启动了本实例 ——
 * 新进程已把自己的 pid 写进 pid 文件。此时若用**认领时的死 pid**（[adoptedPid]）无条件回写，
 * 会把新文件覆盖回死 pid，孤儿保护失效（与 K03 的"误删新 pid 文件"同族的覆盖版）。
 *
 * 判据（与调用点 [DshRuntime.adoptOrphan] 的注释一致）：
 * 仅当 文件不存在（[latestPid] == null，如清理竞态刚删过）／文件里仍是认领时的 pid ／
 * 文件里是 0（占位，本代码库不会写出、视为可安全覆盖）时才允许写。
 * 写出的两个持久化源（pid 文件 + token 侧车）由**这同一个判断** gate —— 侧车没有 pid 概念，
 * 但它同样会被新 run 更新，分裂判断会让"pid 文件不动、侧车却被旧 token 覆盖"。
 *
 * 写成顶层函数而不是 private：单测 harness 不加载 android 依赖，顶层落在 `DshRuntimeKt`
 * 静态方法上（同 [pidFileBelongsTo] / [canSendQuitSignal] 的惯例）。
 *
 * ⚠️ **SP-01 之后这个两态重载只保留给旧单测（`R18RuntimeTest`），生产代码一律用三态版** ——
 * 它对 `null` 的放行同时覆盖了"读不出"，在生产路径上会允许把死 pid 覆盖到新进程的文件上。
 * 新代码请用下面那个 `PidFileRead<Long>` 重载。
 */
@Deprecated(
    "SP-01：两态版把「读不出」当「文件不存在」而放行覆盖；生产代码用 PidFileRead 三态重载",
    ReplaceWith("pidFileAllowsAdoptionWriteBack(latest: PidFileRead<Long>, adoptedPid)")
)
fun pidFileAllowsAdoptionWriteBack(latestPid: Long?, adoptedPid: Long): Boolean =
    latestPid == null || latestPid == adoptedPid || latestPid == 0L

/**
 * ★ SP-01：上式的**三态**版本（认领回写用的 compare-and-write），与 [pidFileMayBeDeleted] 对称。
 *
 * 两态版有个同样形状的前提错误：`latestPid == null` 把"文件不存在"与"读不出"折在一起，
 * 而"读不出"意味着**另一个线程正在写这份文件**（新 run 正在写自己的 pid）。这时回写会把
 * 认领来的**死 pid** 覆盖到新进程刚写的文件上 —— 与"删错"同族，只是破坏方式是覆盖。
 *
 * 判据：
 * - [PidFileRead.Missing] → 允许（没有文件，写出去不会毁掉任何东西）；
 * - [PidFileRead.Present] 且 pid 等于认领值 / 等于 0（占位）→ 允许（幂等回写 / 本代码库不写 0）；
 * - [PidFileRead.Present] 且是别的 pid → 拒绝（新进程已接管，BL-158 的原意）；
 * - **[PidFileRead.Unreadable] → 拒绝**（读不出 ≠ 可以覆盖，宁可这次回写不落盘）。
 *
 * 拒绝的代价：这一代次认领的 token 没被持久化 → 下次冷启认领要多走一遍 start-log 扫描
 * （已有路径，只是慢一点）。接受的代价：把死 pid 覆盖到活进程的文件上 → 认领链断掉、孤儿残留。
 */
fun pidFileAllowsAdoptionWriteBack(latest: PidFileRead<Long>, adoptedPid: Long): Boolean =
    when (latest) {
        PidFileRead.Missing -> true
        // ★ 读不出就不写：那多半是新 run 正在写这份文件，覆盖它等于毁掉它的孤儿保护。
        PidFileRead.Unreadable -> false
        is PidFileRead.Present -> latest.value == adoptedPid || latest.value == 0L
    }

/**
 * ★ BL-036：**含 Stopping** 的"运行时通道占用者"（[DshRuntime.activeInstanceId] 的纯函数核）。
 * 当前状态是 Starting/Running/Stopping 时返回其 instanceId；Idle/Failed/Exited 返回 null。
 *
 * 与 [ownerOfState] 的差别：后者给"每个有归属的状态"映射归属（含 Failed/Exited，用于"迟到回调
 * 不许改别人的状态"的校验）；本函数只回答"运行时通道此刻是否仍被占用"——
 * Failed/Exited 的进程收尾已经结束或已有明确结论，通道空闲。
 *
 * 为什么单测直接钉这个函数（public）：它是 BL-036 修复的判定核心，五个状态的取舍在 JVM 上
 * 可以精确断言；真机时序（Stopping 窗口内的删除/二次停止）没法在这里复现。
 */
fun activeOwnerOf(state: DshRuntime.State): String? = when (state) {
    is DshRuntime.State.Starting -> state.instanceId
    is DshRuntime.State.Running -> state.instanceId
    is DshRuntime.State.Stopping -> state.instanceId
    else -> null
}

/**
 * ★ BL-040：SIGQUIT 前的身份复核判据（纯函数，便于单测）。
 *
 * proot 的 SIGQUIT 意味着"kill_all_tracees 后退出"——发给错误的进程就是灾难性的（把别人的
 * 任务整条连根带走）。在"pid 解析不可用"的设备上，terminate 现场重解析拿到的 pid 未必是
 * 本实例的 proot（/proc 差集可能选中自检 runOnce 或另一实例的 proot），所以发信号前必须
 * 复核目标身份：cmdline 里同时含 `proot` 与**本实例的 instanceId**（proot 的 argv 带
 * `--bind=.../instances/<id>` 与 INSTANCE_DIR=...，见 [ProotCommand.build]）。
 *
 * 判据取严：cmdline 读不到（null/空）**同样不发** —— 复核的目的就是"不确定就不发"，
 * 放行"读不到"等于把不确定当通过。cmdline 不匹配时改走 destroy/TERM/KILL 兜底路径
 * （对 proot 基本无效，但那条路径不会误伤别的进程）。
 */
fun canSendQuitSignal(pid: Long, cmdline: String, instanceId: String): Boolean =
    pid > 0 && instanceId.isNotBlank() && cmdline.contains("proot") && cmdline.contains(instanceId)

/**
 * ★ R34/RE-01：停止收尾的"这个 pid 上还是不是我那条 proot"判据。
 *
 * 抽成顶层函数（而不是直接调 [canSendQuitSignal]）的理由是**它要能单独被单测钉住**，
 * 而它回答的问题与发信号前的复核不是同一个：
 * - [canSendQuitSignal] 决定"要不要发 SIGQUIT"（发错 = 连根杀掉别人的 tracee 树）；
 * - 本函数决定"停止是否已经生效"（判错的后果在反方向：判"活" ⇒ 永远停不成功、句柄与 pid 文件
 *   永不释放；判"死" ⇒ 少一次 keep，但有 [ProcessUtil.readPidFile] 与下次启动的 killStale 兜底）。
 *
 * 判据本身与 [canSendQuitSignal] 完全一致（同一个事实：`/proc/<pid>/cmdline` 里的 `proot` +
 * instanceId）。**读不到 cmdline ⇒ false**，这是刻意的：进程退出后 `/proc/<pid>` 立即消失，
 * 读不到正是"它已经走了"的常态；而 pid 被系统复用时 cmdline 里没有这两个词，也不会被误判成"活"。
 *
 * @param cmdline `/proc/<pid>/cmdline` 的内容（调用方读不到时传空串/null，见 [ProcessUtil.cmdline]）
 * @return true = 这个 pid 上仍然是本实例的 proot
 */
fun prootStillOwnsPid(pid: Long, cmdline: String?, instanceId: String): Boolean =
    canSendQuitSignal(pid, cmdline.orEmpty(), instanceId)

/**
 * ★ fix12（E3-N-11）：`killBlocking` 发 SIGTERM/SIGKILL 前的身份复核判据（纯函数，便于单测）。
 *
 * 与 [canSendQuitSignal] **同方向**：不确定就不发。旧实现把 `cmd == null`（读不到）当作**通过**，
 * 于是 `/proc/<pid>/cmdline` 读不到（SELinux、pid 刚被回收、进程刚退出）时会**盲发** TERM→KILL —
 * 那个 pid 若已被内核复用给别的 App 的进程，杀的就是别人。两个函数方向相反本身就是缺陷：
 * 一个说"读不到就别发"，一个说"读不到就发"。
 *
 * @param cmdline null = 读不到（不是空串：空串是"读到了但为空"，同样不算通过）
 * @param expectNode true = 目标是 rootfs 内的 node（按 pid 收 node 用），false = 目标是 proot。
 *   两条判据都要求在 cmdline 里找到**专属特征**：node 含 dsh 包路径/node22 路径，proot 含 `proot`。
 */
fun shouldSignal(pid: Long, cmdline: String?, expectNode: Boolean): Boolean {
    if (pid <= 0) return false
    // 读不到 = 身份不明 = 不发（E3-N-11 的核心；与 canSendQuitSignal 的"取严"同口径）
    if (cmdline.isNullOrBlank()) return false
    return if (expectNode) {
        cmdline.contains("@deepseek-ai/dsh") ||
            cmdline.contains("node22/bin/node") || cmdline.contains("/node ")
    } else {
        cmdline.contains("proot")
    }
}

/**
 * 判断"进程在就绪前退出"是否像是 proot 与内核 ptrace/seccomp 不兼容。
 *
 * 典型表现（真机上出现过的一类问题）：proot 起得来，但 rootfs 里的进程刚跑就被信号杀掉，
 * 退出码是 128+signal（例如 SIGSYS=31 → 159、SIGSEGV=11 → 139），日志里出现
 * seccomp / ptrace / Bad system call / Operation not permitted 等字样。
 * 这类情况带 `PROOT_NO_SECCOMP=1` 重试通常就好了（见 [DshRuntime] 的 `seccompFallbackUsed`）。
 *
 * ★ R26（DESIGN-A §1.5）：从 [DshRuntime] 内部挪到顶层、去掉 `private`（同 [shouldSignal] /
 *   [canSendQuitSignal] 的惯例）。原因：这条判据原来**零覆盖**，而 `code > 128` 是一刀切 ——
 *   把行为钉进单测是"先钉住现状、再暴露脆弱点"，不是改 bug。
 *
 * ⚠️ 已知脆弱点：`code > 128` 意味着 **143（SIGTERM）也会命中**，而用户点「停止」走的正是
 *   TERM ⇒ 若调用点不先排除，主动停止会被误判成 seccomp 问题并自动重启。
 *   现由唯一调用点 [DshRuntime] 的 `retryIfSeccompLooksGuilty` 的上游（`onProcessExit` 里的
 *   `wasStopRequested` 守卫）先排除。这个依赖是**隐形的**：把重试挪出 `Starting` 分支就会失效，
 *   所以单测 `sigtermAlsoMatches_trapIsMovedToCallSite` 把 143=true 钉住并注明。
 *   本函数**不能**自己判 143 —— 它拿不到 `wasStopRequested`（纯函数、无状态）。
 */
fun looksLikeSeccompTrouble(code: Int, tail: List<String>): Boolean {
    // 被信号杀死：proot 自身或 rootfs 内进程被内核拦下（注：主动停止的 143 在调用点已被排除）
    if (code > 128) return true
    val text = tail.joinToString(" ").lowercase()
    return text.contains("seccomp") || text.contains("ptrace") ||
        text.contains("bad system call") || text.contains("operation not permitted")
}

/**
 * ★ R33：从一行**脚本自己打印的** `FAILED reason=<code>` 里取原因码。
 *
 * ## 为什么需要"只认脚本行"
 * `onProcessLine` 无条件把**任何**输出写进实例日志流（`appendFor` 在世代校验之前），
 * 而这个流会回流到两条控制流：
 * 1. [looksLikeSeccompTrouble] —— 命中就**自动带 `PROOT_NO_SECCOMP=1` 重启**，
 *    并烧掉该实例本次生命周期的兜底预算；
 * 2. 端口冲突归因 —— 命中 `EADDRINUSE` 就把失败原因显示成"端口被占"。
 *
 * 也就是说：**rootfs 内任何能写 `/tmp/dsh-start-*.log` 的代码**（`ProotCommand` 把
 * `<cacheDir>/dsh/tmp` bind 成 rootfs 的 `/tmp`）都能靠追加一行文本改变这两条决策。
 * 危害不是"能改状态"（那是世代校验在管），而是**能让排障归因失真、能烧掉兜底预算**。
 *
 * ## 本函数的作用
 * 把一个"裸关键词匹配"换成"**结构化来源**匹配"：
 * 只认脚本按固定词表打印的那一行 `[<prefix>] FAILED reason=<code>`。
 * 依据是这三个脚本是全仓唯一会打印该形态的地方（`start-dsh.sh` / `setup-node-dsh.sh`），
 * 而它们的前缀是固定的 `[start-dsh]` / `[setup]`。
 *
 * ⚠️ 这**不能**完全阻止伪造（伪造者当然也能打出 `[start-dsh] FAILED reason=port-in-use`）。
 * 它的价值是把攻击面从"任意含某个词的行"收窄到"必须精确模仿脚本的协约行"，
 * 并且让**真实日志里自然出现的** `seccomp` / `ptrace` 字样不再误触发自动重启 ——
 * 后者是这条修复在日常使用中最主要的收益。
 *
 * @return 原因码（如 `port-in-use` / `package-missing` / `node-exit`），格式不符返回 null
 */
fun scriptFailureReason(line: String): String? {
    // 形如：`[start-dsh] FAILED reason=port-in-use port=3080 code=1`
    //       `[setup] FAILED reason=verify-version`
    val m = SCRIPT_FAILED_RE.find(line) ?: return null
    return m.groupValues[1]
}

/**
 * 脚本打印的失败协约行。
 *
 * ★ 行首可能有 [DshLogBus.stamp] 加的 `HH:mm:ss  ` 时间戳，所以锚 `^` 之后要允许它。
 *   实测（JDK 17 逐个跑过）：
 *   - `^\s*\[start-dsh] FAILED ...` 对 `01:00:05  [start-dsh] FAILED ...` **不匹配**
 *   - `^(\d{2}:\d{2}:\d{2}\s+)?\[start-dsh] FAILED ...` 两种形态**都匹配**
 *
 *   为什么要容忍两种：`recentLogTail` 会用 `substringAfter("  ")` 把时间戳剥掉再传给判据，
 *   但 [scriptFailureReason] 是公开顶层函数，别的调用方可能直接传原始行。
 *   两种都认，调用方不必关心自己手里的是哪一形态。
 *
 * ★ 必须锚行首（`^`）：不锚就等于"行内任意位置出现这个片段都算"，
 *   那样一行被其它输出带出来的文本（例如用户在 dsh 里 `cat` 了一个日志文件）
 *   也会被当成脚本结论 —— 收窄就白做了。
 *
 * ★ 前缀限定为两个脚本名（`start-dsh` / `setup`），这是全仓仅有的两处会打印该形态的地方。
 */
private val SCRIPT_FAILED_RE =
    Regex("""^(?:\d{2}:\d{2}:\d{2}\s+)?\[(?:start-dsh|setup)]\s+FAILED\s+reason=([a-z][a-z0-9-]*)""")

/**
 * ★ R33：从脚本协约行里取**端口冲突**这一条判定结果。
 *
 * 取代原来"日志里出现 `EADDRINUSE` 就算端口冲突"的裸匹配。
 *
 * 为什么原来那条有问题：`EADDRINUSE` 会自然出现在**任何** node 的 stderr 里 ——
 * 包括依赖自己的警告、用户贴的错误、上一次运行的残留输出。把"日志里出现过这个词"
 * 当成"本次失败是端口冲突"，会把无关失败归错因，用户按提示重试也解决不了。
 *
 * 新判据只用脚本自己算出来的结论：`start-dsh.sh` 在 node 退出后 grep 自己的 LOGFILE，
 * 命中才打印 `FAILED reason=port-in-use`（见该脚本 :365-370）。那个判定比宿主的
 * "尾 25 行里有没有这个词"精确得多 —— 它看的是**这次** node 的完整输出，
 * 且与"node 真的退出"这个事件绑定。
 */
fun tailSaysPortInUse(tail: List<String>): Boolean =
    tail.any { scriptFailureReason(it) == "port-in-use" }


/**
 * R16/fix4（BL-136）：本行解析出的 [incoming] 是否属于"会覆盖已带 token url"的坏更新。
 *
 * 判据（纯函数，供 [DshRuntime.onProcessLine] 的"已 Running 刷新"分支用）：
 * 当 **新值无 token**（③级 `READY port=` 合成裸 URL，或任何无 token 行）**且旧值带 token** 时，
 * 该更新是"降级"，不许写 —— 否则 fix3 的三级解析在
 * `dsh web:`(带token) → `READY port=`(合成裸) → `READY url=`(带token) 行序下会在中间那步
 * 把 state 的 url 短暂降级成裸 URL（毫秒级窗口；外跳恰在窗口内取 fresh URL 即得 401 隐患）。
 *
 * 允许的更新：新值带 token（升级/换代）、旧值本来就是裸的（初次/同等降级无损失）、
 * 旧值为 null（首写）。写成顶层函数而不是 private：单测 harness 不加载 android 依赖，
 * 顶层落在 `DshRuntimeKt` 静态方法上（同 `canSendQuitSignal` / `pidFileBelongsTo` 的惯例）。
 */
fun syntheticUrlWouldOverwriteToken(current: String?, incoming: String): Boolean =
    UrlScanner.tokenOf(incoming) == null &&
        current != null && UrlScanner.tokenOf(current) != null

/**
 * ★ R35/RE-02：「已 Running 时只刷新 url」这一次续写要**落成什么**（纯函数，便于单测）。
 *
 * [state] / [running] 是锁内要配对写下去的两个值；[persistUrl] 非 null 表示锁外还要做一次
 * 持久化刷新（pid 文件的 url 字段 + token 侧车），见调用点 [DshRuntime.onProcessLine]。
 *
 * ★ 为什么把"持久化"也写进返回值，而不是让调用点自己再判一遍：
 *   BL-135/R17 的写入条件（`tokenOf(incoming) != null && current.url != incoming`）里的
 *   `current` 必须是**锁内重读到的**那一份 —— 在锁外重判一次就得再读一次状态（又一个窗口），
 *   或者用锁外旧快照（正是 RE-02 这个 bug 的形状）。判定只做一遍，结果带出来。
 *
 * @property persistUrl 非 null ⇒ 锁外写 pid 文件（还需**本实例**的 `handle?.pid > 0`）与 token 侧车
 */
internal data class RunningRefresh(
    val state: DshRuntime.State.Running,
    val running: DshRuntime.Running,
    val persistUrl: String?,
)

/**
 * ★ R35/RE-02：`onProcessLine` 里「状态已是本实例的 Running，dsh 又打印了一行 URL」时
 * 该不该改状态、改成什么（纯函数，便于单测）。
 *
 * ## 为什么存在
 * 这段逻辑原来在 `onProcessLine` 里是**锁外读快照 + 锁外写**：
 * ```
 * val cur = _state.value          // 锁外读
 * ... _state.value = cur.copy(..) // 锁外写
 * ```
 * [DshRuntime.stop] 是 `@Synchronized` 且在锁内置 `State.Stopping`（:1573）：只要它插在
 * 这次读写之间，这里的旧快照就会把 **Stopping 覆盖回 Running**（`_running` 也被重新写活）。
 * 后果：界面显示"还在跑"、`activeOwnerOf` 判通道仍被占用、而停止协程已经把 `_running` 清空过，
 * 两个 flow 互相矛盾；等到进程真的退出，`onProcessExit` 又看到 Running 把它报成"意外退出"。
 * 同一函数里紧邻的 Starting→Running 迁移已在 Round24 A5 修好（锁内重读 + 同一临界区 +
 * 副作用留锁外），两段判据不一致 —— 这就是 RE-02。
 *
 * ## 契约
 * - **返回 null = 一个字都不许动**（不写 state、不写 running、不做任何文件 IO）。
 *   这就是修复的关键：调用点锁外判"是 Running"，锁内重读可能已是 Stopping —— 以重读为准。
 * - 判据要求 [current] **既是 Running、又属于 [instanceId]**。后半条是老缺陷（第三轮）的修复：
 *   被停掉的旧实例在退出前打印 URL，不能把新实例的 url/port 覆盖成旧实例的（WebView 会连到
 *   已经关掉的端口）。
 * - 端口取 `[incomingPort] ?: current.port`（原实现的 `UrlScanner.portOf(url) ?: cur.port`）。
 * - BL-136（R16/fix4）：[syntheticUrlWouldOverwriteToken] 为真时**只更新 port、url 保留旧值**；
 *   判据以**锁内重读到的** [current].url 为基准（只许更严：快照里的 url 可能比锁内更旧）。
 *   这种情况下 [RunningRefresh.persistUrl] 必为 null（新值无 token，BL-135 条件不成立）。
 * - BL-135/R17：`tokenOf(incomingUrl) != null && current.url != incomingUrl` 时带出 [persistUrl]，
 *   调用点在锁外据此刷新 pid 文件与 token 侧车。逐字保留原条件。
 *
 * 写成顶层函数而不是 private：单测 harness 不加载 android 依赖，顶层落在 `DshRuntimeKt`
 * 静态方法上（同 [syntheticUrlWouldOverwriteToken] / [shouldPersistPort] 的惯例）。
 */
internal fun planRunningRefresh(
    current: DshRuntime.State,
    instanceId: String,
    incomingUrl: String,
    incomingPort: Int?,
): RunningRefresh? {
    // ★ 这一行就是 RE-02 的修复本体：不满足"本实例的 Running"就什么都不返回。
    //   Stopping / Failed / Exited / 别的实例 —— 一律不碰（尤其 Stopping：那是 stop() 刚写下的事实）。
    if (current !is DshRuntime.State.Running || current.instanceId != instanceId) return null
    val port = incomingPort ?: current.port
    if (syntheticUrlWouldOverwriteToken(current.url, incomingUrl)) {
        // BL-136：旧值带 token、新值不带 ⇒ 裸 URL 不许覆盖（毫秒级降级窗口）。
        // 端口仍可取（③级合成值里有端口），url 保留旧值。
        return RunningRefresh(
            state = current.copy(port = port),
            running = DshRuntime.Running(current.instanceId, port, current.url),
            persistUrl = null,
        )
    }
    // BL-135：重复打印/迟到的带 token URL 是 pid 文件里 url 字段的刷新机会
    //（首次写入若发生在③级裸 URL 行，writePidFile 会把 url 记为 null；此处补成最终值）。
    val persistUrl =
        if (UrlScanner.tokenOf(incomingUrl) != null && current.url != incomingUrl) incomingUrl else null
    return RunningRefresh(
        state = current.copy(url = incomingUrl, port = port),
        running = DshRuntime.Running(current.instanceId, port, incomingUrl),
        persistUrl = persistUrl,
    )
}

/**
 * ★ R36/D-2：[DshRuntime.onProcessExit] 那一次「退出结算」的判决结果（纯函数产物）。
 *
 * 非 null = 调用点**允许**动 `handle` / `nodePid` / `_running` 三个字段，且必须用
 * [state]（锁内重读到的状态）而不是任何锁外快照去选下游分支。
 *
 * @property wasStopRequested 这次退出是不是 [DshRuntime.stop] 要求的（区分"预期停止"与"崩溃"）
 * @property exitedNodePid 结算那一刻内存里的 node pid —— 给锁外的 compare-and-delete 删文件用
 * @property state 锁内重读到的那一份 `_state.value`（**同一个实例**，不是 copy）
 */
internal data class ExitSettlement(
    val wasStopRequested: Boolean,
    val exitedNodePid: Long,
    val state: DshRuntime.State,
)

/**
 * ★ R36/D-2：`onProcessExit` 的结算判据 —— 「这一次退出，还轮得到我去动全局句柄吗」（纯函数）。
 *
 * ## 缺陷本体
 * 修复前 `onProcessExit` 是：
 * ```
 * val staleGen = gen != runGen                // 锁外读
 * val cur = _state.value                      // 锁外快照
 * if (staleGen || ownerOf(cur) != id) { … return }
 * val wasStopRequested = stopRequestedFor == id   // 锁外读
 * val exitedNodePid = nodePid                     // 锁外读
 * handle = null                                   // 锁外写（全局、无条件）
 * nodePid = 0                                     // 锁外写
 * _running.value = null                           // 锁外写
 * ```
 * 判据与三次写之间没有保护。若这期间新一轮 [DshRuntime.startLocked] 已经写了**它自己的**
 * `handle`（`:1162`），无条件清空会把**新进程**的句柄抹掉。后果链（可执行模型实测）：
 * `handle == null` ⇒ `stop()` 里 `prootPid = h?.pid ?: 0` ⇒ `prootPid == 0` ⇒ `gone == true`
 * ⇒ `stopSucceeded == true` ⇒ **`stop()` 落 `Idle`、对外宣布"已停止"，而 proot 还活着**
 * （正是 round34 RE-01 修掉的那个用户可见症状，成因完全不同），且 `:1650` 那条
 * `stop-incomplete evidence` 诊断行再也打不出来 —— 真机上连线索都没有。
 *
 * ## 契约
 * - **返回 null = 一个字都不许动**（handle / nodePid / _running / _state 全不写）。
 *   调用点据此走"只做 compare-and-delete 删 pid 文件"的无副作用清理。
 * - 判据用 [ownerOfState]（含 Failed/Exited），**不用** [activeOwnerOf]：退出回调必须能为
 *   "本实例的 Failed/Exited 收尾"服务（下游 `cur is State.Failed` / `cur is State.Exited`
 *   两个分支就是干这个的）；`activeOwnerOf` 对 Failed/Exited 返回 null，会把这两条正常分支
 *   误判成"别人的"。
 * - **世代号也在这里比**（[runGen] / [gen]）：修复前 `staleGen` 自己是锁外读，而 `++runGen`
 *   发生在 `startLocked` 的监视器里 —— 所以它能读到"新 run 还没走到 `++runGen`"的旧值，
 *   世代判据本身就不是第二道防线。放进锁内读才算看全。
 * - [stopRequestedFor] / [nodePid] 作为参数传入而不是直接读字段：判据必须是纯函数，
 *   否则单测要么得加载 Android 宿主，要么只能断言源码字符串。
 * - 纯函数，无 IO、无日志、无 `delay`、无 Android 依赖 —— 所以调用点可以把它整个塞进
 *   `synchronized(this)` 而不用把副作用拖进监视器。
 */
internal fun planExitSettlement(
    current: DshRuntime.State,
    instanceId: String,
    stopRequestedFor: String?,
    nodePid: Long,
    runGen: Long,
    gen: Long,
): ExitSettlement? {
    if (ownerOfState(current) != instanceId) return null
    if (gen != runGen) return null
    return ExitSettlement(stopRequestedFor == instanceId, nodePid, current)
}

/**
 * ★ BL-176（R21-E）：认领孤儿时，候选 token URL 的**监听端口是否等于本实例当前端口**的判据
 *（纯函数，便于单测；无状态、无 Android 依赖）。
 *
 * 背景：[DshRuntime.adoptOrphan] 的三源恢复里，③级 [ProcessUtil.recoverTokenUrlsFromStartLogs]
 * 已按 `expectedPort` 过滤候选（[UrlScanner.portOf] == expectedPort 才留），而 ①pid 文件持久化
 * url 与 ②侧车 `dsh-token-url.txt` 的候选过去只做探活 3xx 判定，不比对端口 —— 口径不一致。
 * 探活 3xx 只证明"该 URL 的端口上有个 dsh 受理这个 token"，**不证明它属于本实例当前端口**
 *（跨实例 token 换代 / 旧 node 残留 / 端口漂移后旧端口 URL 恰好仍被某持有同 token 语义的进程
 * 监听等场景）。采信一个端口与本次认领目标端口不一致的候选，会把 `state.url` 指向别的监听端口。
 *
 * 判据取严（与 ③级同一口径）：
 * - candidate 为空（null / 空串 / 纯空白）→ false（无从判定端口，不采信）；
 * - expectedPort <= 0 → false（目标端口本身不可信，不比对）；
 * - candidate 解析不出端口（裸 host、无 `:port`）→ [UrlScanner.portOf] 返回 null → false；
 * - 其余：candidate 端口 == expectedPort 才 true（`?token=` 等 query 不参与端口判定，
 *   [UrlScanner.portOf] 已只取 host:port 段）。
 *
 * 写成顶层函数而不是 private：单测 harness 不加载 android 依赖，顶层落在 `DshRuntimeKt`
 * 静态方法上（同 [syntheticUrlWouldOverwriteToken] / [pidFileBelongsTo] 的惯例）。
 */
fun adoptionPortMatches(candidate: String?, expectedPort: Int): Boolean {
    if (expectedPort <= 0) return false
    if (candidate.isNullOrBlank()) return false
    return UrlScanner.portOf(candidate) == expectedPort
}

/**
 * ★ F2（R31 / `slice-03-security-F2`）：认领候选的**完整**采信判据 = 端口一致 **且** 主机回环。
 *
 * 为什么必须有主机这一道：dsh 只绑回环（[DshRuntime] 的 `HOST=127.0.0.1`），而候选的 ③级来源
 * `dsh-start-*.log` 落在 `TMP_DIR`，`ProotCommand` 把它 `--bind` 成 rootfs 的 `/tmp` ——
 * **rootfs 内可写**。只比端口时，rootfs 里写一行 `http://<任意主机>:<本实例端口>/?token=x` 就能
 * 让宿主向该主机发 GET（[Probe.probeTokenUrl]），对方回 3xx 即判 live，随后被写进侧车/pid 文件
 * 并成为 `state.url`（投毒粘滞）。
 *
 * 拦截**必须在网络调用之前**：探活返回 null（异常/超时）会进 tentative 并在无 live 候选时被采用
 * （[DshRuntime.adoptOrphan] 的 `:1289-1295`），若靠在探活里"让请求失败"来拦，等于把"被拦截"
 * 翻译成"暂定采信"，比不拦更糟。①pid / ②侧车（`tryCandidate`）与 ③收集端共用本判据，
 * 免得再出现 BL-176 那种"某一级少一道门"的口径漂移。
 *
 * 主机只从 [UrlScanner.hostOf] 取（不回退正则）：解析不出就不采信 —— 正常 dsh 只打印
 * `127.0.0.1`，正常路径无损。
 */
fun adoptionCandidateAllowed(candidate: String?, expectedPort: Int): Boolean =
    adoptionPortMatches(candidate, expectedPort) && adoptionHostIsLoopback(candidate)

/** F2：候选主机是否回环（单独暴露，供拒绝路径的诊断日志只记"是否回环"而不打印主机名） */
fun adoptionHostIsLoopback(candidate: String?): Boolean {
    val host = UrlScanner.hostOf(candidate)?.lowercase() ?: return false
    return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
}

/**
 * ★ N3（round32）：一个 URL 是否允许作为**应用内 WebView 的加载目标**。
 *
 * 与 [adoptionCandidateAllowed] 的分工：那条是"这段输出能不能被**认领**成孤儿进程的地址"
 * （额外要求端口匹配），这条是"这个 URL 能不能被**渲染**"。两者的主机判据必须一致 ——
 * 所以这里直接委托 [adoptionHostIsLoopback]，不重抄 `127.0.0.1`/`localhost`/`::1` 清单。
 * 抄第二份清单就是下一次口径漂移的种子（`adoptionCandidateAllowed` 的 KDoc 亲口警告过）。
 *
 * 为什么需要它：`onProcessLine` 采信的 URL 会一路走到 `DshWebViewActivity.loadUrlChecked`
 * 的 `webView.loadUrl(url)`。而 `MARKER_URL` 只要求"非空白"、`AUTH_URL` 只要求"像 http(s) URL"，
 * 两者都不校验主机。rootfs 内任何能写 `/tmp/dsh-start-*.log` 的代码
 * （`ProotCommand` 把 `<cacheDir>/dsh/tmp` bind 成 rootfs 的 `/tmp`）追加一行
 * `dsh web: https://evil.example:443/?token=x` 就能把加载目标改走。
 * http 变体会被 `network_security_config.xml` 的 `cleartextTrafficPermitted=false` 拦下，
 * 但 **https 变体能真正渲染**，且同一条 URL 还会流到设置页显示与外跳（绕过 App 的 NSC）。
 *
 * ★ R34（N3 的端口维度）：⚠️ 这**只是完整判据的一半**。真正决定"能不能写进 `state.url` /
 * 进 WebView"的是带端口的重载 [webUiUrlAllowed]`(url, expectedPort)`；
 * 本单参数版本只判 scheme + host，**不带端口维度**，仅保留给"端口此刻确实不可知"的调用方
 * 与既有单测（R32 钉 host 口径）。新调用点若走这一版，等于给 rootfs 留下
 * "写一行 `http://127.0.0.1:<攻击者端口>/?token=x` 就能改 WebView 目标"的口子
 * （R34 红队 `N3Compose.java` 实测：实例端口 3080 时 `40404` 被采信）。
 *
 * 只判 host 是不够的 —— `UrlScanner.hasHttpScheme` 拦 scheme，这里拦 host，
 * 两处各自独立实现：一处被改坏，另一处仍能挡住。
 */
fun webUiUrlAllowed(url: String?): Boolean {
    if (url == null) return false
    if (!UrlScanner.hasHttpScheme(url)) return false
    return adoptionHostIsLoopback(url)
}

/**
 * ★ R34：**完整**的"能否作为应用内 WebView 加载目标"判据 = scheme + 回环 host + **端口绑定**。
 *
 * ## 为什么必须补端口这一维
 * round32 的 N3 只修了 host 一半：同一份 `state.url` 有两条来路、两套口径 ——
 * 认领路径 [adoptionCandidateAllowed] 是"端口 + host"双判据，实时路径（本文件
 * [onProcessLine]）却只有 host。实例端口 3080 时，rootfs 内任何能写 `/tmp/dsh-start-*.log`
 * 的代码（`ProotCommand` 把 `<cacheDir>/dsh/tmp` bind 成 rootfs 的 `/tmp`）追加一行
 *
 * ```
 * dsh web: http://127.0.0.1:40404/?token=<自己造的 43 字符>
 * ```
 *
 * 就能被采信：写进 `state.url`、pid 文件 url 字段、token 侧车，最后进 WebView。
 * proot **没有网络隔离**（`ProotCommand` 的 argv 里没有 `--net`/`unshare`），rootfs 内进程
 * 可以监听 40404；同源（都是 `127.0.0.1`）⇒ `setAcceptThirdPartyCookies(false)` 拦不住，
 * 攻击者页面能带着 dsh 的 cookie 向真实端口发同源请求。
 * 危害链的实测证据见 `docs/reports/round34/REDTEAM-RECENT-FIXES.md` §1.2 与探针
 * `D:\tmp\redteam34\N3Compose.java`（N3/N5/N6 三例，`PORT MATCHES INSTANCE = false` 却
 * `picked by gate` 非空）。
 *
 * ## [expectedPort] 的取值语义：**必须传"本次运行真正让脚本绑定的端口"**
 * 调用点传的是 [startLocked] 的 `launchPort`（= [resolveLaunchPort] 的结果），不是
 * `instance.port`。两者在"配置端口 > 0 且被占用"时会分叉：那时 `launchPort = 0`（脚本改用
 * 系统随机端口），而 `instance.port` 仍是那个被占的旧值 —— 拿 `instance.port` 当基准会把
 * **真实的** URL 全部判死（实例永远到不了 Running）。反方向同样不行：`instance.port` 在
 * 自动端口实例上回写滞后。
 *
 * ## `expectedPort <= 0` ⇒ 跳过端口比对（与 [adoptionPortMatches] **相反**，别统一）
 * `0` 在这里的含义是"本次运行用的是系统分配端口，端口此刻**不可知**"（见
 * [resolveLaunchPort] 的两个分支：配置端口 <= 0，或配置端口被占）。不是"目标端口不可信"。
 * + `adoptionPortMatches` 在 `expectedPort <= 0` 时返回 false，是因为认领路径的端口是**已知**
 *  的（从 pid 文件读出并已探活），那一刻"不知道端口"本身就是可疑。
 * + 这里端口**还没被任何可信来源告知**：若在 `<=0` 时也拒，自动端口实例（新实例默认端口是
 *  `preferredPort`，但端口段全占或用户手填 0 时就是 0）将永远拿不到 URL，state 卡在
 *  Starting 直到 180s 看门狗判超时 —— 把安全门做成了功能回归。
 * 代价（明确登记为残余风险）：自动端口那一档，端口维度仍是空的 —— 因为**在没有网络隔离的
 * 前提下，宿主无法区分"dsh 监听的端口"和"rootfs 内攻击者监听的端口"**，端口号本身不是身份。
 * 固定端口档能挡住，是因为那个值由宿主自己选、且由宿主的预检唯一决定。
 *
 * ## 端口不匹配时**不降级**到③级合成 URL
 * ③级 `http://127.0.0.1:<READY port>/` 的端口来自同一行输出，同样可伪造；拿它兜底等于把
 * "端口不匹配"翻译成"采信另一个同样不可信的端口"。所以这里和 host 门一样只做"逐候选过滤"，
 * 全被拒就是 null（= 这行没有可用 URL）。
 */
fun webUiUrlAllowed(url: String?, expectedPort: Int): Boolean =
    webUiUrlAllowed(url) && webUiPortAllowed(url, expectedPort)

/**
 * ★ R34：完整判据的**端口半边**（单独暴露，供 [webUiUrlAllowed]`(url, expectedPort)` 与单测
 * 分别钉住；与 host 半边 [adoptionHostIsLoopback] 同样的拆分惯例）。
 *
 * 判据：
 * - [expectedPort] <= 0 → **true**（端口不可知，这一维弃权；理由与代价见 [webUiUrlAllowed]
 *   的 KDoc —— 与 [adoptionPortMatches] 的极性相反，**故意**如此）；
 * - url 为 null/空 → false；
 * - 解析不出端口（裸 host、无 `:port`）→ [UrlScanner.portOf] 返回 null → false
 *   （"看起来像回环地址"不等于"在预期端口上"，取严）；
 * - 其余：URL 端口 == [expectedPort]。
 */
fun webUiPortAllowed(url: String?, expectedPort: Int): Boolean {
    if (expectedPort <= 0) return true
    if (url.isNullOrBlank()) return false
    return UrlScanner.portOf(url) == expectedPort
}

/**
 * ★ R49/H-1（审计 S-04）：**端口基准还不可知时**（自动端口档 `launchPort <= 0`、脚本的
 * `READY port=` 行尚未到达）的退让判据 —— 候选 URL 上的端口**此刻真的有人在监听**吗。
 *
 * ## 它补的是哪一个洞
 * [webUiPortAllowed] 在 `expectedPort <= 0` 时返回 true（那一维弃权），而这个条件是**默认配置**
 * （[DshInstance.port] 默认 0）。如果只补"从 `READY port=` 取锚点"而不加这一条，攻击者仍能把
 * 伪造行**排在真 READY 行之前**：那一刻锚点还是 0，端口维度照样弃权，伪造行照样被采信。
 * 加这一条之后，"先到的那行"至少要指向一个**真在监听**的端口。
 *
 * ## 为什么不是"直接拒"（`expectedPort <= 0` ⇒ false）
 * 那正是既有 KDoc 明确否决过的改法：自动端口实例会拿不到任何 URL，state 卡在 Starting 直到
 * 180s 看门狗判超时 —— 把安全门做成功能回归。
 *
 * ## 判别力的诚实边界
 * proot **没有网络隔离**，rootfs 内进程能 bind 回环端口。所以这一条挡不住"已经能在 rootfs 里
 * 跑代码的插件"，它挡的是"往 stdout 顺手写一行 `http://127.0.0.1:40404/?token=…`"
 * （那个端口没人监听 ⇒ 拒）。同样的道理，`Probe.isPortOpen` 证明的是"有人在这个端口上监听"，
 * 不证明"监听者是我们的 node"。要真正闭合，得靠 `docs/PLAN-SANDBOX.md` 的沙箱。
 *
 * ## 为什么把 `isPortOpen` 做成参数
 * 它是唯一的非纯依赖（`Socket().connect`）。做成参数后本判据可在 JVM 单测里被穷举，
 * 不必真去占端口；生产调用点传默认值 [Probe.isPortOpen]。
 *
 * @param isPortOpen 端口探测（默认 [Probe.isPortOpen]；单测注入桩）
 */
fun autoPortCandidateIsLive(
    url: String?,
    isPortOpen: (Int) -> Boolean = { Probe.isPortOpen(it) }
): Boolean {
    if (url.isNullOrBlank()) return false
    // 解析不出端口 ⇒ 无从证明有人监听 ⇒ 拒（与 [webUiPortAllowed] "取严"的取向一致）。
    val port = UrlScanner.portOf(url) ?: return false
    return port in 1..65535 && isPortOpen(port)
}

/** 端口连通性探测（判断孤儿进程是否还活着、是否已就绪） */
object Probe {
    fun isPortOpen(port: Int, timeoutMs: Int = 800): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        }
    }.getOrDefault(false)

    /**
     * R17（H1/H2 根治）：探测一个带 token 的 URL 是否属于**当前活着的** dsh 进程。
     *
     * 返回值三态（X4 红队 A5 修正：**超时与 401 必须区分**——同为 false 会把"dsh 忙导致
     * 的慢响应"误判成"token 已死"，丢弃一个本可用的 token）：
     * - **3xx**（[HttpURLConnection.getResponseCode]）→ token 被受理（现行实现是 303 重定向；
     *   取 3xx 全族，对未来换 302/307 的 dsh 版本保持兼容）＝ **live**；
     * - **4xx/5xx**（当前实现的 401）→ token 被拒 ＝ **dead**（明确死，换下一个候选）；
     * - **null**（连接异常/超时）→ **unknown**（既不能证活也不能证死；调用方可在"没有更好
     *   候选"时作 tentative 使用——最坏与裸 URL 同效，最好直接救活）。
     *
     * 不跟随重定向、不读 body、GET 一次；探活不消耗 token（X1：token 非一次性）。
     * 超时 2s（回环请求通常 ~10ms；认领在 IO 线程，可短暂等待）。
     */
    fun probeTokenUrl(tokenUrl: String, timeoutMs: Int = 2000): Int? = runCatching {
        val conn = (java.net.URL(tokenUrl).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
        }
        try {
            conn.responseCode
        } finally {
            runCatching { conn.disconnect() }
        }
    }.getOrNull()

    /** R17 便捷包装：303/302…（3xx）＝ 当前活进程的有效 token（供简化调用点）。 */
    fun tokenUrlIsLive(tokenUrl: String, timeoutMs: Int = 2000): Boolean =
        probeTokenUrl(tokenUrl, timeoutMs)?.let { it in 300..399 } == true
}

/** 从 dsh / 脚本输出里提取本地 URL 与 token */
object UrlScanner {

    /** dsh 自己打印：`dsh web: http://127.0.0.1:3080/?token=XXX (LAN: http://...)` */
    private val AUTH_URL = Regex("""https?://[^\s"']*?:\d+/[^\s"']*?[?&]token=[A-Za-z0-9_\-]+""")

    /** 脚本就绪标记：`[start-dsh] READY url=http://127.0.0.1:3080/?token=XXX` */
    private val MARKER_URL = Regex("""(?i)READY\s+url=(\S+)""")

    /**
     * ★ P0-2：已被脱敏的 token 值（`token=***`）。
     *
     * 脚本现在把 stdout 上的 `READY url=` 行也脱敏（只保留 `token=***`）；那不是一个可用的凭据。
     * 若 [findMarkerUrl] 原样返回它，`onProcessLine` 会把它当候选：`tokenOf` 为 null 但仍会通过
     * host/port 门，Starting 时把 `state.url` 写成 `?token=***`（必然 401），还会让
     * [syntheticUrlWouldOverwriteToken] 之后的逻辑失真。所以脱敏形态直接拒收（返回 null），
     * 让宿主回落到同一 stdout 上更早的**原始** `dsh web:` 行（[AUTH_URL]），或 `READY port=` 合成裸 URL。
     */
    private val REDACTED_TOKEN = Regex("""(?i)[?&]token=\*+""")

    /**
     * BL-109（R15）：脚本的**兜底**就绪标记 `[start-dsh] READY port=<n>`。
     * 触发场景：端口可达但 20s 内没捕到 token URL（dsh 换过日志格式等）——脚本报端口，
     * 宿主以 cookie 路径接手（应用内 WebView 有持久 cookie，与 loadBestUrl 的无 token 分支同形态）。
     * 与 [MARKER_URL] 分开解析：URL 解析器保持"只认 url="的语义，既有测试契约不破坏。
     */
    private val MARKER_PORT = Regex("""(?i)READY\s+port=(\d+)""")

    fun findAuthenticatedUrl(line: String): String? =
        AUTH_URL.find(line)?.value?.takeIf { hasHttpScheme(it) }

    fun findMarkerUrl(line: String): String? =
        MARKER_URL.find(line)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() && hasHttpScheme(it) && !isRedactedTokenUrl(it) }

    /**
     * ★ P0-2：URL 的 token 是不是脱敏占位（`token=***`）。是的话它不携带凭据，不得被采信为
     * 带 token 的候选（[findMarkerUrl] 拒收；其它调用方也可复用同一判据）。
     */
    fun isRedactedTokenUrl(url: String): Boolean = REDACTED_TOKEN.containsMatchIn(url)

    /**
     * ★ N3（round32）：这个 URL 最终会进 `webView.loadUrl`，所以**必须**限定 scheme。
     *
     * 红队实测（JDK 17，逐条跑过正则）：`MARKER_URL` 是 `(?i)READY\s+url=(\S+)`，
     * 只要求"非空白"，于是下面这些都能被原样采信并送进 `loadUrl`：
     * - `javascript:alert(1)//?token=x` —— `loadUrl` 会**执行**脚本（同源上下文里）
     * - `file:///root/home/.credentials.yaml` —— 读取 rootfs 内任意文件
     * - `data:text/html,<b>x</b>` —— 渲染任意内容
     * - `intent://evil#Intent;end` —— 交给系统解析，可外跳任意组件
     *
     * `AUTH_URL` 自带 `https?://` 前缀，对 http/https **已经是安全的**，但它同样会被
     * `https://evil.example:443/?token=x` 命中 —— host 门由调用方（`onProcessLine`）负责，
     * 这里只做 scheme 白名单，两件事分开、各自可测。
     *
     * 为什么白名单而不是黑名单：`loadUrl` 接受的 scheme 随 WebView 版本变化，黑名单必然漏。
     *
     * ★ N3：改成 `internal` 并更名 `hasHttpScheme`，供顶层 [webUiUrlAllowed] 复用 ——
     *   与 host 门共用同一份 scheme 判据，避免两处写出不同前缀集合。
     */
    internal fun hasHttpScheme(url: String?): Boolean {
        if (url == null) return false
        val lower = url.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    /** 解析 `READY port=<n>`（>0 才返回；见 [MARKER_PORT]） */
    fun findMarkerPort(line: String): Int? =
        MARKER_PORT.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }

    /**
     * ★ 锐评 M1（2026-12-11）：取 URL 的**权威段（authority）端口**——只信 `java.net.URI`，
     * **不回退正则**（先例与理由同 [hostOf]）。
     *
     * 旧实现曾回退 `ANY_URL` 正则对**整个 URL**（含 query）再扫一次端口：URI 端口 <= 0 时
     * `portOf("http://127.0.0.1/img?u=http://x:3080/x")` 会把 query 里内嵌 URL 的 3080 当成
     * 请求端口返回——而请求实际发往 80。[subresourceOriginAllowed] / [webUiPortAllowed] /
     * [adoptionPortMatches] 等门用它判端口，等于对 expectedPort=3080 的页面**放行**（端口走私）。
     *
     * 取严方向：解析不出权威段端口（URI 抛异常、端口缺省、显式 0）→ `null`，
     * 由调用方按**拒**处理（各门的"取不出端口 = 不采信"口径）。
     */
    fun portOf(url: String): Int? =
        runCatching {
            val p = java.net.URI(url).port
            if (p > 0) p else null
        }.getOrNull()

    /**
     * ★ F2（R31）：取 host（只取 `java.net.URI`，**不回退正则**）。
     *
     * 回退正则会重演 `portOf` 的老问题面：解析不出权威段时给出一个"看起来像"的 host 更像
     * 误采信。这里取严——取不到就是 `null`，由 [adoptionHostIsLoopback] 判 false。
     * 实测（JDK 17）：`http://my_host:3080/…` 的 `getHost()` 是 null（`_` 非法），
     * `http://[::1]:3080/…` 是 `[::1]`（**带方括号**），`http://user@127.0.0.1:…` 是 `127.0.0.1`。
     */
    fun hostOf(url: String?): String? = runCatching {
        url?.let { java.net.URI(it).host }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun tokenOf(url: String): String? =
        Regex("""[?&]token=([A-Za-z0-9_\-]+)""").find(url)?.groupValues?.getOrNull(1)
}

/** 进程与 pid 文件相关的小工具（孤儿进程清理用） */
object ProcessUtil {

    /**
     * ★ SP-01：tmp 文件名里的单调计数器（见 [atomicWriteText] 的 tmp 唯一性理由）。
     *
     * 用计数器而不是只靠纳秒：`System.nanoTime()` 在部分内核/虚拟化环境下精度只有毫秒级，
     * "同一线程同一毫秒连写两次"会撞名 —— 两个写者共用一个 tmp 文件，就把原子替换退化成
     * "抢同一个缓冲区"（先关掉的那个会被后者 rename 走，内容可能来自另一次写）。
     */
    private val TMP_NAME_SEQ = AtomicLong(0)

    /** [atomicWriteText] 的尝试次数（理由见那里：吸收瞬时 rename 冲突，Android 上第一次即成功） */
    private const val ATOMIC_WRITE_ATTEMPTS = 3

    /** [atomicWriteText] 重试间隔（瞬时冲突的窗口是微秒级，10ms 足够且不会拖慢启动路径） */
    private const val ATOMIC_WRITE_RETRY_DELAY_MS = 10L

    /** `Throwable` → `Exception`：把 `Files.move` 抛出的 `Error` 形态也折进统一出口，避免丢根因 */
    private fun asException(t: Throwable): Exception =
        t as? Exception ?: RuntimeException(t.toString(), t)

    /**
     * ★ SP-01（场景 B / TOCTOU）：「读 pid 文件 → 判归属 → delete」这三步必须串行，否则
     * 判完到删之间另一线程可能刚好写入了新 pid，删掉的仍是新进程那份。
     *
     * 锁的纪律（照 round35/36 的结论，别往临界区里加东西）：
     * - 临界区里**只**做一次几十字节的文件读 + 一次 delete（微秒级），不做日志、不做网络探活、
     *   不调用 [DshRuntime] 的同步方法 —— 它是**叶子锁**，与对象监视器没有任何嵌套方向，
     *   所以不存在死锁路径。
     * - 写侧只在 **commit 点（rename）** 上进这把锁（见 [atomicWriteText] 的 `commitUnderLock`），
     *   **不覆盖** tmp 写入与 `fd.sync()`（那可能是毫秒级，会拖住 stop 的收尾）。
     *   这样场景 B 才真正闭合：一次写要么发生在"读之前"（读到的就是新 pid ⇒ 判据拒绝删），
     *   要么发生在"删之后"（文件被重新原子创建）。中间不存在"判完→删掉新文件"的缝。
     */
    private val PID_FILE_LOCK = Any()

    /**
     * pid 文件内容。
     *
     * ★ BL-135（R16/fix4）：新增 [url] 字段（默认 null，旧文件反序列化天然兼容 —— GSON 对缺字段
     * 置 null）。这是"认领孤儿后手里没有 token"问题的修复载体：dsh 的 token 是**进程级**的，
     * 只在该进程启动时打印过一次（`dsh web: http://127.0.0.1:P/?token=X`），App 重启认领孤儿时
     * 无法从任何地方恢复它（日志已脱敏、dsh 自身不落盘 URL）—— 于是认领态的 state.url 只能是
     * 裸 URL，外跳浏览器（首访无 cookie）必然 401。把**最后一个带 token 的 URL** 随 pid 文件
     * 一起持久化（该文件的生命周期与进程一一对应：写于 fork/就绪、删于停止/退出/清理），
     * 认领时读回即可让外跳/重载拿到有效 token。
     *
     * 安全口径：文件在实例私有目录（`<filesDir>/dsh/instances/<id>/dsh.pid`），与
     * `dsh-node.pid`/实例日志同级，不新增暴露面；token 换代后旧值随文件删除/覆盖而消失。
     */
    data class PidMeta(val pid: Long, val port: Int, val url: String? = null)

    /**
     * ★ SP-01（round37）：把 [text] **原子地**写到 [f]（tmp + rename），而不是 `f.writeText`。
     *
     * 为什么必须换掉 `writeText`：它是"开 → 截断到 0 字节 → 写 → 关"，中间存在"路径存在、
     * 内容为空/半截"的瞬时态。掉电会留下那种残留；更要紧的是**并发读者**会看到它 ——
     * 而 pid 文件的旧读法把"读不出"折成 `null`，旧删除判据又把 `null` 解释成"不存在 ⇒ 可删"，
     * 于是读到瞬时态的一方会删掉**正在被写的那份**（见 [PidFileRead] 的表）。
     * tmp+rename 之后，目标路径只剩"旧的完整内容"或"新的完整内容"两种状态，**不存在中间态**。
     *
     * 实现细节（每条都有具体理由）：
     * - **同目录**的 tmp：`rename(2)` 只在同一文件系统内原子。跨目录/跨盘的 rename 会退化成
     *   "复制 + 删"，那就又有中间态了，所以 tmp 必须与目标同级。
     * - **tmp 名唯一**（pid + 线程 id + 纳秒）：多个线程同时写同一实例的 pid 文件时（`startLocked`
     *   刚写完 `onProcessLine` 又刷新、认领回写、stop 收尾），共用一个 `.tmp` 名会互相踩掉对方的
     *   内容 —— 那等于把"原子替换"变成"两个写者抢一个缓冲区"。
     * - **`fd.sync()`**：`writeText` 只 close 不 fsync，掉电时"rename 成功但内容还是空的"就是这种
     *   漏法（同 `DshInstances.writeManifest` 的 C-06 结论）。
     * - **文件权限 0600**：`FileOutputStream` 新建文件是 0666 & ~umask（真机通常 0600，但不保证）。
     *   pid 文件里带 token（BL-135），App 私有目录之外不再加一层就不该依赖 umask。所以在 **tmp 上**
     *   显式 `setReadable/setWritable(owner only)`（rename 会把权限一起带过去），把"只有本 App 能读"
     *   钉死。
     * - **rename 失败**：重试有限次后删 tmp 并**抛出真实原因**，由调用方留痕（[writePidFile] /
     *   [writeTokenUrlFile] 内部已 runCatching + 日志，控制流与 BL-046 一致：失败照旧不抛给调用方）。
     *   **绝不**回退成"直接原地写目标"—— 那正是本次要消除的中间态窗口。
     *
     * 为什么要重试：原子替换在部分文件系统/平台上会**瞬时**失败 —— Windows 上目标被另一个进程
     * 以不带 `FILE_SHARE_DELETE` 的句柄打开时，`MoveFileEx` 返回 `AccessDeniedException`
     * （单测宿主上实测并发写有约 25% 命中这一条）。Android/Linux 上 `rename(2)` 不受读者影响
     * （第一次必成），所以这段重试在真机上几乎不会被执行；它存在的意义是"不把一次瞬时冲突当成
     * 写入失败"，同时保持"失败要有可读的原因"。
     *
     * @return 成功时恒为 `true`；失败**抛 [IOException]**（带最后一次的真实原因）。签名保留
     *         `Boolean` 是为了让调用点读起来仍是"一次写入动作"，但真正的失败信号走异常 ——
     *         别退化成"返回 false 吞掉根因"（那正是 BL-046 要防的静默失败）。
     */
    fun atomicWriteText(f: File, text: String): Boolean {
        val dir = f.parentFile
        val bytes = text.toByteArray(Charsets.UTF_8)
        var lastError: Exception? = null
        // 3 次：第 1 次在 Android 上就成功；多出来的两次只用于吸收瞬时冲突。
        repeat(ATOMIC_WRITE_ATTEMPTS) { attempt ->
            // tmp 名每次尝试都唯一：单调计数 + 线程 id + 纳秒。三项都要 ——
            // 计数器兜住"同一线程同一毫秒连写两次"（有些内核的 nanoTime 精度只有毫秒级，会撞名）；
            // 线程 id 兜住"不同线程在同一纳秒"；纳秒让诊断日志里的文件名自带时序。
            val seq = TMP_NAME_SEQ.incrementAndGet()
            val tmpName = "${f.name}.tmp.$seq.${Thread.currentThread().id}.${System.nanoTime()}"
            val tmp = if (dir != null) File(dir, tmpName) else File("$tmpName")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    // 掉电语义：内容先落盘，再让 rename 生效（顺序反过来就会出现"空文件已就位"）
                    out.fd.sync()
                }
                // 0600：先建再改权限（FileOutputStream 建出来的权限受 umask 影响，不可依赖）
                runCatching {
                    tmp.setReadable(false, false)
                    tmp.setReadable(true, true)
                    tmp.setWritable(false, false)
                    tmp.setWritable(true, true)
                }
                // 同目录 rename = 原子替换：目标路径上只会出现"旧的完整内容"或"新的完整内容"。
                // 优先 Files.move(ATOMIC_MOVE)：POSIX 上与 rename(2) 等价，Windows 上也能覆盖已存在
                // 的目标（实测 `File.renameTo` 在 Windows 上"目标已存在"直接返回 false，而单测就跑在
                // Windows 上）。它抛异常时再试 renameTo —— 老文件系统/受限目录下那是最后一条路。
                //
                // ★ SP-01 场景 B：**commit 点与删除判据共用 PID_FILE_LOCK**（见那把锁的 KDoc）。
                //   只把 rename 这一瞬间纳入临界区（微秒级）；tmp 写入与 fd.sync 留在锁外，
                //   否则一次落盘就能把 stop 的收尾拖住。
                val moveFailure = synchronized(PID_FILE_LOCK) {
                    runCatching {
                        Files.move(
                            tmp.toPath(), f.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                        )
                    }.exceptionOrNull()
                }
                if (moveFailure == null) return true
                // renameTo 的退路同样要在锁内（它也是 commit 点）
                val renamed = synchronized(PID_FILE_LOCK) { tmp.renameTo(f) }
                if (renamed) return true
                lastError = lastError ?: asException(moveFailure)
            } catch (e: Exception) {
                // 写 tmp 就失败（磁盘满 / 目录不可写）：重试也没用，但保持同一出口
                lastError = lastError ?: e
            } finally {
                // 无论成败：tmp 不许残留（成功时 mv 已经把它移走，这里的 delete 是 no-op）
                runCatching { tmp.delete() }
            }
            if (attempt < ATOMIC_WRITE_ATTEMPTS - 1) {
                runCatching { Thread.sleep(ATOMIC_WRITE_RETRY_DELAY_MS) }
            }
        }
        // 失败：抛出可读原因，由调用方 runCatching 留痕。绝不回退成原地写。
        throw IOException("atomic replace failed for ${f.name}: ${lastError?.message ?: "unknown"}")
    }

    fun writePidFile(instanceId: String, pid: Long, port: Int, url: String? = null) {
        // BL-046：失败必须留痕（R12-A2-8 点名）—— 这条文件是"孤儿认领/清理"的唯一凭证，
        // 静默失败 = 该实例的后台残留从此无人能认领/清理，事后只能靠"端口被占"反推。
        // 控制流不变（失败照旧吞掉，不抛给调用方）。
        runCatching {
            val f = DshPaths.instancePidFile(instanceId)
            f.parentFile?.mkdirs()
            // BL-135：url 只存**带 token 的**那种（调用方保证）；裸 URL / null 一律不存
            //（裸 URL 存进去对认领无益，反而让"文件里有没有可用的 token"这个判据变模糊）。
            val json = JsonUtils.GSON.toJson(
                PidMeta(pid, port, url?.takeIf { UrlScanner.tokenOf(it) != null })
            )
            // ★ SP-01：原子替换（见 [atomicWriteText]）。这句是"并发读者看不到 0 字节瞬时态"的**唯一**
            //   保证 —— 换回 writeText 就复活了表里最后一格。失败时它会抛，交给下面的 runCatching 留痕。
            atomicWriteText(f, json)
        }.onFailure { e ->
            DshLogBus.appendFor(
                instanceId,
                "[runtime] writePidFile failed for pid=$pid port=$port: ${e.message}; " +
                    "orphan adoption/cleanup will not be available for this instance"
            )
        }
    }

    /**
     * R17（H1/H2/A1 根治）：**当前进程 token URL 侧车文件的读写**（认领恢复的第二恢复源）。
     *
     * 写点：`onProcessLine` 抓到带 token URL 时（不依赖 pid 解析成功 —— 那是 pid 文件 url 字段
     * 覆盖不到的真机常态）；PID 文件 url 字段仍是第一恢复源（同一次写入也照写）。
     * 读点：`adoptOrphan` 在 pid 文件 url 与 start-log 扫描之后、回落裸 URL 之前。
     * 删除点：stop/退出/killStale 的收尾（与 pid 文件同批）——防"死进程的旧 token 冒充"。
     * 读到后一律经探活（三步链的最后一道闸）。
     */
    fun writeTokenUrlFile(instanceId: String, url: String) {
        runCatching {
            val f = DshPaths.instanceTokenUrlFile(instanceId)
            f.parentFile?.mkdirs()
            // ★ SP-01：同样走原子写。侧车没有 pid 概念，不存在 compare-and-delete，但**读**它的人
            //   （`adoptOrphan` → `readTokenUrlFile`）会把"读到半截"当成"没有侧车"从而回落到更弱的
            //   恢复源（裸 URL / 401）。原子替换让"读到"永远是完整 URL。
            atomicWriteText(f, url)
        }.onFailure { e ->
            DshLogBus.appendFor(
                instanceId,
                "[runtime] writeTokenUrlFile failed: ${e.message}; token recovery after process " +
                    "death will rely on the start logs only"
            )
        }
    }

    fun readTokenUrlFile(instanceId: String): String? {
        val f = DshPaths.instanceTokenUrlFile(instanceId)
        if (!f.isFile) return null
        return runCatching { f.readText().trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() && UrlScanner.tokenOf(it) != null }
    }

    /**
     * 删掉实例的 token URL 侧车文件。**返回是否真的删干净了**。
     *
     * ★ R49 RELIABILITY P0-3：原来返回 `Unit` 且内部裸 `runCatching` —— 调用方拿不到任何结果，
     *   于是"清理失败"与"清理成功"在日志里长得一模一样。改成返回 Boolean：
     *   文件本来就不存在也算成功（那是幂等目标态）。
     */
    fun deleteTokenUrlFile(instanceId: String): Boolean {
        val f = DshPaths.instanceTokenUrlFile(instanceId)
        // ★ P0-2：脚本侧的 token URL 文件（dsh-token-url.script）与本侧车成对清理。
        //   两者缺一，死代次的明文 token 就会留在实例目录里。
        val script = DshPaths.instanceScriptTokenUrlFile(instanceId)
        return runCatching {
            (!f.isFile || f.delete()) and (!script.isFile || script.delete())
        }.getOrDefault(false)
    }

    /**
     * 读一个 pid 文件并把**三态**分开（★ SP-01）。[parse] 返回 null 表示"内容不可用"。
     *
     * 泛型版供 `dsh.pid`（JSON）与 `dsh-node.pid`（`"<pid> <port>"` 纯文本）共用 —— 两个文件都
     * 有同一个前提错误要修：它们都是**先截断后写**（`File.writeText` / 脚本的 `> "$NODE_PID_FILE"`），
     * 中间存在"路径存在、内容为空/半截"的瞬时态，而旧的两态读法把它折成 `null`（= 不存在）。
     */
    fun <T> readStateOf(f: File, parse: (String) -> T?): PidFileRead<T> {
        // 先 exists 再 isFile：目录/符号链接之类的存在物**不是** Missing（那是"读不出"，不是"没文件"）
        if (!f.exists()) return PidFileRead.Missing
        if (!f.isFile) return PidFileRead.Unreadable
        val text = runCatching { f.readText() }.getOrNull() ?: return PidFileRead.Unreadable
        // 空白 = 截断写的瞬时态（"截断到 0 字节"那一步）或掉电残留。显式判而不是交给 parse：
        // 让"为什么是 Unreadable"在代码里可读，而不是藏在某个解析器的容错行为里。
        if (text.isBlank()) return PidFileRead.Unreadable
        return PidFileRead.Present(parse(text) ?: return PidFileRead.Unreadable)
    }

    /**
     * 读 pid 文件，把"不存在"与"读不出"分开（★ SP-01）。
     *
     * 旧实现 [readPidFile] 把两者都折成 `null`，于是下游无法区分
     * "没有文件（删一下无妨）" 与 "文件正在被写（删了就是删掉新进程那份）"。
     * 判据见 [pidFileMayBeDeleted]。
     */
    fun readPidFileState(instanceId: String): PidFileRead<PidMeta> =
        readStateOf(DshPaths.instancePidFile(instanceId)) { text ->
            runCatching { JsonUtils.fromNonNullJson(text, PidMeta::class.java) }.getOrNull()
        }

    /** 旧的两态读法（`null` = 不存在**或**读不出）。只留给"拿来做乐观重读"的调用方。 */
    fun readPidFile(instanceId: String): PidMeta? =
        (readPidFileState(instanceId) as? PidFileRead.Present)?.value

    /**
     * R17（H1/H2 根治）：从 start-dsh.sh 的**实时日志文件**里恢复带 token 的 URL 候选。
     *
     * 背景：`start-dsh.sh`（fix2 至今逐版同构）把 node 的原始输出写进
     * `${TMPDIR}/dsh-start-<pid>.log`（脚本退出时删除）；`/tmp` 在宿主侧映射到
     * `<cacheDir>/dsh/tmp`（见 ProotCommand 的 `--bind`），tmp 不可写时落到
     * `$INSTANCE_DIR/dsh-start-<pid>.log`（宿主侧 = 实例目录）。node 打印的那一行
     * `dsh web: http://127.0.0.1:P/?token=X` 因此**在 App 私有目录里有一份明文**——
     * 进程活着（认领场景）时这份文件也活着。
     *
     * 恢复出的候选**必须再经 [Probe.tokenUrlIsLive] 探活**（303=有效）才可采信：
     * 文件可能是上一代次残留。本函数只负责"找出全部候选、新的在前"，不负责判定。
     *
     * 读取有界（每个文件最多读 4MiB：token 行出现在输出前段；超大文件只读头部，
     * 避免把长会话期间的输出整读进内存）。去重、按文件 mtime 降序（新的更可能是活代次），
     * 总量上限 [MAX_TOKEN_URL_CANDIDATES]。
     *
     * @param tmpDir 宿主侧 `cacheDir/dsh/tmp`（[DshPaths.TMP_DIR]）
     * @param instanceDir 宿主侧实例目录（[DshPaths.instanceDir]；脚本的 fallback 落点）
     * @param expectedPort 只接受**监听端口等于它**的候选 —— `/tmp` 是跨实例共享的，
     *   别的实例的日志文件也在那里；不过滤就可能把别的实例的 token URL 写进本实例的
     *   state/pid 文件（串台）。认领场景"本实例的活进程"必然监听 [PidMeta.port]，
     *   按端口过滤是精确且廉价的隔离判据。
     */
    fun recoverTokenUrlsFromStartLogs(tmpDir: File, instanceDir: File, expectedPort: Int): List<String> {
        val out = LinkedHashSet<String>()
        // ★ P0-2：脚本侧 token URL 文件（实例目录，0600）是脱敏日志之后的新恢复源。
        //   它由 start-dsh.sh 的 awk 分流器在 dsh 打印 token URL 时写入；与日志候选同一道门
        //   （端口 + 回环）且同样有界读取。放在日志之前：它属于本实例、没有跨实例串台问题。
        runCatching {
            val scriptTokenFile = File(instanceDir, DshPaths.SCRIPT_TOKEN_URL_FILE_NAME)
            if (scriptTokenFile.isFile) {
                val text = readBoundedText(scriptTokenFile)
                text.lineSequence().forEach { line ->
                    UrlScanner.findAuthenticatedUrl(line)?.let { url ->
                        if (adoptionCandidateAllowed(url, expectedPort) &&
                            out.size < MAX_TOKEN_URL_CANDIDATES
                        ) {
                            out += url
                        }
                    }
                }
            }
        }
        val files = mutableListOf<File>()
        runCatching {
            tmpDir.listFiles { f -> f.isFile && f.name.startsWith("dsh-start-") && f.name.endsWith(".log") }
                ?.let { files += it }
        }
        runCatching {
            instanceDir.listFiles { f -> f.isFile && f.name.startsWith("dsh-start-") && f.name.endsWith(".log") }
                ?.let { files += it }
        }
        if (files.isEmpty()) return out.toList()
        files.sortedByDescending { it.lastModified() }
            .take(MAX_START_LOG_FILES)
            .forEach { file ->
                if (out.size >= MAX_TOKEN_URL_CANDIDATES) return@forEach
                runCatching {
                    val text = readBoundedText(file)
                    // 逐行扫（与 onProcessLine 同一解析器，口径一致）；端口+回环双重过滤防跨实例
                    // 串台与 rootfs 内投毒（★ F2 / R31）：`/tmp` 对 rootfs 可写，只比端口时任意主机
                    // 的候选都能进列表。这里与 `tryCandidate` 共用 [adoptionCandidateAllowed]。
                    text.lineSequence().forEach { line ->
                        UrlScanner.findAuthenticatedUrl(line)?.let { url ->
                            if (adoptionCandidateAllowed(url, expectedPort) &&
                                out.size < MAX_TOKEN_URL_CANDIDATES
                            ) {
                                out += url
                            }
                        }
                    }
                }
            }
        return out.toList()
    }

    /** 有界读：超过 [MAX_START_LOG_READ_BYTES] 只读头部（token 行在输出前段）。 */
    private fun readBoundedText(file: File): String {
        val len = file.length()
        return if (len <= MAX_START_LOG_READ_BYTES) {
            file.readText()
        } else {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val buf = ByteArray(MAX_START_LOG_READ_BYTES)
                val n = raf.read(buf)
                String(buf, 0, n, Charsets.UTF_8)
            }
        }
    }

    /** 恢复候选的上限（探活有超时代价，数量要有界） */
    private const val MAX_TOKEN_URL_CANDIDATES = 6

    /** 一次恢复最多扫几个日志文件（按 mtime 新的在前） */
    private const val MAX_START_LOG_FILES = 8

    /** 单文件最多读多少字节（token 行在前段；防超大文件整读） */
    private const val MAX_START_LOG_READ_BYTES = 4 * 1024 * 1024

    /** BL-149：`dsh-start-*.log` 的最长保留龄（7 天）；仅对"不在最新 keep 份"的文件生效（见 [pruneStartLogs]） */
    private const val PRUNE_START_LOG_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * ★ BL-149：轮转清理 `dsh-start-*.log`（**明文 token 日志**，无上限残留的修复）。
     *
     * 事实：`start-dsh.sh` 把 node 的原始输出写 `${TMPDIR}/dsh-start-<pid>.log`（宿主侧 =
     * [DshPaths.TMP_DIR]，cacheDir 下；tmp 不可写时回落**实例目录**）—— 脚本只在**正常退出**
     * 路径自删（含超时/失败路径），被 SIGKILL（App 被杀、proot 被宿主 KILL）后残留；全仓此前
     * 无第二删除方。该文件含 dsh 启动时打印的 `http://127.0.0.1:P/?token=X` **明文 token**
     * （R17/fix5 起它同时是认领恢复的候选源之一，不能一禁了之，所以是"轮转"而不是"禁用"）。
     *
     * 语义（**双保险，顺序要紧**）：
     * 1. 两类目录（共享 tmp + 本实例目录）的 `dsh-start-*.log` 合并，按 mtime **降序**；
     * 2. 最新 [keep] 份**永不删** —— 正在跑的实例的日志必然在这一档里（它刚被创建/刚有输出写入，
     *    全场最新），这一步就是"不删现场、不毁恢复源"的保证；
     * 3. 只在 `drop(keep)` 的候选中**再**删 mtime 早于 7 天的 —— "keep 内永不按 7 天规则删"，
     *    否则"启动很久、之后 node 无输出（mtime 陈旧）的**活**实例"的日志可能被当成老文件删掉
     *    （毁掉它的恢复源）。顺带：最近写入的文件（10 分钟内）由 7 天规则自然覆盖 —— 不可能被删。
     *
     * 容错（全部静默 + 计数，绝不抛）：目录不存在 / `listFiles` 抛异常 / 文件被并发删除
     * （`delete()` 返回 false、mtime 读成 0）都容忍；仅当 mtime **已知**（>0）且确实早于 7 天
     * 才尝试删 —— "不确定就不删"。
     *
     * @return 实际删掉的份数（调用方据此决定要不要记一行日志）
     */
    fun pruneStartLogs(tmpDir: File, instanceDir: File, keep: Int = 6): Int {
        val files = mutableListOf<File>()
        runCatching {
            tmpDir.listFiles { f -> f.isFile && f.name.startsWith("dsh-start-") && f.name.endsWith(".log") }
                ?.let { files += it }
        }
        runCatching {
            instanceDir.listFiles { f -> f.isFile && f.name.startsWith("dsh-start-") && f.name.endsWith(".log") }
                ?.let { files += it }
        }
        if (files.size <= keep) return 0
        val cutoff = System.currentTimeMillis() - PRUNE_START_LOG_MAX_AGE_MS
        var deleted = 0
        files.sortedByDescending { it.lastModified() }
            .drop(keep.coerceAtLeast(0))
            .forEach { f ->
                runCatching {
                    val m = f.lastModified()
                    // m == 0：文件已被并发删掉（或 mtime 读不到）→ 跳过，不计数、不抛
                    if (m > 0 && m < cutoff && f.delete()) deleted++
                }
            }
        return deleted
    }

    /**
     * 删除实例的 proot pid 文件（K03 compare-and-delete，★ SP-01 三态版）。
     *
     * 两个修复点：
     * 1. **判据改三态**：旧口径 [pidFileBelongsTo] 把"读不出"也当成"不存在 ⇒ 可删"，而"读不出"
     *    的典型成因正是"另一个线程正在写这份文件"—— 于是迟到退出的一方会删掉**新进程刚写的**
     *    那份。现在 [pidFileMayBeDeleted] 对 [PidFileRead.Unreadable] 一律返回 false（保守不删）。
     * 2. **读-判-delete 放进 [PID_FILE_LOCK]**（场景 B 的 TOCTOU）：即使判据全对，三步之间被别的
     *    线程插进来写入新 pid，第三步仍会删错。锁是 `ProcessUtil` 私有的**叶子锁**（持锁期间不获取
     *    其它锁、只做几十字节的文件 IO），与 `DshRuntime` 的对象监视器互不嵌套，不会死锁。
     *
     * [expectedPid] 传 0（拿不到自己的 pid）时等价于"文件里只要不是 0 就不删"，天然不会误删新进程。
     *
     * @return 是否真的删掉了（调用方一般不关心；`false` 也包含"本来就没有文件"）
     */
    fun removePidFile(instanceId: String, expectedPid: Long): Boolean =
        compareAndDelete(
            readState = { readPidFileState(instanceId).map { it.pid } },
            expectedPid = expectedPid,
            onDelete = { DshPaths.instancePidFile(instanceId).delete() },
        )

    /**
     * compare-and-delete 的**通用内核**（★ SP-01）：在同一把叶子锁里完成「读 → 判 → 删」。
     *
     * 抽出来是为了让 `dsh.pid`（JSON，本文件写）、`dsh-node.pid`（`"<pid> <port>"`，脚本写）与
     * 它们的 token 侧车共用**同一份**判据与同一把锁 —— 这几个文件有同一个前提错误（先截断后写），
     * 分裂成几套判据必然有一边漏。
     *
     * @param readState 三态读取（[ProcessUtil.readPidFileState] / `readNodePidFileState`）
     * @param onDelete 判据为真时要删的东西（调用方给，锁内执行，只许做文件删除）
     * @return 判据是否为真（`true` 时 [onDelete] 已执行）
     */
    fun compareAndDelete(
        readState: () -> PidFileRead<Long>,
        expectedPid: Long,
        onDelete: () -> Unit,
    ): Boolean = synchronized(PID_FILE_LOCK) {
        runCatching {
            if (pidFileMayBeDeleted(readState(), expectedPid)) {
                onDelete()
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    fun isAlive(pid: Long): Boolean {
        if (pid <= 0) return false
        return File("/proc/$pid").exists() || runCatching {
            android.os.Process.sendSignal(pid.toInt(), 0); true
        }.getOrDefault(false)
    }

    fun cmdline(pid: Long): String? = runCatching {
        File("/proc/$pid/cmdline").readText().replace('\u0000', ' ')
    }.getOrNull()

    suspend fun kill(
        pid: Long,
        graceMillis: Long = 5000,
        expectNode: Boolean = false,
        logInstanceId: String? = null
    ) = withContext(Dispatchers.IO) { killBlocking(pid, graceMillis, expectNode, logInstanceId) }

    /**
     * [kill] 的阻塞版。
     *
     * **为什么要有阻塞版**：[DshRuntime.terminateNodeProcess] 是普通（非 suspend）函数，用它按 pid
     * 收掉 rootfs 内 node 时要阻塞等 TERM→KILL 的宽限期。它的调用点（启动前的孤儿清理、[DshRuntime.stop]
     * 的收尾协程、认领巡检）都在 IO 线程上执行（见 [DshRuntime.start] 的 `withContext(Dispatchers.IO)`
     * 与各 `scope.launch`），阻塞等待是安全的；但这段等待**不再持有对象监视器**（BL-007：已从
     * `@Synchronized` 的 [DshRuntime.startLocked] 临界区移出），所以不会再拖住 stopIf / 二次 start。
     *
     * @param logInstanceId 这次终止是**为哪个实例**做的（用于日志归属）。给 id = 该实例的流；
     *                      null = 全局流（调用方也说不清是哪个实例时，宁可归全局也不要猜）。
     */
    fun killBlocking(
        pid: Long,
        graceMillis: Long = 5000,
        expectNode: Boolean = false,
        logInstanceId: String? = null
    ) {
        if (!isAlive(pid)) return
        // ★ 身份校验（第五轮修复）：pid 是会被系统复用的。停止"认领来的孤儿进程"时（PidHandle），
        // 我们手里只有一个上次记下的 pid；如果那个进程早就退出了、pid 又被别的进程用掉，
        // 直接发 SIGTERM/SIGKILL 就会误杀无辜。cmdline 能读到就必须确认它是 proot，否则放手。
        // [expectNode] = true 时改为确认"它是我们 rootfs 内的 node"（B10 按 pid 终止 node 用）。
        //
        // ★ fix12（E3-N-11）：判据收进顶层纯函数 [shouldSignal]，且 `cmd == null` **不再放行**
        //   —— 旧实现把"读不到"当通过，等于把不确定当确定，会盲发 TERM→KILL（pid 复用即误杀）。
        val cmd = cmdline(pid)
        if (!shouldSignal(pid, cmd, expectNode)) {
            // 实例级（有归属时）：这条"没杀成"的线索属于发起终止的那个实例 —— 它的实例页上
            // 只有"停止"却看不到下文，就会以为停干净了（而 pid 其实还在，下次启动可能端口冲突）。
            logFor(
                logInstanceId,
                "[runtime] pid=$pid 无法确认归属（cmdline=${if (cmd == null) "unreadable" else "mismatch"}），拒绝发信号"
            )
            // ★ 不再 removePidFileByPid(pid)：拿不到身份就不该丢掉唯一的把手。
            //   pid 文件是"下次还能按它再试一次"的唯一线索；删了，若那个 pid 真是我们的进程
            //   （只是这一瞬间 /proc 读不到），就再也找不回来了。
            return
        }
        // ★ R49 RELIABILITY P0-1：两条 sendSignal 原来都是裸 runCatching（失败全静默）。
        //   失败的真实成因有两种，都不可忽略：
        //     · SecurityException —— Android 12+ 对非本应用 UID 发信号受限，而"认领态"的 pid
        //       可能已被系统回收到别的 UID；
        //     · SELinux 拦截 / pid 已变成非法值。
        //   静默的后果：信号根本没发出去，代码继续往下走，最终 [verifyProotGone] 只打印
        //   "停止后 proot 仍存活（两段宽限后仍未退出）" —— **只有结果、没有原因**。
        //   同文件的 [killStale]（:4165）与 ProotProcessExecutor 早就补了 onFailure（BL-046），
        //   唯独这条主停止链漏了。
        runCatching { android.os.Process.sendSignal(pid.toInt(), 15) } // SIGTERM
            .onFailure { e ->
                logFor(logInstanceId, "[runtime] SIGTERM failed for pid=$pid: ${e.javaClass.simpleName}: ${e.message}")
            }
        val deadline = System.currentTimeMillis() + graceMillis
        while (System.currentTimeMillis() < deadline && isAlive(pid)) {
            Thread.sleep(200)
        }
        if (isAlive(pid)) {
            runCatching { android.os.Process.sendSignal(pid.toInt(), 9) } // SIGKILL
                .onFailure { e ->
                    logFor(
                        logInstanceId,
                        "[runtime] SIGKILL failed for pid=$pid (进程仍然存活，停止不会成功): " +
                            "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
        }
        removePidFileByPid(pid)
    }

    /** 日志归属的小工具：[instanceId] 为空时进全局流（不猜实例） */
    private fun logFor(instanceId: String?, line: String) {
        if (instanceId == null) DshLogBus.append(line) else DshLogBus.appendFor(instanceId, line)
    }

    private fun removePidFileByPid(pid: Long) {
        runCatching {
            File(DshPaths.INSTANCES_DIR).listFiles()?.forEach { dir ->
                // ★ SP-01：走 [ProcessUtil.removePidFile] 的三态 compare-and-delete（同一个叶子锁 +
                //   同一份判据），而不是自己 `isFile && read == pid && delete()` —— 裸的三步之间有
                //   TOCTOU，且"读不出"在这里会被 `?.pid == pid` 判成 false（保守方向对，但也漏掉了
                //   "文件是我的、只是瞬时读不出"这条会永久滞留的情况）。集中到一个实现，别让同一
                //   判据在这份文件里出现第二套。
                ProcessUtil.removePidFile(dir.name, pid)
            }
        }
    }

    /**
     * App 冷启时清理"上次进程被系统杀掉后留下的孤儿"。
     * 只清理 cmdline 里确实是我们这个实例的 proot 进程，避免误伤。
     *
     * ★ BL-046 判定（读全调用链后定）：SIGKILL 直发**保持不变**，只补失败日志。依据：
     * 唯一调用点是 [DshRuntime.start] fork 前的清理段，且紧下一行就是 [DshRuntime.terminateNodeProcess]
     * —— "proot 被 SIGKILL 来不及 kill_all_tracees、rootfs 内 node 可能残留"这一已知缺口，
     * 有 `dsh-node.pid` 这条确定性兜底（R12-A2-8 原文也据此把它定性为"兜底清理"）。升级为
     * "SIGQUIT→等→KILL"三段式只在"node pid 文件也缺失"的边角上多救一层，代价却是给启动路径
     * 加一段秒级等待（与 BL-047"启动别被清理拖住"的方向相反）；且该边角的后果（孤儿 node
     * 占端口）已有端口避让（`resolveLaunchPort`）兜底，有界。故行为不动，仅加日志（R-LOG）。
     *
     * ★ 这两行保持**全局**：它属于"pid 文件 + 孤儿进程"这套跨实例的清理机制
     *   （`removePidFileByPid` 会扫所有实例目录找同一个 pid），是启动器在整理**进程现场**，
     *   而不是某个实例自己跑出来的输出。放到实例流里会让实例页混进"别人的 pid 被忽略"这种
     *   与它无关的行。
     */
    fun killStale(instanceId: String) {
        val meta = readPidFile(instanceId) ?: return
        if (!isAlive(meta.pid)) {
            removePidFile(instanceId, meta.pid)
            return
        }
        val cmd = cmdline(meta.pid) ?: ""
        if (cmd.contains("proot") && cmd.contains(instanceId)) {
            DshLogBus.append("[runtime] 清理实例 $instanceId 的残留进程 pid=${meta.pid}")
            runCatching { android.os.Process.sendSignal(meta.pid.toInt(), 9) }
                .onFailure { e ->
                    DshLogBus.append(
                        "[runtime] killStale SIGKILL failed for pid=${meta.pid} (instance=$instanceId): ${e.message}"
                    )
                }
        } else {
            DshLogBus.append("[runtime] pid=${meta.pid} 已不属于本实例，忽略")
        }
        removePidFile(instanceId, meta.pid)
    }
}
