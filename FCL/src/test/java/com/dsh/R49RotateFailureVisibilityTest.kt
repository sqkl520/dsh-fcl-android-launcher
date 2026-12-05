package com.dsh

import com.dsh.core.DshLogBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * R49 验收（R2-RELIABILITY §3a）：**轮转失败被同一调用栈里的"写成功"立刻清掉**。
 *
 * ## 缺陷本体
 *
 * `appendToFile` 的结构是：
 * ```
 * val failure = runCatching {
 *     synchronized(fileIoLock) {
 *         f.appendText(...)
 *         rotateIfTooBig(f)        // ← 它自己吞异常，内部 noteFileWriteError 置位
 *     }
 * }.exceptionOrNull()          // ← rotate 失败时这里仍是 null
 * if (failure == null) {
 *     clearFileWriteErrorIfPath(...)   // ← 把刚置的失败清掉了
 * }
 * ```
 * 实测发射序列是 `SET → NULL`：横幅**永远不会出现**。
 *
 * 而"日志文件超过 1 MiB + 轮转失败"恰恰是**最需要横幅**的场景 ——
 * 设备磁盘快满时，读一个 1 MiB 文件 OOM/失败的概率最高，而那正是"日志正在丢"的时刻。
 * （轮转的失败出口有两条：读全文、写回尾部；后者在本机可稳定复现，见
 * [rotateWriteBackFailureIsRecordedAndVisibleOnBothChannels]。）
 *
 * ## 修复
 *
 * `rotateIfTooBig` 改成返回 Boolean（含"不需要轮转"= true），调用方把它单独拎出来：
 * `if (failure == null && !rotatedButFailed) { 清状态 }`。
 * 并且旋转失败时**不再调** `handleFileWriteFailure` —— 那会重复计数、让重试封顶提前触发。
 */
class R49RotateFailureVisibilityTest {

    /**
     * ★ 核心：轮转失败时，可订阅的失败状态必须**留在那里**，不许被同一次调用清掉。
     *
     * 手法：造一个超过 [DshLogBus.FILE_MAX_BYTES] 的文件，让 `rotateIfTooBig` 真正进入，
     * 然后让它读失败 —— 用"文件存在但是目录"做不到（length() 会是 0），
     * 所以改用**削可读位**：`setReadable(false)` 在 Linux 上通常有效。
     * ⚠️ 但本机（Windows）**实测无效**：`setReadable(false, false)` 返回 false、`canRead` 仍是 true，
     * 所以这条在开发机上被前置条件跳过 —— 即"在本机什么都没验证"。
     * 削可写位（`setWritable(false)`）在本机有效，写回出口的覆盖见下一条用例。
     * 若跑在无法削权的环境（root / Windows 某些配置），这条会**跳过前置**并如实说明 —— 不假装测过。
     */
    @Test
    fun rotateFailureIsNotClearedByTheSameSuccessfulAppend() {
        val dir = Files.createTempDirectory("dsh-r49-rotate").toFile()
        val f = File(dir, "big.log")
        val previous = DshLogBus.attachedFilePathForTest
        try {
            DshLogBus.detachFileForTest()
            DshLogBus.resetFileWriteErrorForTest()

            // 造一个超限文件：全 'a'，这样按字节裁也不会切坏 UTF-8
            // 1 MiB 是 DshLogBus.FILE_MAX_BYTES 的值（private，这里按字面量写并注明来源）
            val big = ByteArray((1L * 1024 * 1024 + 1024).toInt()) { (97).toByte() }
            f.writeBytes(big)

            // 削权让它读不了。若削不掉（root / 平台不支持），如实跳过。
            // ★ 原来这里是 `println(...) ; return` —— 那条 return 会被 MiniRunner 记成 **PASS**：
            //   一条断言都没跑，日志里却和真跑过的用例长得一样。这条用例在 Windows 上恒走这条分支
            //   （实测 `setReadable(false,false)` 返回 false、canRead 仍是 true），于是"轮转读失败
            //   会置位"这件事在开发机上**长期零覆盖，而基线显示它是绿的**。
            //   改成 Assume 后由 MiniRunner 单独记 SKIP，跳过和通过不再混为一谈。
            val madeUnreadable = f.setReadable(false, false) && !f.canRead()
            Assume.assumeTrue(
                "本环境无法把文件削成不可读 (canRead=${f.canRead()})，无法构造轮转读失败",
                madeUnreadable
            )

            DshLogBus.attachFile(f)
            DshLogBus.append("r49-rotate-probe-${System.nanoTime()}")
            DshLogBus.flushNow()

            val afterFlush = DshLogBus.logFileWriteFailure.value
            assertNotNull(
                "★ 轮转读失败必须出现在可订阅的流上。若这里是 null，说明" +
                    "「append 成功」把轮转失败清掉了 —— 实测发射序列会是 SET → NULL，" +
                    "横幅永不出现，而「磁盘快满导致日志正在丢」正是最该让用户知道的场景。",
                afterFlush
            )
            assertTrue2(
                "描述里应带 rotate 或路径线索，便于排障。实际：<$afterFlush>",
                afterFlush!!.contains("rotate") || afterFlush.contains("big.log")
            )
        } finally {
            runCatching { f.setReadable(true, false) }
            DshLogBus.detachFileForTest()
            DshLogBus.resetFileWriteErrorForTest()
            runCatching { f.delete() }
            runCatching { dir.deleteRecursively() }
            // 恢复原附着点（别的用例可能依赖）
            if (previous != null) runCatching { DshLogBus.attachFile(File(previous)) }
        }
    }

