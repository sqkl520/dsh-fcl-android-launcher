package com.dsh

import com.dsh.core.ProotProcessExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * round49 / RELIABILITY 审查：**三个"失败被静默吞掉"的点**。
 *
 * ## 这组测试在守什么
 *
 * R49 的可靠性审查（`docs/reports/round49/agents/RELIABILITY.md`）用口径 C
 * （"异常既不进日志、也不进 UI、也不进状态、也不 return/throw"）筛出 9 个可行动站点。
 * 这里钉住其中三个**最严重的**，它们的共同特征是：
 *
 * > 失败时不是"少了一条日志"，而是**上层会据此得出错误结论**或**现场完全不可诊断**。
 *
 * | 点 | 失败时的假象 |
 * |---|---|
 * | `killBlocking` 的 SIGTERM/SIGKILL | 信号没发出去，上层只看到"停止后 proot 仍存活"，没有原因 |
 * | `writeFileAtomically` 的备份 | 备份没写成，后续保存**成功**，`.bak` 里是更旧的内容，用户以为回滚点是最近的 |
 * | 死 pid / token 侧车删除 | 删除失败，日志却宣布 "removed stale pid file and token sidecar" |
 *
 * ## 为什么是源码文本断言而不是运行时
 *
 * 三个点都需要 Android `Context` / `android.os.Process.sendSignal` / 真实磁盘权限失败才能触发，
 * JVM 单测跑不到。所以这里钉**代码形态**：断言 `onFailure`/返回值判断存在，且断言反面
 * （裸 `runCatching`）不存在。
 *
 * 这类断言的弱点是"能用另一种写法绕过"（比如把 `runCatching` 换成 `try/catch{}` 空块也能骗过
 * 第一条）。所以每条都配了**反面断言**，让"最省事的回退"变成 obviously wrong。
 */
class R49SilentFailureTest {
    private val runtime by lazy { mainSourceFile("core/DshRuntime.kt") }
    private val instances by lazy { mainSourceFile("core/DshInstances.kt") }

    // ===== 1. killBlocking 的信号失败必须留痕 ==============================

    /**
     * `killBlocking` 里两条 `sendSignal` 都必须带 `onFailure`。
     *
     * ## 为什么这条重要
     *
     * 同文件的 `killStale`（`ProcessUtil` 内）在 BL-046 那一轮就补过 `onFailure`，
     * `ProotProcessExecutor` 也有 —— **唯独这条主停止链漏了**。所以这不是"没想到"，
     * 是"改的时候漏了一处"。漏的代价：停止失败时上层 `verifyProotGone` 只打印
     * "停止后 proot 仍存活（两段宽限后仍未退出）" —— 只有结果、没有原因。
     *
     * 变异验证：删掉任一条 `.onFailure { ... }` ⇒ 本条变红。
     */
    @Test
    fun killBlockingLogsBothSignalFailures() {
        val src = runtime.readText()
        val start = src.indexOf("fun killBlocking(")
        assertTrue("找不到 killBlocking 定义（源码结构变了？）", start >= 0)
        // 取函数体：到下一个同缩进的 fun 声明为止（killBlocking 后面紧跟的是 logFor）
        val body = src.substring(start, minOf(src.length, start + 4000))

        val sigTerm = Regex("""sendSignal\(pid\.toInt\(\), 15\)\s*\}""")
        val sigKill = Regex("""sendSignal\(pid\.toInt\(\), 9\)\s*\}""")
        assertTrue("找不到 SIGTERM 发送点（pid, 15）", sigTerm.containsMatchIn(body))
        assertTrue("找不到 SIGKILL 发送点（pid, 9）", sigKill.containsMatchIn(body))

        // 两条 sendSignal 都必须紧跟 onFailure（中间可能夹行尾注释 `// SIGTERM`，以及注释行）
        val withHandler =
            Regex(
                """sendSignal\(pid\.toInt\(\), (?:15|9)\)\s*\}.*?\n\s*\.onFailure""",
                setOf(RegexOption.DOT_MATCHES_ALL)
            ).findAll(body).count()
        assertEquals(
            "★ killBlocking 的两条 sendSignal 都必须接 .onFailure 记录失败；" +
                "实际命中 $withHandler 处（应为 2）。不接的后果：停止失败时只剩「仍存活」这句，" +
                "查不出是 SecurityException 还是 SELinux 拦的",
            2,
            withHandler
        )
    }

