package com.dsh.core

import android.content.Context
import com.dsh.fcl.androidlauncher.R
import com.tungsten.fcl.util.RuntimeUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * 底座缺口的**机器可读**分类（`isReady()` 的判定内核输出）。
 *
 * 为什么要有它（C-17）：`isReady()` 只回答"能不能用"，把整张判据表压成一个布尔；
 * 而 `missingSummary()` 原来是**另一套** if 链 —— 少了 `isLatest` 与 `scriptsOutdated`
 * 两条判据，顺序也不同。结果是 `isReady()==false` 时报出的原因可能与真正卡住的那条不符。
 * 现在两边都从 [readinessGaps] 取同一份事实、同一套顺序。
 */
enum class ReadinessGap {
    SCRIPTS_MISSING, ROOTFS_MISSING, PROOT_BIN_MISSING,
    PROOT_BIN_NOT_EXECUTABLE, PROOT_LOADER_MISSING, OUTDATED, SCRIPTS_STALE
}

/**
 * 一轮 rootfs 解压的**结论**（R35 / RE-04）。判据内核是 [extractVerdict]，本枚举只是它的值域。
 *
 * 为什么要三个值而不是两个布尔：`CLEAN` 之外的两种失败**后果完全不同**，必须分开：
 * - [PARTIAL_FAILURES]：解压这一轮有子项没落实（符号链接没建出来 / 可执行位没还原 / 硬链接
 *   既建不成也复制不成）—— 树本身可能"看起来"完整，但那一部分在 guest 里用不了；
 * - [LAYOUT_BAD]：这一轮没报失败，但解出来的目录**不像**一个 rootfs（典型成因：tar 里多套了
 *   一层顶层目录）。两者的用户指引不同（前者重试/换设备，后者是打包问题），所以不能合并成
 *   "失败"一个值。
 *
 * `PARTIAL_FAILURES` 排在 `LAYOUT_BAD` 之前（同时命中时优先报它）：它的 [RuntimeUtils.ExtractReport.describe]
 * 带着**首个失败条目名 + 异常**，比"找不到 bin/sh"更能定位问题。
 */
internal enum class ExtractVerdict {
    CLEAN,
    PARTIAL_FAILURES,
    LAYOUT_BAD
}

/**
 * 解压是否**完整**（R35 / RE-04 的门禁内核，纯函数）。
 *
 * [hasFailures] 必须来自 `ExtractReport.hasFailures()`，**不能**用 `describe() == "all entries applied"`、
 * 也不能把 `getDegradedHardLinks() > 0` 算进来：硬链接退化为复制是**内容正确**的降级路径，
 * 在不支持硬链接的文件系统上"退化即失败"会把正常装机打成假失败（见 `ExtractReport` 的 KDoc）。
 *
 * [layoutUsable] 必须来自布局判据（现为 `DshBootstrap.looksUsable` 的 3 路径）。两条判据
 * **并列**、互不替代：布局门回答"这棵树长得像不像 rootfs"，本函数回答"这一轮有没有把每一条
 * 子项都落实"。前者对后者无蕴含关系 —— `bin/sh` 在、但 1049 条符号链接一条都没建出来的树，
 * 布局门照样判 true，这正是 RE-04。
 */
internal fun extractVerdict(hasFailures: Boolean, layoutUsable: Boolean): ExtractVerdict = when {
    hasFailures -> ExtractVerdict.PARTIAL_FAILURES
    !layoutUsable -> ExtractVerdict.LAYOUT_BAD
    else -> ExtractVerdict.CLEAN
}

/**
 * 替换成功后，能不能删掉 `.old` 备份（R35 / RE-04，纯函数）。
 *
 * 收紧前的判据只有 [newTreeUsable]（`looksUsable(destDir)`）：新树解压**部分失败**时它仍然
 * 为 true，于是**可用的旧备份被删**、回滚路径永久消失（用户只剩"重下 500MB"一条路）。
 * 现在必须两条同时成立 —— 内容完整性（[extractComplete]）与布局可用性缺一不可。
 *
 * 这不会造成"备份永不删除、磁盘被两份 300MB+ 的 rootfs 吃满"：`extractComplete` 为 false 的
 * 情况在今天走不到这里（解压失败在动 dest 之前就抛了，见 [DshBootstrap] 的 `extractRootfs`），
 * 所以正常路径上它恒为 true、备份照旧在本轮末尾删掉；而万一将来有人把失败判定挪晚，
 * 这里会走回滚分支（旧树回到 dest），`.old` 同样不会跨轮残留。
 */
internal fun shouldDropBackup(extractComplete: Boolean, newTreeUsable: Boolean): Boolean =
    extractComplete && newTreeUsable

/**
 * 一次 rootfs 目录替换的**结论**（R38 / RE-05）。值域见下面的 [SwapResult]。
 *
 * ## 为什么失败要带 [SwapResult.SwapStep] 而不是一个布尔
 *
 * 四个失败步骤的现场与用户指引**完全不同**：
 * - [SwapResult.SwapStep.CLEAN_OLD]：上一轮遗留的 `.old` 清不掉（多半是磁盘满/被占）。此时
 *   `dest` 与 `tmp` 一个字节都没动，重试或腾空间即可；
 * - [SwapResult.SwapStep.BACKUP_OLD]：`dest → .old` 改名失败。`dest` 仍是那份完好的旧底座，
 *   属于文件系统层故障（重试/换设备）；
 * - [SwapResult.SwapStep.PROMOTE_NEW]：新树上位失败，但**已经回滚**到替换前，用户手上的底座
 *   还是旧的、可用的；
 * - [SwapResult.SwapStep.ROLLBACK]：**最坏的一种** —— 新树没上位、旧树也没能挪回 `dest`，
 *   旧底座只剩 `backup` 里那一份。用户唯一的自救手段是手工把它挪回去，所以 detail 里必须带
 *   绝对路径。
 *
 * 压成一个布尔，界面与日志就只能说一句"替换失败"，而这四种现场该做的事没有一件相同。
 */
internal sealed class SwapResult {
    /** 新树已上位，且 `.old` 已按 [shouldDropBackup] 的决策**删掉**（正常升级路径）。 */
    object Replaced : SwapResult()

    /**
     * 新树已上位，但 `.old` **被保留**。两种成因合并成同一个值是有意的（对调用方都是
     * "替换完了、备份还在"）：
     * - 新树不可用（`newTreeUsable(dest)` 为假）⇒ 调用方必须走回滚，**绝不能删** `.old`；
     * - 新树可用、只是 `.old` 删不掉 ⇒ 不致命，下一轮开头的预清理会再试一次。
     * 调用方用同一个 [shouldDropBackup] 判据就能分辨这两种（见 `extractRootfs`）。
     */
    object ReplacedBackupKept : SwapResult()

    /**
     * 替换失败。[step] 指明**卡在哪一步**，[detail] 是给日志/排障看的英文细节（含绝对路径），
     * [destUsable] 回答"用户现在手上的底座还能不能用"。
     */
    data class Failed(
        val step: SwapStep,
        val detail: String,
        val destUsable: Boolean
    ) : SwapResult()

    /** 失败发生在哪一步。顺序即执行顺序。 */
    enum class SwapStep {
        /** 预清理遗留的 `.old` —— 删不干净的话，下一步 `dest→.old` 必然撞 `ENOTEMPTY`。 */
        CLEAN_OLD,

        /** `dest → .old`：把旧底座整体挪开。这一步失败时**一个字节都不许删**。 */
        BACKUP_OLD,

        /** `tmp → dest`：新树上位。失败即回滚。 */
        PROMOTE_NEW,

        /** 上位失败后的回滚（`.old → dest`）。 */
        ROLLBACK
    }
}

/**
 * 原子替换 rootfs 目录（R38 / RE-05）：`tmp` 上位成 `dest`，旧 `dest` 整体挪进 `backup`。
 *
 * ## 缺陷本体（为什么必须重写这一段）
 *
 * 旧实现在 `tmp→dest` 的 `renameTo` 失败后"退化为逐个搬子项"：
 *
 * ```kotlin
 * if (!tmpDir.renameTo(destDir)) {
 *     destDir.mkdirs()
 *     tmpDir.listFiles()?.forEach { f -> f.renameTo(File(destDir, f.name)) }  // ← 每个返回值都不判
 *     tmpDir.deleteRecursively()                                             // ← 没搬成功的在这里被删掉
 * }
 * ```
 *
 * 后果：`dest` 变成「一部分新 + 一部分旧 + 一部分空」的混合体，而**没搬成功的新内容随 `tmp`
 * 一起没了**；紧接着"删备份"的判据只要 `bin/sh` 还在（它很可能正是搬成功的那几个之一）就会
 * 返回 true ⇒ **可用的旧备份被删**，回滚路径永久消失。
 *
 * ## 为什么整段删掉 fallback，而不是"补上返回值判断"
 *
 * 那个 fallback 是为**不存在的成因**写的。`rootfs` / `rootfs.tmp` / `rootfs.old` 是同一父目录
 * 的三个兄弟（`DshPaths.kt:85` 只定义 `ROOTFS_DIR = "$ROOT_DIR/rootfs"`，另两个由本文件拼出同
 * 前缀）⇒ 必然同挂载点 ⇒ `EXDEV`（跨文件系统）**不可能**发生，而旧注释说的正是"某些文件系统上
 * 跨目录 rename 失败"。真会让 `tmp→dest` 失败的是 `dest` 此刻仍是个**非空目录**
 * （`ENOTEMPTY`），而那种情况下"逐个搬子项"也**必然**全部撞同名条目 —— 它是一条注定失败的分支，
 * 留着它只会把"失败"变成"一半成功"。
 *
 * ## 回滚策略（每步都是强制步，每步都判返回值）
 *
 * | 失败点 | 就地状态 | 处理 |
 * |---|---|---|
 * | [SwapResult.SwapStep.CLEAN_OLD] | `dest` 与 `tmp` 都没动 | 直接返回失败，**不碰任何东西** |
 * | [SwapResult.SwapStep.BACKUP_OLD] | `dest` 原封不动（rename 失败即源未动） | 直接返回失败，**不删旧内容** |
 * | [SwapResult.SwapStep.PROMOTE_NEW] | 旧树在 `backup`，新树在 `tmp` | `backup → dest` 搬回来；成功后即"回到替换前" |
 * | [SwapResult.SwapStep.ROLLBACK] | 旧树**只在** `backup` 里 | 保留 `backup`，detail 写明绝对路径 |
 *
 * **任何失败路径都不删 `tmp`**：哪怕 `tmp→dest` 失败了，`tmp` 里也是完整的、刚解压好的新树，
 * 留着下一轮就能复用/重试；删掉它等于让用户重下 142MB 的 tar.xz。清理是**下一轮开头**的事
 * （`extractRootfs` 的第一行），不是失败路径该做的决定。
 *
 * ## `extractComplete` 为什么在这里恒为 true
 *
 * R35 的删备份判据是"完整性 ∧ 布局可用"。本函数拿到的 `tmp` 已经过了 R35 的两道门
 * （`PARTIAL_FAILURES` / `LAYOUT_BAD` 都在动 `dest` 之前就删 tmp 并抛了），且 promote 是
 * **整体原子**的 rename ⇒ "新树完整但只搬了一半"这个形态在结构上**不可能存在**。
 * 所以这里 `extractComplete = true` 不是偷懒，而是被结构保证的常量；本轮的调用方
 * （`extractRootfs`）另外还把真正的 `verdict` 带进了"保留备份后怎么办"的处置里。
 *
 * ## 可测性（为什么抽成顶层函数 + 三个注入点）
 *
 * 纯 `java.io`，不碰 `Context` / `DshPaths` ⇒ 能在 JVM 单测里用真临时目录端到端跑。
 * [rename] / [deleteTree] 注入只为**制造每个分支**（真机上要造 `ENOTEMPTY` 得先有 fs 故障），
 * 生产调用点一律用默认实现。见 `R38RootfsSwapTest`。
 *
 * @param newTreeUsable 判"上位后的新树能不能用"。口径由调用方注入（生产传 `looksUsable`），
 *   本函数不自己判断布局 —— "什么样的树算可用"只该有一份定义。
 */
