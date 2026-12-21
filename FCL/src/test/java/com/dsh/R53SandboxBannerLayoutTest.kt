package com.dsh

import com.dsh.fcl.androidlauncher.R
import com.dsh.ui.sandboxBannerTextRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * fix/banner-layout：内置 WebView 顶部「无沙箱」横幅的回归测试（源码/资源级 + 纯函数行为级）。
 *
 * 真机 fix24 的现象：`activity_dsh_webview.xml` 里 `sandbox_banner` 是 match_parent 宽的
 * 覆盖层（贴 parent 顶、声明在 WebView 之后），压住了 dsh 页面顶栏的返回/侧栏/标题按钮；
 * 误触它还会跳到外壳全局设置 tab。
 *
 * 本文件钉住修复的四个面：
 * 1. **布局**：WebView 用 0dp + 四边约束，top 约束到 sandbox_banner 的 bottom；banner 默认
 *    gone、自身只占 wrap_content 一行、top→parent 不依赖 WebView；progress 也跟到 banner 下沿。
 *    （GONE 时 ConstraintLayout 把 banner 收成一个点、其 bottom 锚点在 parent 顶部 ⇒ WebView 仍
 *    铺满全屏。这是框架行为，这里的断言是"布局声明本身没有退回覆盖写法"。）
 * 2. **点击**：banner 点击监听里用 `runningInstanceId()` 取当前运行实例，走
 *    `intentForInstanceReorder(this, id, DshInstanceDetailPage.TAB_CONFIG)`；拿不到 id 才回落
 *    `intentForTab(this, DshShellHost.TAB_SETTINGS)`。
 * 3. **文案语义**：纯函数 [sandboxBannerTextRes] 区分「无隔离但未开启」（dsh_sandbox_banner）与
 *    「已开启 danger-full-access」（dsh_sandbox_banner_enabled）；非 NONE 不显示。
 * 4. **三语资源**：两个横幅 key 三语非空、英文基准不含中文、两条文案不同。
 *
 * ## 诚实标注
 * 这是 JVM 单测，不执行 Android 布局测量；「GONE 后 WebView 真能铺满」「点击真的打开配置页」
 * 需真机/模拟器验收。本文件守的是「声明与接线不被改回旧形态」。
 */