    /**
     * 反面断言：`killBlocking` 内不许再出现**没有 `.onFailure` 收尾**的 sendSignal。
     *
     * ★ 注意这里**不能**只判「这一行长什么样」：修复后的写法第一行仍然是
     *   `runCatching { ...sendSignal(...) } // SIGTERM`，与修复前**逐字相同**，
     *   区别全在下一行有没有 `.onFailure`。所以判据是"这一行之后紧跟的不是 .onFailure"。
     *   （第一版就是只判单行，于是把修好的代码判成了没修 —— 假红。）
     */
    @Test
    fun killBlockingHasNoBareSendSignal() {
        val src = runtime.readText()
        val start = src.indexOf("fun killBlocking(")
        val body = src.substring(start, minOf(src.length, start + 4000))
        val lines = body.lines()

        var bareCount = 0
        for (i in lines.indices) {
            val line = lines[i]
            if (!line.contains("sendSignal(pid.toInt(), 15)") && !line.contains("sendSignal(pid.toInt(), 9)")) continue
            // 找下一条非空、非注释行
            var j = i + 1
            while (j < lines.size && (lines[j].isBlank() || lines[j].trimStart().startsWith("//"))) j++
            val next = lines.getOrNull(j)?.trimStart() ?: ""
            if (!next.startsWith(".onFailure")) bareCount++
        }
        assertEquals(
            "★ killBlocking 里每条 sendSignal 后面都必须紧跟 .onFailure；" +
                "没有收尾的有 $bareCount 条（应为 0）",
            0,
            bareCount
        )
    }

    // ===== 2. 写前备份失败必须留痕 ========================================

    /**
     * `writeFileAtomically` 的备份失败要记日志。
     *
     * ## 为什么这条是"注释与实现矛盾"的典型
     *
     * 那个函数里的注释原文是：
     * > 备份失败**不**中止写入：备份是保险，不是前提。
     * > 但也不能静默 —— 调用方（编辑器）会把异常抛给用户。
     *
     * 而实现是裸 `runCatching { target.copyTo(backup, overwrite = true) }` —— 一条都不成立。
     * 实际后果：备份失败后**写入仍然成功**，用户看到"保存成功"，此后 `.bak` 里是更旧的内容，
     * 真回滚时拿到的不是"上一次保存前"的版本，且没有任何线索说明为什么。
     *
     * 变异验证：把 `.onFailure {}` 去掉 ⇒ 本条变红。
     */
    @Test
    fun atomicWriteLogsBackupFailure() {
        val src = instances.readText()
        val start = src.indexOf("fun writeFileAtomically(")
        assertTrue("找不到 writeFileAtomically（源码结构变了？）", start >= 0)
        val body = src.substring(start, minOf(src.length, start + 2500))

        assertTrue(
            "★ 写前备份失败必须留痕（注释自己写着「不能静默」）；" +
                "找不到 copyTo(backup) 后面接的 .onFailure",
            Regex(
                """target\.copyTo\(backup, overwrite = true\)\s*\}.*?\n\s*\.onFailure""",
                setOf(RegexOption.DOT_MATCHES_ALL)
            ).containsMatchIn(body)
        )
        // 反面：copyTo 那一行之后必须紧跟 .onFailure（同样不能只判单行 —— 修复前后那一行逐字相同）
        val lines = body.lines()
        var bareCopy = 0
        for (i in lines.indices) {
            if (!lines[i].contains("target.copyTo(backup, overwrite = true)")) continue
            var j = i + 1
            while (j < lines.size && (lines[j].isBlank() || lines[j].trimStart().startsWith("//"))) j++
            if (!(lines.getOrNull(j)?.trimStart() ?: "").startsWith(".onFailure")) bareCopy++
        }
        assertEquals(
            "★ 备份失败必须被观测：copyTo 之后紧跟 .onFailure 的写法只应有 1 处、裸写法应为 0；" +
                "实测裸写法 $bareCopy 处",
            0,
            bareCopy
        )
    }

    // ===== 3. 死 pid / 侧车删除的结果必须反映到日志 =========================