    /**
     * ★ 核心（写回出口）：轮转**读得出来、但写回不进去**时，失败状态必须被置上。
     *
     * ## 为什么单独有这一条
     *
     * 上一个用例构造的是"轮转**读**失败"（削可读位），而那一步在本机（Windows）根本不成立——
     * `File.setReadable(false, false)` 返回 false、`canRead` 仍是 true，那条用例被前置条件跳过，
     * 于是"轮转失败会置位"这件事在开发机上**一条都没验证**（本类另一条只覆盖普通写成功）。
     *
     * 修复重点：写回出口（修复前是 `return runCatching { f.writeBytes(tail) }.isSuccess`，
     * 失败时既不置字段也不置流）—— 不改回 `noteFileWriteError` 就永远不会有人知道轮转没做成。
     *
     * ## 构造手法（本机实测可行，与"削可读"相反）
     *
     * 用 `setWritable(false, false)` 把文件削成**只读**：Windows 上返回 true、`canRead` 仍为 true
     * （所以 [rotateIfTooBig] 的 `f.readBytes()` 会成功 —— 本机实测 `FileInputStream` 把
     * 1049600 字节完整读了出来），而 `File.writeBytes` 抛
     * `FileNotFoundException: <绝对路径> (拒绝访问。)` —— 正好落在写回出口上。
     * 读得通、写不通，这个不对称就是这条用例赖以为生的支点。
     *
     * ## 判别力（改回 `.isSuccess` 这条会不会红）
     *
     * 会红，且红在第一条断言上：`f.writeBytes` 失败被 `runCatching` 吞掉后
     * [DshLogBus.lastFileWriteError] 停在 null，`assertNotNull` 立刻失败。
     * 只有两条断言**都**读得到值且**相等**时才算过 —— 光置字段不置流（或反过来）也会被抓。
     */
    @Test
    fun rotateWriteBackFailureIsRecordedAndVisibleOnBothChannels() {
        val dir = Files.createTempDirectory("dsh-r49-rotate-write").toFile()
        val f = File(dir, "readonly.log")
        val previous = DshLogBus.attachedFilePathForTest
        try {
            DshLogBus.detachFileForTest()
            DshLogBus.resetFileWriteErrorForTest()

            // 先造超限文件（全 'a'，按字节裁也不会切坏 UTF-8），再削可写位。
            // 顺序很重要：削成只读之后就连写不进去了，文件得先写出来。
            // 1 MiB 是 DshLogBus.FILE_MAX_BYTES 的值（private，这里按字面量写并注明来源）
            val big = ByteArray((1L * 1024 * 1024 + 1024).toInt()) { (97).toByte() }
            f.writeBytes(big)

            // 削可写位。若削不掉（root / 平台不支持 / 文件系统忽略只读属性），如实跳过。
            val madeReadOnly = f.setWritable(false, false) && !f.canWrite()
            Assume.assumeTrue(
                "本环境无法把文件削成只读 (canWrite=${f.canWrite()})，" +
                    "构造不出「读得出、写不回」的轮转写回失败（root 或文件系统忽略只读属性）",
                madeReadOnly
            )
            // 前置：读必须还是通的 —— 否则失败会落到"读全文"出口，这条就不再测写回了。
            Assume.assumeTrue(
                "削权后文件读不出来，失败会落在轮转的读出口而不是写回出口，本用例失去针对性",
                f.canRead() && f.length() > 1L * 1024 * 1024
            )

            // 直接调轮转本身（不经 append）：写回失败必须是 false。
            val rotated = DshLogBus.rotateFileForTest(f)
            // root（容器/CI）能无视只读位写进去：构造不成立，如实跳过而不是判红。
            Assume.assumeFalse(
                "只读文件在本环境仍可写（多半是 root 无视了只读位），无法构造轮转写回失败",
                rotated
            )

            val sticky = DshLogBus.lastFileWriteError
            val live = DshLogBus.logFileWriteFailure.value
            val path = f.absolutePath

            assertNotNull(
                "★ 轮转**写回**失败必须记进 lastFileWriteError。若这里是 null，说明写回出口" +
                    "又变回了裸 runCatching —— 而「磁盘满导致尾写失败」恰恰是最常发生的那一类，"+
                    "排障时一行痕迹都不会留下。",
                sticky
            )
            assertNotNull(
                "★ 同一次失败必须同时出现在 UI 订阅的那条流上（横幅靠它）。",
                live
            )
            assertEquals(
                "两条通道说的必须是同一件事（同一次失败、同一个描述），不许各写各的。",
                sticky, live
            )
            // 到这一步两个都非 null（上面断言过），取出来做串内容检查
            val desc = sticky!!
            assertTrue(
                "描述必须以 `log file rotate failed:` 开头（与读出口逐字对齐），便于排障检索。实际：<$desc>",
                desc.startsWith("log file rotate failed:")
            )
            assertTrue(
                "描述里必须带绝对路径，否则不知道是哪个文件写不进去。实际：<$desc>",
                desc.contains(path) && File(path).isAbsolute
            )
        } finally {
            // 只读状态下删不掉文件（Windows 上 delete 会失败），必须先恢复可写
            runCatching { f.setWritable(true, false) }
            DshLogBus.detachFileForTest()
            DshLogBus.resetFileWriteErrorForTest()
            runCatching { f.delete() }
            runCatching { dir.deleteRecursively() }
            // 恢复原附着点（别的用例可能依赖）
            if (previous != null) runCatching { DshLogBus.attachFile(File(previous)) }
        }
    }