internal fun swapRootfsDirs(
    tmp: File,
    dest: File,
    backup: File,
    newTreeUsable: (File) -> Boolean,
    rename: (File, File) -> Boolean = { a, b -> a.renameTo(b) },
    deleteTree: (File) -> Boolean = { it.deleteRecursively() }
): SwapResult {
    // ── 第 1 步：清掉上一轮遗留的 .old ─────────────────────────────────────────
    // 判"删完还在不在"而不是只信布尔：deleteRecursively() 在某一条 unlink 不掉时返回 false，
    // 但**已经把其余内容删了**，此时 .old 是个半空的目录。继续往下走，第 2 步的 dest→backup
    // 会撞 ENOTEMPTY 必然失败。与其让它以一个更难懂的方式失败，不如在这里就报出去。
    if (backup.exists()) {
        deleteTree(backup)
        if (backup.exists()) {
            return SwapResult.Failed(
                SwapResult.SwapStep.CLEAN_OLD,
                "cannot remove stale backup ${backup.absolutePath}",
                destUsable = newTreeUsable(dest)
            )
        }
    }

    // ── 第 2 步：dest → .old（把旧底座完整地挪开）──────────────────────────────
    // 这一步失败时**什么都不删**：rename 的语义是"要么整个成功、要么源原封不动"，
    // 所以 dest 此刻仍是那份完好的旧底座。旧实现正是在这里 `deleteRecursively()` 之后
    // "猜着搬"，把旧底座毁掉的。
    val hadOld = dest.exists()
    if (hadOld && !rename(dest, backup)) {
        return SwapResult.Failed(
            SwapResult.SwapStep.BACKUP_OLD,
            "cannot move ${dest.absolutePath} to ${backup.absolutePath}",
            destUsable = newTreeUsable(dest)
        )
    }

    // ── 第 3 步：tmp → dest（新树上位）────────────────────────────────────────
    if (!rename(tmp, dest)) {
        // 首装（本来就没有旧树）：没有可回滚的东西，直接报失败。tmp 原样保留。
        if (!hadOld) {
            return SwapResult.Failed(
                SwapResult.SwapStep.PROMOTE_NEW,
                "cannot move ${tmp.absolutePath} to ${dest.absolutePath}",
                destUsable = newTreeUsable(dest)
            )
        }
        // 有旧树 ⇒ 立刻回滚到"替换前"的样子。**不删 tmp**（见 KDoc）。
        return if (rename(backup, dest)) {
            SwapResult.Failed(
                SwapResult.SwapStep.PROMOTE_NEW,
                "cannot move ${tmp.absolutePath} to ${dest.absolutePath}; " +
                    "rolled back to the previous rootfs",
                destUsable = newTreeUsable(dest)
            )
        } else {
            // 最坏的一种：旧树只在 backup 里了。**绝不能删 backup** —— 它是唯一能用的底座。
            // detail 带绝对路径，是因为用户唯一的自救手段是手工把它挪回去。
            SwapResult.Failed(
                SwapResult.SwapStep.ROLLBACK,
                "cannot move ${tmp.absolutePath} to ${dest.absolutePath} and the rollback failed too; " +
                    "the previous rootfs is still at ${backup.absolutePath} " +
                    "(move it back to ${dest.absolutePath} manually)",
                destUsable = newTreeUsable(dest)
            )
        }
    }

    // ── 第 4 步：备份去留 ─────────────────────────────────────────────────────
    // 到这一步 dest 已经是完整的新树（rename 是原子的），"新树完整但只搬了一半"在结构上不可能
    // 存在 —— 这正是 `extractComplete = true` 可以接受的理由（见 KDoc）。
    if (!hadOld) return SwapResult.Replaced   // 首装：本来就没有备份
    if (!shouldDropBackup(extractComplete = true, newTreeUsable = newTreeUsable(dest))) {
        // 新树不可用 ⇒ **保留** .old 作为回滚路径，交给调用方处置（它会用同一个判据走回滚）。
        return SwapResult.ReplacedBackupKept
    }
    // 删不掉不致命：下一轮第 1 步会再试一次。所以只看"删完还在不在"来决定返回值，
    // 不把"备份删不掉"升级成失败 —— 那会让一次**已经成功**的替换变成红字。
    deleteTree(backup)
    return if (backup.exists()) SwapResult.ReplacedBackupKept else SwapResult.Replaced
}

/**
 * 把 [only] 里的顶层条目逐个搬进 [target]，然后删掉 [only]（R38 / RE-05，`hoistSingleTopLevelDir`
 * 的判据内核，纯 `java.io`）。
 *
 * ## 为什么必须判每个子项的返回值
 *
 * 原实现是 `only.listFiles()?.forEach { f -> f.renameTo(File(dir, f.name)) }` + 无条件
 * `only.delete()`：搬失败的那几个子项**留在 only 里**，紧接着 `only.delete()` 只在目录为空时
 * 才成功 —— 而一旦它成功（或调用方忽略了失败），那些内容就永久消失了。更糟的是 `tmp` 变成
 * "上提了一半"的树，随后 `looksUsable(tmpDir)` 只要 `bin/sh` 搬成功就判 true ⇒ 残缺树进了替换环节。
 *
 * 所以：**任何一个子项搬不动就不删 `only`**，把失败详情返回给调用方去报警。
 *
 * ## 为什么失败时连 [only] 也不删
 *
 * 它是"还没搬进去的新内容"唯一的副本。留着它，用户/下一轮至少还有得救；删掉就等于把
 * 刚解压出来的东西扔了（与 [swapRootfsDirs] 的"失败绝不删 tmp"同一条不变式）。
 *
 * @return null = 全部搬成功；非 null = 英文失败详情（含首个失败条目的绝对路径与计数）
 */
internal fun hoistEntriesInto(
    target: File,
    only: File,
    rename: (File, File) -> Boolean = { a, b -> a.renameTo(b) },
    deleteDir: (File) -> Boolean = { it.delete() }
): String? {
    val children = only.listFiles()
        ?: return "cannot list ${only.absolutePath} while hoisting the extra top-level directory"
    val failed = children.filter { !rename(it, File(target, it.name)) }
    if (failed.isNotEmpty()) {
        return "cannot hoist ${only.absolutePath}: ${failed.size}/${children.size} entries not moved " +
            "(first: ${failed[0].absolutePath})"
    }
    // 全部搬完，内层目录此时应为空。删不掉说明"里面还有东西"（并发写入 / 隐藏条目），
    // 同样属于"上提了一半"—— 报出去，而不是当成功。
    if (!deleteDir(only)) {
        return "hoisted every entry but cannot remove ${only.absolutePath} (still not empty?)"
    }
    return null
}

/**
 * 盘上是否**已经有一份旧 rootfs**（决定空间门槛用哪一档，见 [DshBootstrap.requiredFreeBytes]）。
 *
 * ## 为什么不是 `DshPaths.rootfsLooksUsable()`
 *
 * 那个判据回答的是"旧底座看起来**可用**吗"（`bin/sh` / `usr/bin/env` / `bin/busybox` 三条
 * 路径存在性），**与"盘上有没有旧底座"是两件事**。把它当 `replacing` 的代理，方向恰好反了：
 * 旧 rootfs **存在但损坏**（最需要重解压的一次）会被判成首装，门槛从 960 MiB 抬到 1560 MiB。
 * 真机可用空间约 1.1 GB（`docs/BUGLEDGER.md:399` BL-066 / `docs/CHANGELOG.md:1767` /
 * `docs/reports/round12/A6-bootstrap.md:46,59`）：完好时能升级，一坏就**永久卡在空间门**上 ——
 * 提示"需要 1.5GB、现有 1.1GB"，而事实是删掉盘上那 ~900 MB 就够。
 *
 * ## 为什么是"存在**且非空**"，不是 `exists()`
 *
 * `DshPaths.loadPaths()` 在启动时就把 `ROOTFS_DIR` mkdirs 出来了（`DshPaths.kt:95` 的 dirs
 * 列表含 `ROOTFS_DIR`），所以**首装时这个目录也存在，只是空的**。照字面写
 * `rootfsDir.exists()` 会把首装误判成升级 ⇒ 1560 MiB 门槛被砍成 960 MiB ⇒ 首装放行后紧接着的
 * npm install 才撞空间墙（`DshInstaller.checkInstallSpace`），把一次清楚的"首装空间不足"
 * 推迟成一次安装期失败。仓库里同口径的先例：`DshSetupActivity.hasAnyEntry`（空目录 = 还没来过）。
 *
 * ## 边界取"宽"
 *
 * `list()` 返回 null（目录读不出 / 不是目录之外的原因）时按"有旧内容"处理：宁可给宽松的
 * 960 MiB，也不要在"读不到目录"时抛一句"空间不足"。这与本仓既有的方向一致 ——
 * `DshPaths.freeSpaceBytes()` 读不到就返回 -1（放行）、`DshInstaller.checkInstallSpace`
 * 读不到也放行。被误判成升级时上界风险有限：`rootfs.tmp` 解压只需 960 MiB，随后 npm 前还有
 * [DshInstaller] 那道独立门槛兜着。
 *
 * ## 不碰既有判据
 *
 * 刻意**不**改 `DshPaths.rootfsLooksUsable`：它同时是 `ProotCommand.preflight` 的判据，给它加
 * 约束会让**手工放置的 rootfs** 从"可用"变"不可用"（round31 `round31-handoff-index.md:207`
 * 的明文结论，`R35PartialExtractTest.dshPathsRootfsProbeIsUntouched` 已用源码切片钉住）。
 * 手工 rootfs 通常非空 ⇒ 在新判据下仍是 `replacing = true`（门槛 960 MiB，比修前更宽松），
 * 不把任何手工用户挡在门外。
 *
 * 用 `list()` 而不是 `listFiles()?.isNotEmpty()`：与 `DshSetupActivity.hasAnyEntry` 同口径，
 * 且 rootfs 有近 4 万条目，返回名字数组比构造 4 万个 `File` 对象便宜。
 */
internal fun isReplacingExistingRootfs(rootfsDir: File): Boolean {
    if (!rootfsDir.isDirectory) return false
    val entries = rootfsDir.list()
    // 读不出（null）按"有旧内容"处理，理由见上面的「边界取宽」。
    return entries == null || entries.isNotEmpty()
}

/**
 * ★ RE-09：清掉上一轮中断遗留的 `rootfs.tmp`，**并且把"没清掉"这件事留痕**。
 *
 * ## 为什么清理失败必须留痕（而不是像旧代码那样静默）
 *
 * 这一步唯一的目的就是"把可回收空间还给下面那次空间检查"（BL-072：不清的话 `.tmp` 会被算进
 * 已占用，中断遗留越多越被误拦）。而旧实现是裸的
 * `runCatching { …deleteRecursively() }` —— 异常被吞、`Boolean` 返回值被当语句丢掉，于是：
 * 真机上 SELinux 拒删 / 目录里有 root 属主文件 / 被别的进程占着 时，用户拿到的仍是
 * **"空间不足，需要 X，现有 Y"**，而真实原因是 **"rootfs.tmp 没删掉"**；界面没有"删 rootfs.tmp"
 * 按钮，日志里也没有这条线索 —— 排障者拿不到任何可操作的抓手。
 *
 * ## 三种结果分开处置（只有第三种才报警）
 *
 * | 结果 | 日志 |
 * |---|---|
 * | 本来就不存在 | **不记** —— 绝大多数启动都走这条，为它刷日志只会淹没真问题 |
 * | 删干净了 | 不记（`deleteRecursively()` 报了 false 但路径确实已消失时才记一行 INFO） |
 * | 抛异常 / 没删干净 | 记 ERROR：含**绝对路径**、异常摘要，以及"仍然存在时它占了多少" |
 *
 * ## 判"删完还在不在"而不是只信返回值
 *
 * `deleteRecursively()` 的布尔只在"每一条都删掉"时为 true；它返回 false 时**已经把能删的删了**。
 * 决定空间门槛的其实是"这个路径还在不在"（[isReplacingExistingRootfs] 与
 * `DshPaths.freeSpaceBytes()` 都读盘），所以这里以 `exists()` 为结论、把布尔只当诊断信息 ——
 * 与 [swapRootfsDirs] 第 1/4 步同一口径（"只看删完还在不在"）。
 *
 * ## 那个体积扫描在哪个线程上跑（本仓对主线程 IO 有明确纪律，见 BUGLEDGER SP-06）
 *
 * 唯一生产调用点是 [DshBootstrap.install]，它的调用契约就是"在 IO 线程调用"
 * （`DshSetupActivity.beginPrepare` 走 `DshAppScope.scope.launch`，即 `Dispatchers.IO`；
 * 函数内还有数分钟的同步解压 + `runBlocking`，主线程上根本不可能跑得通）。
 * 所以这里递归累加体积（[DshPaths.dirSize]，对近 4 万条目，不跟随目录符号链接）是安全的。
 * 另外它**只在失败分支**执行 —— 正常启动一次都不会走到。
 *
 * ## 注入点（与 [swapRootfsDirs] 同一惯例）
 *
 * [log] / [sizeOf] / [deleteTree] 生产调用点一律用默认实现；测试靠它们**确定地**造出
 * "抛异常 / 返回 false / 仍存在" 三种分支（真机上要造 ENOTEMPTY 得先有 fs 故障或 SELinux 策略）。
 *
 * @return `true` = 路径已不存在（含"本来就没有"）；`false` = 清理后**仍然存在**（空间检查会把它算进已占用）
 */