    /**
     * `deleteTokenUrlFile` 必须**返回真实结果**，不能悄悄吞掉。
     *
     * ## 为什么
     *
     * 它原来返回 `Unit` 且内部裸 `runCatching`，于是"清理失败"与"清理成功"在调用方
     * 眼里完全一样。认领跳过（adoption skip）路径紧跟着要写一行
     * "removed stale pid file and token sidecar" —— 删除失败时**那行就是在说谎**。
     *
     * 文件本来不存在算成功（幂等目标态），所以判据是 `!f.isFile || f.delete()`，
     * 不是裸 `f.delete()`（后者对不存在的文件返回 false，会被误判成失败）。
     */
    @Test
    fun deleteTokenUrlFileReportsRealOutcome() {
        val src = runtime.readText()
        val start = src.indexOf("fun deleteTokenUrlFile(")
        assertTrue("找不到 deleteTokenUrlFile", start >= 0)
        val header = src.substring(start, minOf(src.length, start + 400))

        assertTrue(
            "★ deleteTokenUrlFile 必须返回 Boolean（调用方要靠它决定日志措辞）；" +
                "签名里找不到 「: Boolean」",
            header.lineSequence().first().contains(": Boolean")
        )
        assertTrue(
            "★ 判据必须是「文件不存在也算成功」：`!f.isFile || f.delete()`；" +
                "裸 `f.delete()` 对不存在的文件返回 false，会误报清理失败",
            header.contains("!f.isFile || f.delete()")
        )
    }

    /**
     * 认领跳过路径的日志必须按**实际结果**分别措辞，不能无条件宣布"已清理"。
     *
     * 这是 BL-250 之外的另一处"日志说谎"：原来那行无条件写
     * `removed stale pid file and token sidecar`，无论删除成没成。
     */
    @Test
    fun adoptionSkipLogReflectsActualCleanupResult() {
        val src = runtime.readText()
        assertTrue(
            "★ 认领跳过路径要按实际结果分两种措辞（成功 / INCOMPLETE）",
            src.contains("but cleanup was INCOMPLETE")
        )
        // 成功那行必须是条件拼接，不能是死字符串
        assertTrue(
            "★ 成功分支的 'removed stale ...' 必须由 pidGone/sidecarGone 条件拼出来",
            Regex("""listOfNotNull\([\s\S]{0,400}?pidGone""").containsMatchIn(src)
        )
    }

    // ===== 4. ProotProcessExecutor（T-40）的诊断与 stdin 收口 =================

