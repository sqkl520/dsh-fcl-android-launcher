package com.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R51：沙箱接线的**源码级断言**（与 R33LoadUrlGateWiringTest / R31Fix224Test 同一手法）。
 *
 * ## 诚实标注：这不是行为证据
 * 纯函数的行为证据在 [R51SandboxProbeTest] / [R51SandboxAckTest] / [R51SandboxCopyTest]。
 * 本文件钉的是**那根线**：纯函数测得全对、调用点被撤销时其它测试照样全绿
 * （BL-245/246 的教训），所以接线必须单独有守卫。
 *
 * ## 为什么有的断言要切方法体
 * 只断言"文件里有某符号"挡不住"符号被挪进永远走不到的分支"。对关键接线
 * （RESANDPROBE 分支、maybeWarnNoSandbox 调用点）用花括号配对切出所在方法体再断言，
 * 挪走即红（R33LoadUrlGateWiringTest 的既有做法）。
 *
 * ## 为什么 probe.sh / start-dsh.sh 也进源码断言
 * POSIX 自检的桩 node 对 `node "$CHK"` 落 `*) exit 0`，JS **整体不执行**
 * （裁决 #5）—— sandbox 项在自检里只能静态 grep，真实运行验证靠真机。
 * `_probe_ok=1` 这条尤其要钉：配方漏了它就是 probe_ok=0/verdict=unknown 的静默失效
 * 缓存（裁决 #1），且没有任何行为测试能抓住。
 */
class R51SandboxWiringTest {
    private fun mainSource(rel: String): String {
        val file =
            resolveMainSource(rel)
                ?: throw AssertionError(
                    "找不到 $rel：请在仓库根或 FCL/ 目录下运行测试（兼容 FCL/FCL/ FCL/ src/main/ 三种布局）"
                )
        return file.readText()
    }

