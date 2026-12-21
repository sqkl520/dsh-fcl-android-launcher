package com.dsh

import com.dsh.core.DshLogBus
import com.dsh.core.DshPaths
import com.dsh.core.ProcessUtil
import com.dsh.core.UrlScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * P0-2：dsh 启动日志「从不落明文 token」。
 *
 * ## 缺陷
 * `start-dsh.sh` 过去把 node 的原始 stdout/stderr 直接写进 `${TMPDIR:-/tmp}/dsh-start-$$.log`
 * （共享 /tmp），dsh 启动时打印的 `dsh web: http://127.0.0.1:PORT/?token=XXX` 于是**在整个运行期
 * 明文落盘**；`READY url=...token=...` 也把完整 token 打到 stdout。共享 /tmp 在 proot 里是
 * 各实例共享的 cacheDir/dsh/tmp，rootfs 内任意进程可读。
 *
 * ## 修法（脚本侧）
 * node 的 stdout/stderr 进 awk 分流器：一路**原始**行直发脚本 stdout（宿主靠它拿 token），
 * 一路**脱敏**（`token=***`）追加进 LOGFILE，一路把原始 token URL 写进实例目录下的
 * `dsh-token-url.script`（0600）。stdout 的 `READY url=` 也脱敏。node 真 pid 由首端
 * `sh -c 'echo $$; exec node'` 写进 probe 文件（`$!` 是 awk，不是 node）。
 *
 * ## 本文件钉什么
 * 纯文件/纯文本断言（JVM 可测）：脚本源码结构（分流器、不直接重定向 LOGFILE、pid 来源、
 * 重试路径也走 launch_node、READY 脱敏）＋宿主解析（脱敏 READY 行不被采信、原始行照旧、
 * 新恢复源被读到且仍过端口+回环门）。
 *
 * 真机/proot 下的行为无法在 JVM 测；开发时用 dash + 桩 node 的 harness 实跑过
 * （明文只出现在 stdout 与 0600 文件里，LOGFILE 只有 `token=***`；重试路径同样；
 * pid 文件里的 pid == 桩 node 的 $$）。
 */
class P02TokenRedactTest {

    private fun scriptText(): String = asset("start-dsh.sh").readText()

    private fun asset(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            listOf(
                File(dir, "FCL/FCL/src/main/assets/dsh/scripts/$rel"),
                File(dir, "FCL/src/main/assets/dsh/scripts/$rel"),
                File(dir, "src/main/assets/dsh/scripts/$rel")
            ).firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("找不到 assets/dsh/scripts/$rel")
    }

    private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    // ---------------------------------------------------------------- 脚本：LOGFILE 不再直写原始输出

    @Test
    fun nodeOutputNeverRedirectsDirectlyIntoLogfile() {
        val text = scriptText()
        val code = text.lines().filter { !it.trimStart().startsWith("#") }.joinToString("\n")
        // 旧写法：node ... >"$LOGFILE" 2>&1 &  —— 明文直接落盘
        val logVar = "\$" + "LOGFILE"
        assertFalse(
            "node 的 stdout/stderr 不得再直接重定向进 LOGFILE（那是明文落盘的根因）",
            Regex("node\\s+--expose-internals[^\\n]*>\\s*\"" + Regex.escape(logVar) + "\"").containsMatchIn(code)
        )
        assertFalse(
            "不得再有 `>logfile 2>&1 &` 形态的 node 启动（包括重试路径）",
            Regex(">\\s*\"" + Regex.escape(logVar) + "\"\\s+2>&1\\s*&").containsMatchIn(code)
        )
        // 新的形态：launch_node 走 awk 分流器
        assertTrue("必须经 awk 分流器（REDACT_AWK）", code.contains("awk \"\$REDACT_AWK\""))
        assertTrue("launch_node 必须在重试路径也被调用", Regex("""launch_node plain""").findAll(code).count() >= 2)
        assertTrue("首启带 patch 走 launch_node patch", code.contains("launch_node patch"))
    }