    /**
     * `terminate` / `destroyActive` 里的诊断必须全部走 [ProotProcessExecutor.appendQuietly]。
     *
     * ## T-40 的真实后果（为什么这不是"多包一层"）
     *
     * 这两个函数跑在 `dsh-proot-watchdog`（超时终止）与 `dsh-proot-kill`（升级强杀）两条守护线程上。
     * 线程上抛未捕获异常 = `CrashReporter` 装的 default handler
     * （`Thread.setDefaultUncaughtExceptionHandler`，见 `CrashReporter.install`）
     * ⇒ `killCurrentProcess()`（`android.os.Process.killProcess` + `System.exit(10)`）
     * ⇒ **整个 App 被终止**，而不只是"这一次取消失败"。
     *
     * ## 为什么逐点包而不是整段 runCatching
     *
     * 整段包会把 `terminate` 里真正该发出的信号（sendSignal / destroy / destroyForcibly）的失败
     * 一并吞进同一个 catch，"取消没做成"就彻底无痕 —— 那正是本项目反复踩过的"过度防御 ⇒ 静默失败"。
     * 所以判据是**只**把诊断出口收口，信号调用与它们的 `runCatching` 原样保留。
     *
     * 变异验证（逐点实测过，不是推断）：把 `terminate` / `destroyActive` 里**任一处**
     * `appendQuietly(` 改回 `DshLogBus.append(` ⇒ 本条变红。这条测试**只**管这两段；
     * `dsh-proot-watchdog` 里那处由 [watchdogGuardsThrowableButDoesNotGoSilent] 管，
     * `ProotRunner.start` 里那处由 [prootRunnerStartClosesChildStdin] 管。
     */
    @Test
    fun prootTerminateDiagnosticsGoThroughGuardedEmitter() {
        val text = executor.readText()

        // ① 发射器本身必须是"吞异常"形态，而不是又一个裸 append
        assertTrue(
            "★ T-40：appendQuietly 必须是 runCatching 包住的单行发射器；" +
                "找不到 `fun appendQuietly(line: String) { runCatching { DshLogBus.append(line) } }`",
            Regex(
                """fun appendQuietly\(line: String\) \{\s*runCatching \{ DshLogBus\.append\(line\) \}\s*\}"""
            ).containsMatchIn(text)
        )

        // ② 两个调用链（terminate 的信号分支 + destroyActive 的逐条兜底）里不许再有裸 append
        for ((name, start, end) in listOf(
            Triple("terminate", "private fun terminate(active: Active)", "private class Active("),
            Triple("destroyActive", "fun destroyActive(tag: String? = null) {", "private fun terminate(active: Active)")
        )) {
            val from = text.indexOf(start)
            val to = text.indexOf(end, from + start.length)
            assertTrue("切片 $name 起点未命中（源码结构变了？）：$start", from >= 0)
            assertTrue("切片 $name 终点未命中：$end", to > from)
            val body = text.substring(from, to)
            val code = codeLines(body)
            val bare = code.filter { it.contains("DshLogBus.append(") }
            assertEquals(
                "★ T-40：$name 里不许再有裸 DshLogBus.append —— 它若抛，异常会穿出守护线程，" +
                    "CrashReporter 会 killCurrentProcess() 把整个 App 带走；必须走 appendQuietly。" +
                    "实测裸调用：${bare.map { it.trim() }}",
                0,
                bare.size
            )
            assertTrue(
                "★ T-40：$name 的诊断必须真的还在（别为了过测试把日志删了）—— 代码行里找不到 appendQuietly(",
                code.any { it.contains("appendQuietly(") }
            )
        }
    }

    /**
     * 看门狗线程：`terminate(active)` 外面必须有 `catch (t: Throwable)`，且**不许**因此变静默。
     *
     * 这条线程上抛的唯一已知路径是 `terminate` 末尾的 `Thread{}.start()`（OOM，见 `destroyActive`
     * 的 KDoc 自述）—— 但后果不是"这次超时没杀掉"，而是整个 App 消失。
     *
     * ## 反面断言为什么必须同时存在
     *
     * "加个 catch 让它不崩"最容易的错解是 `catch (_: Throwable) { }` —— 于是"超时判定了、但终止没
     * 走完"这条事实消失，上层只看到 `TIMEOUT_EXIT_CODE`，日志里什么都没有。所以除了要求
     * `catch (t: Throwable)`，还要求 catch 体里既有 appendQuietly、又引用了 TIMEOUT_EXIT_CODE
     * （"结论不变"必须写在诊断里，否则读者会以为终止成功了）。
     */
    @Test
    fun watchdogGuardsThrowableButDoesNotGoSilent() {
        val text = executor.readText()
        val from = text.indexOf("\"[proot] timeout after")
        val to = text.indexOf("name = \"dsh-proot-watchdog\"", from)
        assertTrue("看门狗切片未命中（源码结构变了？）", from >= 0 && to > from)
        val body = text.substring(from, to)

        assertTrue(
            "★ T-40：看门狗里 terminate(active) 必须被 catch (t: Throwable) 兜住" +
                "（OOM 是预期抛点，catch Exception 接不住）",
            Regex("""catch \(t: Throwable\)""").containsMatchIn(body)
        )
        // 取 catch 体本身再断言内容：不用"catch 之后 N 个字符内"的窗口 —— 这里最需要防的
        // 恰恰是"catch 体是空的"，而窗口式断言会被**紧跟其后的注释**（本文件的注释规范就是
        // 引用代码原文）满足，等于假绿。花括号配对没有这个漏洞。
        val catchAt = body.indexOf("catch (t: Throwable)")
        val open = body.indexOf('{', catchAt)
        val catchBody =
            braceBody(body, open)
                ?: throw AssertionError("catch (t: Throwable) 的括号不配对（源码被改坏了？）")
        // ★ 只认**代码行**：本文件的注释规范就是引用代码原文（`[TIMEOUT_EXIT_CODE]` 那类引用
        //   会出现在 KDoc 里）。实测过：只用 `catchBody.contains(...)` 时，把 catch 体掏空
        //   只剩注释，本条仍然绿 —— 那正是"加了 catch 让它不崩、然后什么都不记"这个错解。
        val catchCode = codeLines(catchBody).joinToString("\n")
        assertTrue(
            "★ T-40（反面）：兜住之后必须留痕 —— catch 体（代码行，不含注释）里要有 appendQuietly(；" +
                "实际体：${catchBody.trim()}",
            catchCode.contains("appendQuietly(")
        )
        assertTrue(
            "★ T-40（反面）：诊断必须声明超时结论不变（代码里引用 TIMEOUT_EXIT_CODE），" +
                "否则读者会以为终止成功了、实际只发出首个信号；实际体：${catchBody.trim()}",
            catchCode.contains("TIMEOUT_EXIT_CODE")
        )
        // 中断语义不许被 Throwable 那条顺手吞掉（R49 C-2 的规范）
        assertTrue(
            "★ R49 C-2 不倒退：InterruptedException 的专门 catch 必须仍在（恢复标志）",
            Regex("""catch \(_: InterruptedException\)[\s\S]{0,400}?Thread\.currentThread\(\)\.interrupt\(\)""")
                .containsMatchIn(body)
        )
    }

