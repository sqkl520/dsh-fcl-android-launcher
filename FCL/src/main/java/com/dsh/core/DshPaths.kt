package com.dsh.core

import android.content.Context
import android.os.StatFs
import java.io.File

/**
 * dsh 启动器的集中路径定义，仿 [com.tungsten.fclauncher.utils.FCLPath] 的组织方式。
 *
 * 目录布局（都在 App 私有目录内，无需存储权限）：
 * ```
 * <filesDir>/dsh/
 *   rootfs/            解压后的 proot Linux rootfs，所有实例共享。
 *                      发行版/版本以 assets 内 `rootfs/version` 为准（当前是 Debian bookworm 派生），
 *                      别在这里写死某个发行版名 —— 换底座时那行注释不会跟着改。
 *   proot/             assets 方案的 proot 二进制解压目录（推荐走 jniLibs，见 DshBootstrap；
 *                      方案 B 下这里只剩 PLACEHOLDER，真二进制在 jniLibs）
 *   scripts/           setup-node-dsh.sh / start-dsh.sh
 *   npm-cache/         所有实例共享的 npm 缓存（经 NPM_CONFIG_CACHE 指给容器内的 npm，
 *                      重复安装同一版本不必重下依赖树）
 *   logs/runtime.log   运行日志（DshLogBus 落盘）。⚠️ **不是**固定 1MB 上界：轮转要先读全文，
 *                      峰值内存随文件实际体积增长，见 DshLogBus.rotateIfTooBig 的 KDoc。
 *   instances/         每个 dsh 实例一个子目录，互相隔离
 *     <instanceId>/
 *       node_modules/   该实例安装的 @deepseek-ai/dsh 及依赖
 *       package.json
 *       home/           DSH_HOME：会话、配置、profile、免登录 cookie
 *       workspace/      agent 的工作目录（proot 内 chdir 到这里）
 *       dsh.pid         运行中的 proot 进程 pid（用于清理孤儿进程）
 *   instances.json     实例清单元数据（DshInstances 持久化）
 * <cacheDir>/dsh/
 *   tarballs/          **当前没有写入方**：本对象会把它 mkdirs 出来，但启动器自己不解压 npm
 *                      tarball（安装一律交给容器内的 `setup-node-dsh.sh`）。保留定义是给将来
 *                      自带下载器留位 —— 别据此推断"这里会有下载中的临时文件"。
 *   tmp/              proot / rootfs 内 /tmp 的宿主目录
 * ```
 *
 * 说明：真正在 rootfs 内的绝对路径由 proot 的 -w/-r/--bind 决定，
 * 这里存的是安卓文件系统里的宿主路径（会通过 proot bind 暴露给 rootfs）。
 *
 * ⚠️ 各目录的**体积不在本文件里许诺**：`node_modules` 与 npm 缓存的大小随 dsh 版本与依赖树变化。
 *   空间门槛的唯一权威是 [com.dsh.core.DshBootstrap.requiredFreeBytes]（那里有实测出处）。
 */
object DshPaths {

    /** dsh 根目录：<filesDir>/dsh */
    lateinit var ROOT_DIR: String
        private set

    /** 共享 rootfs 解压目录 */
    lateinit var ROOTFS_DIR: String
        private set

    /** 所有实例的父目录 */
    lateinit var INSTANCES_DIR: String
        private set

    /** 实例清单元数据文件 */
    lateinit var INSTANCES_MANIFEST: String
        private set

    /** 下载临时目录（cacheDir 下，系统可回收） */
    lateinit var TARBALL_CACHE_DIR: String
        private set

    /** proot 打包脚本所在目录（从 assets 解压出来的一份，供实例复用） */
    lateinit var SCRIPTS_DIR: String
        private set

    /** 共享 npm 缓存目录（挂在 rootfs 内 /opt/dsh/npm-cache） */
    lateinit var NPM_CACHE_DIR: String
        private set

    /** 运行日志文件（DshLogBus 落盘） */
    lateinit var LOG_FILE: String
        private set

    /** proot 用的宿主临时目录（挂在 rootfs 内 /tmp） */
    lateinit var TMP_DIR: String
        private set