    @Test
    fun redactorMasksTokenValuesBeforeLogging() {
        val text = scriptText()
        // awk 脱敏函数：token= 后跟 [A-Za-z0-9_-]+ → token=***
        assertTrue("必须有 redact() 函数", text.contains("function redact(s"))
        assertTrue("必须把 token= 后的值替换成 ***", text.contains("out = out \"***\""))
        // 日志只写 redact(raw)，绝不写 raw
        val awkBody = text.substringAfter("REDACT_AWK='").substringBefore("\n'\n")
        assertTrue("分流器必须把 redact(raw) 追加进 LOGFILE", awkBody.contains("print redact(raw) >> logfile"))
        assertFalse("分流器不得把原始行写进 LOGFILE", awkBody.contains("print raw >> logfile"))
        // 原始行只去 stdout（print raw）和 token 文件
        assertTrue("含 token= 的原始行要原样到 stdout", awkBody.contains("print raw"))
        // 明文 token 行到 stdout 必须 fflush（宿主实时读）
        assertTrue("print raw 后必须 fflush", Regex("""print raw\s*\n\s*fflush\(\)""").containsMatchIn(awkBody))
        // token URL 写进实例私有文件（追加）
        assertTrue("原始 token URL 写进 tokenfile", awkBody.contains("print url >> tokenfile"))
        assertTrue("token 文件来自实例目录", text.contains("SCRIPT_TOKEN_URL_FILE=\"\$INSTANCE_DIR/dsh-token-url.script\""))
        assertTrue("token 文件 0600（umask 077 + chmod 600）", text.contains("umask 077") && text.contains("chmod 600"))
    }

    @Test
    fun nodePidIsTheRealNodeNotThePipelineTail() {
        val text = scriptText()
        val code = text.lines().filter { !it.trimStart().startsWith("#") }.joinToString("\n")
        // $! 现在是管道末端 awk：绝不能赋给 NODE_PID
        assertFalse("NODE_PID=\$! 必须消失（\$! 现在是 awk）", Regex("""NODE_PID=\$!""").containsMatchIn(code))
        assertTrue("node pid 由 exec 前包装进程的 $$ 写到 probe 文件", text.contains("printf \"%s\\n\" \"$$\" > \"\$1\"; shift; exec \"\$@\""))
        assertTrue("NODE_PID 取自 probe 文件", code.contains("NODE_PID=\"\$pid\""))
        assertTrue("probe 文件在实例目录下", text.contains("NODE_PID_PROBE=\"\$INSTANCE_DIR/.dsh-node-pid.\$\$\""))
        // wait "$NODE_PID" 不是自己的子进程（node 是管道首端孙进程），必须换成退出码文件
        assertFalse("不得 wait \"\$NODE_PID\"（非本 shell 子进程，拿不到退出码）", code.contains("wait \"\$NODE_PID\""))
        assertTrue("退出码由管道首端写文件", text.contains("printf '%s\\n' \"\$?\" > \"\$NODE_EXIT_FILE\""))
        assertTrue("读退出码走 node_exit_code", code.contains("code=\$(node_exit_code 1)"))
        // 重试后 pid 文件写入仍用新的 NODE_PID
        assertTrue("pid 文件写的是 NODE_PID（launch_node 后已更新）", code.contains("printf '%s %s\\n' \"\$NODE_PID\" \"\$PORT\" > \"\$NODE_PID_FILE\""))
        // launch_node 在启动时重新取 pid（重试路径）
        assertTrue("launch_node 每次重置 NODE_PID 并重读 probe", code.contains("NODE_PID=\"\"") && code.contains("while [ ! -s \"\$NODE_PID_PROBE\" ]"))
    }