internal fun clearStaleRootfsTmp(
    tmpDir: File,
    log: (String) -> Unit = { DshLogBus.append(it) },
    sizeOf: (File) -> Long = { DshPaths.dirSize(it) },
    deleteTree: (File) -> Boolean = { it.deleteRecursively() }
): Boolean {
    // 本来就不存在 ⇒ 正常路径，一个字都不记（大多数启动都走这条）。
    if (!tmpDir.exists()) return true
    val path = tmpDir.absolutePath
    val deleted = runCatching { deleteTree(tmpDir) }
        .onFailure { e ->
            log(
                "[bootstrap] failed to clear stale $path: ${e.javaClass.simpleName}: ${e.message}; " +
                    "the space check below will count its footprint as used " +
                    "(remove it manually: rm -rf $path)"
            )
        }
        .getOrDefault(false)
    val stillThere = tmpDir.exists()
    if (stillThere) {
        // 体积是排障时唯一能把"空间不足"和"没删掉的 .tmp"对上号的数字：拿不到就如实说拿不到，
        // 不猜一个 0（0 会被读成"它没占空间"，恰好把结论引向反面）。
        val bytes = runCatching { sizeOf(tmpDir) }.getOrDefault(-1L)
        val sizeText = if (bytes >= 0) DshPaths.formatSize(bytes) else "size unknown"
        log(
            "[bootstrap] failed to clear stale $path: still present after cleanup " +
                "($sizeText, deleteRecursively=$deleted); the space check below will count it as used " +
                "(remove it manually: rm -rf $path)"
        )
    } else if (!deleted) {
        // 报 false 但路径确实没了：更可能是一条 unlink 失败后被并发删掉/或 root 先空掉。
        // 不算失败（结论就是"没了"），但留一行 INFO，免得下次有人对着一个 false 猜。
        log("[bootstrap] stale $path is gone (deleteRecursively reported false)")
    }
    return !stillThere
}

/**
 * 判定内核：按 `isReady()` 的 `&&` 短路顺序收集**全部**不满足项（空表 = 就绪）。
 *
 * 顺序与 [DshBootstrap.isReady] 一一对应：rootfs 版本 → scripts 版本 → scripts 版本
 * （独立通路）→ `start-dsh.sh` / `probe.sh` 存在 → proot 二进制（存在 + 可执行）→ proot loader
 * → rootfs 布局。返回整张表而不是第一个缺口：横幅只要第一条，但"到底缺几项"是排障时唯一能对上
 * 日志的东西。
 *
 * 三处刻意的归并：
 * - `!scriptsCurrent` 与 `scriptsStale` 都是 [ReadinessGap.SCRIPTS_STALE]：它们是同一件事
 *   （磁盘脚本落后于 APK 内 assets）的两条独立通路（`RuntimeUtils.isLatest` 与
 *   `scriptsOutdated`）。拆成两个 key 会让同一张横幅里出现两句同义的话。
 * - `!rootfsCurrent` 归 [ReadinessGap.OUTDATED]：与 `missingSummary` 原来的兜底句同义
 *   （"底座需要更新"）。
 * - ★ R50：[startScriptExists] 与 [probeScriptExists] 都归 [ReadinessGap.SCRIPTS_MISSING]：
 *   两者都是"scripts 目录不完整"的两种形态（缺启动脚本 / 缺自检探针），而用户要做的事完全
 *   相同 —— 让准备页把脚本重新解出来（「重试」已能自愈，见 [DshBootstrap.install] 的判据）。
 *   为此新增一条枚举值只会让同一张横幅里出现两句同义的话，且要配三份新文案。
 *
 * 为什么入参是布尔而不是 `File`：这些判据里有两处 JVM 里造不出来 ——
 * `canExecute()` 在 Windows 上恒 true、`RuntimeUtils.isLatest` 要 assets。把"怎么取事实"
 * 留给调用方（[DshBootstrap] 内部 + 单测），这里只做布尔组合，才能被 D 组用例逐条钉死。
 */
@JvmOverloads
fun readinessGaps(
    rootfsCurrent: Boolean,
    scriptsCurrent: Boolean,
    scriptsStale: Boolean,
    startScriptExists: Boolean,
    prootBinPresent: Boolean,
    prootBinExecutable: Boolean,
    prootLoaderPresent: Boolean,
    rootfsUsable: Boolean,
    // ★ R50：带默认值且放在**末尾**，是为了不破坏既有调用方 —— R25FixTest 用 8 个位置参数、
    //   R31Fix217Test 用**按 8×boolean 的 JVM 签名反射取方法**（`getMethod`）的方式调本函数，
    //   `@JvmOverloads` 保留那条 8 参重载（默认探针存在），两者都原样编得过、原样绿。
    //   默认 true 的口径：老调用方表达的是"除此之外一切正常"，探针这一条由生产侧的新实参负责。
    probeScriptExists: Boolean = true
): List<ReadinessGap> = buildList<ReadinessGap> {
    if (!rootfsCurrent) add(ReadinessGap.OUTDATED)
    if (!scriptsCurrent || scriptsStale) add(ReadinessGap.SCRIPTS_STALE)
    // 两个必需文件任一缺失都算"scripts 不完整"。用 || 合成一条 if（而不是两条 if）：两者
    // 映射到同一个枚举值，分两句写只会让 buildList 里出现两次 add 同一个值。
    if (!startScriptExists || !probeScriptExists) add(ReadinessGap.SCRIPTS_MISSING)
    // "不存在"与"在但不可执行"是两件事：前者是没打包/没解压，后者是打包坏了（W^X/无执行位）。
    // 用 when 而不是两个独立的 if —— 缺文件时 canExecute() 必然也是 false，
    // 两条都报会在横幅上堆出"缺 proot + proot 不可执行"这种自相矛盾的两句。
    when {
        !prootBinPresent -> add(ReadinessGap.PROOT_BIN_MISSING)
        !prootBinExecutable -> add(ReadinessGap.PROOT_BIN_NOT_EXECUTABLE)
    }
    if (!prootLoaderPresent) add(ReadinessGap.PROOT_LOADER_MISSING)
    if (!rootfsUsable) add(ReadinessGap.ROOTFS_MISSING)
}

/**
 * 缺口 → 文案资源 id。**只映射现有 key**（三语文案都已齐），本函数不新增文案。
 *
 * 与 [readinessGaps] 拆开的理由与 `setupStepStateRes` 相同：`getString` 要 Context，
 * 而资源 id 是纯值，可以在 JVM 单测里直接断言映射关系（不必起 Android 环境）。
 */
fun gapMessageRes(gap: ReadinessGap): Int = when (gap) {
    ReadinessGap.OUTDATED,
    ReadinessGap.SCRIPTS_STALE -> R.string.dsh_bootstrap_outdated
    ReadinessGap.SCRIPTS_MISSING -> R.string.dsh_bootstrap_missing_scripts
    ReadinessGap.ROOTFS_MISSING -> R.string.dsh_bootstrap_missing_rootfs
    ReadinessGap.PROOT_BIN_MISSING -> R.string.dsh_bootstrap_missing_proot
    ReadinessGap.PROOT_BIN_NOT_EXECUTABLE -> R.string.dsh_bootstrap_proot_not_executable
    ReadinessGap.PROOT_LOADER_MISSING -> R.string.dsh_bootstrap_missing_proot_loader
}

/**
 * dsh 运行时底座的首启解压：把打包在 assets 里的 proot 二进制 + rootfs + 脚本，
 * 首次启动时解压到 App 私有目录（[DshPaths]）。
 *
 * 复用 FCL 现成的 [RuntimeUtils]（同款 tar.xz 解压 + version 文件比对增量更新逻辑）。
 *
 * ## assets 布局约定（打包时放到 FCL/src/main/assets/dsh/ 下）
 * ```
 * assets/dsh/
 *   version                 底座版本号（说明用；实际按各子项 version 增量解压）
 *   proot/     version, libproot.so, libproot-loader.so
 *   rootfs/    version, rootfs.tar.xz
 *   scripts/   version, setup-node-dsh.sh, start-dsh.sh, probe.sh,
 *              launcher-assets.mjs, inode-shim.cjs
 * ```
 *
 * ## 本次加固（对应审查发现的问题）
 * 1. **解压完了要能用**：新增 [verify] 自检——真正在 proot 里跑一条最小命令确认整条链路可用。
 *    原来只检查 "version 文件对不对"，解压出一个空壳也会被判为就绪，然后在安装阶段抛一堆看不懂的错。
 * 2. **rootfs 少一层目录也能救**：rootfs.tar.xz 若带顶层目录（如 `ubuntu/`），解压出来会多套一层，
 *    proot -r 直接指错根。现在解压后检测"是否存在 /bin/sh"，若只有一个顶层目录则自动上提（hoist）。
 * 3. **磁盘空间检查**：rootfs + node_modules 动辄 1GB 起，空间不够时给明确提示，
 *    而不是解到一半失败留下半个 rootfs。
 * 4. **原子替换**：rootfs 先解到 `rootfs.tmp`，成功后换名，避免"解压中途被杀 → 半成品被当成就绪"。
 * 5. **进度可见**：[progress] StateFlow（阶段 + 明细 + 百分比），界面不再只有一句"请稍候"。
 * 6. **proot 缺失时给人话**：assets 方案在 Android 10+ 常因 W^X 无法执行，
 *    现在直接给出"请把 proot 放进 jniLibs"的可操作指引，而不是静默失败。
 *
 * ## 日志归属（本类全部走全局流）
 * 底座是**所有实例共享**的（一份 rootfs，实例只是它里面的一个目录），所以这里的每一行都是
 * App 级事实：解压进度、空间检查、原子替换/回滚、自检结论、底座就绪或失败。
 * 归到某个实例上是错的 —— 底座失败时**所有**实例都起不来，把原因写进"当时碰巧在装的那个实例"
 * 的日志，会让另外几个实例页上什么都不显示，用户反而找不到根因。
 * 因此本类一律 `DshLogBus.append`（全局流），不进任何实例流。
 */
object DshBootstrap {

    private const val ASSET_ROOT = "dsh"

    /**
     * rootfs 解压后的**门槛**体积（Debian bookworm arm64 + 官方 Node 22 + 预装 dsh，瘦身版 slim1）。
     *
     * 实测来源：docs/ROOTFS.md §9「瘦身后（0.1.3 起）」—— 解压后 apparent-size 合计
     * **904,335,360 B（≈862 MiB）**，tar.xz 压缩后 142 MB。assets 内 `rootfs/version` =
     * `debian-bookworm-arm64-node22-dsh0.1.6-alpha.2-slim1`，正与该瘦身记录对应。
     *
     * ★ K21 修正：旧值 1,650 MiB 是**瘦身前**的数字，把空间门槛抬高近一倍，误拦中低端机。
     * ★ BL-072（R15）：apparent-size **低估实际占盘约 8%** —— 真机实测（
     *   `docs/reports/round12/A6-bootstrap.md` A6-3）：34,050 文件 867,218,857 B，4K 块对齐后
     *   961,220,608 B，加 4,865 个目录约 936 MiB（f2fs 实际只会更大）。门槛若按 apparent-size
     *   会在窄空间带放行 → 中途 ENOSPC 留半成品。本常量改为**不小于实测的保守值 960 MiB**
     *   （与"宁多勿少"同向：这是要拦"注定写满"的门槛，不是体积展示）。
     *   项目惯例：阈值必须有实测出处。
     */
    private const val ROOTFS_EXTRACTED_BYTES = 960L * 1024 * 1024