    private fun resolveMainSource(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            val candidates =
                listOf(
                    File(dir, "FCL/FCL/src/main/java/com/dsh/$rel"),
                    File(dir, "FCL/src/main/java/com/dsh/$rel"),
                    File(dir, "src/main/java/com/dsh/$rel")
                )
            candidates.firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
            depth++
        }
        return null
    }

    private fun shellAsset(name: String): String {
        val file =
            resolveShellAsset(name)
                ?: throw AssertionError("找不到 assets/dsh/scripts/$name（布局同上）")
        return file.readText()
    }

    private fun resolveShellAsset(name: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            val candidates =
                listOf(
                    File(dir, "FCL/FCL/src/main/assets/dsh/scripts/$name"),
                    File(dir, "FCL/src/main/assets/dsh/scripts/$name"),
                    File(dir, "src/main/assets/dsh/scripts/$name")
                )
            candidates.firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
            depth++
        }
        return null
    }

    /** 切出从 `signature` 所在行起的第一个平衡花括号块（R33LoadUrlGateWiringTest 同款）。 */
    private fun braceBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        if (start < 0) {
            throw AssertionError("找不到声明 `$signature` —— 被改名或删了？")
        }
        val braceStart = text.indexOf('{', start)
        if (braceStart < 0) throw AssertionError("`$signature` 没有方法体？")
        var depth = 0
        var i = braceStart
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(braceStart, i + 1)
                }
            }
            i++
        }
        throw AssertionError("`$signature` 的花括号没有闭合 —— 解析失败")
    }

    // ===== 实例详情页：行构造 + 映射被消费 =====

    @Test
    fun instanceSettingPageBuildsSandboxRow() {
        val page = mainSource("ui/shell/DshInstanceSettingPage.kt")
        // runRows 构造点：Row.Value 带着 SANDBOX_LEVEL tag 与 desc 一起出现
        assertTrue(
            "实例详情页必须构造 Tag.SANDBOX_LEVEL 的只读行（隔离级别行消失 = 用户又看不见结论了）",
            page.contains("DshInstanceSettingAdapter.Tag.SANDBOX_LEVEL")
        )
        // 行清单构造点（不是 onValue 的 `-> Unit` 分支）：三样东西必须同处一段
        val ctor = page.indexOf("R.string.dsh_sandbox_level_row")
        val tag = page.indexOf("DshInstanceSettingAdapter.Tag.SANDBOX_LEVEL")
        // sandboxLevelColorRes 的消费点在同一构造调用里（runRows 的 valueColorRes 参数）
        val color = page.indexOf("sandboxLevelColorRes(")
        assertTrue(
            "dsh_sandbox_level_row 必须在源码里出现（行构造点被删 = 功能整体下线）",
            ctor >= 0
        )
        assertTrue("Tag.SANDBOX_LEVEL 必须在源码里出现", tag >= 0)
        assertTrue(
            "sandboxLevelColorRes 必须在源码里出现（消费点被删 = NONE 红色消失，风险行不再显眼）",
            color >= 0
        )
        // 只读行的三个参数在同一构造调用里（顺序 title → desc → value → tag → valueColorRes）
        assertTrue(
            "沙箱行构造点必须把 dsh_sandbox_level_row 与 Tag.SANDBOX_LEVEL 写在同一处调用里（距离过远 = 断言对象可能不是构造点）",
            tag > ctor && tag - ctor < 400
        )
        assertTrue(
            "sandboxLevelColorRes 必须在同一构造调用里消费（同段圈住，防止文件级 contains 被顶层定义行自满足）",
            color > tag && color - ctor < 400
        )
    }

    @Test
    fun instanceSettingPageConsumesBothMappings() {
        val page = mainSource("ui/shell/DshInstanceSettingPage.kt")
        // 映射必须真的被消费：title 进文案、color 进 valueColorRes。
        // 文件级 contains 会被顶层定义行 `fun sandboxLevelTitleRes(` 自满足
        // （删掉调用点照样绿），所以 title 的消费点要切出 sandboxLevelText 方法体；
        // color 的消费点在行构造调用里，由 instanceSettingPageBuildsSandboxRow 的
        // 同段距离断言圈住（见下）。
        val slt = braceBody(page, "private fun sandboxLevelText(")
        assertTrue(
            "sandboxLevelTitleRes 必须被消费（映射写好了没人调 = 四档全显示不出来）",
            slt.contains("sandboxLevelTitleRes(")
        )
        // 读盘接线：页面必须真的调 readSandboxVerdict（BL-245/246 教训：调用点撤销仍全绿）
        assertTrue(
            "页面必须调用 readSandboxVerdict 读探测缓存",
            page.contains("readSandboxVerdict(")
        )
    }

    // ===== 启动器设置页：RESANDPROBE 分支（else 兜底下唯一防线）=====

    @Test
    fun launcherSettingsPageWiresResandProbe() {
        val page = mainSource("ui/shell/DshLauncherSettingsPage.kt")
        // onAction 的 when 有 `else -> Unit` 兜底：分支被删会静默变成"点了没反应"。
        // 把分支体切出来断言 —— 分支挪走/改名叫红。
        val body = braceBody(page, "private fun onAction(")
        assertTrue(
            "onAction 里必须有 RESANDPROBE -> 分支（else 兜底下它是唯一防线，删了=按钮点了没反应）。方法体：\n$body",
            body.contains("ActionType.RESANDPROBE ->")
        )
        // 分支必须真的调 reprobeSandbox（不是空分支）
        assertTrue(
            "RESANDPROBE 分支必须调用 reprobeSandbox()",
            body.contains("RESANDPROBE -> reprobeSandbox()")
        )
        // reprobeSandbox 必须删的是 .sandbox-probe 缓存（精确文件名，防误删 home/ 下别的文件）
        val reprobe = braceBody(page, "private fun reprobeSandbox(")
        assertTrue(
            "reprobeSandbox 必须按文件名精确删 .sandbox-probe（deleteRecursively 会带走凭据）",
            reprobe.contains(".sandbox-probe")
        )
        assertTrue(
            "reprobeSandbox 必须用 isFile 判存在再删（只删机器写的缓存文件本体）",
            reprobe.contains("isFile")
        )
    }

    // ===== 适配器：沙箱组与重探按钮真的构造出来（否则 onAction 的 dispatch 是死代码）=====

    @Test
    fun launcherAdapterBuildsSandboxRows() {
        val adapterSrc = mainSource("ui/shell/DshLauncherSettingAdapter.kt")
        // 行清单在 rebuild() 的 listOf 里（签名已实读确认，不叫 buildRows）。
        // 只断言"文件里有 RESANDPROBE"会被枚举定义行（ActionType 里的常量声明）自满足，
        // 所以切出行清单方法体：按钮行被删 = dispatch 分支变成死代码，测试必须红。
        val rows = braceBody(adapterSrc, "fun rebuild()")
        assertTrue(
            "沙箱组与重探按钮必须真的构造出来（否则 onAction 的 dispatch 是死代码）。方法体：\n$rows",
            rows.contains("R.string.dsh_sandbox_reprobe") && rows.contains("ActionType.RESANDPROBE")
        )
        // 组头也要在（组头没了按钮行会掉进上一组，读起来像运行时自检的一部分）
        assertTrue(
            "「沙箱与隔离」组头必须与按钮行同一清单",
            rows.contains("R.string.dsh_setting_group_sandbox")
        )
    }

    // ===== WebView：确认框判据调用点 + 横幅 =====

    @Test
    fun webViewCallsMaybeWarnNoSandboxBeforeKeyHint() {
        val activity = mainSource("ui/DshWebViewActivity.kt")
        assertTrue(
            "mustWarn 判据调用点：maybeWarnNoSandbox 必须存在",
            activity.contains("private fun maybeWarnNoSandbox()")
        )
        // 调用点在 onPageFinished 里，且先于 key hint（叠框裁决：show() 立即返回，顺序连调会叠）。
        // 只断言"文件里有 maybeWarnNoSandbox()"会被定义行自满足（删掉真实调用照样绿），
        // 必须切出 onPageFinished 方法体再断言 —— 调用点被挪走/删掉即红。
        val opf = braceBody(activity, "override fun onPageFinished(")
        assertTrue(
            "onPageFinished 必须调用 maybeWarnNoSandbox()",
            opf.contains("maybeWarnNoSandbox()")
        )
        assertTrue(
            "弹了沙箱框必须跳过本轮 key hint（叠框裁决）",
            opf.contains("if (!warned)")
        )
        val ackKey = activity.indexOf("sandboxAckKeyPrefix")
        assertTrue("确认标记前缀必须存在（同 rev 只弹一次靠它）", ackKey >= 0)
        // 判据函数必须真的进判断：确认框判据在 SandboxAck，调用点要传 prefs 的 rev
        assertTrue(
            "maybeWarnNoSandbox 必须经 sandboxAckNeeded 判据（单测钉的就是这个纯函数，绕过它=白测）",
            activity.contains("sandboxAckNeeded(")
        )
    }

    @Test
    fun webViewWiresSandboxBanner() {
        val activity = mainSource("ui/DshWebViewActivity.kt")
        assertTrue(
            "WebView 页必须接线 R.id.sandbox_banner 横幅",
            activity.contains("R.id.sandbox_banner")
        )
        // 横幅文案与显隐都必须在 render 里驱动
        assertTrue(
            "横幅必须用 dsh_sandbox_banner 文案",
            activity.contains("R.string.dsh_sandbox_banner")
        )
        val layout = resolveLayout()
        assertNotNull("找不到 activity_dsh_webview.xml", layout)
        val layoutText = layout!!.readText()
        assertTrue(
            "布局里必须有 sandbox_banner TextView（代码 findViewById 找不到 id 会直接 NPE）",
            layoutText.contains("@+id/sandbox_banner")
        )
    }

    private fun resolveLayout(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            val candidates =
                listOf(
                    File(dir, "FCL/FCL/src/main/res/layout/activity_dsh_webview.xml"),
                    File(dir, "FCL/src/main/res/layout/activity_dsh_webview.xml"),
                    File(dir, "src/main/res/layout/activity_dsh_webview.xml")
                )
            candidates.firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
            depth++
        }
        return null
    }

    // ===== probe.sh：sandbox 项存在（裁决 #5：桩 node 不执行 JS，只能静态断言）=====

    @Test
    fun probeShHasBothSandboxItemsViaReport() {
        val probe = shellAsset("probe.sh")
        // 调用点形状（grep 实测）：report('sandbox.bwrap' 恰 1 处，report('sandbox.landlock'
        // 恰 2 处（not found 分支 + probe rc 分支），合计 3 —— 与 §13 的静态断言同一口径。
        // 走 report() 不走 reportCritical()：失败不进 critical 计数、不改 dsh-probe-ok 语义。
        val bwrapCount = Regex("""report\('sandbox\.bwrap'""").findAll(probe).count()
        val llCount = Regex("""report\('sandbox\.landlock'""").findAll(probe).count()
        assertEquals("probe.sh 必须恰好 1 处 sandbox.bwrap report", 1, bwrapCount)
        assertEquals("probe.sh 必须恰好 2 处 sandbox.landlock report", 2, llCount)
        assertTrue(
            "probe.sh 不许再出现 reportCritical('sandbox. —— 判据漂移（bwrap 单判复辟 / landlock 误升级）",
            !probe.contains("reportCritical('sandbox.")
        )
    }

    // ===== start-dsh.sh：_probe_ok=1（裁决 #1 命门）与 PROBE_REV="4" =====

    @Test
    fun startDshShAssignsProbeOkOneBeforeVerdict() {
        val script = shellAsset("start-dsh.sh")
        assertTrue(
            "start-dsh.sh 必须有 _probe_ok=1 赋值（漏了它 = probe_ok=0/verdict=unknown 的静默失效缓存，" +
                "所有 UI 全部显示「暂无隔离级别数据」且无任何测试能抓住 —— 裁决 #1）",
            script.contains("_probe_ok=1")
        )
        assertTrue(
            "PROBE_REV 必须是 \"4\"（3 是旧缓存，不升会让存量安装永不重探，verdict 永不生成）",
            script.contains("PROBE_REV=\"4\"")
        )
        assertTrue(
            "PROBE_REV 不许还留着 3",
            !script.contains("PROBE_REV=\"3\"")
        )
        // 顺序：_probe_ok=1 赋值必须在 verdict 计算（_verdict= 分支）之前
        val assign = script.indexOf("_probe_ok=1")
        val verdict = script.indexOf("_verdict=full")
        assertTrue(
            "_probe_ok=1 必须出现在 verdict 计算之前（先置 1 再算 verdict；倒过来=恒 unknown）",
            assign >= 0 && verdict > assign
        )
        // 四个结论变量必须在探测段入口初始化（set -u 下 bwrap=absent 真机路径不初始化直接炸）
        assertTrue(
            "探测段入口必须初始化 _userns/_bwrap_ok/_probe_ok/_verdict（set -u 兜底）",
            script.contains("_userns=na; _bwrap_ok=0; _probe_ok=0; _verdict=unknown")
        )
    }
}