    /**
     * [loadPaths] **跑过没有** —— 注意不是"目录可用不可用"。
     *
     * 语义刻意定得这么窄：它存在的目的是让 [com.dsh.core.DshInstances] / [com.dsh.core.DshLogBus]
     * 那些守卫能在 JVM 单测（没有 Android Context、从不调 [loadPaths]）里安全地跳过磁盘访问，
     * 而不是判断"目录建出来了"。判"可用"请用 [isUsable]。
     *
     * ⚠️ [loadPaths] 里 mkdirs 失败时**仍然会把它置 true**（失败只走返回值）。所以读它为 true
     *    **不蕴含**下面那些 `lateinit` 路径指向的目录真实存在。
     */
    var isLoaded: Boolean = false
        private set

    /**
     * 初始化所有路径并创建目录。
     *
     * @return 创建失败时的可读原因（成功为 null）。失败要显式告诉用户，而不是等到后面
     *         在 proot 里抛一堆看不懂的错（磁盘满/权限异常等）。
     *
     * ## 调用方必须看返回值 —— 这是本函数唯一的失败通道
     *
     * 函数本身**不抛**：失败只进返回值。所以"调了就算成功"是错的用法。冷启动链上有一条
     * 结构性缺口：[com.tungsten.fcl.FCLApp] 的 `initStep(String, Runnable)` 收的是 `Runnable`，
     * **没有地方放返回值**，于是主链路这一次调用的失败被丢弃（它只捕 Throwable）。后果是
     * mkdirs 失败后 [isLoaded] 照样为 true，各处 `if (!isLoaded)` 守卫全部放行，故障被推迟到
     * proot 里表现为"找不到脚本"。要真正修它得改 FCLApp 的调用形状（不在本文件职责内）。
     *
     * ## 幂等与副作用
     *
     * 可反复调用（多个 Activity 的 onCreate 都会调）：路径字段按 context 重算、目录 mkdirs 幂等。
     * 末尾会 [DshLogBus.attachFile]，同样幂等（同一路径不重复做截断 IO）。
     *
     * ⚠️ `context.filesDir` / `context.cacheDir` 在存储未挂载时会**抛**（这是本函数唯一会抛的来源，
     *   在 [isLoaded] 被置位**之前**）—— 那正是冷启动链要把每一步单独包住的理由。
     */
    @JvmStatic
    fun loadPaths(context: Context): String? {
        val filesDir = context.filesDir.absolutePath
        ROOT_DIR = "$filesDir/dsh"
        ROOTFS_DIR = "$ROOT_DIR/rootfs"
        INSTANCES_DIR = "$ROOT_DIR/instances"
        INSTANCES_MANIFEST = "$ROOT_DIR/instances.json"
        SCRIPTS_DIR = "$ROOT_DIR/scripts"
        NPM_CACHE_DIR = "$ROOT_DIR/npm-cache"
        LOG_FILE = "$ROOT_DIR/logs/runtime.log"
        TARBALL_CACHE_DIR = "${context.cacheDir.absolutePath}/dsh/tarballs"
        TMP_DIR = "${context.cacheDir.absolutePath}/dsh/tmp"

        val failed = mutableListOf<String>()
        listOf(ROOT_DIR, ROOTFS_DIR, INSTANCES_DIR, SCRIPTS_DIR, NPM_CACHE_DIR, TARBALL_CACHE_DIR, TMP_DIR)
            .forEach { d ->
                val f = File(d)
                if (!f.exists() && !f.mkdirs() && !f.isDirectory) failed += d
            }
        isLoaded = true
        // 日志落盘位置就绪后立刻绑定（进程崩了也能事后取证）
        runCatching { DshLogBus.attachFile(File(LOG_FILE)) }
        return if (failed.isEmpty()) null else failed.joinToString(", ")
    }