    /**
     * 一个实例的 dsh 依赖树（node_modules）大致占用，实测 300~500 MB，取 600 MB 留余量。
     * （瘦身只剔了 rootfs 的 /opt 工具链与文档，不影响实例各自 npm 装出来的 node_modules，故此值不变。）
     *
     * ★ internal：这条门槛有**两个**使用方 —— 本类解压 rootfs 前的空间检查，以及 [DshInstaller]
     *   起 npm 之前的空间检查。两处必须用同一个数，否则会出现"底座说够、安装说不够"的矛盾提示。
     */
    const val INSTANCE_NODE_MODULES_BYTES = 600L * 1024 * 1024

    /**
     * 首装 / 升级分别需要的最小**可用空间**（字节）。纯函数，便于单测（见 DshBootstrapSpaceTest）。
     *
     * 两种口径为什么不同：
     * - **首装**（replacing=false）：解压把一份 rootfs 写进 `rootfs.tmp`，吃掉 1 份可用空间；
     *   随后首个实例还要 npm install → 再留 1 份 node_modules。需要 `rootfs + node_modules`。
     * - **升级/重装**（replacing=true）：旧 rootfs 已占盘（**不计入可用空间**），解压同样只把新的
     *   一份写进 `.tmp`（吃掉 1 份可用空间）；之后 dest→.old、tmp→dest 全是 rename（不再吃可用
     *   空间），.old 删除后净增量为 0。新旧两份只是**磁盘占用**上短暂并存，并不要求可用空间里再
     *   空出一整份；已有实例的 node_modules 原样留着也无需再预留。需要 `rootfs` 一份。
     *
     * ★ K21 修正：旧实现升级分支按 `rootfs×2 + node_modules`（把"磁盘占用并存"错当成"可用空间
     *   要双份"），门槛虚高到 ~3.9 GB，1.1 GB 可用的真机被直接误拦。
     */
    fun requiredFreeBytes(replacing: Boolean): Long =
        if (replacing) ROOTFS_EXTRACTED_BYTES
        else ROOTFS_EXTRACTED_BYTES + INSTANCE_NODE_MODULES_BYTES

    sealed class Progress {
        data class Stage(val text: String, val fraction: Double? = null) : Progress()
        data class Detail(val detail: String) : Progress()
        object Done : Progress()
        data class Failed(val reason: String) : Progress()
    }

    /**
     * 自检结果。
     *
     * [warnings] 是探针里**非 critical** 的 sandbox 项（`dsh-probe: sandbox.*` 行）：
     * rc 与 dsh-probe-ok 语义都不因它们改变（probe.sh 走 report() 不走 reportCritical()），
     * 但它们提示"沙箱链在这台设备上不可用"。带默认值空表 ⇒ 其余 4 处构造点（preflight 失败 /
     * 探针缺失 / proot 失败 / 异常）的位置参数调用零改动。
     */
    data class VerifyReport(
        val ok: Boolean,
        val detail: String,
        val warnings: List<String> = emptyList(),
    )

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 互斥用：两个界面同时触发解压时，只允许一个真正执行（比读 _busy 再写更可靠） */
    private val busyGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 当前解压任务的「归属者」标识（页面/入口名）。
     *
     * ★ 修的问题：原来只看 `busy` 布尔值，页面被 ViewPager 回收 → 页面级协程被 cancel →
     * 进度对话框不再刷新（看起来像卡死），用户再点一次就撞上互斥，只得到一句
     * 「已有解压任务在进行」——**完全看不到进度**。
     * 现在配合进程级作用域（[DshAppScope]）与 [progress] StateFlow：
     * 任务本身与界面生命周期解耦，界面只是订阅显示；同一归属者重复点击不再报错。
     */
    private val busyOwner = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** 是否有解压任务在跑 */
    @JvmStatic
    fun isBusy(): Boolean = busyGuard.get()

    /** 当前任务的归属者（排查用） */
    @JvmStatic
    fun currentOwner(): String? = busyOwner.get()

    /** 当前进度（界面订阅显示；无任务时为 null） */
    @JvmStatic
    fun currentProgress(): Progress? = _progress.value

    /**
     * 底座是否已就绪。
     *
     * ★ 方案 B：proot / loader / busybox 一律由 **jniLibs** 提供（nativeLibraryDir 有执行位，
     * 才能在 W^X 下 execve），因此不再要求 assets 里存在 proot 副本与版本文件。
     *
     * ★ BL-214（fix10）：新增 [scriptsOutdated] 判据。原实现只信 `RuntimeUtils.isLatest`（走
     *   `Class.getResourceAsStream`），而它在 Android 上的行为在不同 ROM/打包方式下有分歧：
     *   若解析不到 assets 就**恒返回 true（视为最新）**，于是"脚本 9 → 10"这类升级永远被跳过。
     *   这里用一条**确定的通路**（`context.assets.open`）独立比对一次脚本版本，两者是 `&&` 关系：
     *   - `isLatest` 正常 → 两条判据结论一致，无行为变化；
     *   - `isLatest` 恒 true → 本判据仍能把"脚本过期"判出来，不会假就绪。
     *
     *   代价：这一步要读 assets 里 3 字节的 version 文件。调用方（准备页 onCreate / 下载页）
     *   本来就在做磁盘 stat，量级相同；读失败一律返回 false（见 [scriptsOutdated]），
     *   宁可多走一次幂等准备，也不误判"已就绪"。
     *
     * ★ fix12 / C-17：判定内核抽到 [readinessGaps]（顶层纯函数），这里只剩
     *   "收集事实 → 判空"。**行为与抽之前完全等价**：所有判据同序、异常仍一律降级为 false，
     *   见 [collectGaps]。这样做是因为 [missingSummary] 必须与它同序——两套 if 链迟早会漂移。
     */
    fun isReady(): Boolean = runCatching { collectGaps().isEmpty() }.getOrDefault(false)

    /**
     * 收集一次事实并交给 [readinessGaps]。**唯一的取事实处** —— [isReady] 与 [missingSummary]
     * 都走这里，C-17 要求的"同序"由此在结构上成立（而不是靠两处注释互相对齐）。
     *
     * 每条判据各自兜异常（见 [fact]），理由：`RuntimeUtils.isLatest` 会抛 IOException、
     * [scriptsOutdated] 会读 assets。整段共用一个 try 的话，任何一条抛异常都会让
     * [missingSummary] 退化成"没有原因"——比报一句可能不准的原因更差（E3 C-17 的原文结论）。
     * 逐条兜住则是"这一条当作不满足"，恰好等价于 `&&` 短路到它时返回 false 的旧行为。
     */
    private fun collectGaps(): List<ReadinessGap> {
        // 两次 resolve 也各自兜住：它们读 DshPaths 的 lateinit 字段，路径未初始化时会抛
        // UninitializedPropertyAccessException。旧实现里这一步在 isReady 的 runCatching 之内、
        // 在 missingSummary 的 try 之外 —— 也就是说 missingSummary 那时**会**抛。
        // 现在 missingSummary 不再包 try，所以必须在这里兜住，否则同一场景会变成崩溃。
        val nativeLibDir = com.tungsten.fclauncher.utils.FCLPath.NATIVE_LIB_DIR
        val prootBin = runCatching { DshPaths.resolveProotBin(nativeLibDir) }.getOrNull()
        return readinessGaps(
            rootfsCurrent = fact { RuntimeUtils.isLatest(DshPaths.ROOTFS_DIR, "/assets/$ASSET_ROOT/rootfs") },
            scriptsCurrent = fact { RuntimeUtils.isLatest(DshPaths.SCRIPTS_DIR, "/assets/$ASSET_ROOT/scripts") },
            scriptsStale = fact { scriptsOutdated(null) },
            startScriptExists = fact { File(DshPaths.SCRIPTS_DIR, "start-dsh.sh").isFile },
            // ★ R50：探针与启动脚本同权 —— 缺 probe.sh 时自检必红（[verifySync] 缺失即判失败），
            //   而 [install] 的 scripts 重解压判据已包含它，所以报缺口后走一遍准备页/「重试」即可自愈。
            //   事实取自与 [install] 同一路径（SCRIPTS_DIR 下的文件名），两处不会漂移。
            probeScriptExists = fact { File(DshPaths.SCRIPTS_DIR, "probe.sh").isFile },
            // "存在"用同一个 File 对象判；"可用"直接复用 prootBinReady()/prootLoaderReady()——
            // 它们同时是准备页第 1 行的判据（C-16），不在这里另写一份 `isFile && canExecute()`。
            prootBinPresent = fact { prootBin?.isFile == true },
            prootBinExecutable = fact { prootBinReady() },
            prootLoaderPresent = fact { prootLoaderReady() },
            rootfsUsable = fact { DshPaths.rootfsLooksUsable() }
        )
    }

    /**
     * 磁盘上的脚本目录是否落后于 APK 内的脚本（**只读、不触发任何解压**）。BL-214。
     *
     * 为什么需要它：启动页（[com.tungsten.fcl.activity.SplashActivity]）只认
     * `DshSetupActivity.isCompleted()`（`KEY_SETUP_DONE` 一次置真永真）就直接进主壳，而
     * `install()` 的唯一生产调用点在准备页 —— 存量用户升级后**根本不经过**那条路，脚本版本
     * 9 → 10 的解压永不发生（BL-191 的新日志因此对他们永远不可见）。启动链调用本方法，
     * 过期就改道准备页（[com.dsh.ui.setup.DshSetupActivity] 的 `beginPrepare()` 会因
     * `isReady()` 为 false 而重解压脚本）。
     *
     * 读哪两处（有意避开 `Class.getResourceAsStream`）：
     * - assets：`context.assets.open("$ASSET_ROOT/scripts/version")` —— Android 上确定能读的通路；
     * - 磁盘：`DshPaths.SCRIPTS_DIR/version` —— 解压时由 `copyAssets` 原样写下的那份。
     *
     * 判定（**宁可不打扰，也不误弹**）：
     * - 磁盘 version 缺失 / 为空 / 与 assets 不同 → `true`（需要重解压）；
     * - 任一侧读取失败（assets 条目不存在、IO 异常、路径未初始化）→ `false`。
     *   失败时返回 false 而不是 true：这条判据挂在启动链上，误判为 true 会让每个用户每次
     *   启动都进准备页；而"磁盘真缺文件"另有 `start-dsh.sh` / `probe.sh` 存在性兜底（[isReady] / [install]）。
     *
     * @param context 任意可拿 assets 的 Context；传 null 时退回进程级 Application Context
     *                （assets 不随语言/主题变化，用它读版本是安全的）。
     */
    @JvmStatic
    fun scriptsOutdated(context: Context?): Boolean {
        if (!DshPaths.isLoaded) return false
        // assets 读不到 = 这个包本身没有版本文件（打包问题）：不据此打扰用户
        val assetVersion = readAssetScriptsVersion(context) ?: return false

        val diskFile = File(DshPaths.SCRIPTS_DIR, "version")
        if (!diskFile.isFile) return true
        // 文件在但读不出（权限/IO）：不确定，按"不打扰"处理
        val diskVersion = runCatching { diskFile.readText().trim() }.getOrNull() ?: return false
        if (diskVersion.isEmpty()) return true

        return !sameScriptsVersion(diskVersion, assetVersion)
    }

