package com.dsh.core

import com.dsh.fcl.androidlauncher.R

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一份 dsh 树的磁盘事实（只读快照）。
 *
 * ★ fix12（Round 25 §2.2）：把"装好了没"从五套互相矛盾的口径收成一个纯函数的输入。
 *   [readError] 必须是"读 package.json 时抛异常"（EIO / 权限 / 同名目录），
 *   **不是**"文件不存在"（后者是 [hasPackageJson] == false）；两者混同会让"磁盘一时读不了"
 *   被当成"没装"，进而把状态改错、把目标版本擦掉。
 */
data class InstallFacts(
    // package.json 里的 version；解析不出 = null
    val version: String?,
    val hasPackageJson: Boolean,
    val hasBinJs: Boolean,
    // 读 package.json 时抛异常（EIO/权限）——区别于"文件不存在"
    val readError: Boolean = false
) {
    /** 与 DshInstaller.isInstallComplete(dir, null) 完全等价 */
    val complete: Boolean get() = version != null && hasBinJs
}

/** repair 对单个实例的裁决（纯数据，日志/写盘由调用方做） */
data class RepairPlan(
    // 写入 dshVersion 的值；null = 保持原值（不覆盖）
    val version: String?,
    val state: DshInstance.State,
    // true = 本次不动它（磁盘读失败，事实不明；宁可保留旧结论也不猜）
    val keepAsIs: Boolean = false,
    // 日志用，英文
    val reason: String = ""
)

/**
 * requested = null / 空白 / "latest" / 与 actual 相等 ⇒ 视为匹配（与 isInstallComplete 的 null 语义一致）。
 *
 * "latest" 之所以算匹配：它是界面上的"最新版"这个 tag，不是精确版本号；预装的是什么就是什么。
 * null 之所以算匹配：旧清单/新建实例没有目标版本，预装完整时它本来就"能跑"（收编孤儿目录的口径）。
 *
 * ★ R2b-A1-2（fix12 收尾）：**空白串也算匹配**。原来只有 null 算，于是
 *   `dshVersion = ""`（手工编辑 / 回滚留下的脏值）在这一侧判"不匹配 ⇒ NOT_INSTALLED"，
 *   而 `resolveLaunchTarget` 的 `takeIf { isNotBlank() }` 判"没有具体请求 ⇒ 放行预装" ——
 *   同一台实例，卡片说未安装、点启动却能跑。两套判据必须逐序等价，
 *   所以这里把"空/纯空白"与 null 归成同一档（语义上都是"没有目标版本"）。
 */
fun versionMatches(requested: String?, actual: String?): Boolean =
    requested == null || requested.isBlank() || requested == "latest" ||
        (actual != null && requested == actual)

/**
 * 新建实例的**首选端口**（R27 / P0-C）。
 *
 * ## 为什么不再用 0（交给系统随机分配）
 *
 * dsh 的会话 cookie 名里编进了 `host:port`（`browser-auth.ts:106-107` 的
 * `cookieName = 'dsh-auth-' + base64url(sha256(authority))`，authority 含端口）。
 * 端口一变 ⇒ cookie 名变 ⇒ **浏览器里那条 30 天有效的 cookie 直接作废**，
 * 外部浏览器只能退回一次性 token —— 而 token 每次进程启动都会重新生成，于是必然过期。
 *
 * 也就是说：**端口稳定 = 外部浏览器可以长期免认证**。这条把"随机端口"换成"稳定端口"，
 * 是让「复制一条链接给浏览器用」这件事真正可行的前提。
 *
 * ## 规则
 * - 从 [PORT_RANGE_START] 起按序号递增（序号来自实例 id 里的 `seq`，见 [buildId]）；
 * - 撞上已用端口时**线性探测**（+1，最多试 [PORT_PROBE_ATTEMPTS] 次）；
 * - 全部撞满则**回落到 0**（交给系统分配）—— 宁可这次不稳定，也不要让新建实例失败。
 *
 * ## 为什么仍然可能变成 0
 * 端口是"首选值"不是"保证值"：真正 bind 时若已被别的 App 占用，
 * `DshRuntime.resolveLaunchPort` 会退避并回写新端口（既有逻辑，不动）。
 * 本函数只保证**我们自己**不会把同一个端口分配给两个实例。
 *
 * @param seq 该实例的进程序列号（正数）
 * @param taken 当前所有实例已占用的端口（含 0，0 表示"未固定"，应被跳过）
 */
fun preferredPort(seq: Int, taken: Set<Int>): Int {
    if (seq <= 0) return 0
    var candidate = PORT_RANGE_START + (seq % PORT_RANGE_SIZE)
    repeat(PORT_PROBE_ATTEMPTS) {
        if (candidate !in taken && candidate > 0) return candidate
        candidate = if (candidate >= PORT_RANGE_START + PORT_RANGE_SIZE - 1) {
            PORT_RANGE_START
        } else {
            candidate + 1
        }
    }
    return 0
}

/** 首选端口段的起点（避开常见服务端口；38501 这个数就落在这个段里）。 */
const val PORT_RANGE_START = 38500

/** 首选端口段的大小（每个实例一个槽位）。 */
const val PORT_RANGE_SIZE = 500

/** 撞端口时的线性探测次数上限。 */
const val PORT_PROBE_ATTEMPTS = 20

/**
 * 从实例 id 里取序号。
 *
 * id 形如 `inst-<ms>-<seq>-<hex>`（[buildId]）。序号用来给新实例分配**互不相同**的
 * 首选端口起点（[preferredPort]），所以解析失败时返回 0（⇒ `preferredPort` 回落到 0，
 * 即"交给系统"）—— 宁可这个实例端口不固定，也不要因为 id 形态意外而崩溃。
 */
fun seqOf(id: String): Int =
    id.split('-').getOrNull(2)?.toIntOrNull() ?: 0

/**
 * 一个实例启动时该用哪个目录当 `HOME`（rootfs 内绝对路径）。
 *
 * ## 为什么需要它
 *
 * dsh 的目录选择器（`dsh-host-directory-picker-browse`）打开对话框时用 `homedir()`（= `$HOME`）
 * 当初始目录，而它的 `list()` **只返回目录**（`dirent.isDirectory() || isSymbolicLink()`）。
 * 所以 `HOME` 指向"存在但没有任何子目录"的地方时，用户看到的就是**一个空框** ——
 * 这正是"选择工作区目录加载不出来"的真正原因（R27 诊断）。
 *
 * 两个历史教训（都踩在同一个坑上）：
 * - `HOME=/root`：rootfs 的 `/root` 只有 `.profile`/`.bashrc`，**零子目录** ⇒ 空框；
 * - `HOME=<instance>/workspace`（fix15）：目录**确实是空的**（只 `mkdirs()` 建了壳）⇒ 仍是空框。
 *
 * ## 默认值为什么是实例目录
 * `instances/<id>/` 天然含三个子目录 —— `home/`（DSH_HOME）、`workspace/`（agent 工作目录）、
 * `node_modules/`（dsh 本体）⇒ 列表非空，且 `workspace/` 就在第一屏，点进去就是目标目录。
 *
 * ## 自定义值
 * 用户可在实例设置里把 `HOME` 指到别处（例如整个 `instances/` 根）。
 * 值必须是 **rootfs 内绝对路径**（以 `/` 开头）：相对路径会让 `homedir()` 解析到 proot 的
 * 当前工作目录，行为随 `-w` 变化而变化 —— 那种"看起来能用但换个启动方式就变"的配置不接受。
 *
 * @param instancePathInRootfs 实例目录在 guest 内的绝对路径（如 `/opt/dsh/instances/<id>`）
 * @param custom 用户自定义值（[DshInstance.homeDir]），可为 null
 * @return 实际使用的 `HOME`
 */
fun resolveHomeRootfs(instancePathInRootfs: String, custom: String?): String {
    val trimmed = custom?.trim()
    // 只接受 guest 内绝对路径；非绝对 / 空白一律回落默认值（而不是拼出一个可疑路径）。
    if (trimmed.isNullOrEmpty() || !trimmed.startsWith("/")) return instancePathInRootfs
    // 去掉尾随斜杠，避免 HOME=/x/ 这类值在拼 `${HOME}/.config` 时出现双斜杠
    // （多数程序容忍，但会让日志与错误信息变得难读）。
    val normalized = trimmed.trimEnd('/').ifEmpty { "/" }
    // ★ R28（锐评 C2-8）：拒绝含 `..` 的路径。
    //
    // 这不是"防黑客"（用户填的是自己的 home，没有权限边界），而是**防歧义**：
    // `/opt/dsh/../etc` 与 `/opt/etc` 是同一个位置，但日志、报错、以及"我设了什么"
    // 的界面显示会给出两条不同的字符串 —— 出问题时用户和我看到的东西对不上。
    // 而且 dsh 的 picker 会把 `path` 原样回显在面包屑里，含 `..` 的 crumb 点回去会跳来跳去。
    //
    // 拒绝的方式是**回落默认值**（与其它非法输入一致），而不是抛异常：
    // 这个函数在 UI 的每一帧渲染里都会被调用（`homeDirText()`），抛异常会让整页崩掉。
    if (normalized.split('/').any { it == ".." || it == "." }) return instancePathInRootfs
    return normalized
}

/**
 * 把 guest 内路径换算成宿主文件系统路径（R28 / 锐评 C2-5）。
 *
 * 项目的 proot 把 `$GUEST_ROOT`（`/opt/dsh`）bind 到宿主 `DshPaths.ROOT_DIR`，
 * 其余路径走 rootfs。只有落在 `$GUEST_ROOT` 下的路径能在宿主侧直接对应到文件 ——
 * 这也正是实例目录、`workspace/`、`npm-cache/` 这些"用户会选的地方"所在的范围。
 *
 * ## 为什么需要它
 * 用户在设置里填的「启动目录」是 guest 内路径。若那个目录**不存在**，
 * dsh 的 picker 会 `opendir` 失败、返回 `directory-unreadable` —— 用户看到的是一个空框加一行
 * 12px 小字（几乎看不见），也就是**同一个坑的第三次**。所以启动前要在宿主侧把它建出来。
 *
 * @return 宿主的 [File]；路径不在 `$GUEST_ROOT` 下（即落在 rootfs 里）时返回 null ——
 *         那部分我们无权也无需创建，交给 rootfs 自己的内容。
 */
fun hostPathForGuestDir(guestPath: String, hostRootDir: File, guestRoot: String): File? {
    val root = guestRoot.trimEnd('/')
    if (guestPath == root) return hostRootDir
    if (!guestPath.startsWith("$root/")) return null
    val relative = guestPath.removePrefix("$root/").trim('/')
    if (relative.isEmpty()) return hostRootDir
    // ★ R28 / C2-C：拒绝含 dot-segment 的相对段。
    //
    // 本函数是 public 的，KDoc 里把它称作"安全边界"，但它原来只做字符串拼接 ——
    // `a/../../etc` 会逃出 `hostRootDir`。生产路径上调用方已经先过 [resolveHomeRootfs]
    // （它会拒绝 `..`），但"边界靠调用方记得先洗一遍"不是边界。这里自己再挡一次。
    if (relative.split('/').any { it == ".." || it == "." }) return null
    return File(hostRootDir, relative)
}

/** 自定义 HOME 在宿主侧该如何创建（[planHomeDirCreation] 的输出）。 */
sealed interface HomeDirPlan {    /** 目录已存在，什么都不用做。 */
    object AlreadyExists : HomeDirPlan

    /** 需要创建 [dir]（不在 `instances/` 下，安全）。 */
    data class Create(val dir: File) : HomeDirPlan

    /**
     * 拒绝创建：路径落在 `instances/` 下但不存在。
     *
     * `adoptOrphanInstanceDirs()` 会把 `instances/` 下"存在但不在清单里"的目录收编成
     * NOT_INSTALLED 实例（`DshInstances.rebuildMissingInstances:1421-1428`），
     * 且每个冷启成功出口都会跑（`:1179/1228/1237/1279`）。在这里建目录 = 凭空多出一个幽灵实例。
     */
    data class RefusePhantom(val dir: File) : HomeDirPlan

    /** 路径不在 `$GUEST_ROOT` 下（rootfs 内部）—— 我们不往解压出来的 rootfs 里写东西。 */
    object OutsideGuestRoot : HomeDirPlan
}

/**
 * 启动器自带 patch overlay 的**内容**（纯函数，BL-222）。
 *
 * ## 这是什么、为什么要它
 *
 * dsh 支持 `--patch <path>` 追加一层 patch，优先级高于 bundle / profile / `$DSH_HOME` 三层
 * （`dsh-app-boot/lib/index.js:1127-1133`，最后一层 `context.overlays`）。这一层是**启动器自己的**，
 * 不碰用户的 `cordis.patch.yml`，也不碰实例里 dsh 自己会写的 `profiles/<name>/cordis.patch.yml`。
 *
 * 为什么不能直接改 `$DSH_HOME/cordis.patch.yml`：
 * - 那是 dsh 文档里定义的**用户层**（"machine-local preferences that apply to **every** profile"），
 *   写进去会泄漏到用户的其它 profile；
 * - 我们手里没有 YAML 解析器（`FCL/build.gradle.kts` 只有 gson + kotlinx-serialization），
 *   "读→合并→写"只能靠字符串匹配，判断错一次就把用户自己的 patch 清空。
 * - `--patch` 吃的就是 YAML，而 **JSON 是合法 YAML**（实测 0.2.1-rc.2 接受），所以用 gson
 *   生成 JSON 即可，一行解析器都不用引。
 *
 * 两个实例都挂这层：每条都是"加法"，失败只影响自己那一行，不会连累启动：
 *
 * 1. **`launcher-assets`** —— 给 `/assets` 下的静态资源补 `cache-control: immutable`。
 *    dsh 的 `frontend-static` 只写 `content-type`（`dsh-host-frontend-static/lib/index.js:73`），
 *    于是外部浏览器每次导航都把整个前端重下一遍并重新 gzip。在手机上这是"打开很慢"里
 *    唯一我们这侧能真正消掉的一项。
 *    （`/plugins` 那边 dsh 自己就带 immutable 头，不用我们管。）
 * 2. **`client-hmr` 的 `pollIntervalMs` 500 → 5000** —— 它每 500ms 把全部 plugin bundle
 *    stat 一遍（在 proot 里每次 stat 都要过一次 ptrace）。**这不是"慢"的原因**，只是省电；
 *    单独做它收益最小，跟着这层顺手带上。500ms 只负责"磁盘上的 bundle 被重写"的检测
 *    （`pnpm run dev:web`），装插件走的是 `onGraphChanged` 事件，所以对终端用户零功能影响。
 *
 * ## 为什么**不**禁用 `client-hmr`
 *
 * 试过，评估后放弃：它是"在插件页装完插件、当前页面不刷新就出现"的**唯一**通路
 * （全仓只有 `dsh-client-hmr/lib/client.js:272` 一处调 `entries.sync`）。禁掉之后插件页
 * 仍会报"已生效"（那个判定看的是 boot 侧 `hmr`，`dsh-plugin-manager/lib/index.js:2360-2381`），
 * 用户会看到"装好了、显示已生效、页面上没有"。**静默半失效比明说"要重启"更糟。**
 *
 * @param pluginGuestPath 启动器插件在 **guest 内**的绝对路径（rootfs 视角）。
 *   用绝对路径而不是相对路径：overlay 文件在实例目录、插件在 `/opt/dsh/scripts/`，
 *   两者不在同一层，相对路径会锚到 overlay 所在目录从而指错。
 */
fun launcherPatchOverlayJson(pluginGuestPath: String): String = """
[
  {
    "id": "client-hmr",
    "config": {
      "pollIntervalMs": 5000
    }
  },
  {
    "insert": [
      {
        "id": "launcher-assets",
        "name": ${jsonStringLiteral(pluginGuestPath)}
      }
    ]
  }
]
""".trimStart()

/**
 * 用户那份 overlay 文件（`launcher.patch.yml`）的解析结论（★ R49 / S-07）。
 *
 * 为什么要单独分类、而不是只看 [mergeLauncherPatchOverlay] 的返回值：合并的结果在
 * "用户文件不存在"与"用户文件坏了"这两种情况下**完全相同**（都只有启动器那两条），
 * 但对**调用方要做的动作**完全不同 —— 后者必须先备份用户的原文件，否则用户的配置
 * 在下一次启动时无声消失（真机现场见 [mergeLauncherPatchOverlay] 的 KDoc）。
 */
enum class UserOverlayState {
    /** 文件不存在 / 读失败（`existing == null`）：没有可丢的内容，不需要备份 */
    Absent,

    /** 解析成功且根是数组：正常合并，用户的条目都会保留 */
    Parsed,

    /** 存在但解析不了 / 根不是数组：用户的条目**会全部丢失**，调用方必须先备份 */
    Corrupt,
}

/**
 * 判定用户 overlay 的解析结论（纯函数，★ R49 / S-07）。
 *
 * 判据与 [mergeLauncherPatchOverlay] 内联的那段**必须一致**（同一份文本分出不同结论
 * 就是又一套口径）：能 `JsonParser.parseString` 且 `isJsonArray` 才算 [UserOverlayState.Parsed]。
 *
 * 注意这不是"最终答案"：dsh 读的是 YAML，JSON 只是它的子集。用户若写了块序列
 * （`- id: foo`）会落到 [UserOverlayState.Corrupt] —— 而那种写法是否真能被 dsh 接受
 * **尚未实测**，所以这里的 [UserOverlayState.Corrupt] 语义严格是"我们读不懂 ⇒ 合并必然
 * 丢内容"，不是"dsh 一定不接受"。备份 + 日志对两种情形都成立。
 */
fun classifyUserOverlay(existing: String?): UserOverlayState {
    if (existing == null) return UserOverlayState.Absent
    val parsed = runCatching {
        val root = JsonParser.parseString(existing)
        if (root.isJsonArray) root.asJsonArray else null
    }.getOrNull()
    return if (parsed == null) UserOverlayState.Corrupt else UserOverlayState.Parsed
}

/**
 * 把用户写坏的 overlay 文件另存一份（`<name>.bak.BAD-<毫秒>`），返回备份文件（失败为 null）。
 *
 * ★ 为什么**不**复用编辑器那套 `<name>.bak`：那个名字是"上一次保存前的内容"，
 *   会被下一次保存覆盖掉。这里要保留的是"启动器读不懂的那一份"，它必须**不与任何
 *   常规备份抢名字**，否则下一次启动就把证据冲掉了。
 *
 * ★ 为什么备份失败**不**中止写入：不写 ⇒ 文件保持坏的 ⇒ dsh 读到坏 overlay 会**直接启动失败**
 *   （见 [writeLauncherPatchOverlay] 的 KDoc），那比"丢掉用户的条目"更糟。
 *   所以两种情况都写，但备份失败必须留痕（否则用户会以为备份在那儿）。
 *
 * ★ 为什么只留**最近一份**：这个函数在**每次启动**都会跑（[writeLauncherPatchOverlay] 是
 *   启动链的一部分），而用户可能长期不改那份坏文件 ⇒ 每启动一次多一个 `.bak.BAD-*`。
 *   留最新一份就够"找回原文"这个目的（内容是同一份坏文件）；多留的只是同一段文本的副本。
 *   ⚠️ 删旧的那份是**有损**的：如果用户**每次**改一点再启动，中间那几版就没有了。
 *   取舍理由：那些中间版本来就没被任何人读过（dsh 也读不懂），而无限增长是确定的害处。
 *   删除失败静默（下次启动还会试）。
 */
internal fun backupUnparsableOverlay(target: File, nowMs: Long): File? {
    val prefix = "${target.name}.bak.BAD-"
    val backup = File(target.parentFile, "$prefix$nowMs")
    val ok = runCatching { target.copyTo(backup, overwrite = true) }.isSuccess
    if (ok) {
        // 只留最新一份（见 KDoc）。在成功备份之后做 —— 备份没成功时更不能删旧的证据。
        target.parentFile?.listFiles()?.forEach { f ->
            if (f.name != backup.name && f.name.startsWith(prefix)) runCatching { f.delete() }
        }
        DshLogBus.append(
            "[instances] 用户 overlay 解析失败，已备份到 ${backup.name} " +
                "（本次仍会写入启动器条目 —— 否则坏文件会让 dsh 启动失败）：${target.absolutePath}"
        )
        return backup
    }
    DshLogBus.append(
        "[instances] 用户 overlay 解析失败，且**备份也失败**，本次写入会丢掉其中的用户条目：" +
            "${target.absolutePath}"
    )
    return null
}

/**
 * ★ BL-246：把启动器自己那两条 overlay 与**用户在同一个文件里写的条目**合并。
 *
 * ## 缺陷（真机发现，2026-11-19）
 *
 * `--patch` 指向的文件（实例根目录的 `launcher.patch.yml`）是 dsh 的**用户可见配置入口**
 * —— 用户/文档都照着它加 provider、加插件。但 [writeLauncherPatchOverlay] 每次启动都
 * 用 [launcherPatchOverlayJson] **整份覆盖**它，于是用户写进去的东西在下次启动时无声消失。
 *
 * 真机现场：按 dsh 文档把 `llm-pi-ai` 的 `providers.mygateway` 写进这个文件、
 * 重启 dsh —— 文件被覆盖回两条内置条目，provider 消失，前端只能看到内置的 DeepSeek，
 * 用户以为是"配置没生效"或"模型不支持"。
 *
 * ## 合并规则
 *
 * 启动器**拥有**这两条（按 `id` 认领）：
 * - `{"id":"client-hmr", ...}` —— HMR 轮询间隔
 * - `{"insert":[{"id":"launcher-assets", ...}]}` —— `/assets` 缓存头插件
 *
 * 其余条目**原样保留**，且排在启动器那两条**之后**（后写的条目在 dsh 的 patch 语义里
 * 覆盖先写的同 id 配置，让用户的选择赢）。
 *
 * 文件不存在 / 解析失败 / 不是数组 ⇒ 直接用启动器那两条（**不能**因为用户文件坏了就让启动失败；
 * 这与 [writeLauncherPatchOverlay] 既有的"overlay 是优化项，失败不影响启动"同一原则）。
 *
 * ★ R49 / S-07：最后那种情况（**用户文件存在但读不懂**）在旧实现里是**纯静默**的 ——
 *   用户的条目被整份丢掉，下一次启动文件就只剩启动器那两条。现在由调用方
 *   [writeLauncherPatchOverlay] 用 [classifyUserOverlay] 判定、并先调 [backupUnparsableOverlay]
 *   把原文件另存一份再写。**本函数本身保持纯函数**（不做 IO），否则它就没法被直测。
 *
 * @param existing 现有文件内容（null = 文件不存在/读失败）
 * @return 合并后的完整 JSON 文本
 */