    /**
     * [ROOT_DIR] 指向的目录**真的存在**吗 —— 与 [isLoaded] 的分工是"可用"vs"跑过"。
     *
     * ⚠️ 它**不能**替代 [isLoaded] 做"未初始化兜底"，两者不可互换：
     * - [isLoaded] 为 false 时本函数返回 false，**不抛**（`&&` 短路，不会碰 `lateinit`）；
     * - 但 [isLoaded] 为 true 而 `ROOT_DIR` **没被赋过值**时，本函数会抛
     *   `UninitializedPropertyAccessException`。这条路径是真实存在的：JVM 单测靠反射只把
     *   `isLoaded` 置 true（例如 `DshInstancesPersistenceTest` / `R31Fix227Test`），`ROOT_DIR`
     *   不一定设。所以**给生产代码当守卫用它时，要确认 `isLoaded` 为 true 一定伴随 `ROOT_DIR` 已赋值**
     *   （只有走 [loadPaths] 才有这个保证）。
     *
     * 目前**无调用点**：它是为"mkdirs 失败仍置 isLoaded"这个缺口准备的安全网（见 [isLoaded] 的
     * ⚠️），但接线要改 main 侧全部 7 处 `DshPaths.isLoaded` 判断（6 处 `if (!…)` 提前返回 +
     * 1 处 `if (…)` 分支）的语义边界，属行为变更，尚未做。别以为是死代码
     * 就删掉 —— 它是那个缺口的现成判据。
     */
    fun isUsable(): Boolean = isLoaded && File(ROOT_DIR).isDirectory

    /**
     * ★ F1（R31 / `slice-03-security-F1`）：把 `instanceId` 折成**单个路径分量**。
     *
     * 合法 id（`DshInstances.buildId` 的 `inst-<ms>-<seq>-<hex>`）与收编来的目录名**原样返回**
     * ⇒ `instanceDir` 对它们逐字节恒等，`id ↔ 目录名` 仍是 identity 映射（无需持久化）。
     * 取「合法路径分量」而不是 id 语法（别改成 `^inst-\d+-\d+-[0-9a-f]+$`）：`File.listFiles()` /
     * `File.name` 的名字永远非空、不等于 `.`/`..`、不含分隔符，语法白名单会把历史/手工恢复目录名
     * 挡在门外、静默打断收编（`G2-a` 的假绿）。
     */
    fun safeInstanceDirName(instanceId: String): String {
        val s = instanceId.map { if (it == '/' || it == '\\' || it == '\u0000') '_' else it }.joinToString("")
        return if (s.isEmpty() || s == "." || s == "..") "_$s" else s
    }

    /** F1：`instanceId` 是否已是单个合法路径分量（= [safeInstanceDirName] 的恒等点） */
    fun isSafeInstanceIdComponent(instanceId: String): Boolean = instanceId == safeInstanceDirName(instanceId)

    /**
     * 某实例的根目录。
     *
     * ★ F1（R31）：`File(parent, child)` **不解析也不拒绝** `..`，原样拼接时含 `../` 的 id 在操作
     *   系统层面会越出 [INSTANCES_DIR]（本文件中所有实例作用域路径都由本函数派生 —— 别在这里
     *   绕过它另拼一份）。合法分量**行为完全不变**；越界形态折回本目录内且**不抛异常** ——
     *   清单被手工改坏时让界面还能打开。
     */
    fun instanceDir(instanceId: String): File = File(INSTANCES_DIR, safeInstanceDirName(instanceId))

    /**
     * 某实例在 **guest（proot 内）** 的根路径，如 `/opt/dsh/instances/<id>`。
     *
     * ★ R49 / BL-251：这个函数的存在就是为了**消灭第二份拼接**。
     *
     * 改造前各调用点自己拼一遍（`DshRuntime` / `DshInstaller` 都拼过），用的是**裸
     * `instance.id`**；而宿主侧所有路径都过 [safeInstanceDirName]（把 `/` `\` `NUL` 折成 `_`）。
     * 现在它们都收敛到本函数；`R49InstallPathDivergenceTest` 用源码断言钉住"必须走本函数"，
     * 别改回裸拼。
     *
     * 正常 id（`inst-<ms>-<seq>-<hex>`）下两者一致，所以这个缺陷长期不可见。但
     * [com.dsh.core.DshInstances] 收编孤儿目录时用 `id = it.name` 直接接受目录名，
     * 而 `File.name` 只排除 `/`、**不排除 `\`**（Linux 上 `\` 是合法文件名字符）：
     *
     * ```
     * id = "weird\name"
     *   宿主找   instances/weird_name      （折叠后）
     *   guest 找 /opt/dsh/instances/weird\name  （裸拼）
     * ```
     *
     * ⇒ 实例永远起不来，日志报 `No such file or directory`，而用户在文件管理器里看到的是
     * `weird_name`，两边对不上、极难诊断。
     *
     * 现在 guest 侧也过 [safeInstanceDirName]：**宿主与 guest 共用同一个折叠函数**，不可能再漂。
     * 而 [com.dsh.core.ProotCommand.build] 的 bind 是 `--bind=<宿主 ROOT_DIR>:/opt/dsh` —— bind 的是
     * 宿主目录树，所以 guest 侧看到的名字本来就是宿主侧折叠后的文件名，改后反而**更正确**。
     */
    fun instanceGuestDir(instanceId: String): String =
        "${ProotCommand.GUEST_ROOT}/instances/" + safeInstanceDirName(instanceId)