class R53SandboxBannerLayoutTest {

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val APP_NS = "http://schemas.android.com/apk/res-auto"
        const val LAYOUT_REL = "FCL/src/main/res/layout/activity_dsh_webview.xml"
        const val ACTIVITY_REL = "FCL/src/main/java/com/dsh/ui/DshWebViewActivity.kt"
        val THREE_LOCALES = listOf("values/strings.xml", "values-zh/strings.xml", "values-zh-rTW/strings.xml")
        val STRING_RE = Regex("""<string name="([^"]+)"([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            if (File(dir, LAYOUT_REL).isFile) return dir
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("找不到仓库根（从 ${System.getProperty("user.dir")} 向上未找到 $LAYOUT_REL）")
    }

    private fun read(rel: String): String {
        val f = File(repoRoot(), rel)
        assertTrue("缺少文件 $rel", f.isFile)
        return f.readText()
    }

    private fun parseStrings(rel: String): Map<String, String> =
        STRING_RE.findAll(read("FCL/src/main/res/$rel")).associate { m ->
            m.groupValues[1] to m.groupValues[3].replace("\\'", "'")
        }

    /** 从 `signature` 所在处起切出第一个平衡花括号块（R51SandboxWiringTest.braceBody 同款）。 */
    private fun braceBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        if (start < 0) throw AssertionError("找不到 `$signature` —— 被改名或删了？")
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

    // ===== 1. 布局 =====

    private fun parseLayout(): org.w3c.dom.Element {
        val xml = read(LAYOUT_REL)
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        return doc.documentElement
    }

    private fun childrenByTag(root: org.w3c.dom.Element, tag: String): List<org.w3c.dom.Element> {
        val nodes = root.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
    }

    private fun androidAttr(el: org.w3c.dom.Element, local: String): String? =
        el.getAttributeNS(ANDROID_NS, local).takeIf { it.isNotEmpty() }

    private fun appAttr(el: org.w3c.dom.Element, local: String): String? =
        el.getAttributeNS(APP_NS, local).takeIf { it.isNotEmpty() }

    @Test
    fun webViewIsConstrainedBelowBannerWithScreenFillingAnchors() {
        val root = parseLayout()
        assertEquals("根容器必须是 FCLConstraintLayout", "com.tungsten.fcllibrary.component.view.FCLConstraintLayout", root.tagName)
        val webViews = childrenByTag(root, "WebView")
        assertEquals("应恰有一个 WebView", 1, webViews.size)
        val web = webViews.single()
        assertEquals("@+id/web_view", androidAttr(web, "id"))
        assertEquals("WebView 宽必须是 0dp 约束尺寸（不再 match_parent）", "0dp", androidAttr(web, "layout_width"))
        assertEquals("WebView 高必须是 0dp 约束尺寸（不再 match_parent）", "0dp", androidAttr(web, "layout_height"))
        assertEquals(
            "WebView 顶必须约束到横幅下沿（不覆盖横幅、不被横幅覆盖）",
            "@id/sandbox_banner",
            appAttr(web, "layout_constraintTop_toBottomOf")
        )
        assertEquals("WebView 底→parent", "parent", appAttr(web, "layout_constraintBottom_toBottomOf"))
        assertEquals("WebView 左→parent", "parent", appAttr(web, "layout_constraintStart_toStartOf"))
        assertEquals("WebView 右→parent", "parent", appAttr(web, "layout_constraintEnd_toEndOf"))
        assertNull("WebView 不得再有 top→parent 的覆盖写法", appAttr(web, "layout_constraintTop_toTopOf"))
    }

    @Test
    fun bannerOccupiesOwnRowAtTopAndIsGoneByDefault() {
        val root = parseLayout()
        val banners = childrenByTag(root, "TextView").filter { androidAttr(it, "id") == "@+id/sandbox_banner" }
        assertEquals("应恰有一个 sandbox_banner TextView", 1, banners.size)
        val b = banners.single()
        assertEquals("横幅默认必须 GONE（未确认无沙箱时不占位）", "gone", androidAttr(b, "visibility"))
        assertEquals("横幅只占自身一行高度", "wrap_content", androidAttr(b, "layout_height"))
        assertEquals("横幅贴 parent 顶", "parent", appAttr(b, "layout_constraintTop_toTopOf"))
        assertEquals("横幅左→parent", "parent", appAttr(b, "layout_constraintStart_toStartOf"))
        assertEquals("横幅右→parent", "parent", appAttr(b, "layout_constraintEnd_toEndOf"))
        assertNull("横幅不得约束底边拉伸自己", appAttr(b, "layout_constraintBottom_toBottomOf"))
        assertNull("横幅不得约束底→parent 撑满高度", appAttr(b, "layout_constraintBottom_toTopOf"))
    }

    @Test
    fun progressBarAnchorsBelowBannerNotOverIt() {
        val root = parseLayout()
        val bars = childrenByTag(root, "com.tungsten.fcllibrary.component.view.FCLProgressBar").filter {
            androidAttr(it, "id") == "@+id/progress"
        }
        assertEquals(1, bars.size)
        val p = bars.single()
        assertEquals("@id/sandbox_banner", appAttr(p, "layout_constraintTop_toBottomOf"))
        assertNull("进度条不能再 top→parent（横幅可见时会压在横幅上）", appAttr(p, "layout_constraintTop_toTopOf"))
    }

    // ===== 2. 点击与 render 接线（源码级） =====

    @Test
    fun bannerClickOpensRunningInstanceConfigWithFallback() {
        val activity = read(ACTIVITY_REL)
        val click = braceBody(activity, "findViewById<View>(R.id.sandbox_banner).setOnClickListener")
        assertTrue(
            "点击必须取当前运行实例 id（runningInstanceId）",
            click.contains("DshRuntime.runningInstanceId()")
        )
        assertTrue(
            "必须用 intentForInstanceReorder 跳当前实例配置页 TAB_CONFIG（与确认框同款，不销毁本页）",
            Regex("""DshMainActivity\.intentForInstanceReorder\(\s*this,\s*id,\s*DshInstanceDetailPage\.TAB_CONFIG\s*\)""")
                .containsMatchIn(click)
        )
        assertTrue(
            "拿不到运行实例 id 时退回原 TAB_SETTINGS 行为",
            click.contains("DshMainActivity.intentForTab(this, com.dsh.ui.shell.DshShellHost.TAB_SETTINGS)")
        )
        // 兜底必须在 id == null 分支里（不能把 TAB_SETTINGS 当默认路径）
        assertTrue("必须有 id 判空分支", Regex("""if\s*\(\s*id\s*!=\s*null\s*\)""").containsMatchIn(click))
    }

    @Test
    fun renderDistinguishesDangerFullAccessFromVerdictOnly() {
        val activity = read(ACTIVITY_REL)
        val render = braceBody(activity, "private fun render(")
        assertTrue("render 仍要读 verdict", render.contains("readSandboxVerdict(runningId).level == SandboxLevel.NONE"))
        assertTrue(
            "render 必须用实例的 dangerFullAccess 标志区分两种文案，且经 DshInstances.byId(runningId) 取（纯内存）",
            render.contains("DshInstances.byId(runningId)?.dangerFullAccess == true")
        )
        assertTrue(
            "render 必须调用纯函数 sandboxBannerTextRes 决定文案/显隐",
            render.contains("sandboxBannerTextRes(noSandbox, sandboxOptedIn)")
        )
        assertFalse("render 内不得新增其它磁盘读（只应有 readSandboxVerdict）", render.contains(".readText("))
    }

    // ===== 3. 纯函数行为 =====

    @Test
    fun sandboxBannerTextResMapsVerdictAndOptIn() {
        assertNull("非 NONE 且开关未开 → 不显示", sandboxBannerTextRes(noSandbox = false, dangerFullAccess = false))
        assertNull("非 NONE 即使开关为 true → 不显示（不生效）", sandboxBannerTextRes(noSandbox = false, dangerFullAccess = true))
        assertEquals(
            "NONE 但未开启 → 提醒文案",
            R.string.dsh_sandbox_banner,
            sandboxBannerTextRes(noSandbox = true, dangerFullAccess = false)
        )
        assertEquals(
            "NONE 且已开启 danger-full-access → 如实说明状态的文案",
            R.string.dsh_sandbox_banner_enabled,
            sandboxBannerTextRes(noSandbox = true, dangerFullAccess = true)
        )
        assertTrue(
            "两种可见文案必须是不同资源 key",
            sandboxBannerTextRes(true, false) != sandboxBannerTextRes(true, true)
        )
    }

    // ===== 4. 三语资源 =====

    @Test
    fun bannerCopyKeysExistInAllThreeLocales() {
        val keys = listOf("dsh_sandbox_banner", "dsh_sandbox_banner_enabled")
        THREE_LOCALES.forEach { rel ->
            val strings = parseStrings(rel)
            keys.forEach { key ->
                val body = strings[key]
                assertNotNull("$rel 缺少 @string/$key", body)
                assertTrue("$rel 的 @string/$key 为空", body!!.isNotBlank())
                assertFalse("$rel 的 @string/$key 不应带占位符（无参 getString 调用）", body.contains('%'))
            }
            assertTrue(
                "$rel 两条横幅文案不能相同（已开启与未开启必须可区分）",
                strings["dsh_sandbox_banner"] != strings["dsh_sandbox_banner_enabled"]
            )
        }
    }

    @Test
    fun englishBannerCopyHasNoChinese() {
        val cjk = Regex("""[一-鿿㐀-䶿]""")
        val en = parseStrings("values/strings.xml")
        listOf("dsh_sandbox_banner", "dsh_sandbox_banner_enabled").forEach { key ->
            val body = en[key]
            assertNotNull("英文基准缺少 @string/$key", body)
            assertFalse("@string/$key（英文基准）含中文字符：$body", cjk.containsMatchIn(body!!))
        }
    }

    @Test
    fun enabledBannerCopyDoesNotUseWarningTone() {
        // 已开启时必须如实说明状态（无沙箱/无隔离），不能只写「无沙箱」提醒。
        val en = parseStrings("values/strings.xml")
        val enabled = en["dsh_sandbox_banner_enabled"]!!
        assertTrue("英文已开启文案应说明 no isolation / without a sandbox 的运行状态", enabled.contains("no isolation", ignoreCase = true))
        assertTrue("英文已开启文案应指向查看实例设置（仍是点击入口）", enabled.contains("instance settings", ignoreCase = true))
        val zh = parseStrings("values-zh/strings.xml")["dsh_sandbox_banner_enabled"]!!
        assertTrue("简体已开启文案应说明无隔离运行", zh.contains("无隔离"))
        assertTrue("简体已开启文案应说明已开启", zh.contains("已开启"))
        val tw = parseStrings("values-zh-rTW/strings.xml")["dsh_sandbox_banner_enabled"]!!
        assertTrue("繁体已开启文案应说明無隔離執行", tw.contains("無隔離"))
        assertTrue("繁体已开启文案应说明已開啟", tw.contains("已開啟"))
    }
}