fun mergeLauncherPatchOverlay(pluginGuestPath: String, existing: String?): String {
    val launcherEntries = runCatching {
        JsonParser.parseString(launcherPatchOverlayJson(pluginGuestPath)).asJsonArray
    }.getOrNull()
    // 启动器自己那两条生成失败是不可能的（纯字符串模板），真发生了就退回纯静态文本 ——
    // 宁可丢掉用户的条目，也不能让 overlay 整个不可用。
    if (launcherEntries == null) return launcherPatchOverlayJson(pluginGuestPath)

    val userEntries = existing?.let { text ->
        runCatching {
            val root = JsonParser.parseString(text)
            // 只接受数组：对象/标量的形态 dsh 也不认，保留它只会让 patch 加载报错。
            if (root.isJsonArray) root.asJsonArray else null
        }.getOrNull()
    } ?: return launcherPatchOverlayJson(pluginGuestPath)

    // 按 id 认领哪些属于启动器：用户文件里若已有同 id 的条目，丢弃它、用启动器这份
    // （否则会重复注入同一个插件，dsh 加载时报 id 冲突）。
    val ownedIds = setOf("client-hmr", "launcher-assets")
    fun JsonElement.launcherOwnedId(): String? {
        if (!isJsonObject) return null
        val o = asJsonObject
        o.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?.let { if (it in ownedIds) return it }
        // 形如 {"insert":[{"id":"launcher-assets"}]} 的插入条目
        o.get("insert")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { entry ->
            if (entry.isJsonObject) {
                entry.asJsonObject.get("id")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString?.let { if (it in ownedIds) return it }
            }
        }
        return null
    }

    val merged = JsonArray()
    launcherEntries.forEach { merged.add(it) }
    userEntries.forEach { entry ->
        if (entry.launcherOwnedId() == null) merged.add(entry)
    }
    return Gson().toJson(merged)
}

/**
 * 把任意字符串变成一个 JSON 字符串字面量（含引号）。
 *
 * 只用于 [launcherPatchOverlayJson] 里那个路径 —— 它可能带 Windows 反斜杠或非 ASCII 字符。
 * 写成手写实现而不是拉 gson：这个函数要在 JVM 单测里跑，而 gson 在主模块的 classpath 上
 * 未必可用（harness 用的是编译产物 + 一组固定 jar）。
 */
internal fun jsonStringLiteral(raw: String): String {
    val sb = StringBuilder(raw.length + 8)
    sb.append('"')
    for (c in raw) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    sb.append('"')
    return sb.toString()
}

/**
 * 把 [f] 的内容**真正刷到盘上**（`fsync`，★ R49 / S-09）。
 *
 * ## 为什么是"另开一个 fd 再 sync"而不是一个流写完顺手 sync
 *
 * `File.writeText` 只 `close` 不 `fsync`：数据停在页缓存里就算"写完"了，断电时会出现
 * **rename 已经生效、内容还是旧的/空的**（丢新值 —— 不是半截，比半截更难察觉）。
 *
 * 本函数在内容写完之后另开一个 fd 调 `fsync(2)`：`fsync` 刷的是**这个 inode 的脏页**，
 * 与"是哪条 fd 写进去的"无关，所以分两步与一步的持久化语义完全相同。
 * 分成两步的唯一原因是**调用点的形状**：`R43OverlayAtomicReplaceTest` 对
 * `writeLauncherPatchOverlay` 有一条"必须先 `writeText(` 再 rename"的前置断言
 * （它靠那个字面量确认用例不是在守一个空函数），把调用点写成单一辅助函数会让那条断言失效。
 * 这是既有测试的形状约束，不是持久化语义的要求。
 */
internal fun fsyncFile(f: File) {
    // append=true：绝不能截断 —— 内容已经由 writeText 写好了，这里只负责刷盘。
    FileOutputStream(f, true).use { out ->
        out.flush()
        out.fd.sync()
    }
}

/**
 * 凭据类文件的判据（纯函数）：这类文件**不备份**、并且写完全强制 `0600`。
 *
 * ## 为什么这两类文件的待遇不同（★ R49 / S-06）
 *
 * `writeFileAtomically` 会给目标留一份 `<name>.bak`。对普通配置文件（`launcher.patch.yml`、
 * `cordis.patch.yml`）这是纯粹的好事：写坏了能回滚。但对**明文密钥**文件，`.bak` 就是
 * **第二份明文 Key**，而且：
 *
 * 1. 它**永不清理** —— 用户轮换 Key 之后，旧 Key 仍以明文长期躺在同一个目录里；
 *    而"轮换"的语义本该是"旧凭据作废"，留着它等于把轮换变成追加；
 * 2. 多一份副本 = 泄漏面翻倍（同一个目录下任何可读上下文都拿到两份历史 Key）。
 *
 * 所以判据按**文件名**（而不是调用方传参）：①这个内核的调用方是通用编辑对话框
 * （[com.dsh.ui.DshFileEditDialog]），它只认得 `target` 这一个输入；②文件名是
 * "这是不是密钥"的**唯一稳定事实** —— 靠调用方记得传 `secret = true`，漏一个就是明文泄漏，
 * 而漏传不会报错。
 *
 * 覆盖面：dsh 现存唯一的凭据文件是 `$DSH_HOME/.credentials.yaml`；同时收进历史遗留的
 * `credentials.env`（明文！）/ `credentials.enc`（启动器旧实现）—— 它们已不再被读，
 * 但用户仍可能在编辑器里打开它们（[DshInstanceSettingPage] 的文件表）。
 *
 * 另外：`.bak` **不主动删除**（已存在的那份是用户上一次保存前的数据，删除是不可逆操作）。
 */
fun isCredentialFileName(fileName: String): Boolean {
    val n = fileName.lowercase()
    return n == ".credentials.yaml" || n == ".credentials.yml" ||
        n.startsWith("credentials.") || n.startsWith(".credentials.")
}

/**
 * 生成一个**唯一**的临时文件名（★ R49 / S-08；与 `ProcessUtil.atomicWriteText` 同款）。
 *
 * 旧实现用固定名 `<target>.tmp`：两个写者共用同一个 tmp ⇒ 先 close 的那个会被后者的
 * rename 带走，落到目标上的内容可能来自**另一次写**（"原子替换退化成两个写者抢一个缓冲区"）。
 * Android 上的并发写者（`writeFileAtomically` 走 UI 对话框，`writeLauncherPatchOverlay` 走启动）
 * 目前不同刻发生，但接口本身不设防。
 *
 * 三要素**都要**（理由同 `DshRuntime.atomicWriteText` 的注释）：
 * 计数器兜住"同一线程同一毫秒连写两次"（部分内核 `nanoTime` 精度只到毫秒，会撞名）；
 * 线程 id 兜住"不同线程落在同一纳秒"；纳秒让残留文件名自带时序，便于排障。
 */
internal fun uniqueTmpName(targetName: String): String =
    "$targetName.tmp.${TMP_NAME_SEQ.incrementAndGet()}.${Thread.currentThread().id}.${System.nanoTime()}"

/** [uniqueTmpName] 的单调计数器（见那里的三要素说明）。 */
private val TMP_NAME_SEQ = AtomicInteger(0)

/**
 * 把 [text] 以 UTF-8 写入 [target]，并确保**内容真的落盘**（★ R49 / S-09）。
 *
 * ## 为什么必须是 `FileOutputStream` + `fd.sync()` 而不是 `writeText`
 *
 * `writeText` 只 `close` 不 `fsync`：数据停在页缓存里就算"写完"了。断电时可能出现
 * **rename 已经生效、内容还是旧的/空的**（丢新值 —— 不是半截，比半截更难察觉）。
 *
 * ## 顺序：先落盘，再让 rename 生效
 *
 * 调用方必须在**本函数返回之后**才做 `Files.move`。反过来（先 rename 再 fsync）会造出
 * "空文件已经就位"的窗口：崩溃后目标路径上是一份**存在但为空**的文件，
 * 而 dsh 对空的 `.credentials.yaml` 和空的 `cordis.patch.yml` 的反应都不是"当作没配"。
 */
internal fun writeTextSynced(target: File, text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    FileOutputStream(target).use { out ->
        out.write(bytes)
        out.flush()
        out.fd.sync()
    }
}

/**
 * 把 [f] 的权限钉成"只有 owner 可读写"（`0600`，★ R49 / S-05）。
 *
 * ## 为什么必须在 **tmp** 上做、且必须在 `Files.move` **之前**
 *
 * `rename` 会把源文件的 mode 一起带过去 —— 所以在 tmp 上设好，目标位置天然就是 `0600`；
 * 反过来对已就位的目标 `chmod`，中间那一瞬已经是宽松权限了。
 *
 * ## 为什么不能靠 umask
 *
 * `FileOutputStream` 建文件的 mode 是 `0666 & ~umask`。Android App 的 umask 通常是 `0077`
 * （结果恰好 `0600`），但那是**环境**给的，不是代码保证的：部分 ROM / 部分文件系统上
 * dsh 会因此**拒绝加载凭据**（上游 `credentials-local` 在读之前就检查 group/other 位，
 * 报错原文是 `run "chmod 600 <path> before starting again`）。
 *
 * 与 `DshRuntime.atomicWriteText` 的写法逐行同款（先 `false,false` 关掉 "everyone"，
 * 再 `true,true` 只留给 owner）。每一步都 `runCatching`：`setReadable`/`setWritable`
 * 在部分文件系统（FAT/exFAT 挂载、某些虚拟 FS）返回 false 是**正常**的，
 * 那不是写入失败，不该让保存失败。
 *
 * @return true = 四步都执行完且没抛异常（不代表这个文件系统真的支持）
 */
internal fun hardenOwnerOnly(f: File): Boolean = runCatching {
    f.setReadable(false, false)
    f.setReadable(true, true)
    f.setWritable(false, false)
    f.setWritable(true, true)
}.onFailure { e ->
    // 不中止写入（这不是写入的前提），但也不能完全静默：真出问题时这是唯一线索。
    DshLogBus.append(
        "[instances] 收紧文件权限失败（写入继续）：${f.absolutePath} ← ${e.javaClass.simpleName}: ${e.message}"
    )
}.isSuccess

/**
 * [writeFileAtomically] 收紧权限那一步的注入点（**测试专用**，与 [DshInstances.dirFsync] 同一手法）。
 *
 * 为什么必须有它：`setReadable` / `setWritable` 的**可观测效果**是平台相关的 ——
 * 在 Windows 上 `setReadable(false, false)` 直接返回 false 且什么都不做（实测），
 * 所以"写完之后看权限位"在开发机上永远看不到差异，"删掉收紧那一步"的变异也测不出来。
 * 通过这个钩子，测试能断言**收紧那一步在这条路径上被调用了、且作用于 tmp 文件**，
 * 这在所有平台上都成立（真机上权限位是否真的变成 0600 只能靠 on-device 实测）。
 *
 * null = 走生产实现 [hardenOwnerOnly]。测试必须在 `@After` 里复原（它是进程级全局）。
 */
internal var writeFilePermissionHook: ((File) -> Unit)? = null

/**
 * 原子写 + 备份（BL-249，配置文件编辑器用的写入内核；纯 JVM 可测）。
 *
 * ## 顺序是刻意的
 *
 * 1. 先备份原文件到 `<name>.bak`（覆盖式，只留一份）——
 *    **必须在改动前**，否则写坏了就没有可回滚的内容；
 *    **凭据类文件除外**（见 [isCredentialFileName]：`.bak` 是第二份明文 Key）；
 * 2. 写一个**唯一名**的 `<name>.tmp.<seq>.<tid>.<nano>`，写完 `fd.sync()`（先落盘）；
 * 3. 凭据类文件在 tmp 上把权限钉成 `0600`（rename 会把 mode 带走）；
 * 4. `rename` 覆盖目标。
 *
 * ## 为什么不先删目标再 rename
 *
 * `renameTo` 在 POSIX 上本身就是原子覆盖，多一步删除只是多造一个
 * "删成功了、rename 失败了"的毁数据窗口（[writeLauncherPatchOverlay] 的注释里有同样的结论）。
 *
 * ## 失败时不留垃圾
 *
 * rename 失败会把 `.tmp` 留在实例目录里。这里删掉它再抛 ——
 * 否则用户每试一次就多一个残留文件，且它们不会被任何清理逻辑回收。
 *
 * @throws IOException rename 失败（返回 false，或底层抛异常）
 */
fun writeFileAtomically(target: File, text: String) {
    target.parentFile?.mkdirs()
    // ★ R49 / S-06：凭据类文件**不**留 `.bak`（旧 Key 明文永不清理 —— 见 [isCredentialFileName]）。
    val secret = isCredentialFileName(target.name)
    if (target.isFile && !secret) {
        val backup = File(target.parentFile, target.name + ".bak")
        // 备份失败**不**中止写入：备份是保险，不是前提。
        // 但也不能静默 —— 调用方（编辑器）会把异常抛给用户。
        //
        // ★ R49 RELIABILITY P1-3：上面这两行注释原本只说了"不能静默"，实现却是裸 runCatching，
        //   于是一条都不成立。实际后果：备份写失败（目录只读 / 磁盘满 / 文件被占用）时用户
        //   完全不知道，接着**保存成功**，此后 `.bak` 里留下的是更旧的内容 —— 而用户以为
        //   那就是"上一次保存前"的回滚点。真出问题时回滚到的是更早的版本，且没有任何线索。
        //   现在记录到日志（不改写返回值语义：备份仍不是前提，写入继续）。
        runCatching { target.copyTo(backup, overwrite = true) }
            .onFailure { e ->
                DshLogBus.append(
                    "[instances] 备份失败（写入继续）：${backup.absolutePath} " +
                        "← ${e.javaClass.simpleName}: ${e.message}"
                )
            }
    }
    // ★ R49 / S-08：tmp 名必须**唯一**（固定名会让两个写者抢同一个缓冲区）。
    val tmp = File(target.parentFile, uniqueTmpName(target.name))
    // ★ R49 / S-09：先 fd.sync 落盘，**再** rename（顺序反了会出现"空文件已就位"）。
    writeTextSynced(tmp, text)
    // ★ R49 / S-05：凭据类文件在 tmp 上钉 0600 —— rename 会把 mode 一起带到目标位置。
    //   放在 sync 之后：先保证内容完整，再谈权限；两步都在 move 之前完成。
    if (secret) {
        val tighten: (File) -> Unit = writeFilePermissionHook ?: { f -> hardenOwnerOnly(f); Unit }
        tighten(tmp)
    }

    // ★ 必须用 `Files.move(REPLACE_EXISTING, ATOMIC_MOVE)`，**不能**用 `File.renameTo`。
    //
    //   这是被单测抓到的一个真 bug：`File.renameTo` 的覆盖行为**平台相关** ——
    //   Windows 上目标已存在时直接返回 false（不覆盖），Linux 上才覆盖。
    //   我原来那行 `if (!tmp.renameTo(target)) throw` 在 Windows 上等于
    //   "编辑任何已存在的文件都失败"。单测在 Windows 上跑了三条覆盖场景，全红。
    //
    //   `Files.move` 的 `REPLACE_EXISTING` 是明确语义，`ATOMIC_MOVE` 让它走
    //   rename(2)/MoveFileEx，Android 上是普通 POSIX rename —— 真正的原子替换。
    //   两者一起用：要么整个替换成功，要么目标文件保持原样（不会出现半截内容）。
    try {
        Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
        // ★ R49 验收补（G-2 的另一半）：rename 之后必须 fsync **父目录**。
        //
        //   只 sync 文件不够：rename 改的是目录项，目录项本身也可能还在页缓存里。
        //   掉电时可能出现"文件内容已落盘、但目录项没写下去" ⇒ 目标路径仍是**旧文件**。
        //   对 `.credentials.yaml` 就是：用户改了 Key、以为生效了、重启后还是旧 Key ——
        //   dsh 拿旧 Key 请求，表现为 401。不是数据损坏，是**静默回退到上一个版本**。
        //
        //   同仓 `ProcessUtil.atomicWriteText`（DshRuntime.kt）早就有这一步，
        //   `writeFileAtomically` 一直没有 —— 同一类"原子写"两份实现口径不一致，
        //   正是 ARCH 报告 B2 说的那件事。
        //
        //   ★ 失败只记日志、不抛：把"写成功但目录 fsync 失败"报成写失败会触发无谓的重试，
        //     而那正是 E5-04 明确禁止的（见 platformFsyncDir 的 KDoc）。
        target.parentFile?.let { dir ->
            runCatching { (DshInstances.dirFsync ?: ::platformFsyncDir)(dir) }
                .onFailure { e ->
                    DshLogBus.append(
                        "[instances] 目录 fsync 失败（写入本身已成功，掉电时可能回退到旧内容）：" +
                            "${dir.absolutePath} ← ${e.javaClass.simpleName}: ${e.message}"
                    )
                }
        }
    } catch (e: Exception) {
        // 失败时 tmp 必须清掉，否则实例目录里每试一次就多一个残留。
        runCatching { tmp.delete() }
        throw IOException("atomic move failed: ${tmp.absolutePath} -> ${target.absolutePath}: ${e.message}", e)
    }
}

/**
 * 决定"要不要给用户弹一个空文件确认"（纯函数，BL-249）。
 *
 * 为什么单独抽出来：`launcher.patch.yml` 被清空有**具体后果** ——
 * `start-dsh.sh` 用 `[ -f "$LAUNCHER_PATCH" ]` 判断要不要传 `--patch`，
 * 文件空着但存在时仍然会传，而 dsh 读到空 overlay 会认为没有 patch 层。
 * 也就是说那两条优化（`/assets` 缓存头、HMR 轮询 5000ms）会静默失效。
 * 用户可能是故意清空（他不想用启动器的 overlay），但必须让他知道代价。
 *
 * 其余文件（credentials / profile patch）清空就是清空，没有额外机制受影响，
 * 不需要确认 —— 多一次无意义的弹框只会让人烦。
 */
fun needsEmptyFileConfirmation(fileName: String, newText: String): Boolean =
    newText.isBlank() && fileName == LAUNCHER_PATCH_OVERLAY

/**
 * 收掉实例目录里**过旧**的 overlay 临时文件（★ R49 / S-08 的配套；不删 [keepName]）。
 *
 * ## 为什么需要它
 *
 * tmp 名改成唯一（[uniqueTmpName]）之后，"同一秒内重复失败"不再共用一个文件，
 * 而是**每次留一个**。overlay 只在启动前写，真机上 rename 几乎不会失败，
 * 所以这在实践中几乎不会发生；但"几乎不会"不等于"不会"，而残留没有任何清理逻辑会回收。
 *
 * ## 为什么用"够老"而不是"全删"
 *
 * 删掉**刚建的**那个 = 替一个正在写的并发者制造 rename 失败（正是 S-08 要消灭的形态）。
 * 只收 1 小时前的，既兜住长期增长，又不可能撞上任何在途写入
 * （overlay 写入是微秒级，且实例启动期间本就串行）。
 *
 * 失败静默（下次启动还会试）：这是纯卫生动作，不该让启动路径因为"删不掉"而报错。
 */
private fun pruneStaleOverlayTmp(dir: File, keepName: String) {
    val cutoff = System.currentTimeMillis() - STALE_OVERLAY_TMP_MS
    val prefix = "$LAUNCHER_PATCH_OVERLAY.tmp"
    dir.listFiles()?.forEach { f ->
        if (f.name == keepName) return@forEach
        // 两种命名都要收：唯一名 `launcher.patch.yml.tmp.<seq>.<tid>.<nano>`，以及失败
        // 改回的那个规范名 `launcher.patch.yml.tmp`（见 writeLauncherPatchOverlay 的失败分支）。
        if (f.name != prefix && !f.name.startsWith("$prefix.")) return@forEach
        if (!f.isFile || f.lastModified() > cutoff) return@forEach
        runCatching { f.delete() }
    }
}

/** [pruneStaleOverlayTmp] 的"够老"阈值：1 小时。理由见那个函数的 KDoc。 */
private const val STALE_OVERLAY_TMP_MS = 60L * 60L * 1000L

/**
 * 把 [launcherPatchOverlayJson] 写进实例目录，返回宿主侧的 [File]（供启动脚本判断）；
 * 任何一步失败都返回 `null`（调用方据此不传 `--patch`，启动照旧）。
 *
 * ## 三个刻意的选择
 *
 * 1. **写实例目录，不写 `$DSH_HOME`**。`$DSH_HOME/cordis.patch.yml` 是 dsh 定义的
 *    **用户层**，对所有 profile 生效（实测：在里面写一条，`--profile <别的>` 也会被它影响）。
 *    实例目录是"这一份安装"的私有空间，写崩了最多影响这一个实例。
 * 2. **先写临时文件再 rename**。rename 在同一文件系统内是原子的；直接覆写会在中间态
 *    留下半截 JSON，而 dsh 读到坏 overlay 会**直接启动失败**（实测
 *    `failed to read overlay ... ENOENT` 后进程退出）—— 那是唯一一个"我们的优化把 dsh 弄挂了"
 *    的路径，必须用原子写堵死。
 * 3. **路径用 guest 绝对路径**。overlay 在实例目录、插件在 `/opt/dsh/scripts/`，
 *    两者不在同一层，写相对路径会锚到 overlay 所在目录从而指错（实测相对路径按
 *    overlay 所在目录解析）。
 *
 * @param instancePathInRootfs 实例在 **guest 内**的绝对路径（`/opt/dsh/instances/<id>`）
 * @param scriptsHostDir 宿主侧的脚本目录（默认 `DshPaths.SCRIPTS_DIR`，注入以便单测）
 * @return 写成功的宿主 [File]；插件不存在或写失败时为 `null`
 */