    /** 某实例的 DSH_HOME（会话/配置/cookie 都在这，重装 dsh 也不丢） */
    fun instanceHome(instanceId: String): File = File(instanceDir(instanceId), "home")

    /**
     * agent 工作目录。
     * **改进点**：原来 proot 的工作目录固定是 rootfs 内的 `/root`，而 rootfs 是"可被重新解压覆盖"的
     * 共享底座——一旦底座升级重解压，agent 在里面写的文件全没了。现在给每个实例一个宿主侧的
     * `workspace/` 目录，bind 进 rootfs 并 chdir 进去，重装/升级都不丢。
     */
    fun instanceWorkspace(instanceId: String): File = File(instanceDir(instanceId), "workspace")

    /**
     * 实例内 dsh 包的相对路径。
     *
     * ★ 从 `private` 提到 `internal`（fix12 / C6 判据）：[com.dsh.core.resolveLaunchTarget] 是纯函数，
     *   故意不收 instanceId 而收目录（不依赖 DshPaths 的静态状态、能用假目录单测），它需要这个
     *   常量拼自己的树。此前那里抄了一份字面量 —— 常量散落正是本轮 S1 要消灭的东西。
     */
    internal const val INSTANCE_DSH_REL = "node_modules/@deepseek-ai/dsh"

    /**
     * 实例**自己**的 dsh 包目录（绝不回退预装）。payload 同 [INSTANCE_DSH_REL]。
     *
     * ★ 为什么需要它（而不是一律用 [effectiveDshDir]）：`effectiveDshDir` 是"启动时到底跑哪份包"
     *   的解析器，它会在实例没有包时**回退到预装**；但"这个实例装好了没"必须只看它**自己**的树 ——
     *   否则"请求 0.2.1、自己的树是半棵、预装是 0.1.6"的实例会被判成有包可跑，卡片说就绪、
     *   启动却按另一份版本跑。修 fix12 的判据统一（Round 25 §2.1）时，判官要分别拿
     *   "自己的树"和"预装"两份事实，所以这里只给"自己的那份"。
     */
    fun ownDshDir(instanceId: String): File = File(instanceDir(instanceId), INSTANCE_DSH_REL)

    /**
     * rootfs 内**预装** dsh 包的相对路径。
     *
     * ★ 必须与 `setup-node-dsh.sh` 的 `DSH_PREINSTALL_DIR`（默认 `/opt/dsh-preinstalled`）
     * 和 `start-dsh.sh` 的三级入口解析保持一致 —— 改一处必须三处同步。
     * 宿主路径 = `<ROOTFS_DIR>/opt/dsh-preinstalled/...`（rootfs 解压后即可读到）。
     */
    const val PREINSTALLED_DSH_REL = "opt/dsh-preinstalled/node_modules/@deepseek-ai/dsh"