    @Test
    fun readyUrlOnStdoutIsRedactedAndReadinessReadsPrivateFile() {
        val text = scriptText()
        val code = text.lines().filter { !it.trimStart().startsWith("#") }.joinToString("\n")
        // READY url= 必须脱敏后再打印
        assertTrue("READY url= 行必须经过 sed 脱敏", code.contains("READY_URL_SAFE=") && code.contains("sed 's/token=[A-Za-z0-9_-]*/token=***/g'"))
        assertTrue("stdout 打的是脱敏后的 READY_URL_SAFE", code.contains("echo \"[start-dsh] READY url=\$READY_URL_SAFE\""))
        assertFalse("不得再原样 echo READY_URL 的明文", code.contains("echo \"[start-dsh] READY url=\$READY_URL\""))
        // READY_URL 不再从脱敏 LOGFILE grep，改从实例私有文件读
        assertTrue("READY_URL 从 SCRIPT_TOKEN_URL_FILE 读", code.contains("READY_URL=\"\$(sed -n '1p' \"\$SCRIPT_TOKEN_URL_FILE\""))
        assertFalse("不得再从 LOGFILE grep token URL", code.contains("grep -o \"\$URL_RE\" \"\$LOGFILE\""))
    }

    @Test
    fun retryResetsOffsetAndUsesTheSameRedactor() {
        val text = scriptText()
        val code = text.lines().filter { !it.trimStart().startsWith("#") }.joinToString("\n")
        val retry = code.substringAfter("if [ \"\$PATCH_USED\" = \"1\" ]; then")
        assertTrue("重试前日志截断", retry.contains(": > \"\$LOGFILE\""))
        assertTrue("重试前 OFFSET 归零", retry.contains("OFFSET=0"))
        assertTrue("重试走 launch_node（同一脱敏通道）", retry.contains("launch_node plain"))
        // 重试不应保留旧的 token URL 文件内容（launch_node 清空它）
        assertTrue("launch_node 清空旧 token URL 文件", code.contains(": > \"\$DSH_TOKEN_URL_FILE\""))
    }

    // ---------------------------------------------------------------- 宿主：脱敏 READY 行不得被采信

    @Test
    fun redactedReadyMarkerIsNotAcceptedAsTokenUrl() {
        val redacted = "[start-dsh] READY url=http://127.0.0.1:42984/?token=***"
        assertNull("脱敏 READY 行不得被 findMarkerUrl 采信", UrlScanner.findMarkerUrl(redacted))
        assertNull("脱敏 READY 行也不得被 findAuthenticatedUrl 采信（token=* 不匹配）", UrlScanner.findAuthenticatedUrl(redacted))
        assertTrue(UrlScanner.isRedactedTokenUrl("http://127.0.0.1:1/?token=***"))
        assertFalse(UrlScanner.isRedactedTokenUrl("http://127.0.0.1:1/?token=abc"))
        // 原始 READY 行（旧宿主/旧脚本）照旧
        val raw = "[start-dsh] READY url=http://127.0.0.1:42984/?token=SECRET_abcdef0123"
        assertEquals("http://127.0.0.1:42984/?token=SECRET_abcdef0123", UrlScanner.findMarkerUrl(raw))
        // 原始 dsh web 行照旧（宿主真正的 token 来源）
        val web = "dsh web: http://127.0.0.1:42984/?token=SECRET_abcdef0123"
        assertEquals("http://127.0.0.1:42984/?token=SECRET_abcdef0123", UrlScanner.findAuthenticatedUrl(web))
    }

    @Test
    fun redactedUrlDoesNotOverwriteAGoodToken() {
        // 脱敏 READY 行被拒 → 不会走到 syntheticUrlWouldOverwriteToken；即使被当候选，tokenOf 也是 null
        assertNull(UrlScanner.tokenOf("http://127.0.0.1:42984/?token=***"))
        // 真实 token URL 仍带 token
        assertNotNull(UrlScanner.tokenOf("http://127.0.0.1:42984/?token=SECRET_abcdef0123"))
    }

    // ---------------------------------------------------------------- 宿主：新的恢复源