    /**
     * 只读快照：`(磁盘版本, assets 版本)`，读不到的一侧为 null。BL-214 日志用。
     *
     * 与 [scriptsOutdated] 同一套读取方式，只为把"X → Y"写进日志（排障时要能一眼看出
     * 到底哪一版落后，而不是只有一句"过期了"）。任何异常都降级为 null，绝不影响启动链。
     */
    @JvmStatic
    fun scriptsVersionPair(context: Context?): Pair<String?, String?> {
        val disk = if (!DshPaths.isLoaded) null else runCatching {
            File(DshPaths.SCRIPTS_DIR, "version").takeIf { it.isFile }?.readText()?.trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        return disk to readAssetScriptsVersion(context)
    }

    /** assets 内的脚本版本号；Context 不可用或条目缺失/为空时返回 null。 */
    private fun readAssetScriptsVersion(context: Context?): String? = runCatching {
        val ctx = context ?: DshAppContextHolder.context ?: return@runCatching null
        ctx.assets.open("$ASSET_ROOT/scripts/version")
            .use { it.bufferedReader().readText().trim() }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * 两个脚本版本号是否等价：字符串相等，或两边都是纯数字时数值相等
     * （与 [RuntimeUtils.isLatest] 的历史兼容口径一致，"007" 与 "7" 视为同版本）。
     *
     * BL-214（fix10）：实现挪到文件顶层（`scriptsVersionSame`），理由同 `trimDeltaFor`：
     * 单测 harness 的 classpath 没有 androidx，经 companion/object 访问会拉起整条父类链。
     */
    private fun sameScriptsVersion(installed: String, asset: String): Boolean =
        scriptsVersionSame(installed, asset)

    /**
     * proot 主程序是否\"可用\"。
     * ★ 与 [ProotCommand.preflight] 的口径对齐：preflight 要求 `exists() && canExecute()`，
     * 这里原来只要求 `isFile` —— 若二进制存在但没有执行位，就会出现\"横幅隐藏（以为就绪）
     * 但一启动就报『proot 二进制没有执行权限』\"的假就绪（第九轮修的是同一类问题，
     * 只是当时漏了执行位这一维）。判据必须**不弱于**真正会失败的那个入口。
     *
     * ★ fix12 / C-16：`private` → `internal`。准备页第 1 行原来自己写了一份
     *   `isFile && isFile`（漏了 `canExecute()`），于是会出现同屏"清单已就绪 + 标题准备失败"。
     *   改可见性而不是复制判据，是为了让这条判据只有一个定义。
     */
    internal fun prootBinReady(): Boolean =
        DshPaths.resolveProotBin(com.tungsten.fclauncher.utils.FCLPath.NATIVE_LIB_DIR)
            .let { it.isFile && it.canExecute() }

    /** proot loader 是否在。可见性理由同 [prootBinReady]（C-16）。 */
    internal fun prootLoaderReady(): Boolean =
        DshPaths.resolveProotLoader(com.tungsten.fclauncher.utils.FCLPath.NATIVE_LIB_DIR).isFile

    /**
     * 一句话描述当前缺口（界面提示用）。
     *
     * ★ fix12 / C-17：改为与 [isReady] **同一个内核**（[collectGaps]）的第一条。
     *   原实现是另一套 if 链：缺 `isLatest` / `scriptsOutdated` 两条判据、顺序也不同，
     *   于是 `isReady()==false` 时可能报出一句与真实缺口无关的兜底话
     *   （典型：脚本版本落后，却因为 `start-dsh.sh` 在、rootfs 布局完好而落到"底座过期不了"的 else）。
     *
     * 仍然不包 `runCatching`：逐条事实已在 [collectGaps] 里各自兜住异常，这里只剩取值与取文案，
     * 没有可抛点；若整个包起来，反而会把"读 assets 失败"退化成"没有原因"（E3 C-17）。
     */
    fun missingSummary(): String? {
        val gaps = collectGaps()
        val gap = gaps.firstOrNull() ?: return null
        val ctx = DshUiText.contextOrNull() ?: return null
        return ctx.getString(gapMessageRes(gap))
    }

    /**
     * 把"取一条事实"包成"失败即不满足"。
     *
     * 等价性说明：旧 [isReady] 是 `A && B && …` 包在**一个** `runCatching` 里 ——
     * 第 k 条抛异常时整体返回 false，恰好等于"第 k 条为假"。逐条兜住后，异常那条为 false，
     * 其后的判据照常求值；对 [isReady] 的**布尔结果**没有任何影响（第一条假就已经不是就绪），
     * 对 [missingSummary] 则变成了"能报出这条"，而不是整段降级成 null。
     */
    private fun fact(block: () -> Boolean): Boolean =
        runCatching { block() }.getOrDefault(false)

    /**
     * 界面文案用的 Context。
     *
     * ## 为什么不是调用方传进来的那个
     * 这里的文案最终显示在准备页与首页任务区，而进程级单例（[DshServices]、[DshTasks]）持有的
     * 是 `applicationContext` —— Android 的**资源级**语言（`values-zh/…` 选哪一套）是在每个 Context
     * 上解析的，Application 那份跟随系统，**不认启动器设置里选的语言**。直接用它就等于"界面切成英文
     * 了，这里还是中文"。所以每次取这条链上的文本时都现取一份**当前 Activity** 的 Context
     * （`setLanguage` 在 `FCLActivity.attachBaseContext` 里生效），拿不到才退回 App Context。
     *
     * 一个字段缓存不成立：这条链是进程级的，用户可以在 App 存活期间切语言，缓存会把它钉死在旧语言上。
     */
    /**
     * 首启解压（幂等）。在 IO 线程调用。逐项检查 version，只解压过期的子项。
     */
    fun install(context: Context, owner: String? = null, forceExtract: Boolean = false, onProgress: (Progress) -> Unit = {}) {
        // 原子占位：避免两个界面（列表页横幅 + 下载页）同时解压同一个 rootfs 互相踩坏
        if (!busyGuard.compareAndSet(false, true)) {
            val cur = busyOwner.get()
            if (owner != null && cur == owner) {
                // ★ 同一入口重复点击：不报错，只把"最新进度"重放给本次调用方（幂等）
                _progress.value?.let(onProgress)
            } else {
                // owner 是**内部标识**（两个界面同时进来时用来分辨"是不是同一入口重复点了"），
                // 不是给人看的名字。这里把标识保留在括号里：它是排障时唯一能对上日志的信息，
                // 而把它翻成一句人话反而会丢掉"是谁在跑"。
                onProgress(
                    Progress.Failed(
                        context.getString(R.string.dsh_bootstrap_busy, cur ?: "")
                    )
                )
            }
            return
        }
        busyOwner.set(owner)
        _busy.value = true
        val emit: (Progress) -> Unit = { p ->
            _progress.value = p
            onProgress(p)
        }
        // 界面文案统一用 DshUiText.contextOrNull()：它与调用方传进来的 context 可能不是同一个
        // （DshInstaller 那条链拿的是 applicationContext，不认启动器语言），详见 DshUiText.contextOrNull()。
        val ui = DshUiText.contextOrNull() ?: context
        try {
            // BL-214（fix10）：这一步现在也承担"让 [scriptsOutdated] 的路径字段可用"——它读 DshPaths
            // 的 lateinit 字段，必须在任何脚本版本判定之前初始化（loadPaths 幂等，顺序不变）。
            val pathErr = DshPaths.loadPaths(context)
            if (pathErr != null) {
                fail(emit, ui.getString(R.string.dsh_bootstrap_data_dir_failed, pathErr))
                return
            }

            // 0) 磁盘空间检查**移到了真正要解压 rootfs 的分支里**（见第 3 步）。
            // 原实现把它放在这里，无论是否需要解压都会先卡一道门槛：rootfs 已经就绪、本次只是
            // 补脚本的场景，也会被"空间不足"直接判失败（假失败）。门槛口径见 [requiredFreeBytes]。

            // 1) 脚本
            // ★ 判定带\"文件存在性\"兜底：RuntimeUtils.isLatest 用 Class.getResourceAsStream(\"/assets/...\")
            // 比对版本，与解压用的 context.getAssets().open(\"dsh/...\") 是两套访问机制；一旦前者在任何
            // 环境解析不到（返回\"已是最新\"），这里仅靠 isLatest 判定就会永远跳过首次解压，导致
            // scripts/probe.sh、start-dsh.sh 缺失、实例永远起不来。加一道\"目标文件在不在\"的硬校验，
            // 文件缺失就无条件补解压（幂等，安全）。
            // ★ BL-214（fix10）：再加 [scriptsOutdated]（确定的 assets 通路）—— 否则 isLatest 恒 true
            //   时，"脚本 9 → 10"在准备页里也会被跳过：isReady() 已判否（进入本页），而这里又判\"无需
            //   解压\"，两个判据互相矛盾，页面就会停在失败/反复重试。四条判据由前面的 || 连成
            //   一条链（isLatest / scriptsOutdated / 两个必需文件存在性），任一为真即重解 scripts，
            //   解压动作本身（RuntimeUtils.install + 加执行位）一行未改。
            // ★ R50：文件存在性兜底要查**两个**必需文件，缺任何一个 scripts 目录都不完整：
            //   - 缺 `start-dsh.sh`：实例起不来（ProotCommand.preflight 直接报缺脚本）；
            //   - 缺 `probe.sh`：[verifySync] 现在缺失即判失败（不再现写假探针），而准备页的
            //     「重试」走的正是本函数 —— 只查 start-dsh.sh 时，磁盘上"start-dsh.sh 在、
            //     version 与 assets 一致、只缺 probe.sh"的存量安装会让其余判据全不命中，
            //     解压被跳过，于是自检永远红、重试永远修不好（当时唯一出路是「重新开始」
            //     删 version 再 forceExtract）。
            //     补上这一条后，「重试」自己就能把它解出来（RuntimeUtils.install 是整目录重写，幂等）。
            //   version 文件在而文件不在，说明那次解压只走了一半（或旧包本就缺这一项）——
            //   版本号不足以代表"目录完整"，所以判据落在文件上而不是版本上。
            if (!RuntimeUtils.isLatest(DshPaths.SCRIPTS_DIR, "/assets/$ASSET_ROOT/scripts") ||
                scriptsOutdated(context) ||
                !File(DshPaths.SCRIPTS_DIR, "start-dsh.sh").isFile ||
                !File(DshPaths.SCRIPTS_DIR, "probe.sh").isFile
            ) {
                emit(Progress.Stage(ui.getString(R.string.dsh_bootstrap_extract_scripts), 0.05))
                RuntimeUtils.install(
                    context, DshPaths.SCRIPTS_DIR, "$ASSET_ROOT/scripts",
                    listener(emit)
                )
                markExecutableShellScripts(File(DshPaths.SCRIPTS_DIR))
            }

            // 2) proot / loader / busybox：方案 B 一律走 jniLibs（nativeLibraryDir 有执行位）。
            // 不再从 assets 解压 proot 副本——assets 方案在 targetSdk>=29 会被 W^X 拒绝 execve。
            val nativeLibDir = com.tungsten.fclauncher.utils.FCLPath.NATIVE_LIB_DIR
            val prootBin = DshPaths.resolveProotBin(nativeLibDir)
            val prootLoader = DshPaths.resolveProotLoader(nativeLibDir)
            if (!prootBin.isFile || !prootBin.canExecute() || !prootLoader.isFile) {
                // 明确报出缺哪个，并给出可操作指引（这是打包问题，不是运行环境问题）
                // 缺哪个原生库是**构建产物的事实**，不是给人读的句子：库名（含"无执行位"这个
                // 形态差异）原样列出即可，列表分隔符走资源（中文用顿号、英文用逗号），
                // 拼句子的事交给 dsh_bootstrap_missing_artifacts 一条文案整体负责。
                val sep = ui.getString(R.string.dsh_list_separator)
                val libs = buildList {
                    if (!prootBin.isFile) add("libproot.so")
                    else if (!prootBin.canExecute()) {
                        add(ui.getString(R.string.dsh_bootstrap_artifact_no_exec, "libproot.so"))
                    }
                    if (!prootLoader.isFile) add("libproot-loader.so")
                }.joinToString(sep)
                fail(emit, ui.getString(R.string.dsh_bootstrap_missing_artifacts, libs))
                return
            }
            emit(Progress.Stage(ui.getString(R.string.dsh_bootstrap_proot_ready), 0.1))

            // 3) rootfs（tar.xz，最耗时）
            // ★ forceExtract（「重新开始」用，BL-069）：isLatest 在 Android 上恒 true（K20）且
            //   rootfsLooksUsable 只查布局 —— "布局完好但内容坏"的底座（如 /opt 被清）两个判据
            //   都不命中，重解压被永久跳过。强制参数给这条恢复路径兜底。
            if (forceExtract ||
                !RuntimeUtils.isLatest(DshPaths.ROOTFS_DIR, "/assets/$ASSET_ROOT/rootfs") ||
                !DshPaths.rootfsLooksUsable()
            ) {
                // 解压前才做空间检查，按"首装 / 升级分别需要多少可用空间"算
                // （口径见 [requiredFreeBytes] —— 升级分支不再按两份 rootfs 的可用空间要求）。
                // ★ BL-072（R15）：评估 free **之前**先把上次中断遗留的 `rootfs.tmp` 清掉 ——
                //   它是可回收空间，不清就把它算进"已占用"，中断遗留越多越被误拦
                //   （"明明删 .tmp 就够"的假失败）。原清理在 extractRootfs 内部（更晚），
                //   现在提前到此；extractRootfs 里那处保留（幂等，且防其它调用路径）。
                //   注：`.old` 不跨启动残留（解压成功路径末尾即删），优先级低，不动。
                // ★ RE-09：这一步的**唯一目的**就是"把可回收空间还给下面的空间检查"，
                //   所以"没删掉"必须留痕 —— 否则用户看到的仍是"空间不足，需要 X，现有 Y"，
                //   而真实原因是 "rootfs.tmp 没删掉"（界面没有对应按钮，日志里也没有线索）。
                //   三种结果分别记录见 [clearStaleRootfsTmp]（不存在不记 / 删干净不记 /
                //   抛异常与"仍然存在"记 ERROR，并带上绝对路径 + 仍占用多少）。
                clearStaleRootfsTmp(File("${DshPaths.ROOTFS_DIR}.tmp"))
                // ★ RE-07：replacing 的语义是「盘上**存在**旧 rootfs」，不是「旧 rootfs 看起来
                //   可用」。用 rootfsLooksUsable() 当代理会让"存在但损坏"的现场（最需要重解压的
                //   那一次）被判成首装，门槛反而抬到 1560MB —— 1.1GB 的真机当场死锁。判据见
                //   [isReplacingExistingRootfs]（存在且非空；不能是 exists()，因为 loadPaths 已
                //   mkdirs 出 ROOTFS_DIR，首装时它是个空目录）。
                val replacing = isReplacingExistingRootfs(File(DshPaths.ROOTFS_DIR))
                val need = requiredFreeBytes(replacing)
                val free = DshPaths.freeSpaceBytes()
                // 放行也要留诊断（对齐 BL-133）：真机上"这次为什么按 960MB 算"是排障唯一能对上的
                // 信息 —— replacing 这个布尔由 dir 内容决定，日志里不印出来就无法从外部复现结论。
                DshLogBus.append(
                    "[bootstrap] space check replacing=$replacing need=${need / 1024 / 1024}MB " +
                        "free=${free / 1024 / 1024}MB"
                )
                if (free in 0 until need) {
                    // 首装与升级**各一条**文案，而不是"共用一条 + 补一段括号说明"：
                    // 升级时那句"新旧两份会同时存在"是解释**为什么**要这么多空间，英文重写后
                    // 放进一条 %3$s 尾注里怎么排都不顺；分成两条让两边都能把话说明白，
                    // 也顺手避开了"缺了这句解释的译文看起来像凭空要双倍空间"。
                    // 两条都登记进 DshResourceFormatTest.callSites（两个参数都是 formatSize 的文本）。
                    fail(
                        emit,
                        ui.getString(
                            if (replacing) R.string.dsh_bootstrap_no_space_replace
                            else R.string.dsh_bootstrap_no_space_extract,
                            DshPaths.formatSize(need),
                            DshPaths.formatSize(free)
                        )
                    )
                    return
                }
                emit(Progress.Stage(ui.getString(R.string.dsh_bootstrap_extract_rootfs), 0.2))
                // 决策 5：解压 rootfs 是数分钟 CPU 密集活，灭屏 Doze 会挂起它。整段持 PARTIAL_WAKE_LOCK。
                // install() 是阻塞函数（调用方在 DshAppScope 的 IO 线程上跑），而帮助函数是 suspend 签名：
                // 用 runBlocking 就地桥接。block 内是纯同步解压、无挂起点，等价于原来的直接调用；
                // 占用的是本就已被 install() 同步阻塞的那个线程，不引入额外阻塞面。
                kotlinx.coroutines.runBlocking {
                    withRuntimeBusyWakeLock(context, EXTRACT_WAKE_LOCK_TIMEOUT_MS) {
                        extractRootfs(context, emit)
                    }
                }
            }

            // 4) 自检：能不能真跑
            emit(Progress.Stage(ui.getString(R.string.dsh_bootstrap_verify_check), 0.98))
            val report = verifySync(context)
            if (!report.ok) {
                fail(emit, ui.getString(R.string.dsh_bootstrap_verify_failed_prefix, report.detail))
                return
            }
            emit(Progress.Done)
            DshLogBus.append("[bootstrap] 运行时底座就绪")
        } catch (e: Exception) {
            fail(emit, e.message ?: e.toString())
        } finally {
            _busy.value = false
            // ★ r31-s02-conc-06（LOW）：**清归属者必须在放互斥之前**。旧顺序是
            //   `busyGuard.set(false)` → `busyOwner.set(null)`，两句之间另一线程可以在 `:393`
            //   CAS 成功、在 `:410` 写入自己的 owner，随后被**上一个任务**（本线程）清成 null：
            //   - `:395` 的 `cur == owner` 幂等判据失效 → 同入口重复点击不再是"重放最新进度"，
            //     而是 `Failed(dsh_bootstrap_busy)`；
            //   - `currentOwner()` 在长达数分钟的解压全程返回 null（排障时唯一能对上日志的标识没了）。
            //   持锁期间 owner 必然是本次任务写的，所以"先清再放"没有清到别人的窗口。
            //   仍用 compareAndSet(本次 owner, null)：万一将来有人改了所有权协议，这里也不会
            //   误清一个更新的任务 —— 清不掉就留着，它本来就是对的。
            busyOwner.compareAndSet(owner, null)
            busyGuard.set(false)
        }
    }

    /**
     * 底座准备失败：写日志 + 发进度事件 + **上报一条终态任务**。
     *
     * ★ 为什么失败也必须 [DshTasks.report]（而不是只发 `Progress.Failed`）：
     *   `Progress.Failed` 是"这一帧的进度状态"，而 [install] 的 `finally { _busy.value = false }`
     *   紧接着就把 `_busy` 置回 false —— [DshTasks] 那句 `if (busy) add(bootstrapTask(progress))`
     *   于是几乎在同一瞬间不再成立。结果：失败信息只在"progress 已更新、busy 还没置 false"那个
     *   竞态窗口里存在过一帧（状态流还是**合帧**的，同一轮里的两次写入只会通知一次），
     *   用户通常根本看不到，只知道"点了准备运行环境，转一圈，什么都没发生"。
     *
     *   `busy` 的语义不能改（界面拿它做门禁：解压中要禁按钮，置 false 太晚会让用户并发触发两次解压），
     *   所以这里不碰它，而是把**失败这件事**变成一条**事件**上报：终态任务是 push 进来的，
     *   不受 `busy` 的影响，会稳定留在任务区（[DshTasks.finished]）里，
     *   显示成"运行环境准备失败：xxx"。这也是"失败态该由事件承载、而不是靠状态残留"的直接体现。
     */
    private fun fail(emit: (Progress) -> Unit, reason: String) {
        DshLogBus.append("[bootstrap] 失败：$reason")
        emit(Progress.Failed(reason))
        // instanceId 留 null：底座是**所有实例共享**的，不属于任何一个实例（与 bootstrapTask 同口径）
        DshTasks.report(
            DshTask(
                id = "bootstrap",
                kind = DshTask.Kind.BOOTSTRAP,
                title = "",
                stage = reason,
                action = DshTask.Action.NONE,
                state = DshTask.State.FAILED,
                error = reason
            )
        )
    }

    /**
     * 运行时自检：在 proot 里跑最小命令，确认 proot + rootfs + bind 都正常。
     * 这是"装机后第一次真正执行 proot"的地方，能提前把 W^X/proot 缺失/rootfs 布局错误暴露出来。
     */
    suspend fun verify(context: Context): VerifyReport = verifySync(context)

    private fun verifySync(context: Context): VerifyReport {
        val ui = DshUiText.contextOrNull() ?: context
        val pre = ProotCommand.preflight(context, DshPaths.ROOTFS_DIR)
        // 预检失败时 reason 必非空（[ProotCommand.Preflight] 的约定），这里的兜底串只是
        // "万一"——真到了那一步说明 ProotCommand 自己也出问题了，所以它不配文案，用一句
        // 不带语言的机器可读串，免得把一条**本该永不出现**的兜底也塞进三套翻译里。
        if (!pre.ok) return VerifyReport(false, pre.reason ?: "preflight failed")

        // 自检脚本：随底座一起解压到 scripts 目录的**真探针**（assets/dsh/scripts/probe.sh）。
        //
        // ★ 缺失时**必须判失败**，绝不许现写一个假探针顶上 —— 历史实现就是那么写的
        //   （`writeText("#!/bin/sh\necho dsh-probe-ok\n")` + `setExecutable`），那是个
        //   **自毁式兜底**：下面判"通过"的条件正是"输出里出现 dsh-probe-ok"，而假探针唯一
        //   的输出就是这一行。于是"脚本没解压出来"（安装包不完整 / 解压只走了一半）这个
        //   场景下，**这一支恒真**。口径说小一点：不是"自检整体恒真" —— 探针在、而 node /
        //   npm / dlopen 那些检查失败时自检照样红（assets/dsh/scripts/probe.sh 只在
        //   `rc == 0` 时打印 dsh-probe-ok，否则打印 FAIL 行并以非 0 退出）。
        //
        //   真探针（FCL/src/main/assets/dsh/scripts/probe.sh）做的是 proot + rootfs 布局 +
        //   node / bash / child_process / npm / 预装 dsh / 原生模块 dlopen 八项 critical 检查
        //   （12 个 reportCritical 调用点），外加 sandbox.bwrap / sandbox.landlock 两条非
        //   critical 项（走 report()，不进 rc 与 dsh-probe-ok 语义）；假探针
        //   一项都不做。现写它等于把"装机后第一次真正执行 proot"这个**唯一**能提前暴露
        //   rootfs 布局错误的手段废掉，属于本项目反复踩过的"假绿"（自检绿了、功能坏了）。
        //   宁可让用户看到一条失败、在应用内把脚本重新解出来，也不能假装通过。
        //
        //   恢复路径（★ R50）：[install] 的 scripts 重解压判据现在也查本文件，所以准备页的
        //   「重试」就能自愈（它走 install()，解压是整目录重写）；「重新开始」是更重的那条路
        //   （删 version + forceExtract），不是唯一出路。
        //
        //   文案走资源（三语齐全）而不是机器可读串：这是**用户可操作**的失败（点一下「重新开始」/
        //   「重试」即可），与上面 preflight 那条"本该永不出现"的兜底不是一类，得说人话。路径一并
        //   给出，真机截图/日志里才能对上到底缺哪个文件。
        //
        //   为什么不干脆删掉了事、让下面的 run() 自己失败：`ProotProcessExecutor.run` 内部确实
        //   还会再跑一次带 script 的 preflight 并因缺脚本返回 -1（`dsh_preflight_missing_script`），
        //   但那条路会被包装成"proot 执行失败（退出码 -1）"——把"安装包不完整"说成了"proot 坏了"，
        //   用户会在错误的方向上折腾。这里先判、并按"缺文件"给话，代价是一次 isFile。
        //
        //   判据只查 `isFile`、**不查执行位**（与同文件 `prootBinReady()` 的 `isFile && canExecute()`
        //   不同）：探针是交给 rootfs 里的 `/bin/sh` 解释执行的
        //   （见 `ProotCommand.build` 的 `add("/bin/sh"); add(script)`），宿主侧不需要它 executable。
        //   多查执行位会把一个本来能跑的自检判成失败。
        val probe = File(DshPaths.SCRIPTS_DIR, "probe.sh")
        if (!probe.isFile) {
            return VerifyReport(
                false,
                ui.getString(R.string.dsh_bootstrap_verify_probe_missing, probe.path)
            )
        }
        return try {
            val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val code = ProotProcessExecutor(context).run(
                script = "${ProotCommand.GUEST_ROOT}/scripts/probe.sh",
                argvEnv = emptyMap(),
                secretEnv = emptyMap(),
                timeoutMs = 60_000
            ) { lines += it }
            when {
                code == 0 && lines.any { it.contains("dsh-probe-ok") } ->
                    VerifyReport(
                        true,
                        ui.getString(R.string.dsh_bootstrap_verify_ok),
                        lines.filter { it.startsWith("dsh-probe: sandbox.") }
                    )
                else -> VerifyReport(
                    false,
                    ui.getString(
                        R.string.dsh_bootstrap_verify_proot_failed,
                        code,
                        lines.takeLast(3).joinToString(" / ").take(300)
                    )
                )
            }
        } catch (e: Exception) {
            VerifyReport(false, e.message ?: e.toString())
        }
    }

    /**
     * 长时运行任务（解压/安装）期间持 `PARTIAL_WAKE_LOCK`（决策 5）：这类任务是数分钟到数十分钟的
     * CPU/网络密集活，灭屏进入 Doze 会把它挂起或掐断。开始前 acquire，任务结束（正常或异常）即 release。
     *
     * [timeoutMs] 是系统级兜底上限（`WakeLock.acquire(timeoutMs)`），只防"忘记释放"，**不代表任务时长**：
     * 即便 release 漏调用，系统也会自动放锁，绝不会无限持有。各调用侧的时长依据：
     * - **解压侧**传 [EXTRACT_WAKE_LOCK_TIMEOUT_MS]（20 分钟）：实测出自 bebug 真机日志 ——
     *   `20:53:31 [bootstrap] wake lock held for rootfs extraction`（旧版日志原文）→
     *   `20:56:41 [bootstrap] 运行时底座就绪`（约 3 分钟），20 分钟足够覆盖且留足余量；
     * - **安装链**会传 [INSTALL_WAKE_LOCK_TIMEOUT_MS]（40 分钟）：npm 安装由 [DshInstaller.INSTALL_TIMEOUT_MS]
     *   （30 分钟）看门狗兜底，bebug「装 29 分钟失败」疑似锁屏 Doze 掐网络所致（BL-051，登记为推断），
     *   40 分钟 = 30 分钟看门狗 + 10 分钟余量，保证锁一定活到看门狗收口之后。
     *
     * WAKE_LOCK 权限已在 AndroidManifest 声明（本任务不改 manifest）。拿不到 PowerManager（或
     * acquire 抛异常）时降级为直接执行 block —— 保活是优化项，绝不能成为新的崩溃点，故全程
     * runCatching 兜住。
     */
    suspend fun <T> withRuntimeBusyWakeLock(context: Context, timeoutMs: Long, block: suspend () -> T): T {
        val wl = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
                setReferenceCounted(false)
                // ★ 必须用单参 acquire(timeout)：双参 acquire(String, long) 是 @hide 系统 API，
                //   对着 public SDK（android-35 android.jar，已 javap 核实只有 acquire/acquire(long)）
                //   编译不过。tag 已在 newWakeLock 时传给系统。
                acquire(timeoutMs)
            }
        }.getOrNull()
        if (wl != null) {
            // 解压与安装共用此函数，日志带上 timeout 值以便区分调用侧（20min=解压 / 40min=安装）
            DshLogBus.append("[bootstrap] wake lock held for long-running task (timeoutMs=$timeoutMs)")
        } else {
            DshLogBus.append("[bootstrap] no wake lock (PowerManager unavailable); task continues")
        }
        try {
            return block()
        } finally {
            runCatching { wl?.let { if (it.isHeld) it.release() } }
        }
    }