    /**
     * 该实例**实际生效**的 dsh 包目录（判断「装好了没」「能不能启动」的权威依据）。
     *
     * 解析顺序（与 `start-dsh.sh` 的入口解析一致）：
     * 1. 实例自己的 `node_modules/@deepseek-ai/dsh`（多版本隔离，优先）
     * 2. rootfs 内预装的 `/opt/dsh-preinstalled/...`（阶段 D-1 的优化：命中预装版本时
     *    `setup-node-dsh.sh` 直接 `DONE source=preinstalled` 并**跳过下载**，
     *    此时实例目录里根本没有 node_modules —— 只查实例路径会把装好的实例误判成
     *    「未安装/BROKEN」，实例永远无法 READY，也永远无法启动）
     * 3. 两处都没有时返回实例内的预期路径（错误信息/日志据此定位）
     *
     * 抽成「接受目录参数」的纯函数便于单测（见 `DshCoreLogicTest`）。
     *
     * ★ fix12（Round 25 §2.1）：注意本函数**按 `package.json`** 判目录，而 `start-dsh.sh` 的入口
     *   解析**按 `lib/bin.js`** 判目录 —— 一份"有 package.json、没有 lib/bin.js"的半棵树在本函数
     *   眼里是"有"，在脚本眼里是"没有"（于是回退预装）。这条错位就是"卡片说就绪、启动跑起来
     *   却是另一份包"的来源。fix12 起**启动路径不再用它**，改用 `resolveLaunchTarget`
     *   （判定与 `DshInstances.planRepair` 严格同口径）。
     *
     * ⚠️ 现存调用点**只剩一个生产用途**：`DshInstaller` 判"这次安装到底把包装到了哪棵树"
     *   （先看脚本回报的 `source=preinstalled`，命中才用本函数取那棵预装树）。**安装空间预算
     *   （`nodeModulesBudgetBytes`）刻意不用它** —— 那里用 [ownDshDir] 单独判，因为本函数会
     *   回退预装、拿它算预算会把"要自己下载"误判成"已经有包了"。
     *   别把这两处又合并回去：它们要回答的是两个不同问题（"包在哪" vs "要下多少"）。
     */
    fun effectiveDshDir(instanceDir: File, rootfsDir: File): File {
        val inInstance = File(instanceDir, INSTANCE_DSH_REL)
        if (File(inInstance, "package.json").isFile) return inInstance
        val preinstalled = File(rootfsDir, PREINSTALLED_DSH_REL)
        if (File(preinstalled, "package.json").isFile) return preinstalled
        return inInstance
    }

    fun effectiveDshDir(instanceId: String): File =
        effectiveDshDir(instanceDir(instanceId), File(if (isLoaded) ROOTFS_DIR else ""))

    /**
     * 该实例实际生效的 dsh `package.json`（实例内优先，其次 rootfs 预装）。
     *
     * ★ fix12（V1 §5-5）：**零调用点** —— 启动判据已改由 [com.dsh.core.resolveLaunchTarget]
     *   （它按 `lib/bin.js` 判、且与 `planRepair` 同口径），这个包装连同
     *   [effectiveDshBinJs] 一起成了 S1 想要消灭的那种"第四套口径"。保留定义（不删）是因为
     *   它是 [effectiveDshDir] 的语义说明；标 `@Deprecated` 是为了让**下一个人**在 IDE 里
     *   一眼看到"别再用它写新判据"，而不是再分裂出第五套。
     */
    @Deprecated(
        "fix12: 判据请用 resolveLaunchTarget / planRepair；本函数会回退预装，用它判'装好了没'会复活预装冒充",
        ReplaceWith("DshPaths.ownDshDir(instanceId)")
    )
    fun effectiveDshPackageJson(instanceId: String): File =
        File(effectiveDshDir(instanceId), "package.json")

    /** 该实例实际生效的 dsh 入口 `lib/bin.js`（实例内优先，其次 rootfs 预装）。见 [effectiveDshPackageJson] 的说明。 */
    @Deprecated(
        "fix12: 判据请用 resolveLaunchTarget / planRepair；本函数会回退预装",
        ReplaceWith("DshPaths.ownDshDir(instanceId)")
    )
    fun effectiveDshBinJs(instanceId: String): File =
        File(effectiveDshDir(instanceId), "lib/bin.js")

    /** 运行中 proot 进程的 pid 文件（孤儿进程清理用） */
    fun instancePidFile(instanceId: String): File = File(instanceDir(instanceId), "dsh.pid")