fun writeLauncherPatchOverlay(
    instancePathInRootfs: String,
    scriptsHostDir: File = File(DshPaths.SCRIPTS_DIR),
): File? {
    // 插件本体不在就别写 overlay：一条指向不存在模块的 insert 会让 dsh 每次启动都打一行
    // warning（虽然不致命），日志噪音不该由我们自己制造。
    if (!File(scriptsHostDir, LAUNCHER_ASSETS_PLUGIN).isFile) return null

    val hostInstance = hostPathForGuestDir(
        instancePathInRootfs, File(DshPaths.ROOT_DIR), ProotCommand.GUEST_ROOT
    ) ?: return null
    val target = File(hostInstance, LAUNCHER_PATCH_OVERLAY)
    val pluginGuest = "${ProotCommand.GUEST_ROOT}/scripts/$LAUNCHER_ASSETS_PLUGIN"
    // ★ BL-246：**合并**，不是覆盖。这个文件是 dsh 的用户可见配置入口（`--patch` 指向它），
    //   用户会照着 dsh 文档往里加 provider / 插件；整份覆盖会让那些条目在下次启动时无声消失
    //   （真机现场：写进去的 llm-pi-ai provider 被覆盖回两条内置条目，用户以为"配置没生效"）。
    //   读失败/内容坏 ⇒ existing 为 null ⇒ 退回纯启动器条目（不能让坏文件拖垮启动）。
    val existing = runCatching { target.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
    // ★ R49 / S-07：用户文件**存在但读不懂**时必须先备份再写。
    //   旧实现这一支是完全静默的：`mergeLauncherPatchOverlay` 返回的与"文件不存在"时一模一样，
    //   于是用户的 40 行 provider 配置被整份覆盖、没有任何痕迹（既没有 .bak 也没有日志）。
    //   **不**改成"解析失败就不写"：那会让启动器自己那两条也进不去，而 `start-dsh.sh` 用
    //   `[ -f ... ]` 判断要不要传 --patch —— 坏文件留着不仅丢用户的配置，还让 dsh 直接启动失败。
    //   所以取舍是"留证据 + 照写"：用户能在 `.bak.BAD-<时间戳>` 里找回原文，日志里也有一行。
    if (classifyUserOverlay(existing) == UserOverlayState.Corrupt) {
        backupUnparsableOverlay(target, System.currentTimeMillis())
    }
    val body = mergeLauncherPatchOverlay(pluginGuest, existing)

    // ★ R49 / S-08：tmp 名唯一（固定名会让本函数与编辑器的并发写抢同一个缓冲区）。
    val tmp = File(hostInstance, uniqueTmpName(LAUNCHER_PATCH_OVERLAY))
    return runCatching {
        hostInstance.mkdirs()
        // ★ R49 / S-08 的配套：唯一名之后，**重复失败**会一次留一个 tmp（固定名时只留一个）。
        //   写之前先收掉**陈旧**的（超过 [STALE_OVERLAY_TMP_MS]），保持目录不无限增长。
        //   用"够老"而不是"全删"是刻意的：并发写者的 tmp 可能是**几毫秒前**刚建的，
        //   删掉它等于替对方制造一次 rename 失败 —— 那正是 S-08 要消灭的东西。
        pruneStaleOverlayTmp(hostInstance, tmp.name)
        // ★ R49 / S-09：内容先落盘，再让 rename 生效（顺序反了会出现"空 overlay 已就位"，
        //   而 dsh 读到空 overlay 会认为没有 patch 层 —— 两条优化静默失效）。
        //   这里必须是 `tmp.writeText(...)` 这个形状：`R43OverlayAtomicReplaceTest` 有一条
        //   前置断言靠这个字面量确认用例不是在守一个空函数（见 [fsyncFile] 的 KDoc）。
        tmp.writeText(body, Charsets.UTF_8)
        fsyncFile(tmp)
        // ★ SP-08：**不要**先 `target.delete()`。
        //   目标平台只有 Android/Linux，POSIX 的 rename(2) 是原子覆盖 —— 旧实现那一步
        //   （"先删再 rename"是为了绕开 Windows 上 renameTo 不覆盖）在真机上纯属多余，
        //   却制造了一个毁数据的窗口：删掉旧 overlay 成功、rename 失败 ⇒ 目标位置
        //   什么都没有，原本可用的一份也没了（两条优化在该实例上失效到下次写成功）。
        //   同一文件的 [writeManifest]（`:2219`）走的就是纯 rename，是正确的那一侧。
        //   ⚠️ 若将来真要支持 Windows 宿主，必须整段一起重新设计（备份 + 回滚），
        //   不能再退回"先删再 rename"—— 那不是原子替换，那是在赌 rename 不会失败。
        // ⚠️ 失败时 tmp **刻意保留**，不删：R43 的口径是"新 body 不许两边都没有 —— 必须仍
        //   在 tmp 里，可人工恢复改名成 launcher.patch.yml"。所以这里不能清残留，
        //   增长由上面的 [pruneStaleOverlayTmp] 兜住。
        if (tmp.renameTo(target)) return@runCatching target
        // ★ R49 / S-08 × R43：tmp 名唯一了（并发安全），但恢复契约要求"新 body 在
        //   `launcher.patch.yml.tmp` 里可人工恢复成 launcher.patch.yml"。所以 rename 失败时把
        //   那份唯一名就地**改名**成规范名 —— 改名同目录内几乎不会失败（与 rename 覆盖不同，
        //   这里目标通常不存在，Windows 上也成立）。改名不成就把唯一名留下（内容仍在，
        //   只是名字带序号，比丢掉 body 好）。
        runCatching { tmp.renameTo(File(hostInstance, "$LAUNCHER_PATCH_OVERLAY.tmp")) }
        return@runCatching null
    }.getOrNull()
}


/** 启动器自带的 `/assets` 缓存插件（assets 里 `dsh/scripts/` 下同名文件）。 */
internal const val LAUNCHER_ASSETS_PLUGIN = "launcher-assets.mjs"

/** 实例目录里那份 `--patch` overlay 的文件名（必须与 `start-dsh.sh` 里的判断一致）。 */
internal const val LAUNCHER_PATCH_OVERLAY = "launcher.patch.yml"

/**
 * dsh 的会话写锁文件名（上游 `session-persistence-jsonl/src/lease.ts` 的 `LEASE_FILENAME`）。
 *
 * 每个会话一个目录：`<DSH_HOME>/sessions/<projectKey(cwd)>/<encoded-session-id>/session.lock`。
 * 我们**不依赖**中间两层的编码规则 —— 清理时是递归扫描，见 [planStaleSessionLockCleanup]。
 */
internal const val SESSION_LOCK_FILE = "session.lock"

/** [planStaleSessionLockCleanup] 的结果：要删哪些锁文件、以及为什么没删。 */
data class StaleSessionLockPlan(
    /** 可以安全删除的锁文件（按路径排序，保证日志与测试稳定） */
    val removable: List<File>,
    /** 扫描到但没有删的锁文件 → 原因（进日志用；空 Map 表示扫描没发现问题） */
    val skipped: Map<File, String>
)

/**
 * 判定"哪些 `session.lock` 可以安全删除"（纯函数，JVM 可测）。
 *
 * ## 背景：BL-247（会话锁卡死）
 *
 * dsh 的会话写锁是**内核 flock**（`lease.ts`：*the kernel releases the lock when the
 * holder's descriptor closes, including on any process death*）。所以正常情况下，
 * 残留的 `session.lock` **文件**不构成阻塞 —— 文件在、但没人持有锁，下一次 flock 直接成功。
 *
 * 但真机上出现过发消息报 `session "…" is already owned by an active write handle`、
 * 且**停止→重启实例也不恢复**的情形。`lease.ts` 的 POSIX 路径在 flock 成功之后还要校验
 * `handle.stat()` 与 `stat(path)` 的 `ino`/`dev` 一致，最多重试 3 次，全不匹配就抛
 * `SessionAlreadyOwnedError` —— proot 虚拟化 inode/dev 时两次 stat 可能对不上，
 * 于是**误报"已被占用"**，而实际上没有任何持有者。
 *
 * 这种情况用户唯一的出路是删掉那个锁文件。但非 debuggable 包连 `files/` 都读不到，
 * 用户自己做不到。所以由启动器在**安全的时刻**代劳。
 *
 * ## 什么叫"安全的时刻"
 *
 * `DshRuntime.start()` 采用**单实例策略**：进入 [startLocked] 之前必然已经把别的实例
 * stopAndWait 干净（见 `DshRuntime.start` 的 KDoc 与 `stopAndWait` 的调用点）。
 * 也就是说，本函数被调用时**本 App 没有任何 dsh 进程在跑** ⇒ 那些锁不可能有活的持有者
 * ⇒ 删掉它们不会放弃任何互斥。
 *
 * ★ 这个前提是**硬约束**，不能在别的时机调用本函数（例如实例运行中）。
 *   上游注释原话：*Removing a live session's lock file therefore forfeits exclusion on POSIX*。
 *
 * ## 为什么不只删"出问题的那一个"
 *
 * 我们没有可靠办法在启动前知道"哪个会话会出问题"（错误发生在 dsh 内部的 resume 阶段，
 * 而且用户可能换一个会话继续用）。既然前提是"没有任何 dsh 进程在跑"，那么所有 session.lock
 * 都是无主的，一起清掉是一致的做法 —— 而且剩下的锁文件本来也会在下次 flock 时被忽略。
 *
 * @param sessionsRoot dsh 的 sessions 根目录（`<DSH_HOME>/sessions`）；不存在 ⇒ 返回空计划
 * @param hasLiveDshProcess 有没有活着的 dsh/node 进程。**传 true 时一个都不删**
 *   （防御性参数：调用方理论上已保证没有进程，但把这个判据做成显式输入，
 *   让它可测、并且将来若有人挪动调用时机，行为会退化成"什么都不做"而不是"误删"）
 */
fun planStaleSessionLockCleanup(
    sessionsRoot: File,
    hasLiveDshProcess: Boolean
): StaleSessionLockPlan {
    if (!sessionsRoot.isDirectory) return StaleSessionLockPlan(emptyList(), emptyMap())

    val locks = runCatching {
        sessionsRoot.walkTopDown()
            .onEnter { it.name != "." && !it.name.startsWith(".") }
            .filter { it.isFile && it.name == SESSION_LOCK_FILE }
            .toList()
    }.getOrElse { return StaleSessionLockPlan(emptyList(), emptyMap()) }

    if (locks.isEmpty()) return StaleSessionLockPlan(emptyList(), emptyMap())

    // ★ 唯一的否决条件。有活进程就**一个都不碰** —— 哪怕某个锁看起来是老的。
    //   宁可不修，也不能在一个活会话上放弃互斥（那会让两次 append 撕裂同一份日志）。
    if (hasLiveDshProcess) {
        return StaleSessionLockPlan(
            removable = emptyList(),
            skipped = locks.associateWith { "a dsh process is alive; refusing to touch any session lock" }
        )
    }

    return StaleSessionLockPlan(removable = locks.sortedBy { it.absolutePath }, skipped = emptyMap())
}

/**
 * 决定"要不要为自定义 HOME 建目录"（纯函数，R28 / C2-C-1）。
 *
 * **为什么要抽出来**：原来的判断写在 `DshRuntime.startLocked` 里，而那里需要
 * Context / DshPaths / 锁 —— JVM 单测碰不到。结果就是"把这段代码整体删掉"或
 * "改回 workspace"这类回归**全绿通过**（C2 实测）。判定内核抽成纯函数后才钉得住。
 *
 * @param homeGuest 已经过 [resolveHomeRootfs] 的 guest 内路径
 * @param hostRootDir guest 的 `$GUEST_ROOT` 对应的宿主目录（`DshPaths.ROOT_DIR`）
 * @param guestRoot guest 根（`ProotCommand.GUEST_ROOT` = `/opt/dsh`）
 * @param instancesHostDir 宿主侧的 `instances/` 目录（`DshPaths.INSTANCES_DIR`）
 * @param exists 目录是否存在（注入以便单测；生产传 `File::isDirectory`）
 */
fun planHomeDirCreation(
    homeGuest: String,
    hostRootDir: File,
    guestRoot: String,
    instancesHostDir: File,
    exists: (File) -> Boolean
): HomeDirPlan {
    val dir = hostPathForGuestDir(homeGuest, hostRootDir, guestRoot) ?: return HomeDirPlan.OutsideGuestRoot
    if (exists(dir)) return HomeDirPlan.AlreadyExists
    val instancesPath = instancesHostDir.absolutePath
    val insideInstances = dir.absolutePath == instancesPath ||
        dir.absolutePath.startsWith(instancesPath + File.separator)
    return if (insideInstances) HomeDirPlan.RefusePhantom(dir) else HomeDirPlan.Create(dir)
}

/**
 * repair 的判定内核（顶层纯函数，JVM 可测）。
 *
 * 判定表（顺序即优先级，**不得调换**）：
 * 0. 任一侧磁盘读取抛异常 ⇒ 不动它（事实不明时改状态 = 把可恢复的读故障变成永久误判）；
 * 1. 自己的树完整 ⇒ READY，版本取磁盘真实值（BROKEN 也随之自愈 —— 条件 sticky 的逃生门）；
 * 2. 自己有 package.json 但没有 lib/bin.js ⇒ **不回退预装**，按不完整处理（与 effectiveDshDir
 *    的"看到 package.json 就认为是它"同口径；否则卡片说就绪、启动却跑另一份包）；
 * 3. 自己没有 package.json、预装完整且版本相符（含目标版本为 null/latest）⇒ READY + 预装版本；
 * 4. 其余 ⇒ 保留 BROKEN（保住失败原因），否则 NOT_INSTALLED。
 *
 * BROKEN 保留时 `version = null`，即**不覆盖** dshVersion —— 否则"重试"的目标版本会被磁盘上的
 * 半棵树/预装版本带跑（修 E1-6 的重试目标漂移）。
 */
fun planRepair(inst: DshInstance, own: InstallFacts, pre: InstallFacts): RepairPlan {
    // ★ R3a-A1-1 / A1-2（fix12 收尾）：读失败**只在自己那份树**上才值得"什么都不动"。
    //   原来 `own.readError || pre.readError` 一起短路，代价有两条：
    //   ① 自己的树完整、但预装那份读不出来 ⇒ 一个好实例被留在旧状态（NOT_INSTALLED/损坏），
    //      用户看到「安装」按钮，最自然的动作是重装 500MB 把好树覆盖掉；
    //      而 `pre` 是**循环外只读一次**的共享输入 ⇒ 一次读失败让全部实例本轮都不被校准。
    //   ② 上次安装被杀留下的持久化 INSTALLING 会被永久跳过清理（keepAsIs 早于兜底），
    //      卡片画成「安装中」且不可点，连「重装/删除」都藏在详情页 —— 没有"再校准一次"的出口。
    //   正确的边界：自己树的事实足够裁决时（own 完整 / own 有 package.json 但缺入口），
    //   根本不需要 pre；只有"要靠预装兜底"的那一支才受 pre 读失败影响。
    if (own.readError) {
        return RepairPlan(version = null, state = inst.state, keepAsIs = true, reason = "own tree read failed")
    }
    if (own.complete) {
        return RepairPlan(version = own.version, state = DshInstance.State.READY, reason = "own tree complete")
    }
    if (own.hasPackageJson) {
        // 半棵树（缺 bin.js）：结论不依赖 pre，所以 pre 读失败也不该改写它。
        return RepairPlan(
            version = null,
            state = if (inst.state == DshInstance.State.BROKEN) DshInstance.State.BROKEN
            else DshInstance.State.NOT_INSTALLED,
            reason = "own tree incomplete (missing lib/bin.js)"
        )
    }
    // 到这里只剩"自己没有包、要靠预装兜底"——这一支才真正需要 pre 的事实。
    if (pre.readError) {
        return RepairPlan(version = null, state = inst.state, keepAsIs = true, reason = "preinstalled tree read failed")
    }
    if (pre.complete && versionMatches(inst.dshVersion, pre.version)) {
        return RepairPlan(version = pre.version, state = DshInstance.State.READY, reason = "preinstalled")
    }
    return RepairPlan(
        version = null,
        state = if (inst.state == DshInstance.State.BROKEN) DshInstance.State.BROKEN
        else DshInstance.State.NOT_INSTALLED,
        reason = "not installed"
    )
}

/**
 * 目录 fsync（落点 2，best-effort）：rename 之后把父目录的目录项刷到盘上，
 * 否则断电时可能"rename 丢了 = 旧文件还在、新文件不见了"。
 *
 * ★ 只能用 `O_RDONLY`：`OsConstants.O_DIRECTORY` 在本项目用的 android.jar 里不存在（E2 实测），
 *   而 `O_RDONLY` 是 0，在 Linux 上以只读打开目录再 fsync 是合法做法。
 * ★ JVM 单测下 `android.system.Os` 是 `Stub!`，所以调用方必须经 [DshInstances.dirFsync] 注入，
 *   且**任何失败都只记日志**（E5-04：把"写成功但目录 fsync 失败"报成写失败会触发无谓的重试）。
 */
private fun platformFsyncDir(dir: File) {
    val fd = android.system.Os.open(dir.absolutePath, android.system.OsConstants.O_RDONLY, 0)
    try {
        android.system.Os.fsync(fd)
    } finally {
        android.system.Os.close(fd)
    }
}

/**
 * [applyRepairPlans] 的结果：新的列表 + 本次真的改了几条 + 因"快照之后被并发改写"而丢弃的 id。
 *
 * `changed` 由本函数自己数出来（而不是靠调用方在 `_instances.update {}` 的 lambda 里置标志）：
 * `MutableStateFlow.update` 的 lambda 在并发冲突时会**重试**，lambda 里的副作用会被执行多次，
 * 于是"改过 / 没改过"这种判断放在 lambda 里会让一次被中止的尝试污染最终结论。
 * 调用方（[DshInstances.repair]）对重试的处理是"以最后一次（被 CAS 接受的那次）结果为准"：
 * 被中止的尝试从未写进内存，所以拿它的结论去写盘才是错的。
 */
data class RepairApplyResult(
    val instances: List<DshInstance>,
    val changed: Boolean,
    /** 计划被丢弃的实例 id（快照之后 state/dshVersion 被别人改过 —— 见 [applyRepairPlans]） */
    val skipped: List<String>
)

/**
 * repair 的**写回**半步（纯函数，JVM 直测）：把 [planned] 的裁决落到 [current] 上，并做**期望前态校验**。
 *
 * ## 为什么需要"期望前态"（r31-s02-conc-01，HIGH）
 *
 * `repair()` 跑在 IO 线程（`DshAppScope.scope.launch { repair() }`），它的输入是"快照时刻"的
 * `_instances.value` + 磁盘事实；而**并发方没有任何共同锁**：
 * `DshInstaller.install()` 在**调用线程**写 `markState(… INSTALLING …)`，装完再写 `READY`。
 * 旧写法（写回时只用 `current.state == plan.state` 与**当前**项比较、`else` 分支无条件
 * `copy(state = plan.state, …)`）于是有这条路径：
 *
 * ```
 * repair 在 :832 读到快照 {A: NOT_INSTALLED}  →  :845 裁决 planned[A] = NOT_INSTALLED
 *          （此时 A 的树确实还不完整，裁决本身是对的）
 * install 线程：markState(A, INSTALLING) → … → markState(A, READY, "0.2.0")
 * repair 写回：当前项 READY ≠ plan.state NOT_INSTALLED ⇒ else 分支
 *          ⇒ copy(state = NOT_INSTALLED) + saveAsync() ⇒ 磁盘上变成"未安装"
 * ```
 *
 * 用户看到"未安装"卡片 + 安装按钮，而磁盘上的树是完整的 —— 最自然的动作是**重下 500MB 覆盖好树**。
 *
 * 修法：`planned` 的每条裁决都附上它**基于的那份快照项**（[baseline]）。写回时只有
 * "当前项与快照项在 repair 会写的两个字段（`state` / `dshVersion`）上仍然相同"才允许落裁决；
 * 否则说明快照之后有人写过它，本次裁决的**前提**已经不成立 —— 丢弃它，保留并发写入的新状态。
 *
 * 为什么比的是 [baseline] 而不是"当前项 vs plan 结论"：后者只能回答"要不要改"，回答不了
 * "该不该改" —— 前提（磁盘事实 + 内存状态）一旦被并发改写，结论再"不同"也不能落。
 *
 * 为什么只比 `state` / `dshVersion`：这两个正是 repair 会写的字段（`lastError`/`updatedAt` 是
 * 附带）。比 `updatedAt` 会让"另一个人只改了名字"也把本次裁决丢掉 —— 那是过修（rename 与 repair
 * 撞上是常态，而 repair 的结论与名字无关）。反过来，只改 `lastError` 的并发写不会被本判据放行
 * 到"覆盖它"的路上：`lastError` 在 plan 里只会被**保留**（`inst.lastError`，取的是当前项）。
 *
 * @param current 写回时刻的列表（`_instances.update {}` 的入参，可能已被并发修改过）
 * @param planned id → 裁决（只含 keepAsIs=false 的实例）
 * @param baseline id → 裁决所基于的**快照项**
 * @param now 时间戳（显式传入，保证纯函数可重复）
 */
fun applyRepairPlans(
    current: List<DshInstance>,
    planned: Map<String, RepairPlan>,
    baseline: Map<String, DshInstance>,
    now: Long
): RepairApplyResult {
    if (planned.isEmpty()) return RepairApplyResult(current, changed = false, skipped = emptyList())
    var changed = false
    val skipped = mutableListOf<String>()
    val next = current.map { cur ->
        val plan = planned[cur.id] ?: return@map cur // 期间新建的 / keepAsIs 的：不动它
        val base = baseline[cur.id]
        if (base == null || base.state != cur.state || base.dshVersion != cur.dshVersion) {
            // 快照之后被改过（并发 markState / update / 收编…）：裁决的前提已不成立，丢弃。
            skipped += cur.id
            return@map cur
        }
        if (cur.state == plan.state && (plan.version == null || cur.dshVersion == plan.version)) {
            return@map cur // 已经是目标状态（且版本相符）：不产生无谓的写盘
        }
        changed = true
        cur.copy(
            state = plan.state,
            // 树完整/命中预装 → 用磁盘真实版本；否则 plan.version == null ⇒ 保留
            // "目标版本"（安装开始时写入），这样卡片能显示"本来要装什么"，
            // 也才能被"同版本重试"复用（修 E1-6 的重试目标漂移）。
            dshVersion = plan.version ?: cur.dshVersion,
            lastError = if (plan.state == DshInstance.State.READY) null else cur.lastError,
            updatedAt = now
        )
    }
    return RepairApplyResult(next, changed, skipped)
}

/**
 * dsh 实例的仓库单例，仿 [com.tungsten.fcl.setting.Profiles]：
 * - 用 StateFlow 暴露实例列表与当前选中项，UI 层订阅即可自动刷新
 * - 增删改统一走本对象的方法，内部负责持久化到 [DshPaths.INSTANCES_MANIFEST]
 * - 选中项在列表变化时自动校正（删掉当前选中时回落到第一个）
 *
 * ## 本次加固（对应审查发现的问题）
 * 1. **卡死状态自愈**：原来 `INSTALLING` 会被持久化，装到一半退出（Activity 销毁 / 进程被杀）后
 *    该实例永远停在"安装中"，界面既不能启动也不能重装。现在 [init] 之后会异步按磁盘真实内容
 *    校准状态（[repair]）：装好了→READY，没装完→NOT_INSTALLED/BROKEN。
 * 2. **主线程磁盘 IO**：原来 `delete()` 在主线程 `deleteRecursively()` 删 ~300MB（必 ANR），
 *    `save()` 也在调用线程写盘。现在删除和写盘都在 [DshAppScope] 的 IO 上，写盘用"临时文件+rename"
 *    原子替换，且在 `Mutex` 里串行化（避免并发写坏清单）。
 * 3. **id 冲突**：原来 id = `inst-<毫秒>`，同一毫秒创建两个实例会撞 id（目录互踩、清单出现重复项）。
 *    现在加进程序列号 + 随机后缀，并保证与现有 id 不重复。
 * 4. **清单损坏**：原来 JSON 解析失败会被静默吞掉（用户看到"实例全没了"）。现在把坏文件另存为
 *    `.corrupt-<时间>`，并往日志总线写一行，便于事后找回。BL-098 起分两级：单个坏元素（未知
 *    state 枚举名 / 缺 id、name 必填字段）只丢该元素并逐条警告，只有**整份**解析不了才走
 *    `.corrupt`；读文件失败（EIO）不再直穿 [init] / FCLApp.onCreate。
 * 5. 新增 [rename]/[updateConfig]/[recheck]，配合新的设置页与"修复"入口。
 *
 * ## Round 15 批 B 加固（BL-099/100/101）
 * 6. **id 生成原子化**（BL-099）：[newId] 的"查列表 + 查目录"判据与目录占位现在在同一临界区
 *    （[createLock]）内完成，生成与占位之间不再有 TOCTOU 窗口；id 组装规则抽成公开纯函数 [buildId]。
 * 7. **update 先 copy 再入表**（BL-100）：不再原地改传入对象再别名进列表（传列表内同一对象时
 *    列表结构相等、可能静默不发射）。[DshInstance] 的字段可变性约定见其类 KDoc。
 * 8. **空清单孤儿回收 + corrupt 恢复就绪**（BL-101）：[listCorruptBackups] 供未来"从备份恢复"的
 *    UI 使用；corrupt 备份日志现在带**完整路径**；清单最终为空（缺失文件 / 空白 / 整体损坏 /
 *    显式空数组）时，[loadFrom] 会扫描 instances 目录（判据内核 [rebuildMissingInstances]，
 *    纯函数可单测），把"存在但不在清单里"的目录收编为 NOT_INSTALLED 实例，不再永久隐形占盘。
 */
object DshInstances {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val writeMutex = Mutex()
    private val seq = AtomicInteger(0)

    /**
     * BL-099：实例 id 生成与目录占位的临界区锁。
     * [newId] 的判据是"列表里没有 且 instances 目录里没有"，而"把 id 落到目录（mkdirs 占位）"
     * 发生在判据返回之后 —— 两步之间若无锁，并发的 [create] 理论上可以拿到同一个 id（先查后建）。
     * 用独立锁对象而不是 this 的监视器：`@Synchronized` 那套（[init]/[resetForTest]）的语义
     * 与实例创建流程无关，不混用。
     */
    private val createLock = Any()

    /**
     * r31-s02-conc-02（G2-a）：**收编的临界区锁** —— `adoptOrphanInstanceDirs` 的"读快照 →
     * 算孤儿 → 追加写回"必须整体串行。
     *
     * 缺陷：`loadFrom` 有两条并发入口（`init()` 的 IO 协程 `:589-591` + UI 直调
     * [retryManifestLoad]），两者各自基于 `_instances.value` 快照算孤儿目录，再
     * `_instances.update { it + recovered }` 追加 —— 追加式且不去重，于是同一 id 出现两份
     * （`List` 不是 `Set`：`byId`/`firstOrNull` 只看第一份，`updateConfig` 的 `map` 会改两份）。
     *
     * 为什么用独立 `Any()` 而不是 [createLock] / [writeMutex]：
     * - [writeMutex] 是 `kotlinx.coroutines` 的挂起锁，而本函数是普通同步函数，拿不到挂起上下文；
     * - [createLock] 的语义是"id 生成 + 目录占位"，与本路径无关（混用只会造出不必要的争用）。
     * 临界区内只有两类动作：内存的"快照 → 追加"，和 [rebuildMissingInstances] 里的
     * `isDirectory` + `listFiles()`（**目录项枚举，不读任何文件内容**，与 loadFrom 本来就要读
     * 清单文件同一量级）。没有网络/内容 IO，阻塞窗口在毫秒以内。
     *
     * 锁序：只有"`init()` 的对象监视器 → [adoptLock]"这一个方向（`init` 是 `@Synchronized`，
     * 其调用链 `load → loadFrom → adopt` 持锁进入本锁）；反向没有任何路径持有 [adoptLock]
     * 再去取对象监视器 —— 不存在成环。
     */
    private val adoptLock = Any()

    /**
     * [delete] 等实例离开 Starting/Running/Stopping 的上限。
     *
     * ★ BL-226：**不再是独立字面量**。原来这里是 `8_000L`，注释却写"与 [DshRuntime.stopAndWait]
     * 的默认预算一致"—— 而那边是 13_000，两者已经漂开 5 秒。删除一个正在停止的实例时，
     * 进程在 9~13 秒才停完，删除流程却在 8 秒处判超时、对仍在写 `node_modules` 的 proot
     * 调 `deleteRecursively()` ⇒ 300MB 级残留 + 下次冷启被 [adoptOrphanInstanceDirs] 收养成幽灵实例。
     * 现在直接引用同一个常量，杜绝再次漂移。
     */
    private const val DELETE_WAIT_TIMEOUT_MS = DshRuntime.STOP_SETTLE_BUDGET_MS

    /** [delete] 轮询 [DshRuntime.activeInstanceId] 的间隔（停止收尾在秒级，100ms 足够跟手且不费） */
    private const val DELETE_WAIT_POLL_MS = 100L

    // 清单备份的后缀前缀（`.corrupt-` / `.empty-` / `.dropped-`），见 [listCorruptBackups]。
    // private const 不能用于 List，用 val（只读引用，不随实例状态变化）。
    private val BACKUP_PREFIXES = listOf(".corrupt-", ".empty-", ".dropped-")

    private val _instances = MutableStateFlow<List<DshInstance>>(emptyList())
    val instances: StateFlow<List<DshInstance>> = _instances.asStateFlow()

    private val _selectedId = MutableStateFlow<String?>(null)
    val selectedId: StateFlow<String?> = _selectedId.asStateFlow()

    /** 正在删除中的实例 id（UI 显示"删除中"并禁用交互） */
    private val _deleting = MutableStateFlow<Set<String>>(emptySet())

    /**
     * **墓碑**：删除已经摘了清单、但目录 `deleteRecursively()` 没删干净（文件被占用/权限）的实例 id。
     *
     * ★ R3b-B3-6（fix12）：没有它的话，下次冷启的 [adoptOrphanInstanceDirs] 会把这个残留目录
     *   原样收养回来（它只按"目录存在且不在清单里"判），用户看到"删掉的实例又回来了"（空壳）。
     *
     * 只在**进程内**有效（内存 Set）：重启后墓碑消失、残留目录会被再收编一次 —— 这是刻意的取舍，
     * 因为持久化墓碑要往清单里加字段（Gson 双向兼容代价，见 E1 §5 对新增持久字段的论证），
     * 而"删不干净"本身是极少数情况（文件系统层面失败）。真机上若反复出现，说明该目录的
     * 删除需要用户介入（adb / 重装 App），届时再考虑持久化。
     */
    private val tombstonedInstanceIds = MutableStateFlow<Set<String>>(emptySet())
    val deleting: StateFlow<Set<String>> = _deleting.asStateFlow()

    /**
     * 删除事务的**待提交记录**（id → 实例）及其临界区。
     *
     * ★ r31-s02-conc-03（G2-b）：`delete()` 的事务前提是"清单写盘成功才删目录；写失败就把实例
     *   插回内存"（见 [delete] 的 fix12 注释），但内存摘除发生在**它自己的同步写盘之前** —— 中间还
     *   隔着 cancel + [DshRuntime.stopIf] + 最长 [DELETE_WAIT_TIMEOUT_MS] 的轮询。这段时间里任何别的
     *   改动触发的 [saveAsync] 都会把"已摘除"的内存成功写到盘上；于是 delete 自己的写一旦失败，
     *   回滚后**磁盘清单已不含该实例**：下次冷启它从清单消失、目录还在，被
     *   [adoptOrphanInstanceDirs] 收编成 `name = id` 的 NOT_INSTALLED 空壳（用户丢掉名称/版本/端口）。
     *
     * 修法（不改事务顺序、不改 UI 观感、不改 [delete] 的返回值语义）：摘内存时把实例登记进本表；
     * 落盘快照 [manifestSnapshot] 会把**尚未提交**的这些记录补回去 —— 并发的写因此永远不会替 delete
     * 提前提交一次删除。delete 自己的写成功后从这里移除（提交），写失败则随内存回滚一起移除。
     * 于是无论并发写怎样交错，磁盘在"回滚"发生的那一刻都仍含该实例。
     *
     * 锁序：只有"[pendingDeleteLock] → 无其他锁"这一个方向；持锁期间只做内存读写
     * （`_instances` 的取快照 / 更新），**不做任何磁盘 IO**，所以不会把 UI 线程的 delete 同步段拖住。
     */
    private val pendingDeleteLock = Any()
    private val pendingDeletes = LinkedHashMap<String, DshInstance>()

    /**
     * **删除事务在途集合**（SP-04）：某个 id 的 [delete] 事务从受理到**彻底收尾**之间都在这里。
     *
     * ★ 为什么不能拿 [pendingDeletes] 当闸门：它的语义是「**磁盘上还没落这一笔**」，在
     *   `commitPendingDelete`（清单落盘成功那一刻）就把 id 摘掉了 —— 而真正耗时的收尾
     *   （[DshPaths.instanceDir] 的 `deleteRecursively`、日志文件删除、`_deleting` 清理、
     *   终态上报）全在提交**之后**。旧闸门于是只覆盖事务的前半段，第二次 [delete] 能在收尾期间
     *   长驱直入：两条事务抢同一棵目录树、各上报一条 DONE、并且共用同一个 `_deleting` 元素
     *   （先收尾的那个会在终态上报前把它摘掉，替还没跑完的另一条宣布"删除结束"）。
     *
     * ★ 为什么也不能拿 `_deleting` 当闸门（两个理由）：
     *   ① `_deleting` 的移除（成功出口）在终态上报**之前**，这是被 KDoc 写死的既有顺序决定
     *      （理由见 `_deleting.update { it - id }` 上方那段注释）；闸门要求"所有收尾做完才放开"，
     *      两者对同一条流的要求正好相反。
     *   ② `_deleting` 是 UI 投影（卡片"删除中"、任务区那一行），语义不该被并发正确性绑住。
     *   把「事务在途」独立成一个集合，两边各归各位。
     *
     * ★ 与 [pendingDeletes] **共用同一把锁** [pendingDeleteLock]：「查闸门 + 占闸门 + 摘内存 +
     *   登记待删」必须在**同一次**临界区里完成。旧写法把检查放在锁内（`synchronized` 里查
     *   [pendingDeletes]）、把置位放在锁外，对主线程串行调用无害，但对任何非主线程调用者就是
     *   标准的 check-then-act 竞态。
     *
     * ★ 覆盖 ghost id：[beginDeleteTransaction] **无条件**占闸，所以"删一个不在清单里的 id"
     *   （`byId(id) == null`，此时它不进 [pendingDeletes]）也会被挡住 —— 旧实现里这种调用
     *   可无限次进入，每次都走完整个流程再留一条幻影 DONE 行。
     *
     * 释放统一在 [delete] 协程体的 `finally`（[endDeleteTransaction]）：正常完成、写盘失败回滚、
     * 异常、取消都走同一条，闸门不会永久卡住。
     */
    private val deleteInFlight = HashSet<String>()

    /**
     * 清单**读取**失败（拒写中）。UI 横幅读它。
     *
     * ★ 为什么读失败要拒写（Round 25 §2.3 / E2-C-04）：读失败时内存里的事实是"空的"
     *   （init 路径）或"上一次的"（重试路径），此时任何一次 [saveAsync] 都会把内存当成真相
     *   写回磁盘 —— 原清单里那些没被读进来的实例就**永久消失**了（E2-F10 已实测复现）。
     *   写成功**永不清**这个位：否则就是"读到的还是空清单、但因为写成功了所以认为好了"的自证清白。
     *   清位只有两条：重试读取成功且本次会话无未保存改动；进程重启。
     */
    private val _manifestLoadFailed = MutableStateFlow(false)
    val manifestLoadFailed: StateFlow<Boolean> = _manifestLoadFailed.asStateFlow()

    /** 最近一次写盘失败（下次写成功自动清）。UI 横幅读它。 */
    private val _manifestWriteFailed = MutableStateFlow(false)
    val manifestWriteFailed: StateFlow<Boolean> = _manifestWriteFailed.asStateFlow()

    /**
     * 读失败期间发生的内存改动次数（[create]/[update]/[updateConfig]/[markState]/[delete]/[select]）。
     *
     * ★ 为什么需要它：拒写期间用户仍能新建/改名/删除（界面层不禁用），这些改动只活在内存里。
     *   若"重试读取"直接整份替换 `_instances`，这些改动会被**无声冲掉**；
     *   所以重试只在计数为 0 时才允许覆盖内存（E2-N-5）。
     *
     * ★ r31-s02-conc-04：必须是**原子**类型，不能是裸 `Int`。
     *   写方跨线程（UI 线程的 create/update/updateConfig/markState/delete/select，加 IO 线程的
     *   [repair]），读方也在 IO 线程（[loadFrom] 的 `replaced` 与 [retryManifestLoad] 的守卫）
     *   —— 裸 `Int` 的 `++` 是读-改-写（并发时丢计数），且没有任何 happens-before（读方可能看到
     *   陈旧值）。两者都会让 `replaced` 判成 true，于是 `_instances.value = parsed.instances`
     *   整份覆盖，把读失败窗口里用户的新建/改名**无声冲掉**（E2-N-5 的原始缺陷）。
     *   `AtomicInteger` 同时给"不丢计数"与"读得到最新值"两条，语义与原来的纯计数一致。
     */
    private val mutationsWhileLoadFailed = AtomicInteger(0)

    /**
     * 目录 fsync 的注入点（测试用）。null = 走平台实现 [platformFsyncDir]。
     * ★ 必须留这个 seam：`android.system.Os` 在 JVM 单测里是 `Stub!`，否则"rename 后刷目录"
     *   这段只能靠"跑了不崩"来假装测过（E2 实测）。
     */
    internal var dirFsync: ((File) -> Unit)? = null

    /**
     * **"清单落盘之前"的注入点（测试专用）**：非 null 时，[delete] 的协程体会在调用
     * `writeNow(excludeId)` **之前**调它一次。
     *
     * ★ 为什么必须留这个 seam：本文件唯一能"在提交之前抛出"的真实抛点是取词
     *   （`DshAppContextHolder.context?.getString`），它在 JVM 单测里能否抛取决于
     *   android.jar 的 `Stub!`，而真机上根本不抛 —— 也就是说这条中止路径在真机上不可达，
     *   只能靠注入才能把"中止之后必须撤登记"钉成回归测试。没有它，本次修复删掉也不会有
     *   一条用例变红（修复不可证伪 = 没有修复）。
     *   与 [dirFsync] / [writeFilePermissionHook] 同一手法：null = 生产行为，一字不差。
     *   测试必须在 `@After` 里复原（它是进程级全局）。
     */
    internal var deleteBeforeManifestWriteHook: ((String) -> Unit)? = null

    private var initialized = false

    /** App 启动时调用一次：从磁盘载入清单 + 异步校准状态 */
    @JvmStatic
    @Synchronized
    fun init() {
        if (initialized) return
        initialized = true
        load()
        // 状态校准放到 IO，别阻塞启动
        DshAppScope.scope.launch { repair() }
        // ★ 读失败时给一次"重试读取"的机会（Round 25 §2.3 规则 6）：启动瞬间的 EIO 常常是
        //   系统还在忙（开机解锁 / 存储挂载收尾），过一次 IO 队列往往就好了。只试一次，
        //   失败就保持横幅，由用户点「重试」或重启。
        if (_manifestLoadFailed.value) {
            DshAppScope.scope.launch { retryManifestLoad() }
        }
    }

    /** 测试/重置用 */
    @Synchronized
    internal fun resetForTest() {
        initialized = false
        _instances.value = emptyList()
        _selectedId.value = null
        _manifestLoadFailed.value = false
        _manifestWriteFailed.value = false
        mutationsWhileLoadFailed.set(0)
        // 墓碑也要清：否则上一条用例留下的 id 会让下一条的收养扫描静默跳过同名目录，
        // 症状是"测试单独跑绿、整批跑红"这种最难查的一类。
        tombstonedInstanceIds.value = emptySet()
        // ★ r31-s02-conc-03：待删记录同理 —— 它的作用是"把还没提交的删除补回写快照"，
        //   漏清会让**下一条**用例的写盘凭空多出一个实例（同样是"单跑绿、整批红"的形状）。
        synchronized(pendingDeleteLock) { pendingDeletes.clear() }
        // ★ SP-04：在途集合同理 —— 它是 delete 的闸门，残留一个 id 会让**下一条**用例
        //   对同一个 id 的 delete 被直接拒绝（症状同样是"单跑绿、整批红"）。
        synchronized(pendingDeleteLock) { deleteInFlight.clear() }
        // ★ SP-04：`_deleting` 原先漏清（既有遗漏）。它是 UI 投影，残留会让下一条用例的
        //   "deleting 最终为空"断言凭空失败，也会让 DshTasks 的投影多一行"删除中"。
        _deleting.value = emptySet()
    }

    /**
     * 读失败期间每改一次内存调一次（调用方先确认 [manifestLoadFailed] 为真）。
     *
     * ## ⚠️ 已知的「看起来像 bug、实际结构不可达」—— 别去修它
     *
     * [updateConfig] / [markState] / [update] 都是**调用即计**，不看这次调用是否真的改了东西。
     * 对**不存在的 id**，它们的 `_instances.update { list.map { ... } }` 是恒等变换，
     * 但计数照样自增。而 [retryManifestLoad] 一旦计数 > 0 就永久拒绝 ——
     * 单看这两点，会得出「一次空写永久废掉唯一恢复出口」的结论（round34 审计 SP-03 原文）。
     *
     * **但那个前置条件在当前结构下不可达**，理由是一条完整的互斥链：
     *
     * 1. 把一个 id 从 `_instances` 移除只有两条路：[delete]（经 [beginDeleteTransaction]
     *    的 `filterNot`）与 [loadFrom] 的整份替换；其余写点全是 `map`/追加，长度不减。
     * 2. [delete] 在 [manifestLoadFailed] 为真时**直接拒绝**（见 `delete()` 开头的守卫），
     *    连内存都不摘。
     * 3. [loadFrom] 的**每一个**成功出口都先调 [markManifestLoadSucceeded] 把位清掉。
     * 4. 该位在进程内只能被置位两次（init + 用户点重试），且 init 自带一次自动重试。
     *
     * ⇒ 「位为 true 期间出现第一个不存在的 id」不可能发生。
     *
     * **什么情况下这条会变成真缺陷**：若将来给 [delete] 加一条绕过拒写的路径，或给
     * `_instances` 加一条不经过上述两条路的移除方式 —— 那时请回来读这段，并按 SP-03
     * 的方案（把计数挪进 `update{}` 内部、只在真的改了东西时计）修。
     */
    private fun countMutationWhileLoadFailed() {
        if (_manifestLoadFailed.value) mutationsWhileLoadFailed.incrementAndGet()
    }

    val selected: DshInstance?
        get() = _instances.value.firstOrNull { it.id == _selectedId.value }

    fun byId(id: String): DshInstance? = _instances.value.firstOrNull { it.id == id }

    fun select(id: String) {
        if (_instances.value.any { it.id == id }) {
            _selectedId.value = id
            countMutationWhileLoadFailed()
            saveAsync()
        }
    }

    /** 新建一个实例（仅建目录与元数据，尚未安装 dsh），返回该实例 */
    fun create(name: String, model: String = DshInstance.MODEL_FLASH): DshInstance {
        // BL-099：id 的"生成 → 判重 → 占位"收进同一临界区（[createLock]）。
        // 旧实现 newId() 判重后返回、由本函数在锁外 mkdirs —— 两步之间无锁，并发的 create
        // 理论上能拿到同一个 id（先查后建）。
        // 占位即"建出实例目录"：newId 的 dir.exists() 判据查的就是它，目录落盘 = 占用生效；
        // 清单（_instances）入表晚一步没关系 —— 判据里的目录检查会拦住后来者。
        val id = synchronized(createLock) {
            val fresh = newId()
            DshPaths.instanceDir(fresh).mkdirs()
            DshPaths.instanceHome(fresh).mkdirs()
            DshPaths.instanceWorkspace(fresh).mkdirs()
            fresh
        }
        val inst = DshInstance(
            id = id,
            name = name,
            model = model,
            // ★ R27 / P0-C：不再用 0（系统随机分配），改成一个**稳定的首选端口**。
            //
            // 理由：dsh 的 cookie 名编进了 host:port（browser-auth.ts:106-107），端口一变
            // cookie 就作废 ⇒ 外部浏览器每次都要重新认证，而 token 每次启动都会换新。
            // 端口稳定后，那条 30 天有效的 cookie 才能在浏览器里长期起作用。
            //
            // 0 仍然可能出现在两种情形：①端口段全被占（preferredPort 回落 0）；
            // ②用户在设置页手工改成 0。两者都由 DshRuntime.resolveLaunchPort 的正常路径处理。
            port = preferredPort(seqOf(id), _instances.value.mapNotNull { it.port }.toSet())
        )
        _instances.update { it + inst }
        if (_selectedId.value == null) _selectedId.value = id
        countMutationWhileLoadFailed()
        saveAsync()
        return inst
    }

    /**
     * 实例 id 的组装规则（public 纯函数，便于单测；BL-099 从 [newId] 的内联拼接抽出）。
     * 形如 `inst-1700000000000-3-7f2a`：毫秒时间戳 + 进程序列号 + 16 位随机值的十六进制
     * （[Integer.toHexString]，小写、无零填充 —— 与旧拼接逐字节一致）。
     * 唯一性保证（与清单、instances 目录互查重）在 [newId] 的循环里，不归本函数。
     */
    fun buildId(ms: Long, seq: Int, rand: Int): String = "inst-$ms-$seq-${Integer.toHexString(rand)}"

    /**
     * 用不可重复的 id：毫秒 + 进程序列号 + 随机后缀（拼接规则见 [buildId]）。
     * ★ 必须在 [createLock] 临界区内调用：判重（清单 + 目录）与调用方的"目录占位"之间
     *   一旦可插入别的创建者，两个并发 [create] 就能拿到同一个 id（BL-099）。
     */
    private fun newId(): String {
        while (true) {
            val id = buildId(
                System.currentTimeMillis(),
                seq.incrementAndGet(),
                (Math.random() * 0xffff).toInt()
            )
            if (_instances.value.none { it.id == id } && !DshPaths.instanceDir(id).exists()) return id
        }
    }

    /**
     * 更新某实例（传入已修改的副本），并持久化。
     *
     * BL-100：**先 copy 再入表**。旧实现把传入对象的 `updatedAt` 原地改掉、再把**同一引用**
     * 放进列表 —— 传入的就是列表内对象（别名）时，新列表与旧列表结构相等，
     * MutableStateFlow 的相等性抑制会让这次变更**静默不发射**（收集者看不到，且无任何征兆）。
     * 现在统一以"复制品"入表：调用方的所有字段改动都被带着走，列表项引用必然变化 ⇒ 可靠发射；
     * 传入对象自身也不再被本方法偷偷改动。
     * （字段可变性与写入路径的整体约定见 [DshInstance] 类 KDoc。）
     */
    fun update(instance: DshInstance) {
        val next = instance.copy(updatedAt = System.currentTimeMillis())
        _instances.update { list -> list.map { if (it.id == next.id) next else it } }
        countMutationWhileLoadFailed()
        saveAsync()
    }

    /** 只改配置字段（设置页用） */
    fun updateConfig(
        id: String,
        name: String? = null,
        model: String? = null,
        profile: String? = null,
        port: Int? = null,
        /**
         * 自定义 `HOME`（rootfs 内绝对路径）。传 `null` = **不改**（与其他参数同款语义）。
         * 要"恢复默认"请传 [clearHomeDir] = true —— 两者分开是因为 `null` 已经表示"不动"。
         */
        homeDir: String? = null,
        /** 把 [DshInstance.homeDir] 清成 `null`（恢复默认的实例目录）。优先于 [homeDir]。 */
        clearHomeDir: Boolean = false,
        /**
         * P0-1 显式风险开关：传 `null` = 不改；true = 用户确认后打开无沙箱模式；false = 收回。
         * 只负责持久化，**是否允许打开**由设置页按探测结论判（见 [canEnableDangerFullAccess]）；
         * 运行期还会再按结论把关（见 [sandboxPermissionModeEnv]）。
         */
        dangerFullAccess: Boolean? = null,
    ) {
        _instances.update { list ->
            list.map {
                if (it.id != id) it else it.copy(
                    name = name ?: it.name,
                    model = model ?: it.model,
                    profile = profile ?: it.profile,
                    port = port ?: it.port,
                    homeDir = if (clearHomeDir) null else (homeDir ?: it.homeDir),
                    dangerFullAccess = dangerFullAccess ?: it.dangerFullAccess,
                    updatedAt = System.currentTimeMillis()
                )
            }
        }
        countMutationWhileLoadFailed()
        saveAsync()
    }

    fun rename(id: String, newName: String) = updateConfig(id, name = newName)

    /** 标记安装状态并记录版本 / 失败原因 */
    fun markState(id: String, state: DshInstance.State, version: String? = null, error: String? = null) {
        _instances.update { list ->
            list.map {
                if (it.id == id) it.copy(
                    state = state,
                    dshVersion = version ?: it.dshVersion,
                    lastError = if (state == DshInstance.State.BROKEN || state == DshInstance.State.NOT_INSTALLED) {
                        error ?: it.lastError
                    } else {
                        null
                    },
                    updatedAt = System.currentTimeMillis()
                ) else it
            }
        }
        countMutationWhileLoadFailed()
        saveAsync()
    }

    /**
     * 依据磁盘真实内容校准所有实例状态（IO 线程调用）。
     *
     * fix12（Round 25 §2.2）：判定内核改为顶层纯函数 [planRepair]，这里只负责"取事实 + 落裁决"：
     * - 自己的树完整（有 version 且有 `lib/bin.js`）→ READY，版本纠正为磁盘真实值；
     *   此时 **BROKEN 会自愈**（BROKEN 是"条件 sticky"：只在树不完整时保留）。
     * - 自己的树不完整（包括"有 package.json、缺 lib/bin.js"的半棵树）→ NOT_INSTALLED（BROKEN 保留）。
     * - 自己没有树、预装完整且版本相符（目标为 null / latest 也算）→ READY + 预装版本。
     * - 任一侧读盘抛异常 → 这个实例原样不动（事实不明时改结论 = 把可恢复的故障变成永久误判）。
     * - 只清掉 INSTALLING 这种"卡死"的瞬态（它落到 NOT_INSTALLED/READY 的兜底里）。
     */
    fun repair() {
        // 0) 顺带清掉历史遗留的凭据文件（见该函数的注释）。
        //    放在 repair 里是因为这里本来就在 IO 线程上、本来就要遍历全部实例 ——
        //    这是"就地升级上来的旧安装"唯一会被统一扫一遍的时机。
        cleanupLegacyCredentialFiles()
        // ★ 先在 `_instances.update {}` 之外算好"磁盘事实"：update 的 lambda 在并发修改时会
        // 被重试，把文件 IO 放在里面（旧实现）会有两个坏处：① 同样的 readText 被重复执行；
        // ② 在原子更新的重试循环里持有 IO 时间。现在只把结果带进去做纯内存替换。
        val planned = HashMap<String, RepairPlan>()
        // ★ r31-s02-conc-01：裁决必须连同它**基于的那份快照项**一起带走 —— 写回时用它做
        //   "期望前态"校验（见 [applyRepairPlans]）。只留 plan 的话，"该不该落这个结论"
        //   这个问题在写回时已经无从回答（快照项被 GC 掉了）。
        val baseline = HashMap<String, DshInstance>()
        // 预装 dsh 的事实：**循环外只读一次**（它是所有实例共享的底座，每个实例各读一遍纯属浪费 IO）。
        // 判定顺序与 `effectiveDshDir` 的解析顺序同口径 —— 见 [planRepair] 序 2/序 3。
        val pre = readInstallFacts(File(DshPaths.ROOTFS_DIR, DshPaths.PREINSTALLED_DSH_REL))
        _instances.value.forEach { inst ->
            // ★ 判定"这个实例装好了没"必须区分两件事：
            //   ① 实例**自己**的 node_modules（真实安装结果）
            //   ② rootfs 里的**预装** dsh（共享底座）
            // 旧实现用 effectiveDshPackageJson（会回退到预装）判"有没有包"，于是"请求 0.2.1、
            // 安装失败"的实例会因为预装有 0.1.6 而被判成 READY —— 卡片出现"标题 0.2.1 /
            // 副标题 0.1.6 / 就绪"这种自相矛盾的状态。现在两份事实分别取、由 [planRepair] 裁决。
            //
            // ★ 必须用 [DshPaths.ownDshDir] 而不是 effectiveDsh*：后者"看到 package.json 就认为
            //   是它"，而这正是本轮要收口的错位（宿主按 package.json 判、脚本按 lib/bin.js 判）。
            val own = readInstallFacts(DshPaths.ownDshDir(inst.id))
            val plan = planRepair(inst, own, pre)
            if (plan.keepAsIs) {
                // 事实不明：状态原样留着，但必须留痕 —— 否则"这次启动为什么没校准"无从解释。
                DshLogBus.append("[instances] ${inst.id}: ${plan.reason}; state left unchanged")
                return@forEach
            }
            planned[inst.id] = plan
            baseline[inst.id] = inst
        }

        // ★ r31-s02-conc-01：写回走 [applyRepairPlans]（纯函数，带期望前态校验），不再在
        //   `_instances.update {}` 的 lambda 里用 `changed = true` 记录副作用 —— 那个 lambda
        //   在并发冲突时会被重试，一次被中止的尝试也会把 changed 置真。
        var applied = RepairApplyResult(emptyList(), changed = false, skipped = emptyList())
        _instances.update { list ->
            applied = applyRepairPlans(list, planned, baseline, System.currentTimeMillis())
            applied.instances
        }
        applied.skipped.forEach { id ->
            DshLogBus.append(
                "[instances] $id: repair verdict dropped (state/version changed after the snapshot; " +
                    "keeping the newer in-memory value)"
            )
        }
        if (applied.changed) {
            // ★ R3b-B4（fix12 收尾）：repair 也是**改内存**的路径，必须计入"读失败窗口内的改动"，
            //   否则重试读成功时会把它整份覆盖（`_instances.value = parsed.instances`），
            //   用户看到的"已按磁盘校准"会在一秒后变回磁盘上的旧结论。
            countMutationWhileLoadFailed()
            saveAsync()
        }
    }

    /**
     * 读一份 dsh 树的三件事实（[InstallFacts]）：version / 有无 `package.json` / 有无 `lib/bin.js`。
     *
     * ★ 只认 `package.json` 是**文件**（[File.isFile]）：同名目录不算（`readText` 会 EISDIR，
     *   但那就该走 readError 而不是"有 package.json"）。
     * ★ "读 package.json 抛异常" 与 "文件不存在" 必须分开：前者是 EIO/权限（事实不明，不能动状态），
     *   后者是"确实没有"（可判 NOT_INSTALLED）。这是 [planRepair] 序 0 的输入。
     *
     * ★ 从 `private` 提到 `internal`（R26 / E6 §5.3-17）：这是 `planRepair` 的**唯一**输入入口，
     *   而 `R26ConsistencyTest` 要拿它和 `DshInstaller.isInstallComplete` 做跨实现一致性对照。
     *   若保持私有，测试只能**重抄**一遍解析逻辑（我第一版就是这么写的）—— 那是"镜像实现"型假绿：
     *   生产侧解析改了，测试的抄本不跟着改，断言仍然绿，等于没测。
     */
    internal fun readInstallFacts(dir: File): InstallFacts {
        val pkg = File(dir, "package.json")
        val hasPkg = pkg.isFile
        val hasBin = File(dir, "lib/bin.js").isFile
        if (!hasPkg) return InstallFacts(version = null, hasPackageJson = false, hasBinJs = hasBin)
        val reading = runCatching { pkg.readText() }
        val text = reading.getOrNull()
            ?: return InstallFacts(version = null, hasPackageJson = true, hasBinJs = hasBin, readError = true)
        // 解析失败（坏 JSON）不算"读失败"：文件读到了，只是内容认不出 ⇒ 按"没有版本"处理，
        // 与 DshInstaller.readVersionFromPackageJson 的 runCatching 口径一致。
        val version = installFactsVersionOf(text)
        return InstallFacts(version = version, hasPackageJson = true, hasBinJs = hasBin)
    }

    /**
     * 从 package.json 文本取 `version`：解析不了 / 不是对象 / 缺失 / 非字符串 / 空串 ⇒ null。
     *
     * 语义与 `DshInstaller.readVersionFromPackageJson` 的 `pkg.version?.takeIf { it.isNotBlank() }` 一致；
     * 分开实现是为了让"读文件"与"解析文本"两步各自可判（前者失败才是 readError）。
     *
     * ★ 同 [readInstallFacts]：提到 `internal` 供跨实现一致性测试直接用（避免测试重抄逻辑）。
     */
    internal fun installFactsVersionOf(text: String): String? = runCatching {
        val root = JsonParser.parseString(text)
        if (!root.isJsonObject) return@runCatching null
        root.asJsonObject.stringOrNull("version")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * 清掉**历史版本**留下的凭据文件：旧的 `credentials.env`（明文！）与 `credentials.enc`
     * （启动器自己那套 Keystore 密文）。
     *
     * ## 为什么现在才清、为什么必须清
     * 这两份文件是"启动器自己管 API Key"那个时期的产物。改造后 Key 归 dsh 自己管
     * （存在实例 home 里的 `.credentials.yaml`），启动器**再也不会读它们** ——
     * 也就是说，旧安装升级上来之后，一个**明文 API Key 会一直躺在实例目录里**，
     * 而没有任何功能需要它。删除是纯粹的卫生问题，但它涉及密钥，不能拖。
     *
     * ## 为什么放在 repair（而不是一次性迁移）
     * 不需要额外的版本标记：这两份文件的存在本身就是"旧安装"的判据，
     * 而 repair 在每次启动时都会跑一遍全部实例。删一个不存在的文件是空操作，
     * 幂等、无状态、不会因为"迁移标记丢了"而漏清。
     *
     * 只删**文件**，不动目录。失败静默忽略（下次启动还会再试）。
     */
    private fun cleanupLegacyCredentialFiles() {
        _instances.value.forEach { inst ->
            listOf("credentials.env", "credentials.enc").forEach { name ->
                runCatching {
                    val f = java.io.File(DshPaths.instanceDir(inst.id), name)
                    if (f.exists() && f.delete()) {
                        DshLogBus.appendFor(inst.id, "[instances] 已清理遗留凭据文件 $name（启动器不再管理 API Key）")
                    }
                }
            }
        }
    }

    /**
     * 删除实例：从清单移除并异步删除磁盘目录（约 300MB，不能放主线程）。
     *
     * ★ fix12（Round 25 §2.6）：**写盘成功才删目录**。旧实现是"先摘内存、异步写盘、无条件删目录"，
     *   那次写盘一旦失败（磁盘满 / rename 失败 / 读失败期间被拒写），磁盘上的清单**没变**而目录
     *   已经删掉 ⇒ 下次冷启该实例"原样复活"、点进去是一个空目录（E2-N-1 / N-8 实测复现）。
     *   现在把"写清单"提到删目录之前、并且同步等它出结果；写不进去就把内存**回滚**（实例回到
     *   列表）并让调用方知道删除没发生。
     *
     * @param onFinished 目录删完后回调（主线程/IO 线程不定，调用方自行切线程）。
     *                   写盘失败/拒绝时以 `false` 回调（且什么都没删）。
     * @return false = 拒绝（清单读取失败中 / 同一 id 的删除**事务仍在途**），**什么都没做**且已用
     *         `false` 回调。true = 已受理（真正的成败走 [onFinished]）。
     *
     * ★ SP-04：「在途」的判据是 [deleteInFlight]，不是 [pendingDeletes]。后者的生命周期只到
     *   "清单落盘成功"（[commitPendingDelete]），而收尾（删目录 / 删日志 / `_deleting` 清理 /
     *   终态上报）全在提交之后；只有前者覆盖**整个事务**，闸门才真正满足"一个 id 一个事务"。
     *   闸门在协程体的 `finally` 里释放 —— 正常完成、写盘失败回滚、异常、取消都走同一条。
     *   另：`byId(id) == null`（删不在清单里的 id）同样占闸，重复调用会被拒。
     */
    fun delete(id: String, onFinished: ((Boolean) -> Unit)? = null): Boolean {
        if (_manifestLoadFailed.value) {
            // 拒写期间删目录是最坏的一种"看起来成功"：目录没了、清单没变 ⇒ 重启就复活。
            // 所以这里**一步都不做**（连内存都不摘），让调用方去提示"当前不可删除"。
            DshLogBus.append(
                "[instances] delete $id refused: manifest load failed (its record cannot be rewritten safely)"
            )
            onFinished?.invoke(false)
            return false
        }
        val inst = byId(id)
        // 记住原位置：写盘失败回滚时按原位放回去，别把用户熟悉的排序打乱。
        // ★ 必须在 [beginDeleteTransaction] 摘内存**之前**取值（摘完就查不到了）。
        val removedIndex = _instances.value.indexOfFirst { it.id == id }
        val wasSelected = _selectedId.value == id
        // ★ SP-04：闸门（旧 :1069，只看 [pendingDeletes]）与"摘内存 + 登记待删"（旧 :1079）合并成
        //   一次原子调用 —— 检查与置位在同一临界区，[deleteInFlight] 覆盖到收尾之后。
        //   同一 id 的删除已在途：不重开第二个事务。两个事务会让**后者**的写盘替前者提交删除，
        //   前者的写再失败就回到"内存有、盘上没有"的原缺陷（比"没删掉"更糟）；更直接的坏处是
        //   两条事务抢同一棵目录树、各上报一条 DONE 行。
        // ★ fix-r31-104：拒绝时**必须**回调 —— 旧写法 `return true` 却永不回调，与 KDoc
        //   "true = 已受理、成败走 [onFinished]"矛盾；改为明确拒绝（回调 true 也不行 ——
        //   那等于替没开始的删除宣布结局）。
        if (!beginDeleteTransaction(id, inst)) {
            onFinished?.invoke(false)
            return false
        }
        if (wasSelected) _selectedId.value = _instances.value.firstOrNull()?.id
        _deleting.update { it + id }
        // 只有"确实改了内存"才计改动（读失败期间的删除会被上面的闸门直接拒掉，走不到这里）。
        countMutationWhileLoadFailed()
        // ★ 这里**不再** saveAsync()（老代码在摘内存后立刻异步写一次）：那次写的失败没人接，
        //   而真正的顺序要求是"清单落盘成功之后才允许删目录"——见协程里的同步写。
        DshAppScope.scope.launch {
            // ★ SP-04：整个事务体包在 try/finally 里 —— `finally` 是**闸门唯一的释放点**，
            //   也是 `_deleting` 的兜底移除点。为什么必须这样：
            //   ① 闸门 [deleteInFlight] 由 [beginDeleteTransaction] 在同步段占下，必须在**收尾之后**
            //      才放（否则第二次 delete 又能挤进"提交之后、收尾未完"那段窗口）；
            //   ② 事务体里有多处未被 runCatching 包住的调用（[DshLogBus.append]、
            //      `DshAppContextHolder.context?.getString`、[DshLogBus.removeStream] …），
            //      任何一处抛出都会让协程带着异常结束 —— 没有 finally 的话闸门**永久不释放**
            //      （该 id 从此再也删不掉，比原来的"卡片卡在删除中"更硬的死锁），
            //      `_deleting` 也会**永久残留**（卡片永远"删除中"、任务区永远挂一行）——
            //      后者是 SP-04 之前就存在的窄风险，这里一并收口。
            //   ③ 正常完成 / 写盘失败回滚 / `return@launch` / 异常 / 取消，五种出路走同一条释放路径，
            //      不需要在每个出口各写一遍"别忘了放闸"。
            try {
                // 先停掉可能还在跑的进程（不然删目录会留下活着的 node）。
                // ★ 必须等进程真正退出再删：stop() 是异步的（TERM→5s→KILL），
                // 若不等它，node 可能还在往 node_modules 写文件，deleteRecursively 就会留下
                // 一堆 300MB 级残留且无提示（界面早已把实例从列表里移除）。
                // 等待上限 [DELETE_WAIT_TIMEOUT_MS]（= [DshRuntime.STOP_SETTLE_BUDGET_MS]，
                // 与 stopAndWait 的预算同源），超时也硬删并靠日志提示。
                //
                // ★ 归属校验（BL-036 重写；旧判据 `runningInstanceId() == id` 漏掉了 Stopping）：
                // DshRuntime 是单实例策略，stop() 停的是**当前正在运行的那个实例**，与传入的 id 无关。
                // 无条件调用会"删除没在跑的 B 却杀掉正在跑的 A"（用户只点了删除 B，A 的会话却断了）。
                // 所以先只对**本实例**发 [DshRuntime.stopIf]（幂等：Starting/Running 拉进 Stopping；
                // 已在 Stopping 或没在跑则 no-op、返回 false —— 返回 false 不代表"停完了"，所以
                // 不看返回值，统一由下面的轮询做"是否真的离场"的唯一判据），
                // 再轮询 [DshRuntime.activeInstanceId]（含 Stopping）直到 != id。
                // 旧实现跳过"已经在 Stopping"的实例不等待，于是停止窗口内删实例会与 node 收尾
                // 抢写盘 —— 这正是要修的 BL-036。
                // 若 activeInstanceId() 返回的是**别的实例**（单实例策略下罕见）：不等它、也不停它，
                // 直接删本实例（保留原有归属校验思想）。
                // ★ BL-151（R18 = K13②/P5-6/P1-4）：删除实例必须先取消**进行中的安装**。
                // 旧实现只停运行时（下面的 stopIf + 轮询），安装（npm 在 DshAppScope 里跑）完全没被
                // 通知：npm 继续写 node_modules，随后 deleteRecursively() 与它抢盘 → 目录残留；
                // 更糟的是残留目录会在"清单为空"的启动路径上被 adoptOrphanInstanceDirs 收编——
                // 已删实例"复活"。cancel 与 stopIf 相互独立（cancel 杀的是 tag=id 的安装 proot，
                // 见 DshInstaller.killActive→ProotProcessExecutor.destroyActive；运行期 proot 不在
                // ProotProcessExecutor 的 actives 表里，不会被误杀），所以先 cancel 再 stopIf。
                //
                // ★ 实读结论（写这段代码前核对过 DshInstaller.cancel()，:528-577）：它**同步**发完
                // 取消信号（标 cancelled + 取消 job + 放掉单飞闸门 + SIGQUIT 安装 proot 并挂一个
                // 非阻塞的强杀升级线程）就返回 —— **不等待 npm 退出**。因此下面的等待循环必须在
                // "运行时离场"之外再加"安装收尾"判据（见循环处注释）。
                // cancel 可能抛（守卫竞态等）——runCatching 包住；失败也不中止删除。
                //
                // ★ 任务区关联影响（已核实：可接受，且不改 DshTask.kt）：cancel 收尾会向
                // DshTasks.finished 上报一条 CANCELLED 行（DshInstaller.cancel :566-576），而此刻实例
                // 已被摘出清单（byId == null → 标题回落到 version/id）——即"删除一个正在安装的实例"
                // 会在任务区留下一条指向**已删实例**的"已取消"历史行。这在任务语义上是对的：
                // finished 是**事件**历史而不是状态表，"这次删除顺带取消了安装"本身就是该留下的事件；
                // 且它不会失控：上限 MAX_FINISHED=20 自动淘汰最老的，终态行在任务区一律无动作按钮、
                // 整行无点击监听（TaskAdapter 对终态强制 Action.NONE 并清监听），点不出指向已删实例的界面。
                val appCtx = DshAppContextHolder.context
                val installer = appCtx?.let { DshServices.installer(it) }
                // ★ BL-244（步骤 2）：取消之前先把**这一次**安装任务的 Job 抓在手里。
                //   为什么必须在 cancel 之前：cancel 之后紧接着可能就有新一次安装接管登记表
                //   （`running[id] = jobB`），那时再读就抓到别人的 job 了。
                val installJob = installer?.installJobOf(id)
                val cancelNote = if (installer == null) {
                    "skipped (no app context)"
                } else {
                    // "请求时有没有可取消的任务"只进日志：cancel 自身有守卫（无任务时 no-op 并记
                    // "[install] cancel ignored …"），这里先记下请求时的状态，便于排障时区分
                    // "本来就没有安装"与"cancel 没生效"。
                    val hadActiveInstall = installer.isInstalling(id) || installer.statusOf(id) != null
                    runCatching { installer.cancel(id) }.fold(
                        onSuccess = {
                            if (hadActiveInstall) "requested (in-flight install signalled)"
                            else "no active install"
                        },
                        onFailure = { e -> "failed: ${e.message}" }
                    )
                }
                // ★ 保持全局（与 stopTimedOut 同一理由：该实例正在被删除，写进它的实例流没人能再看）。
                DshLogBus.append("[instances] install cancel for ${inst?.name ?: id}: $cancelNote")
                val reason = DshAppContextHolder.context?.getString(R.string.dsh_reason_deleted)
                    ?: "Instance deleted"
                runCatching { DshRuntime.stopIf(id, reason) }.onFailure { e ->
                    // stopIf 设计上不该抛；万一抛了也不能让删除协程死掉（那样 _deleting 永远清不掉），
                    // 继续走下面的等待循环 —— 进程若真在跑，还会被等到超时才硬删。
                    DshLogBus.append("[instances] stopIf failed for $id: ${e.message}")
                }
                var stopTimedOut = false
                // ★ BL-151：等待条件 = "运行时离场" **或** "安装收尾完成"（两者共用同一个 deadline，
                // 总预算与旧实现完全相同，不叠加）。两条安装侧判据的分工：
                // · [DshInstaller.isInstalling]（= 单飞闸门）在 cancel() 返回那一刻就被放掉 ——
                //   拿它做唯一判据等于没等（cancel 不等 npm 退出，见上）。保留它只覆盖"取消没生效 /
                //   删除期间又有任务占闸"这类窗口，是廉价的第一道检查；
                // · "npm 真退了吗"由 [installProotStillAlive] 回答：读安装的 dsh-install.pid，
                //   pid 存活且 cmdline 里同时有 proot 与本实例 id（与 BL-041 的孤儿清理
                //   cleanupStaleInstallProcess 同一判据）。该文件在"pid 解析成功"时写入、
                //   在 runInstall 的 finally（一切终态）compare-and-delete —— 文件还在且进程
                //   活着 ⇔ npm 还在写盘；SIGQUIT→proot 退出→finally 删文件后循环自然退出。
                //   连"App 上次被杀、留了活着的孤儿 npm"这种跨进程残留也一并挡住（它同样在写盘，
                //   且不在本进程的 actives 里、cancel 杀不到它）。
                // 超时处理沿用既有口径（硬删 + 全局日志），不是新语义。
                val waitDeadline = System.currentTimeMillis() + DELETE_WAIT_TIMEOUT_MS
                // ★ BL-244（步骤 2）：等**刚刚被取消的那一次安装任务**真正收尾，再进下面的轮询。
                //
                // ## 为什么这是必须的（三条件循环单独不够）
                // [DshInstaller.cancel] 只能杀"已经存在的进程"，而任务体在 fork 之前有一整段没有
                // 挂起点的耗时活。cancel 之后 body 照旧往下走、仍会 fork npm —— 而那时三条件里的
                // `isInstalling` 已被 cancel 自己放掉（闸门），`installProotStillAlive` 在 pid 文件
                // 还没写（fork 未发生）或 pid 解析失败的机型上**恒为 false**。于是循环第一轮就退出，
                // `deleteRecursively()` 与刚 fork 出来的 npm 抢同一个 node_modules。
                // 配合 `DshInstaller.runInstall` 的 fork 前取消检查点，这里的 join 把"取消 → 目录被删"
                // 这段顺序钉住：任务体（含它的 finally 与 pid 文件清理）先收尾，目录才可能被删。
                //
                // ## ★ 硬约束 1：等待必须在安装器那把所有权锁**之外**
                // 本函数全程不取安装器那把对象监视器（它不碰安装器的任何所有权状态），join 也不取
                // 任何锁。反过来做（持那把锁等 job）会成环：任务体的 finally 要拿同一把锁才能
                // `running.remove` + 放闸；持锁等待 ⇒ job 永远收不了尾 ⇒ 白等满 deadline。
                // 更糟的是 `install()` 在**主线程**被调用（实例列表页的"重试"/设置页的"重新安装"），
                // 对象监视器会把主线程阻塞住 —— 那就是 ANR。
                // 同理，**join 也不许阻塞线程**：`Job.join()` 是挂起而非阻塞，且本函数跑在
                // [DshAppScope] 的 IO 弹性线程池上，等待期间不占线程。
                //
                // ## ★ 硬约束 2：与下面的轮询**共用同一条** [waitDeadline]
                // 不新增第二个预算（与 BL-151 "总预算不叠加"同一口径）：用户看到的"删除中"最长仍是
                // [DELETE_WAIT_TIMEOUT_MS]。join 超时即走既有硬删路径，行为与修复前等价 ——
                // 也就是说这一改**只会更早放行**（任务提前收尾就立刻进循环），不会更晚。
                //
                // 用捕获的 [installJob] 而不是"等 running 表清空"：表会被"取消后秒重装"覆盖成新任务，
                // 而且未调度即取消的 job 会永久残留在表里（见 [DshInstaller.installJobOf] 的说明）。
                // `join()` 对"已完成"与"从未被调度"的 job 都立即返回。
                if (DshInstaller.shouldWaitForInstallTask(installJob)) {
                    val remaining = waitDeadline - System.currentTimeMillis()
                    if (remaining > 0) {
                        val joined = withTimeoutOrNull(remaining) { installJob?.join() }
                        // 保持全局：这是"删除事务等了安装任务 / 是不是等到了"的唯一证据。
                        DshLogBus.append(
                            "[instances] install task for ${inst?.name ?: id} " +
                                if (joined != null) "finished before delete" else "still running at deadline"
                        )
                    }
                }
                while (DshRuntime.activeInstanceId() == id ||
                    installer?.isInstalling(id) == true || installProotStillAlive(id)
                ) {
                    if (System.currentTimeMillis() >= waitDeadline) {
                        stopTimedOut = true
                        break
                    }
                    delay(DELETE_WAIT_POLL_MS) // 协程里轮询：让出线程，别阻塞
                }
                if (stopTimedOut) {
                    // ★ 保持全局（不进该实例自己的日志）：这个实例正在被**删除**，写进它的实例流
                    // 等于刚写完就要被丢弃/重建，谁也看不到。而"删除时进程没停干净"恰恰是排障
                    // 要的（残留 300MB），所以必须留在全局流里。
                    DshLogBus.append(
                        "[instances] stop timed out for ${inst?.name ?: id}, deleting directory anyway"
                    )
                }
                // ★ fix12（E2-N-8）：**先让清单落盘，成功之后才允许删目录**。
                //   顺序不能反：目录一旦删掉就无法回滚（300MB 的用户 home/workspace 也在里面），
                //   而清单写失败是**可回滚**的（把内存里的实例放回去即可）。
                //   写盘必须同步等结果（writeMutex 内 writeNow），不能用 saveAsync 那种 fire-and-forget
                //   —— 旧实现正是"异步写 + 无条件删"，写失败时实例在下次冷启原样复活、点进去是空目录。
                // ★ 测试注入点（测试专用，生产恒为 null）：把"提交之前抛出"这条出路钉成可复现的。
                //   放在这里是因为它正好是"已摘内存 + 已登记待删、还没落盘"这段的末端 ——
                //   也就是 finally 那条补偿必须负责的全部形态。它不改变任何生产时序。
                deleteBeforeManifestWriteHook?.invoke(id)
                val manifestWritten = writeMutex.withLock {
                    runCatching { writeNow(excludeId = id) }.fold(
                        onSuccess = {
                            _manifestWriteFailed.value = false
                            // ★ r31-s02-conc-03：提交必须**在本临界区之内**。放到 withLock 之后会留一个
                            //   窗口：排队等锁的 saveAsync 可能在"本次写已成功"与"撤销待删登记"之间拿到锁，
                            //   把待删记录重新补回快照并落盘 —— 那就变成"界面说删了、盘上还在"，冷启复活。
                            commitPendingDelete(id)
                            true
                        },
                        onFailure = { e ->
                            _manifestWriteFailed.value = true
                            // 全局日志：与 saveAsync 的失败同一口径（影响所有实例的索引，不是某个实例的运行问题）。
                            DshLogBus.append("[instances] failed to write instances.json before delete: ${e.message}")
                            false
                        }
                    )
                }
                if (!manifestWritten) {
                    // 回滚内存：实例回到列表（按原位），否则界面会显示"已删除"而磁盘上它还在。
                    //
                    // ★ R3b-B3-5（fix12 收尾）：回滚必须**幂等**。等待写盘的这段时间里
                    //   `retryManifestLoad()` 可能已经把磁盘真相整份替换进来（`_instances.value =
                    //   parsed.instances`），而磁盘上这条记录**还在**（本次写盘正是失败的）——
                    //   无脑插回就会得到"同一 id 两份"，`_instances` 是 List 不是 Set，
                    //   `byId`/`firstOrNull` 只取第一份，`updateConfig` 的 map 却会同时改两份。
                    //   所以插回前先查：已经在列表里（说明重读已经把它放回来了）就不重复插。
                    // ★ r31-s02-conc-03：撤销待删登记必须与回滚**同一临界区**，且要先回到内存再撤销
                    //   （反了会露出一个"内存和待删表里都没有它"的窗口，那一刻的并发写照样会丢记录）。
                    rollbackPendingDelete(id) { restoreInstanceInPlace(id, inst, removedIndex) }
                    if (wasSelected) _selectedId.value = id
                    _deleting.update { it - id }
                    // 任务区不留终态行：这次删除**没有发生**（连目录都没动），留一条 DONE/FAILED
                    // 反而像是在说"删除执行过了"，与实例仍在列表里的事实冲突；`_deleting` 移除后
                    // 投影里那条"删除中"自然消失。
                    onFinished?.invoke(false)
                    return@launch
                }
                // ★ r31-s02-conc-03：清单已落盘 = 删除**已提交**，待删登记已在上面那次写的临界区内撤销。
                //   之后任何写都不会再把该实例补回快照（否则删目录失败留下墓碑时，并发的 saveAsync
                //   会把它写回盘上 —— 与下面 R3b-B3-6 的墓碑语义正好相反）。
                val ok = runCatching { DshPaths.instanceDir(id).deleteRecursively() }.getOrDefault(false)
                // ★ R3b-B3-6（fix12 收尾）：目录删不干净时留下墓碑。
                //   实例记录已经从清单里摘掉，但残留目录会让下次冷启的 adoptOrphanInstanceDirs
                //   **原样收养回来**（它只按"目录存在且不在清单里"判）——用户看到"删掉的实例又回来了"，
                //   而且是个空壳（state=NOT_INSTALLED）。这里记下 id，收养时跳过。
                //   只影响按目录扫描的收养路径：如果用户之后真的新建了一个同名 id（几乎不可能，
                //   id 带时间戳+序号+随机后缀），也不会被这条挡住（`create` 走的是 newId，不经过收养）。
                if (!ok) {
                    tombstonedInstanceIds.update { it + id }
                    DshLogBus.append(
                        "[instances] delete $id dir left files behind; marked as tombstoned so the " +
                            "orphan adoption will not resurrect it"
                    )
                }
                // ★ 保持全局：同上，删除结果是"实例管理"这件事的结论，不是该实例运行期间的输出。
                //   实例页此刻正在被关掉，写实例流没有接收方（实例日志文件也不在实例目录里，
                //   见下方删除块 —— 旧注释"日志文件也已被删"的表述一并更正）。
                DshLogBus.append(
                    "[instances] delete ${inst?.name ?: id} dir: ${if (ok) "done" else "leftover files"}"
                )
                // 实例已删：回收它的内存流（buffer / StateFlow / 文件句柄缓存）。
                // ⚠️ 残余窗口（BL-080 复核）：DshLogBus.appendFor 对未知 id 会**按需重建**内存流，
                //    删除收尾阶段唯一还可能迟到的写方是停止协程的 "[runtime] … 已停止" 收尾行
                //    （见 DshRuntime.stop 的 synchronized 块，Idle 落状态与 appendFor 只隔几微秒）。
                //    最坏后果：重建一条内存流（后续被 MAX_STREAMS=32 的 LRU 自然淘汰）+ 在极窄竞态下
                //    重写一份 ≤1MB 实例日志文件 —— 与 BL-076 原症状同级、有界，故接受；彻底闭环需要
                //    DshLogBus 侧加删除墓碑（不在本文件职责内，登记于报告）。
                DshLogBus.removeStream(id)
                // BL-080/BL-076：实例日志文件是 `<filesDir>/dsh/logs/instance-<id>.log`（由
                // DshPaths.LOG_FILE 的父目录推导，见 DshLogBus.instanceLogFile），**不在实例目录里**，
                // 上面 deleteRecursively() 带不走它 —— 全仓原先没有别的删除方（旧注释"它的目录与
                // 日志文件紧接着就要 deleteRecursively()"是错的：日志文件不在实例目录内），
                // 不删就每删一个实例留一份 ≤1MB 孤儿。放在 removeStream **之后**：removeStream 清掉
                // 内存流与文件句柄缓存后，之后即使再有迟到的 appendFor(id, …) 也只会重建内存流、落盘
                // 是惰性的（再凑满一次 flush 才会重写文件，删除收尾阶段没有这种写入方）；
                // 若反过来先删文件再 removeStream，还挂在 pendingForFile 里的行下一次 flush
                // 就会把文件原地写回来。delete() 返回 false（文件本就不存在）时不打日志，避免噪音。
                runCatching {
                    if (DshLogBus.instanceLogFile(id).delete()) {
                        DshLogBus.append("[instances] removed instance log file for $id")
                    }
                }.onFailure { e ->
                    // 删不掉也只是残留一个日志文件，不该拖垮删除收尾 —— 但得留痕（否则是静默孤儿）。
                    DshLogBus.append("[instances] failed to remove instance log file for $id: ${e.message}")
                }
                _deleting.update { it - id }
                // ★ 终态上报要在 `_deleting` 移除**之后**，但要注意它不能改写"删除是否成功"的判定 ——
                //   失败（有文件残留）在**任务语义**里算 DONE 还是 FAILED？这里选 DONE + 把残留写进 stage：
                //   "删除"这个动作本身确实执行完了（目录删到不能再删），失败的是文件系统层面的残留，
                //   实例记录已经从清单里摘掉、用户也不会再看到它 —— 把它标成 FAILED 反而像"删除没发生"。
                //   真正需要追残留的人看的是上面那行日志（全局流）与实例卡片。
                //   还有一处**必须**这么做：`_deleting` 已移除 → 投影（DshTasks.tasks）里那条"删除中"
                //   已经消失，若终态上报还标 CANCELLED/FAILED，界面会出现"删着删着突然说被取消"的怪状态。
                DshTasks.report(
                    DshTask(
                        id = DshTasks.deleteTaskId(id),
                        kind = DshTask.Kind.DELETE,
                        title = inst?.name ?: id,
                        stage = if (ok) {
                            DshAppContextHolder.context?.getString(R.string.dsh_task_deleted) ?: "Deleted"
                        } else {
                            DshAppContextHolder.context?.getString(R.string.dsh_task_deleted_with_leftover)
                                ?: "Deleted (some files remain)"
                        },
                        action = DshTask.Action.NONE,
                        state = DshTask.State.DONE,
                        instanceId = id
                    )
                )
                onFinished?.invoke(ok)
            } finally {
                // ★ SP-04：`_deleting` 的幂等兜底移除。
                //   两个正常出口（成功 :~1301、回滚 :~1248）各减过一次，这条只在**异常路径**上
                //   真正生效 —— 目标是既有的"永久残留"（卡片永远删除中、任务区永远挂一行），
                //   而不是改变正常路径的时序：`_deleting` 仍在终态上报**之前**移除，
                //   上方那段顺序注释（"上报要在 `_deleting` 移除之后"）与既有决定一字未动。
                //   这里减的必然是**本次事务的 id**（闭包捕获），不会误伤别的实例。
                _deleting.update { it - id }
                // ★ P1（pendingDeletes 泄漏）：事务在**提交之前**异常退出时，没有任何出口撤销待删
                //   登记 —— 于是该 id 在本进程内再也删不掉（[beginDeleteTransaction] 的
                //   `pendingDeletes.containsKey`），且此后每一次**普通**写盘（[saveAsync] →
                //   [writeNow]，不带 excludeId）都会把这份**陈旧快照**当成"磁盘真相"合并进清单：
                //   内存里改名/改配置的新值会被它覆盖（`at >= 0 -> out[at] = pending`），冷启后改动丢失。
                //
                //   为什么判据是"表里还有它"而不是"走到这里就该回滚"：正常成功出口在写盘临界区
                //   内已经 [commitPendingDelete]，写盘失败出口已经 [rollbackPendingDelete]，两者
                //   到这里判据都是假 ⇒ 一次 synchronized 判空即返回，时序与改动前**逐字相同**；
                //   而 `_deleting` 的移除仍早于它、[endDeleteTransaction] 仍是最后一句且全文唯一。
                //
                //   为什么必须是"回滚"（restore + 撤登记）而不是只 `pendingDeletes.remove(id)`：
                //   纯 remove 会让实例**凭空消失** —— 登记发生在 [holdPendingDelete]，它已经把实例
                //   摘出了 `_instances`；此刻内存与待删表里都没有它，而目录还在盘上。下次冷启
                //   [adoptOrphanInstanceDirs] 会把它收编成 `name = id` 的 NOT_INSTALLED 空壳
                //   （用户丢掉名称/版本/端口）。所以语义只能是"这次删除没发生、把它原样放回去"，
                //   与写盘失败那条出口完全一致。
                rollbackDeleteIfStillPending(id, inst, removedIndex, wasSelected)
                // 闸门最后释放：必须在 `_deleting` 之后，保证"第二次 delete 能进来"时
                // UI 上这一次的收尾痕迹已经清掉。
                endDeleteTransaction(id)
            }
        }
        return true
    }

    /** 异步统计某实例占用体积（列表里显示，IO 线程） */
    fun diskUsageAsync(id: String, callback: (Long) -> Unit) {
        DshAppScope.scope.launch { callback(DshPaths.dirSize(DshPaths.instanceDir(id))) }
    }

    /**
     * ★ BL-151（R18）：等待循环的安装侧判据 ——"这个 pid 是否仍是本实例的安装 proot"。
     *
     * 判据逐条镜像 [DshInstaller] 的孤儿清理（cleanupStaleInstallProcess）与 [ProcessUtil.killStale]
     * 的身份核验：pid>0、进程存活、cmdline 同时含 `proot` 与本实例 id（防 pid 复用误认）。
     * 抽成纯函数是为了能在 JVM 单测里钉住判据本身（真实判活/读 /proc 需要设备）。
     */
    fun isLiveInstallProot(pid: Long, alive: Boolean, cmdline: String?, instanceId: String): Boolean =
        pid > 0 && alive && cmdline != null && cmdline.contains("proot") && cmdline.contains(instanceId)

    /**
     * 读本实例的 `dsh-install.pid`（BL-041 三闭环的同一文件），回答"安装 proot 是否还在跑"。
     * 文件缺失/读不出/pid 不合法 → false（没有等待对象）；路径系统未就绪（JVM 单测等）→ false。
     *
     * ## ★ SP-02（round39）：为什么这里**没有**把"读不出"改成 `true`（三态读侧）
     *
     * 这道判据被 `delete` 的等待循环用（见下面 [DELETE_WAIT_TIMEOUT_MS] / 删除事务），
     * 语义方向是 **`true` = 继续等、`false` = 可以删**。于是"不确定"时**看起来**该偏向 `true`
     * （不删），round34 的 SP-02 建议正是这么写的。**这个方向被否决了**，理由三条（逐条可核对）：
     *
     * 1. **等待有 8s deadline，超时后硬删。** 等待循环是
     *    `while (activeInstanceId()==id || isInstalling(id) || installProotStillAlive(id))` +
     *    `if (now >= waitDeadline) { stopTimedOut = true; break }`（预算 [DELETE_WAIT_TIMEOUT_MS] =
     *    8 秒），随后**没有任何二次确认**就走到 `deleteRecursively()`。
     *    所以把"读不出"改成 `true` 能买到的最多是**一个轮询 tick**（[DELETE_WAIT_POLL_MS] = 100ms，
     *    且通常 8s 内也不会自愈），最坏是让**每一次删除**白等满 8 秒后才照样删 ——
     *    它**买不到任何超过 8 秒的保护**。而安装本身是 10~30 分钟的活
     *    （`DshInstaller.INSTALL_TIMEOUT_MS` 是 30 分钟看门狗），8s 只占其 1/225 量级。
     * 2. **写侧已经消掉了 `Unreadable` 的物理来源。** 这个文件只由
     *    `DshInstaller.writeInstallPidFile` 写出，而它现在是**原子替换**
     *    （`ProcessUtil.atomicWriteText`：tmp + fsync + `rename`）。`rename(2)` 之下目标路径只可能是
     *    "旧的完整内容"或"新的完整内容"，**不存在半截/0 字节的中间态**；写失败时它抛异常并且
     *    **不落目标**（绝不回退成原地写），所以连"写坏了"的残留都不会有。
     *    ⇒ 对本 App 自己写出的文件，`Unreadable` 分支**物理上不可达**（只剩历史脏文件/外部破坏）。
     * 3. **8s 白等的代价却是真实的**：删除跑在 `DshAppScope` 的 IO 协程里，界面挂着"删除中"、
     *    任务区有一条进行中的行，用户看到的就是"点了删除，卡 8 秒"。
     *
     * 因此本函数**保持两态**（读不出 → `false`），这不是漏改，是裁决结果。若将来要接
     * round37 的三态工具（`ProcessUtil.readStateOf` + `PidFileRead`），必须**同时**解决第 1 条
     * （deadline 之后照样硬删 ⇒ 保守等待没有意义），否则只是把同一个问题换成三态形状。
     *
     * ## 已知近似（不是本判据的职责，别在这里修）
     * - 文件里记的是 **proot** 的 pid。proot 被 SIGKILL 后，rootfs 内的 node/npm（tracee）
     *   可能还活着写盘 —— 而 `DshInstaller` 在 `proot.run()` 返回后的 `finally` 就删了本文件。
     *   所以"文件没了 ⇒ npm 结束了"是**近似推理**，不是等价。
     * - `isLiveInstallProot` 要求 `cmdline != null`，即"cmdline 读不到"也被当成"它已经走了"。
     *   这在**运行期判停**的语境里是刻意的（[ProcessUtil.isAlive] 那一族的理由：进程退出后
     *   `/proc/<pid>` 立即消失），但在这里代价方向相反。与上一条同族，同属"信号源本身不够"，
     *   换三态读文件补不上。
     */
    private fun installProotStillAlive(instanceId: String): Boolean {
        if (!DshPaths.isLoaded) return false
        val f = File(DshPaths.instanceDir(instanceId), DshInstaller.INSTALL_PID_FILE_NAME)
        if (!f.isFile) return false
        val pid = runCatching {
            gson.fromJson(f.readText(), ProcessUtil.PidMeta::class.java)?.pid ?: 0L
        }.getOrDefault(0L)
        return isLiveInstallProot(pid, ProcessUtil.isAlive(pid), ProcessUtil.cmdline(pid), instanceId)
    }

    // --- 持久化（解析） -----------------------------------------------------

    /**
     * 清单解析结果。语义与 [loadFrom] 的三种出路一一对应：
     * - [Corrupt]：**整体**没法解析（不是合法 JSON / 根不是对象 / `instances` 不是数组）→
     *   调用方照旧另存 .corrupt + 清空；
     * - [Parsed]：解析完成。单个坏元素已被丢弃且计在 [Parsed.dropped]（逐条英文警告），
     *   `state` 缺失/null 的元素已被回填 [DshInstance.State.NOT_INSTALLED]。
     */
    sealed class ParsedManifest {
        /** 解析成功后剩下的实例（顺序保持） */
        data class Parsed(
            val instances: List<DshInstance>,
            val selectedId: String?,
            val dropped: Int
        ) : ParsedManifest()

        /** 整体损坏：交给 [loadFrom] 的 .corrupt 分支（[reason] 进全局日志，便于排障） */
        data class Corrupt(val reason: String) : ParsedManifest()
    }

    /** 取一个"字符串形态"的字段：缺失 / 显式 null / 类型不对都返回 null（调用方决定丢弃或回填） */
    private fun JsonObject.stringOrNull(key: String): String? {
        val e = get(key) ?: return null
        if (!e.isJsonPrimitive || !e.asJsonPrimitive.isString) return null
        return e.asString
    }

    /**
     * 把 instances.json 文本解析成 [ParsedManifest]（BL-098：字段级容错，**纯函数**、可单测）。
     *
     * 与旧实现（整份 `gson.fromJson` + 一个 try）的区别：
     * 1. **逐元素解析**：用 [JsonParser] 先读成 JSON 树，再对 `instances` 里**每个元素**单独
     *    `fromJson` 包 try。单个坏元素（非对象 / 缺 `id`、`name` 必填字段 / 未知 state 枚举名 /
     *    字段抛错）只丢弃它自己 + 一条英文警告，其余实例全部保留 —— 旧实现只要有一个元素抛异常，
     *    整份清单被当"损坏"清空、用户看到"实例全没了"。
     * 2. **state 回填**：Gson 反序列化缺字段 / 未知枚举名的 `var state` 时不会走 Kotlin 默认值，
     *    而是给 null。此前 null 会漏进列表，`when(state)` 在列表页直接崩（BL-098 的崩溃面）。
     *    这里把 null 的 state 显式回填成 NOT_INSTALLED —— 注意本轮实测（Gson 2.10.1，真类）：
     *    未知枚举名**不抛异常**、也是 null，所以"未知枚举名"与"缺字段"必须从**原始 JSON**
     *    上区分（前者丢弃、后者回填）。profile / model 同族防 null（同一条 Gson 语义）。
     * 3. **还是"整体损坏"的才走 Corrupt**：文本不是合法 JSON、根不是对象、`instances` 字段
     *    存在但不是数组 —— 这些是"整份文件坏了"，保留 .corrupt 备份语义不变。
     *
     * 空/纯空白文本约定由 [loadFrom] 处理（视作空清单，不进这里）；本函数对空文本防御性
     * 返回 Corrupt（不会经生产路径到达，纯函数边界自洽）。
     */
    fun parseManifest(json: String): ParsedManifest {
        val root = try {
            JsonParser.parseString(json)
        } catch (e: Exception) {
            return ParsedManifest.Corrupt("not valid JSON: ${e.message}")
        }
        // 非对象（字面量 "null" / 数组 / 数字…）：整份文件是坏的
        if (!root.isJsonObject) return ParsedManifest.Corrupt("root is not a JSON object")
        val obj = root.asJsonObject
        val arr = obj.get("instances")
        // 字段缺失 = 没有实例（与旧语义一致：m.instances ?: emptyList()）
        if (arr == null || arr.isJsonNull) {
            return ParsedManifest.Parsed(emptyList(), null, 0)
        }
        // 存在但不是数组：旧实现会在这抛 → 走 .corrupt；保持
        if (!arr.isJsonArray) return ParsedManifest.Corrupt("\"instances\" is not a JSON array")

        val kept = ArrayList<DshInstance>(arr.asJsonArray.size())
        var dropped = 0
        for (element in arr.asJsonArray) {
            if (!element.isJsonObject) {
                dropped++
                DshLogBus.append(
                    "[instances] dropped a manifest entry (not a JSON object): " +
                        element.toString().take(200)
                )
                continue
            }
            val eo = element.asJsonObject
            // 必填字段：id / name（无 Kotlin 默认值；缺了实例不可用）。从**原始 JSON** 上判，
            // 比"解析后再判 null"更准 —— Gson 对缺失的 String 字段一律给 null，不会抛。
            if (eo.stringOrNull("id") == null || eo.stringOrNull("name") == null) {
                dropped++
                DshLogBus.append(
                    "[instances] dropped a manifest entry (missing required id/name): " +
                        element.toString().take(200)
                )
                continue
            }
            // state 是字符串但不在枚举里 = 未知枚举名 → **降级回填 NOT_INSTALLED**，不丢弃（R14-V2A F2）。
            // ⚠️ 必须在 Gson 之前从**原始 JSON** 上判：实测（Gson 2.10.1，真类）未知枚举名
            //    不抛异常、直接给 null —— 只看解析结果无法区分"未知枚举名"与"缺字段"。
            // 为什么不丢：版本回退/手工编辑产生合法但未知的 state 时，丢弃 = 用户实例**无声
            //    永久消失**（此后任何一次落盘即固化），剩余目录成孤儿；而回填是自愈的——启动
            //    校验以磁盘 package.json 为准（repair/recheck 会把它纠正回真实状态）。缺 state
            //    字段本来就走同款回填（见下方字段级回填），两种"认不出"的策略应当一致。
            // 缺失 / 显式 null / 非字符串原语 → 不算未知，同样交给下面的回填。
            val rawState = eo.get("state")
            var unknownStateSeen: String? = null
            if (rawState != null && rawState.isJsonPrimitive && rawState.asJsonPrimitive.isString) {
                val stateName = rawState.asString
                if (DshInstance.State.entries.none { it.name == stateName }) {
                    unknownStateSeen = stateName
                    DshLogBus.append(
                        "[instances] manifest entry with unknown state '$stateName' kept as NOT_INSTALLED " +
                            "(will be re-checked against disk): " + element.toString().take(200)
                    )
                }
            }
            val inst = runCatching { gson.fromJson(element, DshInstance::class.java) }.getOrNull()
            if (inst == null) {
                dropped++
                DshLogBus.append(
                    "[instances] dropped a manifest entry (failed to deserialize): " +
                        element.toString().take(200)
                )
                continue
            }
            // 字段级回填：Gson unsafe 跳过 Kotlin 默认值，缺失/无法映射的非空字段是 null，
            // 不能让 null 漏进 StateFlow 列表（列表页 when(state) 必崩）。经局部可空变量读取：
            // 字段声明是非空类型，直接判空编译器会当成恒真。
            // 未知枚举名（R14-V2A F2）走同款降级：Gson 对未知枚举名给 null → 落回 NOT_INSTALLED，
            // 上方日志已记录原始 name 便于排障。
            val rawStateField: DshInstance.State? = inst.state
            inst.state = rawStateField ?: DshInstance.State.NOT_INSTALLED
            if (unknownStateSeen != null && inst.state != DshInstance.State.NOT_INSTALLED) {
                // 防御分支：极端 Gson 行为下未知枚举若映射成了别的值，也强制回填，保证策略一致
                inst.state = DshInstance.State.NOT_INSTALLED
            }
            val rawProfile: String? = inst.profile
            inst.profile = rawProfile ?: DshInstance.PROFILE_WEB
            val rawModel: String? = inst.model
            inst.model = rawModel ?: DshInstance.MODEL_FLASH
            kept += inst
        }

        // selectedId：类型不对/缺失按 null；仍只在"它确实在保留列表里"时生效（旧语义）。
        // 即使 selectedId 无效也不影响元素保留 —— 那是选中项校正，不是清单损坏。
        val selected = obj.stringOrNull("selectedId")
        return ParsedManifest.Parsed(
            instances = kept,
            selectedId = selected?.takeIf { sid -> kept.any { it.id == sid } },
            dropped = dropped
        )
    }

    // --- 持久化 ------------------------------------------------------------

    private fun manifestFile() = File(DshPaths.INSTANCES_MANIFEST)

    private data class Manifest(
        val instances: List<DshInstance>?,
        val selectedId: String?
    )

    private fun load() = loadFrom(manifestFile())

    /**
     * Load the manifest from [f]. The production entry point is the no-arg [load] (which uses
     * [manifestFile]); this file-parameterized form is the testable seam.
     *
     * K12: an **empty or whitespace-only** file is treated as an empty manifest, NOT corruption.
     * The old code fed "" straight to Gson, got back null, dereferenced it (NPE), and that NPE was
     * caught by the corrupt branch below — so a brand-new / half-written instances.json was
     * mis-flagged "corrupt", renamed to .corrupt-*, and the whole list was wiped. A *missing* file
     * was already treated as empty; an empty file must behave the same.
     *
     * BL-101b: every path that leaves the manifest **empty** (missing file / blank text / corrupt
     * wipe / explicit empty array) then scans the instances directory and adopts directories that
     * are not in the manifest as NOT_INSTALLED instances ([adoptOrphanInstanceDirs]) — otherwise
     * those directories would stay invisible and occupy disk forever.
     *
     * fix12（Round 25 §2.4）：顺序**必须是** 读 → 空判 → 解析，且每条"读到东西"的出口都要先留证：
     * - 读失败 ⇒ 置 [manifestLoadFailed]（此后 [saveAsync]/[delete] 一律拒写/拒绝），**不动内存**；
     * - 0 字节（[String.isEmpty]，**不是** `f.length() == 0L`）⇒ 备份 `.empty-<ts>` 再按空清单继续；
     *   ⚠️ 判据必须建立在"读成功之后"：`length()` 对同名目录 / stat 失败也返回 0，用它会把一次
     *   真读失败误判成"0 字节清单"，从而绕过上面的拒写、把原清单覆盖掉（E2 C-05 的要害）；
     * - 非 0 空白 ⇒ 与旧语义一致（不备份，防 K12 回归）；
     * - Corrupt ⇒ 备份 `.corrupt-<ts>`；**改名与复制都失败时拒写**（不覆盖原文，E2-N-4）；
     * - Parsed 但有元素被丢 ⇒ 追加 `.dropped-<ts>` 原始文本备份（下一次落盘就会把坏条目永久抹掉）；
     * - 每个"成功"出口统一清 [manifestLoadFailed] 与改动计数（清位只有这里与重启两条）。
     */
    fun loadFrom(f: File) {
        if (!f.exists()) {
            // 缺失文件 = 空清单（K12）。恢复扫描照走：目录存在但清单缺失时，残留实例目录同样会"永久隐形"。
            _instances.value = emptyList()
            _selectedId.value = null
            markManifestLoadSucceeded()
            adoptOrphanInstanceDirs()
            return
        }
        // BL-098: readText 必须包 runCatching —— 读失败（EIO 等）此前直穿 init() 一路抛进
        // FCLApp.onCreate，启动即崩。读不到内容不是"清单损坏"（文件可能好端端的，只是这次读不了），
        // 所以既不清空列表也不做 .corrupt 备份，只记一条全局英文警告。
        // ★ fix12：这一次失败要变成**拒绝写盘**的状态位 —— 否则后续任意一次 create/markState
        //   都会把"内存里的空表"写成磁盘事实，原清单里的实例永久消失（E2-F10 实测）。
        val text = runCatching { f.readText() }.getOrElse { e ->
            DshLogBus.append("[instances] failed to read instances.json: ${e.message}")
            _manifestLoadFailed.value = true
            return
        }
        if (text.isEmpty()) {
            // 真 0 字节（全新安装 / 首次写被打断）：先留证再按空清单继续。
            // 备份必须**在**后面的收编（adopt → saveAsync）之前完成 —— 那次写盘会覆盖原文，
            // 覆盖之后就没有"原来的名字/端口/版本"可挽回了（E2 C-05 §4.3）。
            // 顺序：renameTo（原子、不留副本）→ 失败则 copyTo（父目录只读时 rename 会失败，
            // 但目标可写时 copy 仍可能成功）。都失败 ⇒ 不能覆盖原文，直接拒写。
            val backup = backupFileFor(f, "empty")
            val backedUp = runCatching { f.renameTo(backup) }.getOrDefault(false) ||
                runCatching {
                    if (f.isFile) {
                        f.copyTo(backup, overwrite = true)
                        // copyTo 成功但原文件还在 ⇒ 删掉原名，否则后面的写盘要 rename 覆盖它
                        // （Android/Linux 上可以，但保留"原文已移走"的语义更清楚）。删不掉不算失败：
                        // 备份已到手，写盘时 rename 会覆盖。
                        runCatching { f.delete() }
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
            if (!backedUp) {
                // 一个字节都没动过：留着原文总比覆盖掉好（用户/开发者还能 adb pull 出来）。
                DshLogBus.append(
                    "[instances] instances.json is 0 bytes; could not back it up, left in place at " +
                        f.absolutePath + " (refusing to overwrite)"
                )
                _manifestLoadFailed.value = true
                return
            }
            DshLogBus.append("[instances] instances.json is 0 bytes; backed up to ${backup.absolutePath}")
            _instances.value = emptyList()
            _selectedId.value = null
            // ★ 清位必须在 adopt 之前：adopt 内部会 saveAsync，而它此刻看到的内存就是"空清单 +
            //   收编项"——这正是这次读成功得出的结论，写它是对的。顺序反了（先 adopt 再清位）
            //   会让那次写被"上一次"的拒写位拦住，收编结果落不到盘上。
            markManifestLoadSucceeded()
            adoptOrphanInstanceDirs()
            return
        }
        if (text.isBlank()) {
            // Empty / whitespace-only = empty manifest. Nothing to parse, nothing to back up.
            // ★ 非 0 空白**不备份**：它不是"被截断的写"，而是内容本身无意义（K12 语义不变）。
            _instances.value = emptyList()
            _selectedId.value = null
            markManifestLoadSucceeded()
            adoptOrphanInstanceDirs()
            return
        }
        when (val parsed = parseManifest(text)) {
            is ParsedManifest.Corrupt -> {
                // 整体损坏（不是合法 JSON / 根不是对象 / instances 不是数组）才走这里：
                // 另存一份便于人工找回，并把清单重置为空。
                // 单个元素的坏字段不会到达这里 —— parseManifest 已逐元素容错（BL-098）。
                // ★ 保持全局：清单（instances.json）是**所有**实例的索引，不是任何一个实例的日志。
                //   而且此刻 _instances 已被清空，"这条属于哪个实例"根本无从判断（也不该猜）。
                // BL-101a：日志必须带**完整路径**（旧实现只写 "kept a backup" 连文件名都没有，
                // 无 adb 的用户根本无从把它抄出来）；[listCorruptBackups] 是恢复 UI 的代码侧入口。
                // ★ fix12（E2-N-4）：改名失败要**再试一次复制**；两者都失败 ⇒ 拒写。
                //   旧实现"left in place"之后同一调用栈里就会 adopt → saveAsync 把坏文件覆盖掉，
                //   那句"留证"实际上一秒都留不住。
                val backup = backupFileFor(f, "corrupt")
                val moved = runCatching { f.renameTo(backup) }.getOrDefault(false)
                val copied = moved || runCatching {
                    if (f.isFile) {
                        f.copyTo(backup, overwrite = true)
                        runCatching { f.delete() }
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
                if (!copied) {
                    DshLogBus.append(
                        "[instances] failed to parse instances.json (${parsed.reason}); " +
                            "could not move or copy it to a backup, left in place at ${f.absolutePath} " +
                            "(refusing to overwrite)"
                    )
                    _manifestLoadFailed.value = true
                    return
                }
                DshLogBus.append(
                    "[instances] failed to parse instances.json (${parsed.reason}); " +
                        "kept a backup at ${backup.absolutePath}"
                )
                _instances.value = emptyList()
                _selectedId.value = null
                markManifestLoadSucceeded()
                adoptOrphanInstanceDirs()
            }

            is ParsedManifest.Parsed -> {
                // ★ fix12（E2-N-3）：元素级丢弃（K-07）时，磁盘上那份"坏条目还在"的原文必须留一份 ——
                //   否则用户下一次任意操作（改名 / 装完 / 删除）就会用"已丢元素"的内存整份覆盖磁盘，
                //   坏条目永久消失且无备份可查。备份失败只记日志，**不**因此拒写（内容本身是能用的）。
                if (parsed.dropped > 0) {
                    backupDroppedManifest(f, parsed.dropped)
                }
                val replaced = mutationsWhileLoadFailed.get() == 0
                if (replaced) {
                    // 只有"本次会话在读失败期间没有改动"时才允许整份替换内存 —— 否则会把用户
                    // 在拒写窗口里新建/改名/删除的实例**无声冲掉**（它们本来就没落盘，冲掉即丢）。
                    _instances.value = parsed.instances
                } else {
                    DshLogBus.append(
                        "[instances] manifest is readable again, but this session has " +
                            "${mutationsWhileLoadFailed.get()} unsaved change(s); keeping the in-memory list"
                    )
                }
                // E2-N-2：**无论清单空不空**都跑一次收编。旧实现只在"清单为空"时跑，于是
                // "读失败窗口里 create 出来、但没落盘"的实例目录既不在清单、也不会被收编 ——
                // 永久占盘且永不显示（E2-N-2 实测）。
                // ★ 清位在 adopt **之前**：adopt 内部会 saveAsync，而它看到的内存（磁盘解析结果 +
                //   收编项）正是这次读成功得出的结论，写它是对的；顺序反了会被上一次的拒写位拦住。
                // ★ 只有"内存已被磁盘真相替换"时才清位（§2.3 清位规则 A：读成功**且**无改动）。
                //   保留内存的分支不清位 —— 否则随后的任意一次 saveAsync 会拿这份"混着未保存改动"
                //   的内存去覆盖刚刚读通的清单，等于把 §2.4 的整句"保留内存现状"变成空话。
                if (replaced) markManifestLoadSucceeded()
                adoptOrphanInstanceDirs()
                if (replaced) {
                    // 选中项校正语义与旧实现一致：清单里的 selectedId 有效则用它，否则回落第一个。
                    // （收编可能往列表尾部追加了实例，所以这一步放在 adopt 之后取值。）
                    // ★ 内存被保护（replaced == false）时**不动** selectedId：那是用户在失败窗口里
                    //   自己选的，覆盖它同样是"无声冲掉一次改动"。
                    val current = _instances.value
                    _selectedId.value = parsed.selectedId?.takeIf { sid -> current.any { it.id == sid } }
                        ?: current.firstOrNull()?.id
                }
            }
        }
    }

    /** 所有"读成功"出口的统一收尾：清拒写位 + 清改动计数（E2 §3.3 清位规则 A）。 */
    private fun markManifestLoadSucceeded() {
        _manifestLoadFailed.value = false
        mutationsWhileLoadFailed.set(0)
    }

    /**
     * Parsed 但 [ParsedManifest.Parsed.dropped] > 0：把**原始文本**另存一份 `.dropped-<ts>`。
     *
     * 为什么要副本而不是"重写一份干净的"：目标是"别丢证据"，不是"帮用户修文件"。原文里那条
     * 坏条目的字段恰恰是排障要看的（是 port 类型错了还是 state 拼错了），重写会把它们洗掉。
     * 失败只记日志：清单本身可用，不该因为备份失败就让整个启动路径变成拒写（与 `.empty-` /
     * `.corrupt-` 不同 —— 那两处的原文**紧接着就要被覆盖**，这里不会）。
     */
    /**
     * 备份文件名：`<manifest>.<kind>-<毫秒>`，**并保证不与已有文件重名**。
     *
     * ★ R3b-B2（fix12 收尾）：原来直接用 `System.currentTimeMillis()` 拼名，而三处备份全都
     *   `copyTo(..., overwrite = true)`（`renameTo` 在 Windows 上已存在即失败、在 Linux 上是
     *   原子覆盖）—— 同一毫秒内跑两次 `loadFrom`（`loadFrom` 没有串行化，`init()` 与
     *   `retryManifestLoad()` 可以撞上）就会**静默覆盖掉前一份证据**，日志里还写着两条
     *   "kept a backup at <同一路径>"，看起来像留了两份。
     *   这条分支存在的唯一目的就是留证，所以名字必须唯一：撞了就在后面追加 `-2`、`-3`…
     *   （最多试 100 次，仍撞则退回原名字——此时宁可覆盖，也不要让备份动作本身失败。）
     */
    private fun backupFileFor(manifest: File, kind: String): File {
        val parent = manifest.parentFile ?: return File(manifest.absolutePath + ".$kind")
        val stamp = System.currentTimeMillis()
        val first = File(parent, "${manifest.name}.$kind-$stamp")
        if (!first.exists()) return first
        for (n in 2..100) {
            val candidate = File(parent, "${manifest.name}.$kind-$stamp-$n")
            if (!candidate.exists()) return candidate
        }
        return first
    }

    private fun backupDroppedManifest(f: File, dropped: Int) {
        val backup = backupFileFor(f, "dropped")
                runCatching { f.copyTo(backup, overwrite = true) }
                    .onSuccess {
                        // ⚠️ 只复制、**不删原名**：这份清单是"能用但少了几个元素"的，它必须留在
                        // 原位继续当当前清单（下一次写盘会把它换成干净版本，那是预期行为）。
                        DshLogBus.append(
                            "[instances] manifest had $dropped dropped entr(y/ies); " +
                                "kept the original text at ${backup.absolutePath}"
                        )
                    }
                    .onFailure { e ->
                        DshLogBus.append("[instances] failed to back up the original manifest text: ${e.message}")
                    }
    }

    /**
     * BL-101b：清单为空（缺失 / 空白 / 整体损坏 / 显式空数组）时，把 instances 目录里
     * "存在但不在清单"的目录收编为实例（NOT_INSTALLED，交给随后的异步 [repair] 按磁盘事实校准）。
     *
     * 为什么整个收编、为什么收编而不是删除：
     * - 判据与 [DshRuntime] 的 removePidFileByPid 同款 —— `INSTANCES_DIR` 下每个子目录就是
     *   "一个实例的现场"（"目录即事实"的既有口径）；
     * - 目录里可能有用户的 workspace / home（可能几百 MB 的用户数据），自动删是不可逆的破坏；
     *   收编是自愈的：用户看得见它、可重命名、也可再删除。
     * 状态取 NOT_INSTALLED 与 [repair] 的兜底口径一致：本函数只做浅扫描（读目录项，与 loadFrom
     * 本来就要读清单文件同量级、且只在"清单为空"的少见路径发生），**不**深入读各实例的
     * package.json —— 真实状态（装了没有 / 版本）由随后的异步 [repair] 在 IO 线程上校准。
     *
     * 只由 [loadFrom] 在"清单最终为空"的分支调用；判据内核 [rebuildMissingInstances] 是
     * public 纯函数（可单测）。
     */
    private fun adoptOrphanInstanceDirs() {
        if (!DshPaths.isLoaded) return // 路径系统未就绪（如 JVM 单测）：没有可扫的目录
        // ★ r31-s02-conc-02：**快照 → 算孤儿 → 追加写回**三步必须整体串行（锁的论证见 [adoptLock]）。
        //   否则 init() 的 IO 协程与 UI 直调的 retryManifestLoad 各自按自己的 `_instances.value`
        //   快照算出同一批孤儿，而 `it + recovered` 是追加式写回、不去重 —— 同一 id 会出现两份。
        val recovered = synchronized(adoptLock) {
            // ★ R3b-B3-6：跳过墓碑 —— 那些是"删除已生效但目录没删干净"的残留，收养它等于复活。
            val known = _instances.value.mapTo(HashSet()) { it.id }
            known += tombstonedInstanceIds.value
            val allDirs = File(DshPaths.INSTANCES_DIR).listFiles()
                ?.filter { it.isDirectory && it.name !in known } ?: emptyList()
            // ★ R49 / BL-251：名字不是"安全路径分量"的目录**不收编**（宿主会把 `\` 折成 `_`，
            //   guest 用裸 id ⇒ 实例永远起不来，见 [isAdoptableDirName]）。在这里点名，
            //   否则"目录在、列表里没有"无从解释 —— 这正是本缺陷最难查的地方。
            val rejected = allDirs.filterNot { isAdoptableDirName(it.name) }
            if (rejected.isNotEmpty()) {
                DshLogBus.append(
                    "[instances] 跳过 ${rejected.size} 个名字不可收编的孤儿目录（含会与宿主路径折叠冲突的字符）：" +
                        rejected.joinToString(", ") { it.name }
                )
            }
            val found = rebuildMissingInstances(File(DshPaths.INSTANCES_DIR), known)
            if (found.isNotEmpty()) {
                _instances.update { it + found }
                if (_selectedId.value == null) _selectedId.value = found.first().id
            }
            found
        }
        if (recovered.isEmpty()) return
        // ★ 这行 saveAsync 只在"读成功"的出口被执行（loadFrom 的每个出口都先清拒写位再调本函数），
        //   所以它不会被自己刚恢复出来的"拒写"拦住 —— 顺序见 loadFrom 各出口的注释。
        saveAsync()
        // R-LOG（英文）：恢复了几条 + 完整名单，用户/排障者可据此辨认这些实例的来历。
        DshLogBus.append(
            "[instances] adopted ${recovered.size} orphan instance dir(s) missing from the manifest " +
                "(rebuilt as NOT_INSTALLED): ${recovered.joinToString(", ") { it.id }}"
        )
    }

    /**
     * 恢复扫描的判据内核（public 纯函数，便于单测；BL-101b）：
     * 列出 [instancesRoot] 下**是目录**且 id 不在 [knownIds] 里的子目录，映射为 NOT_INSTALLED 实例。
     *
     * - 目录名即实例 id，也作初始 name —— 清单丢失时没有任何可还原的用户命名，用 id 最诚实
     *   （用户可在界面重命名；恢复名不引入新用户文案，故无需 String 资源）；
     * - 按 id 排序，保证多次扫描结果稳定（listFiles 顺序不保证）；
     * - 只读目录项、不深入内容（状态校准交 [repair]）；非目录项（散落文件）忽略；
     * - [instancesRoot] 不存在 / 不是目录 → 空表（幂等、无异常）。
     * - ★ R49 / BL-251：**拒绝**那些不是 `safeInstanceDirName` 不动点的目录名，见 [isAdoptableDirName]。
     */
    fun rebuildMissingInstances(instancesRoot: File, knownIds: Set<String>): List<DshInstance> {
        if (!instancesRoot.isDirectory) return emptyList()
        val dirs = instancesRoot.listFiles() ?: return emptyList()
        return dirs
            .filter { it.isDirectory && it.name !in knownIds && isAdoptableDirName(it.name) }
            .map { DshInstance(id = it.name, name = it.name) }
            .sortedBy { it.id }
    }

    /**
     * 收编孤儿目录时必须**逐字节等于** `safeInstanceDirName` 的不动点（★ R49 / BL-251）。
     *
     * ## 为什么（宿主与 guest 的两套解析会分叉）
     *
     * 宿主侧拼路径一律走 [DshPaths.instanceDir] → `safeInstanceDirName`（只折 `/` `\` NUL）；
     * 而 guest 侧（`DshRuntime` / `DshInstaller` 传给 proot 的 `INSTANCE_DIR`）用的是**裸 id**。
     * 于是收编一个名为 `weird\name` 的目录（Linux 上 `\` 是合法文件名字符）会得到：
     *
     * ```
     * 宿主：instances/weird_name   （折叠后）
     * proot：/opt/dsh/instances/weird\name  （裸 id，那个目录不存在）
     * ```
     *
     * ⇒ 实例永远起不来，而且**看起来像"目录丢了"**（两边都不报"名字被折叠了"）。
     * 更糟的一种：`a\b` 与 `a_b` 折到同一个宿主目录 ⇒ 两个逻辑实例共享 `home/` `workspace/`，
     * 删一个连带删掉另一个的全部用户数据（R43 已登记为已知折叠缺陷）。
     *
     * ## 为什么是"拒绝"而不是"收编时改名"
     *
     * 改名 = 把用户的目录换一个身份，那是不可逆的破坏，且会让"我的实例怎么不见了"变成新问题。
     * 拒绝收编是**保守**的一侧：目录原样留在盘上（不删、不动），只是不出现在实例列表里 ——
     * 唯一的代价是用户看不见它，而它本来就因为名字而**起不来**。日志里会点名。
     *
     * ## 为什么判据是"不动点"而不是字符黑名单
     *
     * 黑名单要枚举 `/` `\` NUL 三个字符，与 [DshPaths.safeInstanceDirName] 的折叠集合
     * **各写一遍**，就是又一套口径（改一处漏一处）。判"折叠后是否等于原名"自动跟随那个函数。
     * 附带收益：`isSafeInstanceIdComponent` 已经是这条语义的现成实现，两者不会分叉。
     *
     * ⚠️ 这条**只堵住收编这一侧**。`DshPaths.instanceGuestDir` 那半条（guest 侧改用折叠名）
     *   要改 `DshPaths.kt` / `DshRuntime.kt` / `DshInstaller.kt`，不在本轮文件范围。
     */
    internal fun isAdoptableDirName(name: String): Boolean = DshPaths.isSafeInstanceIdComponent(name)

    /**
     * BL-101a：instances.json 的备份清单（`instances.json.<kind>-<毫秒>`，与 manifest 同目录）。
     * **public，供未来"从备份恢复"的 UI 使用**（本轮只做代码侧就绪，UI 入口登记为后续任务）；
     * 无备份 / 路径系统未就绪时返回空表。
     *
     * fix12（Round 25 §2.4）：前缀集合扩为 `.corrupt-` / `.empty-` / `.dropped-` —— 三种证据都来自
     * 同一条"先留证再继续"的策略，只列 `.corrupt-` 等于把另外两种藏起来（无 adb 的用户根本抄不到）。
     * 排序改为按**后缀时间戳数值**倒序：三种前缀的字典序互不相交（`c` < `d` < `e`），
     * 整名排序会让"所有 .corrupt 永远排在所有 .empty 之前"，混排后"最新在前"就不再成立（E2-N-7）。
     */
    fun listCorruptBackups(): List<File> =
        if (DshPaths.isLoaded) listCorruptBackups(manifestFile()) else emptyList()

    /**
     * [listCorruptBackups] 的可测种子：给定 manifest 文件，列出**同一父目录**下的全部
     * `${manifest.name}.{corrupt|empty|dropped}-*` **文件**（不是目录），最新在前；
     * 无父目录 / 无备份返回空表。
     *
     * 时间戳解析不出来（手工改过名）的条目排在最后，且彼此之间保持文件名倒序（稳定、可预期）。
     */
    fun listCorruptBackups(manifest: File): List<File> {
        val dir = manifest.parentFile ?: return emptyList()
        val prefixes = BACKUP_PREFIXES.map { "${manifest.name}$it" }
        return dir.listFiles { f -> f.isFile && prefixes.any { f.name.startsWith(it) } }
            ?.sortedWith(
                compareByDescending<File> { backupTimestampOf(it.name) ?: Long.MIN_VALUE }
                    .thenByDescending { it.name }
            )
            ?: emptyList()
    }

    /** 备份后缀的时间戳（`.corrupt-<ms>` / `.empty-<ms>` / `.dropped-<ms>`）；认不出返回 null */
    /**
     * 从备份文件名里取出毫秒时间戳，供"最新在前"排序。
     *
     * ★ R3b-B2：备份名现在可能带唯一化后缀（`….corrupt-1700000000000-2`），
     *   原来 `substringAfterLast('-')` 会把那个 `2` 当成时间戳（于是那份备份永远排在最后）。
     *   改为取第一个形如 `<kind>-<数字段>` 的值。`\d{4,}` 的下界要够低以容测试里的小时间戳，
     *   又要够高以排除唯一化后缀（那个序号最多 3 位，因为 `backupFileFor` 只试到 100）。
     */
    private fun backupTimestampOf(name: String): Long? =
        Regex("""(?:corrupt|empty|dropped)-([0-9]{4,})""").find(name)
            ?.groupValues?.get(1)?.toLongOrNull()

    /**
     * 异步 + 串行 + 原子写盘。UI 线程只更新内存状态，不做磁盘 IO。
     *
     * fix12（Round 25 §2.3 规则 2）：读失败期间**同步拒绝**。
     * - 入口就判一次：调用方立刻知道"这次没写"，可以做 UI 提示（[Boolean] 返回值就是为这个）；
     * - 协程里 `withLock` **之前再判一次**：置位之前已经排队的任务（例如启动瞬间连发的几次
     *   saveAsync）在拿到锁时会被拦下 —— 只判入口会漏掉它们。
     * - 写成功永不清 [manifestLoadFailed]（否则就是"读到的还是空表、但写成功了所以认为好了"
     *   的自证清白）；写失败/成功只动 [manifestWriteFailed]。
     *
     * @return false = 同步拒绝（清单读取失败中，什么都没写）；true = 已排队
     */
    fun saveAsync(): Boolean {
        if (_manifestLoadFailed.value) {
            DshLogBus.append("[instances] save refused: manifest load failed (not overwriting a manifest we could not read)")
            return false
        }
        DshAppScope.scope.launch {
            // 拿到锁**之前**再判一次：入口那次判不到的，是"置位前已经排队"的任务 ——
            // 它们在队列里等锁的时候位被置上了，等它们真正开跑时这里就会拦下。
            if (_manifestLoadFailed.value) {
                DshLogBus.append("[instances] save dropped: manifest load failed before write")
                return@launch
            }
            writeMutex.withLock {
                if (_manifestLoadFailed.value) {
                    // 排队等锁期间又被置位（读到一半失败了）：这次写同样不能落盘。
                    DshLogBus.append("[instances] save dropped: manifest load failed before write")
                    return@withLock
                }
                runCatching { writeNow() }.fold(
                    onSuccess = { _manifestWriteFailed.value = false },
                    onFailure = {
                        _manifestWriteFailed.value = true
                        // ★ 保持全局：写清单失败影响**所有**实例（下次启动整份清单可能读不出来），
                        //   不是某个实例的运行问题 —— 归到任一实例都会让别处看不到这个 App 级故障。
                        DshLogBus.append("[instances] failed to write instances.json: ${it.message}")
                    }
                )
            }
        }
        return true
    }

    /**
     * 手动重试读取（UI 横幅的「重试」按钮）。
     *
     * 语义（Round 25 §2.3 规则 4）：读成功 **且** 本次会话没有未保存改动 ⇒ 走 [loadFrom] 的成功路径
     * （内部清位）+ 补跑一次 [repair]；否则返回 false 并留一条日志。
     *
     * ★ 为什么要补跑 repair：`init()` 的 repair 是**一次性**的，如果它在读失败时就跑过了（按空表
     *   跑，等于空转），重试成功后磁盘上的 INSTALLING 僵尸态 / "清单说 READY 但树已空"就不会再被
     *   校准，只能等下次冷启（E2 §6）。所以"清位之后必须立刻补跑一次"。
     * ★ 末段的判定不看 [loadFrom] 的"内存是否被替换"：重试的前提是没有未保存改动，而改动计数在
     *   这里必然为 0，所以 `loadFrom` 一定会整份替换内存并清位。
     *
     * @return true = 已恢复（可写）；false = 仍不可用（读取仍失败 / 存在未保存改动 / 路径未就绪）
     */
    fun retryManifestLoad(): Boolean {
        if (!DshPaths.isLoaded) return false
        val f = manifestFile()
        // 先做一次"能不能读"的探测：读不到就保持拒写，别白跑 loadFrom（它也是只读不写，但
        // 会在日志里再刷一遍失败行，横幅点几次就刷几遍）。
        val readable = runCatching { f.readText() }.isSuccess
        if (!readable) {
            // 探测都失败：位保持（loadFrom 里的置位路径这次没走到，这里自己兜住），不发多余日志。
            _manifestLoadFailed.value = true
            return false
        }
        if (mutationsWhileLoadFailed.get() > 0) {
            // ★ 覆盖内存会把这些改动无声冲掉，而它们本来就没落盘 —— 所以这里**不吞掉**这个位，
            //   而是明确保留拒写：让用户看见横幅（"本次会话的改动不会保存"）比假装恢复更诚实。
            //   （顺带纠正 §2.3 规则 4 的括号措辞：这是"保留拒写 + 日志"，不是"重新置位"。）
            DshLogBus.append(
                "[instances] manifest is readable, but this session has " +
                    "${mutationsWhileLoadFailed.get()} unsaved change(s); keeping the in-memory list " +
                    "and write protection"
            )
            return false
        }
        loadFrom(f)
        if (_manifestLoadFailed.value) return false
        // 读成功了：补跑一次状态校准（理由见 KDoc）。
        // ★ SP-06：repair() 是 O(N) 的文件 IO（逐实例 cleanupLegacyCredentialFiles 每次 2 次
        //   exists + 每实例 2 次 readInstallFacts（各含 2 次 stat，命中时再读一次 package.json
        //   并解析），合计 ≥4N 次文件系统调用 + 最多 N 次 JSON 解析），而本函数由
        //   横幅「重试」在主线程直接调用（DshInstancesUI.kt:688-691）—— 慢存储 + 实例多时
        //   有 ANR 风险。它**不影响本函数的返回值**（repair 返回 Unit），正常启动路径
        //   （init()，:756）本来就是在 IO 上 `DshAppScope.scope.launch { repair() }` ——
        //   这里与之一致即可，UI 侧与 manifestRetryPlan 的文案分叉（C-06-01）一个字都不用动。
        DshAppScope.scope.launch { repair() }
        return true
    }

    /** 同步写（测试用；生产路径请用 [saveAsync]）。[excludeId] 见 [manifestSnapshot]。 */
    internal fun writeNow(excludeId: String? = null) {
        writeManifest(manifestFile(), gson.toJson(Manifest(manifestSnapshot(excludeId), _selectedId.value)))
    }

    /**
     * 写盘快照：`_instances` **加上**尚未提交的待删记录（[pendingDeletes]）。
     *
     * ★ r31-s02-conc-03：这样任何一次并发写（[saveAsync] / [delete] 自己的写）都不会"替还在等
     *   进程离场的 delete 提前提交一次删除"，磁盘在回滚那一刻仍含该实例。
     * 同一 id 已在内存里时用待删记录**替换**它（而不是跳过）：内存里那份可能是收编出来的空壳，
     * 而待删记录才是要保住名称/版本/端口的那一份。
     *
     * @param excludeId 正在提交删除的那个 id —— 这次写**就是它自己的落盘**，所以必须把它
     *   **排除**出去（写进去等于自我复活：清单里留着一条，下次冷启它又回来了）。
     *   ⚠️ 旧注释写的是"必须把它落下"，与实现（`out.removeAt`）正好相反，是"manifestSnapshot
     *   会把待删项写回磁盘"这个误判的源头 —— 别照着那句话去"修"这里。
     *   ⚠️ 实现依赖一个**不显眼的事实**：待删项此刻已不在 `_instances` 里，所以 `at == -1`，
     *   命中第一个分支后 `if (at >= 0)` 为假 —— 既不 remove 也不 append。调换 `when` 的分支
     *   顺序会让 excludeId 静默失效（测试里只有注释提到 excludeId，没有任何用例真的以
     *   `writeNow(excludeId=…)` 调它 —— 复验：`grep -rn 'writeNow(excludeId' FCL/src/test/` 零命中，
     *   所以调换 when 分支顺序不会有用例变红）。
     */
    private fun manifestSnapshot(excludeId: String? = null): List<DshInstance> {
        synchronized(pendingDeleteLock) {
            // ★ fix-r31-103：读取必须与下面的判断/合并在**同一临界区** —— 放在锁外会与
            //   [rollbackPendingDelete]（锁内先 restore 再撤销登记）交错，读到"实例只在待删表里"的
            //   旧值、锁内见表已空就直接返回它，把清单写成不含该实例（conc-03 的形态，窗口缩到两次取锁之间）。
            val current = _instances.value
            if (pendingDeletes.isEmpty()) return current
            val out = current.toMutableList()
            pendingDeletes.values.forEach { pending ->
                val at = out.indexOfFirst { it.id == pending.id }
                when {
                    pending.id == excludeId -> if (at >= 0) out.removeAt(at)
                    at >= 0 -> out[at] = pending
                    else -> out += pending
                }
            }
            return out
        }
    }

    /**
     * 原子地「查闸门 + 占闸门 + 摘内存 + 登记待删」：返回 true 表示**本次事务归调用方**。
     *
     * 四步必须在**同一次** [pendingDeleteLock] 临界区里（理由见 [deleteInFlight]）：
     * - 查闸门：[deleteInFlight]（事务在途，覆盖到收尾之后）或 [pendingDeletes]（待删登记，
     *   覆盖"已摘内存、还没落盘"这一段并发写盘的回补需要）任一命中即拒；
     * - 占闸门：**无条件** `deleteInFlight.add(id)` —— ghost id（[byId] 为 null）也要占，
     *   否则"删一个不存在/已删完的 id"可以无限次重入；
     * - 摘内存 + 登记待删：有实例时走 [holdPendingDelete] 的两步（本就在同一临界区内做），
     *   没有实例时只做 `filterNot`（对不存在的 id 是 no-op，保留旧行为）。
     *
     * 拒绝时**什么都没改**（不占闸、不动内存），调用方按 fix-r31-104 的契约
     * `onFinished(false)` + `return false`。
     */
    private fun beginDeleteTransaction(id: String, inst: DshInstance?): Boolean {
        synchronized(pendingDeleteLock) {
            if (id in deleteInFlight || pendingDeletes.containsKey(id)) return false
            deleteInFlight.add(id)
            // 复用 [holdPendingDelete]（同线程可重入，同一把监视器 ⇒ 仍然是同一个临界区）：
            // 它内部就是"先摘内存、再登记待删"这两步，见 r31-s02-conc-03 的论证。
            if (inst != null) holdPendingDelete(id, inst)
            else _instances.update { list -> list.filterNot { it.id == id } }
            return true
        }
    }

    /**
     * 释放闸门（[delete] 协程体的 `finally` 里调，也是测试复位的一部分）。
     *
     * 幂等：正常出口与回滚出口都会走到，重复调用无副作用。
     * ★ 只清 [deleteInFlight]，**不碰** [pendingDeletes]（它有自己的提交/回滚语义，见
     *   [commitPendingDelete] / [rollbackPendingDelete]）与 `_deleting`（UI 投影，由调用方管）。
     */
    private fun endDeleteTransaction(id: String) {
        synchronized(pendingDeleteLock) { deleteInFlight.remove(id) }
    }

    /** 摘内存 + 登记待删：两步在同一临界区（中间漏一次写就会丢掉该实例）。 */

    private fun holdPendingDelete(id: String, inst: DshInstance) {
        synchronized(pendingDeleteLock) {
            _instances.update { list -> list.filterNot { it.id == id } }
            pendingDeletes[id] = inst
        }
    }

    /** 删除已提交（清单里确实没有它了）：此后任何写都不再把它补回来。 */
    private fun commitPendingDelete(id: String) {
        synchronized(pendingDeleteLock) { pendingDeletes.remove(id) }
    }

    /** 回滚：实例先回到内存、再撤销待删登记（顺序反了会有一个"两边都没有它"的窗口）。 */
    private fun rollbackPendingDelete(id: String, restore: () -> Unit) {
        synchronized(pendingDeleteLock) {
            restore()
            pendingDeletes.remove(id)
        }
    }

    /**
     * 把实例按**原位置**放回 `_instances`；已在列表里则原样返回（幂等）。
     *
     * ★ 幂等是硬要求，不是保险：调用者之一是写盘失败的回滚，等待写盘期间
     *   `retryManifestLoad()` 可能已经把磁盘真相整份替换进来（其中这条记录还在，因为本次写
     *   正是失败的）。无脑插回会得到"同一 id 两份"，而 `_instances` 是 List 不是 Set ——
     *   `byId` / `firstOrNull` 只取第一份，`updateConfig` 的 map 却会同时改两份。
     *
     * ★ `inst == null`（ghost id，本来就没登记过待删）时什么都不做：它从未被摘出列表，
     *   凭空插一个空壳实例是把"删不存在的 id"变成"创建实例"。
     *
     * @param removedIndex 摘出前的位置（[delete] 在摘内存**之前**取）；越界会被夹到合法区间。
     */
    private fun restoreInstanceInPlace(id: String, inst: DshInstance?, removedIndex: Int) {
        if (inst == null) return
        _instances.update { list ->
            if (list.any { it.id == id }) {
                list
            } else {
                val back = mutableListOf<DshInstance>()
                var inserted = false
                val at = removedIndex.coerceIn(0, list.size)
                list.forEachIndexed { i, it ->
                    if (!inserted && i == at) {
                        back += inst
                        inserted = true
                    }
                    back += it
                }
                if (!inserted) back += inst
                back
            }
        }
    }

    /**
     * **事务中止时撤销待删登记**（[delete] 的 `finally` 里调）。
     *
     * 判据是"登记表里还有它"：已提交（[commitPendingDelete]）与已回滚（[rollbackPendingDelete]）
     * 的出口都走不到实质性动作，所以这条对**正常路径零时序变化**（一次 synchronized 判空即返回，
     * 且不取 `writeMutex`，不会与写盘成环）。
     *
     * ★ 为什么必须是回滚语义而不是只把 id 从 [pendingDeletes] 摘掉：登记发生在
     *   [holdPendingDelete]，那一步已经把实例摘出了 `_instances`。中止时若只撤登记，
     *   内存与待删表里就都没有它了，而目录还在盘上 —— 下次冷启
     *   [adoptOrphanInstanceDirs] 会把它收养成 `name = id` 的 NOT_INSTALLED 空壳。
     *   也就是"删除没发生"必须意味着"实例原样回来"，两者不能只做一半。
     *
     * ★ 为什么判据可以在锁外读：此刻 id 仍在 [deleteInFlight] 里（[endDeleteTransaction]
     *   是本函数之后的下一条语句），而 [beginDeleteTransaction] 的第一条判据就是它 ——
     *   所以没有任何并发方能在这个窗口里把该 id 重新登记进 [pendingDeletes]。
     */
    private fun rollbackDeleteIfStillPending(
        id: String,
        inst: DshInstance?,
        removedIndex: Int,
        wasSelected: Boolean,
    ) {
        if (!synchronized(pendingDeleteLock) { pendingDeletes.containsKey(id) }) return
        rollbackPendingDelete(id) { restoreInstanceInPlace(id, inst, removedIndex) }
        // 与写盘失败回滚同口径：删除没发生，选中项也该退回来（成功出口早已把它挪走了）。
        if (wasSelected) _selectedId.value = id
    }

    /**
     * Atomically replace [f] with [json]: write a sibling `.tmp` first, then rename it over [f]
     * (an atomic replace on the Android/Linux filesystem the app runs on). Testable seam.
     *
     * K12: if the rename fails we **must not** fall back to a direct in-place overwrite of [f] (the
     * old behavior). A crash midway through a non-atomic overwrite leaves instances.json
     * half-written and unreadable — losing every instance record — which is exactly what this
     * tmp+rename dance exists to prevent, and it would strike precisely when the system is already
     * under stress (why the rename failed). Instead we keep the `.tmp` file (it holds the complete,
     * valid new manifest, recoverable by hand) and throw so the caller surfaces the failure
     * ([saveAsync] logs it in English).
     */
    fun writeManifest(f: File, json: String) {
        val tmp = File(f.parentFile, "${f.name}.tmp")
        // ★ fix12（C-06 落点 1）：必须用 FileOutputStream + fd.sync() 而不是 writeText ——
        //   writeText 只 close 不 fsync，掉电时"rename 成功但内容还是空的/旧的"就是这种漏法。
        FileOutputStream(tmp).use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) {
            throw IOException(
                "atomic rename failed: ${tmp.name} -> ${f.name}; kept ${tmp.name} for recovery " +
                    "(refusing to overwrite ${f.name} non-atomically)"
            )
        }
        // ★ fix12（C-06 落点 2）：rename 之后把父目录的目录项刷一遍 —— 否则断电时"rename 丢了 =
        //   旧文件还在、新文件不见了"。这一步 **best-effort**：数据此刻已经完整地落在目标路径上，
        //   把目录 fsync 失败当写失败会触发无谓的重试/报错（E5-04），所以只记日志。
        val fsync: (File) -> Unit = dirFsync ?: ::platformFsyncDir
        val parent = f.parentFile
        if (parent != null) {
            runCatching { fsync(parent) }
                .onFailure { DshLogBus.append("[instances] dir fsync failed: ${it.message}") }
        }
    }
}