    /**
     * 解压 rootfs.tar.xz 到临时目录，校验布局后原子替换。
     *
     * ## R35 / RE-04：为什么现在接住 `ExtractReport`
     *
     * `RuntimeUtils.uncompressTarXZ` 从 round31 起就**返回**一轮的子项失败汇总
     * （[RuntimeUtils.ExtractReport]），但本方法（它唯一的生产调用点）一直丢弃返回值 ——
     * 于是"符号链接没建出来 / 可执行位没还原 / 硬链接既建不成也复制不成"这类子项失败
     * 只要 `bin/sh`、`usr/bin/env`、`bin/busybox` 三个路径之一存在，就会被下面的布局门判成
     * "解压成功"；随后 `:720` 还会把**可用的旧备份删掉**，回滚路径永久消失。
     *
     * 修法：**新增**一条"这一轮解压是否完整"的门（[extractVerdict]），与布局门并列，
     * **不改布局门**（[looksUsable] 有第三个调用点在 [hoistSingleTopLevelDir]，改它会波及
     * hoist 的判定语义）。新门放在**写 version、动 destDir/.old 之前** —— fail-fast：
     * 部分失败时旧 rootfs 连挪都不挪，回滚路径根本不消耗。
     */
    private fun extractRootfs(context: Context, onProgress: (Progress) -> Unit) {
        val destDir = File(DshPaths.ROOTFS_DIR)
        val tmpDir = File("${DshPaths.ROOTFS_DIR}.tmp")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        // R35 / RE-04：返回值必须判。`mkdirs()` 在"目录已存在"时也返回 false（上面的
        // deleteRecursively 可能没删干净），所以只有在**目录确实不在**时才把它当失败。
        // 不判的后果：在一个不存在/不可写的目录里解压，第一个子项抛 FileNotFoundException，
        // 用户看到的是一句和 rootfs 毫无关系的路径错误。
        if (!tmpDir.mkdirs() && !tmpDir.isDirectory) {
            throw IllegalStateException(
                (DshUiText.contextOrNull() ?: context).getString(
                    R.string.dsh_bootstrap_data_dir_failed, tmpDir.absolutePath
                )
            )
        }

        // ★ R35 / RE-04：**必须接住返回值**（原来这里是裸调用，返回值直接丢弃）。
        val report = context.assets.open("$ASSET_ROOT/rootfs/rootfs.tar.xz").use { input ->
            RuntimeUtils.uncompressTarXZ(input, tmpDir, listener(onProgress))
        }

        // 布局校验 / 自动上提单层顶层目录
        // ★ R38 / RE-05：**返回值必须判**。hoist 搬不动子项时，tmp 里是"上提了一半"的树 ——
        //   内层目录还留着没搬走的条目，而 `looksUsable(tmpDir)` 只要 `bin/sh` 恰好是搬成功的
        //   那几个之一就会判 true ⇒ 残缺树被放行进替换环节（这正是本缺陷的"新树不完整却当成功"
        //   那半）。所以有失败就 fail-fast：**不碰 dest、不删 tmp**（tmp 里既有已搬成功的条目
        //   也有没搬的，删掉等于丢新内容；下一轮开头 `:1035` 会清）。
        val hoistFailure = hoistSingleTopLevelDir(tmpDir)
        if (hoistFailure != null) {
            DshLogBus.append("[bootstrap] rootfs 包内多层目录上提失败：$hoistFailure")
            throw IllegalStateException(
                (DshUiText.contextOrNull() ?: context).getString(
                    R.string.dsh_state_failed, hoistFailure
                )
            )
        }

        // ★ R35 / RE-04 的第一道门（新增）：这一轮解压有没有把每一条子项都落实。
        //   判据是 `report.hasFailures()`，**不是** `describe() == "all entries applied"`，
        //   也**不**把 `getDegradedHardLinks()` 算进失败 —— 硬链接退化为复制是内容正确的
        //   降级路径，算成失败会在不支持硬链接的文件系统上把正常装机打成假失败。
        val verdict = extractVerdict(report.hasFailures(), looksUsable(tmpDir))
        if (verdict == ExtractVerdict.PARTIAL_FAILURES) {
            tmpDir.deleteRecursively()
            // 归因走日志（英文技术细节，含条目名与异常），用户可见文案用本地化的
            // "失败：%1$s" 外壳 + describe() 的摘要 —— describe() 里带着"哪一条没解开"。
            // 顺序说明：这里**故意**不写 version、不碰 destDir、不碰 .old。
            // 旧的 rootfs 一个字节都没动 ⇒ 下次 install 仍会被判为未就绪并重试（不会陷入
            // "version 已最新 ⇒ 永不重解压"的死角）；同时用户手上仍是那个能用的旧底座。
            DshLogBus.append("[bootstrap] rootfs extraction incomplete, discarding this round: ${report.describe()}")
            throw IllegalStateException(
                (DshUiText.contextOrNull() ?: context).getString(
                    R.string.dsh_state_failed, report.describe()
                )
            )
        }

        if (verdict == ExtractVerdict.LAYOUT_BAD) {
            tmpDir.deleteRecursively()
            // 异常消息的去向是 catch → fail() → 准备页/首页任务区（用户可见），所以必须能本地化。
            // 这是首启最容易撞上的一条：rootfs.tar.xz 一旦多套了一层目录，用户看到的就是它。
            throw IllegalStateException(
                (DshUiText.contextOrNull() ?: context).getString(R.string.dsh_bootstrap_rootfs_layout_bad)
            )
        }

        // 写 version（与 assets 内 version 对齐，供下次 isLatest 比对）
        val version = context.assets.open("$ASSET_ROOT/rootfs/version")
            .bufferedReader().use { it.readText().trim() }
        File(tmpDir, "version").writeText(version)

        // 原子替换（★ R38 / RE-05 重写）：旧实现把 `.old` 预清理、`dest→.old`、`tmp→dest`、
        // 删备份四步全写成裸调用 + 一条"rename 失败就逐个搬子项"的 fallback，于是：
        //   · `:801` `.old` 删不干净 → `:803` dest→.old 撞 ENOTEMPTY → `:806` 删 dest 后
        //     "猜着搬"，`bin/sh` 之外的新内容一半在 dest、一半随 `:812` 的 deleteRecursively 消失；
        //   · `dest` 变成「一部分新 + 一部分旧」的混合体，而紧接的删备份判据只要 `bin/sh` 还在
        //     就判 true ⇒ **可用的旧备份被删**，回滚路径永久消失。
        // 现在整段替换的唯一入口是 [swapRootfsDirs]（每步强制步 + 每步判返回值 + 失败必回滚），
        // 本方法只负责**处置它的结论**，不再自己搬目录。
        //
        // ★ 严重性口径（r35 之后）：这不是常态，而是**故障触发**。r35 的 `hasFailures()` 门在
        //   上面就已经把「解压部分失败 → 混合体」变成不可达（非 CLEAN 都在动 dest 之前删 tmp 后
        //   抛了）。仍然可达的只剩「解压完整 + 同文件系统 rename 失败」这条 fs 故障链。
        val backupDir = File("${DshPaths.ROOTFS_DIR}.old")
        when (val swap = swapRootfsDirs(tmpDir, destDir, backupDir, this::looksUsable)) {
            is SwapResult.Replaced -> {
                DshLogBus.append("[bootstrap] rootfs 原子替换完成")
            }

            is SwapResult.ReplacedBackupKept -> {
                // ★ R35 / RE-04 的第二道门（判据一个字没改）：删备份的条件是"新树解压完整 ∧
                //   布局可用"。这里用**同一个** [shouldDropBackup] 分辨 [swapRootfsDirs] 留下的
                //   两种"备份还在"：
                //   · 判据为真 ⇒ 新树可用、只是 `.old` 没删掉（不致命）→ 再试一次删除；
                //   · 判据为假 ⇒ 新树布局不可用 → 必须回滚到备份，别让用户连旧底座都没了。
                if (shouldDropBackup(extractComplete = verdict == ExtractVerdict.CLEAN, newTreeUsable = looksUsable(destDir))) {
                    DshLogBus.append("[bootstrap] .old 未删净，重试删除")
                    backupDir.deleteRecursively()
                } else {
                    // 新内容不可用 → 回滚旧的。同样判返回值（R38 / RE-05：原来这两行都是裸调用，
                    // `destDir.deleteRecursively()` 可能只删了一半，rename 失败也没人知道）。
                    DshLogBus.append("[bootstrap] 新 rootfs 不可用，回滚到备份")
                    destDir.deleteRecursively()
                    if (!backupDir.renameTo(destDir)) {
                        DshLogBus.append(
                            "[bootstrap] 回滚失败：旧 rootfs 仍在 ${backupDir.absolutePath}"
                        )
                        throw IllegalStateException(
                            (DshUiText.contextOrNull() ?: context).getString(
                                R.string.dsh_state_failed,
                                "cannot restore the previous rootfs; it is still at " +
                                    backupDir.absolutePath
                            )
                        )
                    }
                }
            }

            is SwapResult.Failed -> {
                // 失败必须响亮（R38 / RE-05 的 I-4）：只写一行日志然后落到 Progress.Done，用户看到的
                // 就是"准备成功"——那正是本缺陷的症状之一。detail 是英文技术细节（含绝对路径），
                // 走日志总线；用户可见文案套现有的 "失败：%1$s" 外壳，本包不新增文案资源。
                DshLogBus.append("[bootstrap] rootfs 替换失败（${swap.step}）：${swap.detail}")
                throw IllegalStateException(
                    (DshUiText.contextOrNull() ?: context).getString(
                        R.string.dsh_state_failed, "${swap.step}: ${swap.detail}"
                    )
                )
            }
        }
        DshPaths.loadPaths(context) // 重建目录（rootfs 被换过）
    }