    /**
     * 反面：**普通**写入（不触发轮转）成功后，失败状态必须仍然回 null。
     *
     * 这是防止修复过度：`rotatedButFailed` 的引入不能把"正常的恢复"也挡住。
     */
    @Test
    fun ordinarySuccessfulWriteStillClearsTheState() {
        val dir = Files.createTempDirectory("dsh-r49-rotate2").toFile()
        val small = File(dir, "small.log")
        val bad = File(dir, "bad.log")
        try {
            DshLogBus.detachFileForTest()
            DshLogBus.resetFileWriteErrorForTest()
            assertTrue("前置：bad 必须是目录才会写失败", bad.mkdirs())

            DshLogBus.attachFile(bad)
            DshLogBus.append("r49-rotate-fail-${System.nanoTime()}")
            DshLogBus.flushNow()
            assertNotNull("前置：这次必须先真的失败一次", DshLogBus.logFileWriteFailure.value)

            DshLogBus.detachFileForTest()
            DshLogBus.attachFile(small)
            DshLogBus.append("r49-rotate-ok-${System.nanoTime()}")
            DshLogBus.flushNow()

            assertEquals(
                "★ 普通写成功必须清掉失败状态（横幅随恢复消失）—— " +
                    "修复不能把这条也挡住",
                null, DshLogBus.logFileWriteFailure.value
            )
            assertFalse("前置：文件该被写出来", small.length() == 0L)
        } finally {
            DshLogBus.detachFileForTest()
            DshLogBus.resetFileWriteErrorForTest()
            runCatching { dir.deleteRecursively() }
        }
    }

    private fun assertTrue2(msg: String, cond: Boolean) =
        org.junit.Assert.assertTrue(msg, cond)
}