    /**
     * R17（H1/H2/A1 根治）：实例的**当前进程 token URL 侧车文件**（认领恢复的第二恢复源）。
     *
     * 为什么需要它（X4 红队 A1）：主恢复源 start-dsh.sh 的实时日志在 `<cacheDir>/dsh/tmp` ——
     * **cacheDir 可被系统在任意时刻回收**（且脚本在 node 死亡路径会删日志）；pid 文件的 url
     * 字段又依赖"pid 解析成功"（真机曾长期拿不到 pid）。本文件补上最后一块：
     * - 落在**实例目录**（filesDir，系统不回收），与 `dsh-node.pid` 同级；
     * - `onProcessLine` 抓到带 token URL 时**无条件写**（不依赖 pid 解析成功）；
     * - 生命周期与实例绑定：停止/killStale 清理时删除；进程被系统杀（App 也死）时留存 ——
     *   这正是认领场景要读的。
     * - 读到后仍须**探活**（内容可能属上一代次死进程）——由 `DshRuntime.adoptOrphan` 把关。
     *
     * 内容 = 完整 URL（`http://127.0.0.1:<port>/?token=<token>`），纯文本单行。
     * 安全口径同 [instancePidFile]（App 私有目录）；token 换代时被覆盖/随清理删除。
     */
    fun instanceTokenUrlFile(instanceId: String): File =
        File(instanceDir(instanceId), "dsh-token-url.txt")

    /**
     * ★ P0-2：**脚本侧**的 token URL 文件（start-dsh.sh 的 awk 分流器写）。
     *
     * 与 [instanceTokenUrlFile]（宿主侧车，`dsh-token-url.txt`）分开：宿主用原子 tmp+rename 写
     * 侧车，脚本用 shell 追加写本文件 —— 两个写者共用一个路径会互相覆盖。本文件只由脚本写、
     * 宿主只读（[com.dsh.core.ProcessUtil.recoverTokenUrlsFromStartLogs]），生命周期随脚本进程：
     * 正常停止/超时/信号退出时删除，被 SIGKILL 后残留的下一次启动/认领由脚本重写或由宿主清理。
     * 内容 = 原始 token URL（与脚本 stdout 上那条 `dsh web:` 行同源）；权限由脚本以 umask 077
     * 建出并 chmod 600。它落在**实例目录**（不是共享 /tmp），不参与 `dsh-start-*.log` 轮转。
     */
    fun instanceScriptTokenUrlFile(instanceId: String): File =
        File(instanceDir(instanceId), SCRIPT_TOKEN_URL_FILE_NAME)

    /** ★ P0-2：脚本侧 token URL 文件名 —— 与 `start-dsh.sh` 的 `SCRIPT_TOKEN_URL_FILE` 逐字一致 */
    const val SCRIPT_TOKEN_URL_FILE_NAME = "dsh-token-url.script"

    /**
     * 旧的运行期明文凭据文件（`credentials.env`）。
     *
     * ⚠️ **已废弃**：启动器不再管理 API Key（Key 归 dsh 自己管，存在实例 home 的
     * `.credentials.yaml` 里），所以**没有任何功能会读它**。这两个函数保留的唯一用途是
     * [com.dsh.core.DshInstances] 的 `cleanupLegacyCredentialFiles()` ——
     * 就地升级上来的旧安装里可能还躺着一个**明文 Key**，那份清理按这两个函数取路径。
     *
     * 真要下线时，请连同那份清理一起删（它不是死代码），别只删函数。
     */
    fun instanceLegacyCredentials(instanceId: String): File =
        File(instanceDir(instanceId), "credentials.env")

    /** 旧版 Keystore 加密后的 API key 密文（同上，已废弃，仅供清理逻辑取路径） */
    fun instanceCredentialsEnc(instanceId: String): File =
        File(instanceDir(instanceId), "credentials.enc")

    /** proot 二进制解压目录（assets 方案；jniLibs 方案则在 nativeLibraryDir） */
    fun prootDir(): File = File(ROOT_DIR, "proot")

    /**
     * 解析 proot 主程序路径：优先用 jniLibs 打包（nativeLibraryDir 自带执行位，最稳），
     * 回退到 assets 解压目录（[DshBootstrap] 解压并加执行位）。
     *
     * 注意：targetSdk>=29 起，App 私有数据目录里的可执行文件受 W^X/SELinux 限制，
     * assets 方案在多数新机型上会 exec 失败，所以 jniLibs 方案实际是首选。
     * @param nativeLibDir 传入 FCLPath.NATIVE_LIB_DIR；该字段可能为空（FCLPath 未初始化），
     *                     这里容忍 null 并直接走回退路径（原来会 NPE）。
     */
    fun resolveProotBin(nativeLibDir: String?): File {
        if (!nativeLibDir.isNullOrEmpty()) {
            val inJni = File(nativeLibDir, "libproot.so")
            if (inJni.isFile) return inJni
        }
        return File(prootDir(), "libproot.so")
    }