    /**
     * tar.xz 里若只有一个顶层目录，把其内容上提一层（rootfs 必须是"根"的形态）。
     *
     * ★ R38 / RE-05：原来这里也是"逐个 `renameTo` 不判返回值 + 无条件 `only.delete()`"——
     * 搬失败的那几个子项会随内层目录一起被删掉，`tmp` 变成"上提了一半"的树，而随后的
     * `looksUsable(tmpDir)` 又可能因为 `bin/sh` 恰好搬成功而侥幸通过，把残缺树放行到替换环节。
     *
     * 现在把"搬内层条目"抽成 [hoistEntriesInto]（顶层函数，可测）：**一个都不许失败**；
     * 有失败就**不删内层目录**、返回失败详情，由调用方抛错（`tmp` 原样留着 —— 里面既有已搬
     * 成功的条目也有没搬的，删掉等于丢新内容；下一轮开头会清）。
     *
     * 与 [swapRootfsDirs] 的语义差别（所以没有复用它）：这里搬的是**同一棵树内部**的父子条目，
     * 不涉及"旧树/新树"的备份与回滚，失败时也没有可回滚的目标 —— 硬套那个函数只会给它塞进
     * 一个它不需要的语义（以及一个它用不上的 `CLEAN_OLD` 步）。
     *
     * @return null = 无需上提或上提成功；非 null = 英文失败详情（调用方负责本地化外壳）
     */
    private fun hoistSingleTopLevelDir(dir: File): String? {
        val entries = dir.listFiles() ?: return null
        val visible = entries.filter { it.name != "version" }
        if (visible.size != 1) return null
        val only = visible[0]
        if (!only.isDirectory) return null
        if (!looksUsable(only)) return null
        DshLogBus.append("[bootstrap] rootfs 包内多了一层目录 ${only.name}，已自动上提")
        return hoistEntriesInto(dir, only)
    }