    @Test
    fun scriptTokenUrlFileIsRecoveredWithPortAndLoopbackGate() {
        val tmp = tmpDir("p02-tmp")
        val inst = tmpDir("p02-inst")
        try {
            File(inst, DshPaths.SCRIPT_TOKEN_URL_FILE_NAME).writeText(
                "http://127.0.0.1:46501/?token=SCRIPT_REAL\n" +
                    "http://127.0.0.1:46502/?token=SCRIPT_OTHER_PORT\n" +
                    "http://evil.example:46501/?token=SCRIPT_LOOPBACK_GATE\n"
            )
            // 脱敏日志里只剩 token=***，日志本身不再提供候选
            File(tmp, "dsh-start-1.log").writeText(
                "before-token line\ndsh web: http://127.0.0.1:46501/?token=***\nafter-token line\n"
            )
            val got = ProcessUtil.recoverTokenUrlsFromStartLogs(tmp, inst, 46501)
            assertEquals(
                "恢复源：实例目录的脚本 token 文件（仍过端口+回环门），脱敏日志不提供候选",
                listOf("http://127.0.0.1:46501/?token=SCRIPT_REAL"),
                got
            )
        } finally {
            tmp.deleteRecursively()
            inst.deleteRecursively()
        }
    }

    @Test
    fun scriptTokenUrlFileIsBoundedAndDeduplicatedWithLogs() {
        val tmp = tmpDir("p02-tmp2")
        val inst = tmpDir("p02-inst2")
        try {
            val url = "http://127.0.0.1:46503/?token=SAME"
            File(inst, DshPaths.SCRIPT_TOKEN_URL_FILE_NAME).writeText("$url\n$url\n")
            // 旧日志里同一条 URL（旧版本脚本的明文日志）→ 去重
            File(tmp, "dsh-start-2.log").writeText("dsh web: $url\n")
            val got = ProcessUtil.recoverTokenUrlsFromStartLogs(tmp, inst, 46503)
            assertEquals(listOf(url), got)
        } finally {
            tmp.deleteRecursively()
            inst.deleteRecursively()
        }
    }

    @Test
    fun scriptTokenUrlFileIsDeletedWithSidecar() {
        // deleteTokenUrlFile 必须成对清理脚本侧 token 文件（源码级：DshPaths 无 Android 依赖，但
        // instanceDir 依赖 lateinit INSTANCES_DIR；这里钉实现而不是真调）
        val src = runtimeSource()
        val start = src.indexOf("fun deleteTokenUrlFile(")
        assertTrue("找不到 deleteTokenUrlFile", start >= 0)
        val body = src.substring(start, minOf(src.length, start + 700))
        assertTrue("deleteTokenUrlFile 必须清理脚本侧 token 文件", body.contains("DshPaths.instanceScriptTokenUrlFile(instanceId)"))
        assertTrue("仍保留原有侧车删除", body.contains("f.delete()"))
        assertTrue("文件不存在也算成功（!script.isFile || script.delete()）", body.contains("!script.isFile || script.delete()"))
    }

    @Test
    fun scriptTokenUrlFileNameMatchesTheScript() {
        assertEquals("dsh-token-url.script", DshPaths.SCRIPT_TOKEN_URL_FILE_NAME)
        assertTrue("脚本里的文件名必须与常量一致", scriptText().contains("dsh-token-url.script"))
    }

    @Test
    fun newFailureReasonsAreProtectedFromSecretMasking() {
        // 新增的 FAILED reason 码必须进保护词表，否则 x?token=redactor-missing 能打掉归因行
        for (word in listOf("redactor-missing", "node-pid-unavailable")) {
            DshLogBus.clearForTestOfRegisteredSecrets()
            DshLogBus.registerSecret(word)
            val probe = "[start-dsh] FAILED reason=$word"
            assertEquals("协约词 $word 不得被注册成 secret 后打码", probe, DshLogBus.sanitize(probe))
        }
        DshLogBus.clearForTestOfRegisteredSecrets()
    }

    private fun runtimeSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            listOf(
                File(dir, "FCL/FCL/src/main/java/com/dsh/core/DshRuntime.kt"),
                File(dir, "FCL/src/main/java/com/dsh/core/DshRuntime.kt"),
                File(dir, "src/main/java/com/dsh/core/DshRuntime.kt")
            ).firstOrNull { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("找不到 DshRuntime.kt")
    }
}