    /** proot loader 路径，规则同 [resolveProotBin] */
    fun resolveProotLoader(nativeLibDir: String?): File {
        if (!nativeLibDir.isNullOrEmpty()) {
            val inJni = File(nativeLibDir, "libproot-loader.so")
            if (inJni.isFile) return inJni
        }
        // 回退名与 jniLibs 主路径统一用连字符（K36）：实际文件名是 libproot-loader.so，
        // 旧的下划线 libproot_loader.so 恒指向不存在的文件。
        // （方案 B 下 proot/loader 一律走 jniLibs，assets 的 proot/ 仅存 PLACEHOLDER，
        //  故此回退分支实际不会命中；保留它只为与 resolveProotBin 对称，并容忍 nativeLibDir 为空。）
        return File(prootDir(), "libproot-loader.so")
    }

    /**
     * busybox 路径：jniLibs 的 `libbusybox.so`（nativeLibraryDir 有执行位，可在 W^X 下 execve）。
     * rootfs 内的 `/bin/busybox` 通常是指向它的软链（由 DshBootstrap 建立）。
     */
    fun resolveBusybox(nativeLibDir: String?): File {
        if (!nativeLibDir.isNullOrEmpty()) {
            val inJni = File(nativeLibDir, "libbusybox.so")
            if (inJni.isFile) return inJni
        }
        return File(prootDir(), "libbusybox.so")
    }

    /** rootfs 是否看起来可引导（必须有 /bin/sh 或 /usr/bin/env） */
    fun rootfsLooksUsable(): Boolean {
        if (!isLoaded) return false
        return rootfsLooksUsable(File(ROOTFS_DIR))
    }

    /**
     * 同上，但检查**指定目录**。
     * ★ 第十一轮：`ProotCommand.preflight()` 收 `rootfsDir` 参数却调用无参版本（看的是
     * [ROOTFS_DIR]），传非默认 rootfs 时预检结论会失真。现在预检用这个重载，参数与判据一致。
     */
    fun rootfsLooksUsable(root: File): Boolean =
        File(root, "bin/sh").exists() ||
            File(root, "usr/bin/env").exists() ||
            File(root, "bin/busybox").exists()

    // --- 磁盘 ---------------------------------------------------------------

    /** filesDir 所在分区剩余空间（字节） */
    fun freeSpaceBytes(): Long = runCatching {
        val stat = StatFs(File(ROOT_DIR.ifEmpty { "/data" }).absolutePath)
        stat.availableBytes
    }.getOrDefault(-1L)

    /**
     * 递归统计目录体积（IO 线程用；UI 展示"占用"）。
     *
     * ★ BL-102：**不跟随目录符号链接**。`walkTopDown()` 默认把指向目录的 symlink 当目录递归
     * （B1c 实测：造 link→real 环会重复计入甚至成环），而实例目录含 agent 可写的
     * workspace/home —— 一个自引用链接就能让遍历膨胀。`onEnter` 对**起始目录也调用**、
     * 返回 false 即剪枝（B1c 实验确认），对环天然安全；npm 默认 copy、node_modules 无正常
     * symlink 需求，展示语义无损。Kotlin stdlib 无 `File.isSymbolicLink`，用 NIO
     * （API 26+，与 minSdk 匹配无需守卫）。
     */
    fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown()
            .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .forEach { f -> if (f.isFile) total += f.length() }
        return total
    }

    /**
     * 可读的体积文本。
     *
     * ★ BL-034：`"%.1f".format(...)` 默认用系统 locale，小数点会在部分 locale 下渲染成逗号
     * （`1,5 MB`）—— 体积数字与文件名的可复制性都被破坏。显式钉 `Locale.US`。
     */
    fun formatSize(bytes: Long): String = when {
        bytes < 0 -> "—"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(java.util.Locale.US, bytes / 1024.0 / 1024.0)
        else -> "%.2f GB".format(java.util.Locale.US, bytes / 1024.0 / 1024.0 / 1024.0)
    }
}