    private fun looksUsable(dir: File): Boolean =
        File(dir, "bin/sh").exists() || File(dir, "usr/bin/env").exists() ||
            File(dir, "bin/busybox").exists()

    /** 给 scripts 目录下的 .sh 加执行位 */
    private fun markExecutableShellScripts(dir: File) {
        dir.listFiles()?.forEach { if (it.isFile && it.name.endsWith(".sh")) it.setExecutable(true, false) }
    }

    /**
     * 解压进度回调 → [Progress.Detail] +（BL-170）按节流旁路写日志总线。
     *
     * ★ 节流（配合 RuntimeUtils 去掉的"每文件 sleep 25ms"）：解压 rootfs 时每个文件都会回调一次
     * （几万次），如果原样往下传，UI 线程会被几万个 `runOnUiThread { dialog.setMessage(...) }`
     * 淹没。这里把回调压到约 5 次/秒：解压全速跑，界面仍然每 200ms 刷新一次。
     *
     * ★ BL-170（R21）：解包的逐文件明细原来**只**走 [_progress] 这条独立的进度流，一行都不进
     *   [DshLogBus]。而部署页（R20/fix7）的实时日志面板订阅的是总线的全局流 —— 于是在最长的
     *   rootfs 解压那三分钟里，面板恰好只剩 `[app]` + `[bootstrap]` 两行不动，看起来像死机
     *   （E2/E3/E4/E5 四源同判；PLAN 原来猜的"订阅错流"已被反证）。
     *   现在同一个回调里旁路写一行 `[extract] <相对路径>`，间隔见 [EXTRACT_BUS_LINE_INTERVAL_MS]。
     *   **量级自查**：3~4 分钟 × 0.5 行/秒 ≈ 120 行，总线环形上限 2000 行装得下，不会把头部
     *   两行冲掉（面板本来就贴底滚动，头两行少看见也无妨）。
     *   rootfs（tar.xz → [RuntimeUtils.uncompressTarXZ]）与 assets 脚本（→ [RuntimeUtils.install]
     *   → copyAssets）**共用这个 listener**，两个阶段一并覆盖（E3-C15 提的同型问题即此）。
     *
     * ★ 线程：回调由解压线程发出（调用方在 IO 线程上同步跑 install），而 [DshLogBus.append]
     *   的契约就是"任意线程可调"（内部串行化 + ~200ms 合并 flush），所以这里直接调，不再切线程。
     *
     * ★ fix8 / BL-170 配套（W1B 上报、主代理裁决）：路径行走 [DshLogBus.appendProgress] 而非
     *   [DshLogBus.append]。原因：rootfs 里有 464/35101（1.3%）条文件路径**本身**含
     *   error/failed/exception 字样（`libgpg-error.so.0`、`npm/lib/utils/audit-error.js` 这类
     *   包名），[DshLogBus.classifyLevel] 按整行文本跑正则会把它们判成 ERROR 刷红字 —— 那是
     *   假错误，排障现场里假错误的代价比没有错误更高。"正在解哪个文件"是进度事件、本无语义
     *   级别可言，appendProgress 正是为这类行开的窄口（脱敏与时间戳照旧，只跳过判级）。
     */
    private fun listener(onProgress: (Progress) -> Unit) =
        object : RuntimeUtils.InstallListener {
            private var lastEmitAt = 0L
            private var lastBusEmitAt = 0L

            override fun onUpdate(detail: String) {
                val now = System.currentTimeMillis()
                // 总线走自己的（更慢的）节奏：它要的是"一直在动"的观感，不是逐文件流水账
                if (shouldEmitExtractLine(lastBusEmitAt, now, EXTRACT_BUS_LINE_INTERVAL_MS)) {
                    lastBusEmitAt = now
                    // tar 是 `tar … .` 打的，条目名带 `./` 前缀：去掉它，行更短也更好和磁盘路径对照
                    DshLogBus.appendProgress("${EXTRACT_BUS_LINE_PREFIX} ${detail.removePrefix("./")}")
                }
                if (!shouldEmitExtractLine(lastEmitAt, now, DETAIL_THROTTLE_MS)) return
                lastEmitAt = now
                onProgress(Progress.Detail(detail))
            }

            override fun onStage(resId: Int) { /* dsh 用文本 Stage，忽略 resId */ }
        }

    /** 解压进度明细的最小刷新间隔（毫秒） */
    private const val DETAIL_THROTTLE_MS = 200L

    /**
     * BL-170：解包活动行写日志总线的最小间隔（毫秒）—— 2 秒一行。
     *
     * 取 2 秒而不是 [DETAIL_THROTTLE_MS] 的理由：面板要的是"还在动"的证据，不是逐文件流水账；
     * 200ms × 34000 文件会把 2000 行的环形缓冲整轮刷成解压清单，把真正要看的安装/启动行挤掉。
     */
    const val EXTRACT_BUS_LINE_INTERVAL_MS = 2_000L

    /** BL-170：解包活动行的前缀（与 `[bootstrap]`/`[app]` 同轨 —— 底座是 App 级，不带实例归属） */
    const val EXTRACT_BUS_LINE_PREFIX = "[extract]"

    /**
     * BL-170：解包活动行要不要落一行进日志总线（[listener] 的判据内核，纯函数）。
     *
     * ★ 抽出来放对象里（与 [requiredFreeBytes] 同一惯例）是为了能在 JVM 单测里直接钉住：
     *   整条解压链要 assets、要 tar.xz、要真文件系统，测试里构造不出来，而"什么时候写一行"恰恰是
     *   这轮唯一的可判定核心（写太密 = 把总线当流水账冲掉别的行，写太疏 = 面板又看起来像死的）。
     *   见 `R21FixBTest`。
     *
     * @param lastEmitMs 上一行的时间戳（毫秒）；`<= 0` = 这一轮还没写过（必写首行）
     * @param nowMs      本行的时间戳（毫秒）
     * @param intervalMs 最小间隔（毫秒）；`<= 0` = 不节流（每行都写）
     * @return true = 该写一行（调用方随即把 [lastEmitMs] 更新为 [nowMs]）
     *
     * ★ `nowMs < lastEmitMs`（系统时钟被校正回跳）判**放行**而不是拦住：回跳后差值恒为负，
     *   拦住就等于"整轮不再写一行"；放行则顺便把时间戳重新对齐到当前时钟。
     */
    @JvmStatic
    fun shouldEmitExtractLine(
        lastEmitMs: Long,
        nowMs: Long,
        intervalMs: Long = EXTRACT_BUS_LINE_INTERVAL_MS
    ): Boolean = lastEmitMs <= 0L || nowMs < lastEmitMs || nowMs - lastEmitMs >= intervalMs

    /** 任务保活用的 WakeLock 标签（决策 5）：解压与安装共用，tag 只做日志/排障标识 */
    private const val WAKELOCK_TAG = "dsh:bootstrap-extract"

    /**
     * 解压 rootfs 的 WakeLock 兜底超时：20 分钟（保持原 `WAKELOCK_TIMEOUT_MS` 值，不降不改）。
     * 实测依据出自 bebug：解压全程约 3 分钟（`20:53:31` 持锁 → `20:56:41` 底座就绪），20 分钟是
     * "忘记释放"的兜底上限而非任务时长。public：供安装链与测试/文档引用同一口径。
     */
    const val EXTRACT_WAKE_LOCK_TIMEOUT_MS = 20 * 60_000L

    /**
     * npm 安装期的 WakeLock 兜底超时：40 分钟 = [DshInstaller.INSTALL_TIMEOUT_MS]（30 分钟看门狗）
     * + 10 分钟余量。约定由安装链在调用 [withRuntimeBusyWakeLock] 时传入（本文件只定义常量）。
     */
    const val INSTALL_WAKE_LOCK_TIMEOUT_MS = 40 * 60_000L
}

/**
 * 两个脚本版本号是否等价（BL-214，fix10）。
 *
 * 口径与 `RuntimeUtils.isLatest` 的历史兼容行为一致：字符串相等，或两边都是纯数字时数值相等
 * （`"007"` 与 `"7"` 视为同版本 —— 解压写盘的是 assets 原文，理论上不会出现前导零，
 * 但历史版本文件曾手改过，宽松比较能少一次无谓重解压）。
 *
 * 写成**顶层函数**而不是放进 [DshBootstrap]：单测 harness 的 classpath 没有 androidx，
 * 经 object 访问会拉起父类链（同 `trimDeltaFor` / `isRowBusy` 的既有理由）。
 */
fun scriptsVersionSame(installed: String, asset: String): Boolean {
    if (installed == asset) return true
    return try {
        java.lang.Long.parseLong(installed) == java.lang.Long.parseLong(asset)
    } catch (e: NumberFormatException) {
        false
    }
}