    /**
     * `ProotRunner.start` 必须在 `.start()` 之后立刻关掉子进程 stdin —— 与 `run()` 的 BL-001 对齐。
     *
     * ## 实测依据（不是推理）
     *
     * JDK `ProcessBuilder` 实测（子进程 `sh -c 'read line; echo CHILD_READ_RC=$?; exit 7'`）：
     * 不关写端 ⇒ 3 秒 waitFor 超时、子进程**仍阻塞在 read**、被 destroyForcibly 收掉；
     * `close()` 之后 ⇒ 子进程当轮读到 EOF（`CHILD_READ_RC=1`）并正常退出（实测约 1.4 s，
     * 含 JVM 冷启动与该 shell 的启动开销 —— 关键差别是"永不返回"变"会返回"，不是那几百毫秒）。
     * rootfs 内的 `start-dsh.sh` 把 node 的 stdout/stderr 都重定向进日志文件、stdin 继承 proot
     * （即本进程从不关闭的那条管道）；同仓库 `setup-node-dsh.sh` 的注释记着同一形态的代价：
     * "waits for stdin that never comes，整条安装挂住直到 30 分钟看门狗来杀"。
     * 复验那两句：`grep -n "node --expose-internals" FCL/src/main/assets/dsh/scripts/start-dsh.sh`
     * （只看得到 `>\"$LOGFILE\" 2>&1`，没有 `0<`）、`grep -n "stdin that never comes" FCL/src/main/assets/dsh/scripts/setup-node-dsh.sh`、
     * `grep -n "INSTALL_TIMEOUT_MS = " FCL/src/main/java/com/dsh/core/DshInstaller.kt`（30 分钟）。
     *
     * 变异验证：删掉 `runCatching { process.outputStream.close() }` 那一行（或把它换成空的
     * `runCatching { }`）⇒ 本条变红（实测两种都红）。
     */
    @Test
    fun prootRunnerStartClosesChildStdin() {
        val text = executor.readText()
        val from = text.indexOf("fun start(")
        val to = text.indexOf("return handle", from)
        assertTrue("ProotRunner.start 切片未命中（源码结构变了？）", from >= 0 && to > from)
        val body = text.substring(from, to)

        val started = body.indexOf("spec.toProcessBuilder().start()")
        // 只认代码行：这段 KDoc/注释里**引用**了 `runCatching { p.outputStream.close() }`（BL-001），
        // 连注释一起找的话，把真正那行删掉本条仍然绿（实测踩到过一次）。
        val code = codeLines(body).joinToString("\n")
        val closed = code.indexOf("outputStream.close()")
        assertTrue("前置：应先有 spec.toProcessBuilder().start()", started >= 0)
        assertTrue(
            "★ T-40：ProotRunner.start 必须关掉子进程 stdin（`run()` 的 BL-001 早就这么做了）；" +
                "代码行里找不到 outputStream.close()",
            closed >= 0
        )
        assertTrue(
            "★ T-40：close 必须在 start 之后才写（顺序反了拿不到流）；" +
                "代码行顺序：start@$started close@$closed",
            body.substring(started).let { tail -> codeLines(tail).joinToString("\n").contains("outputStream.close()") }
        )
        assertTrue(
            "★ T-40：close 必须自己兜住异常（启动路径的唯一职责是把进程起来，" +
                "关写端失败不该让上层误判成「proot 启动失败」）",
            Regex("""runCatching \{ process\.outputStream\.close\(\) \}""").containsMatchIn(code)
        )
        // close 失败那行诊断也必须走守门发射器（否则"为失败加的诊断"本身成了新的抛点）。
        // ⚠️ 切片只取 start() 的**前置段**（start → scope.launch）：再往后是读循环，
        //    那里的 `runCatching { DshLogBus.append(...) }` 是被守着的（onExit 回调失败），
        //    用"整个 start() 里不许有裸 append"去判会把它误判成缺陷（实测踩到过一次假红）。
        val launchAt = body.indexOf("scope.launch(")
        assertTrue("前置：start() 里应有 scope.launch( 起读循环", launchAt > 0)
        val prelude = codeLines(body.substring(started, launchAt)).joinToString("\n")
        assertEquals(
            "★ T-40：start() 启动段里不许出现裸 DshLogBus.append（诊断必须走 appendQuietly）；" +
                "实测：${prelude.lines().filter { it.contains("DshLogBus.append(") }.map { it.trim() }}",
            0,
            prelude.lines().count { it.contains("DshLogBus.append(") }
        )
        assertTrue(
            "★ T-40：start 里关写端失败的诊断必须真的还在（ProotProcessExecutor.appendQuietly）",
            prelude.contains("ProotProcessExecutor.appendQuietly(")
        )
    }

    /**
     * 运行时：`appendQuietly` 必须真的**写进**日志总线（而不是一个"包了 runCatching 的空动作"）。
     *
     * 这是本组里唯一有运行时判别力的断言 —— 收口的代价是把日志藏进一个 helper，而 helper 里
     * 漏掉 `DshLogBus.append(line)` 时所有源码文本断言都会照样通过。
     */
    @Test
    fun appendQuietlyStillLandsInTheLogBus() {
        val token = "dsh-t40-appendquietly-" + System.nanoTime()
        ProotProcessExecutor.appendQuietly("[proot] $token")
        val all =
            com.dsh.core.DshLogBus
                .export()
        assertTrue(
            "★ T-40：appendQuietly 必须真的往总线追加（空实现会让所有诊断一起消失）；" +
                "日志尾部：${all.lines().takeLast(3)}",
            all.contains(token)
        )
    }

    // ===== 辅助 ============================================================

    private val executor by lazy { mainSourceFile("core/ProotProcessExecutor.kt") }

    /**
     * 去掉注释行后的代码行。
     *
     * 为什么必须过滤：本文件的 KDoc 里**大量引用**被修掉的代码原文（这是本仓库的注释规范，
     * 便于后来者看到"缺陷长什么样"）。连注释一起扫会把文档当成缺陷，实测在其他轮次已踩过
     * 一次假红（见 `R49ProotExecFixTest.pidPreResolveIsNotBareRunCatching` 的说明）。
     */
    private fun codeLines(block: String): List<String> =
        block.lines().filter { line ->
            val t = line.trimStart()
            !(t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") || t.startsWith("*/"))
        }

    /** 从 `{` 的下标开始做花括号配对，返回**体内**文本；不配对返回 null（口径同 R49ProotExecFixTest）。 */
    private fun braceBody(text: String, openBraceIndex: Int): String? {
        var depth = 0
        for (i in openBraceIndex until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(openBraceIndex + 1, i)
                }
            }
        }
        return null
    }

    private fun mainSourceFile(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            listOf(
                File(dir, "FCL/FCL/src/main/java/com/dsh/$rel"),
                File(dir, "FCL/src/main/java/com/dsh/$rel"),
                File(dir, "src/main/java/com/dsh/$rel")
            ).firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("找不到 com/dsh/$rel（请在仓库根或 FCL/ 目录下运行测试）")
    }
}
