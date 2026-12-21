package com.dsh

import com.dsh.ui.DshWebViewCompat
import com.dsh.ui.DshWebViewPolyfill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1（fix/webview-polyfill）：老 WebView document-start polyfill 的 JVM 单测。
 *
 * 纯逻辑（[DshWebViewPolyfill] 的判定与 origin 规则、[DshWebViewCompat.parseProbeResult] /
 * `probeItemIsPolyfilled`）直接调用；Android 侧接线（setupWebView/loadUrlChecked/
 * installDocumentStartPolyfill 的调用形态）用源码级断言，因为 JVM harness 没有可运行的
 * WebView/Context（同 R33/R49 的源码断言口径）。脚本行为本身在 Node 里另做过自检
 * （见回报），本仓没有 JS 测试环境，不在这里假装运行它。
 */
class DshWebViewPolyfillTest {

    // ---- 门禁判定：版本 × 注入结果 ------------------------------------------

    @Test
    fun gateIsSkippedFor114WhenPolyfillInjected() {
        assertFalse("114 + 注入成功 → 不应拦", DshWebViewPolyfill.webViewNeedsGate(114, true))
        assertTrue("114 + 未注入 → 仍走旧门禁", DshWebViewPolyfill.webViewNeedsGate(114, false))
        assertTrue("114 + 注入失败（false）→ 仍走旧门禁", DshWebViewPolyfill.webViewNeedsGate(114, false))
    }

    @Test
    fun gateBoundaryAtPolyfillMinimum() {
        assertFalse("100 是兼容层下限，含", DshWebViewPolyfill.webViewNeedsGate(100, true))
        assertTrue("99 低于下限，即使注入成功也拦", DshWebViewPolyfill.webViewNeedsGate(99, true))
        assertTrue("95 老设备照旧拦", DshWebViewPolyfill.webViewNeedsGate(95, true))
        assertTrue("0 照旧拦", DshWebViewPolyfill.webViewNeedsGate(0, true))
        assertFalse("119 原生满足", DshWebViewPolyfill.webViewNeedsGate(119, false))
        assertFalse("131 原生满足", DshWebViewPolyfill.webViewNeedsGate(131, false))
        assertTrue("null 版本：不静默放行（旧 unknown 契约）", DshWebViewPolyfill.webViewNeedsGate(null, true))
    }

    @Test
    fun polyfillCoversOnlyWithinRangeWithInjection() {
        assertTrue(DshWebViewPolyfill.polyfillCovers(114, true))
        assertTrue(DshWebViewPolyfill.polyfillCovers(100, true))
        assertFalse(DshWebViewPolyfill.polyfillCovers(114, false))
        assertFalse(DshWebViewPolyfill.polyfillCovers(99, true))
        assertFalse(DshWebViewPolyfill.polyfillCovers(null, true))
        // 119+ 不需要也不该声称"由 polyfill 覆盖"（原生已有）；ensureSupported 先走原生早退。
        assertFalse(DshWebViewPolyfill.polyfillCovers(119, true))
        assertEquals(100, DshWebViewPolyfill.MIN_POLYFILL_WEBVIEW_MAJOR)
        assertTrue(DshWebViewPolyfill.MIN_POLYFILL_WEBVIEW_MAJOR < DshWebViewCompat.MIN_WEBVIEW_MAJOR)
    }

    // ---- origin 规则：必须带实际端口，只限回环 --------------------------------

    @Test
    fun originRuleCarriesActualPortForDshUrl() {
        assertEquals(
            "http://127.0.0.1:38501",
            DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1:38501/?token=secret")
        )
        assertEquals(
            "http://localhost:3080",
            DshWebViewPolyfill.originRuleForUrl("http://localhost:3080/")
        )
        assertEquals(
            "https://127.0.0.1:8443",
            DshWebViewPolyfill.originRuleForUrl("https://127.0.0.1:8443/x")
        )
        // 无端口：只匹配默认 80，不是"任意端口"。保留规则但不能单靠它覆盖 38501。
        assertEquals("http://127.0.0.1", DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1/"))
        assertTrue(DshWebViewPolyfill.LOOPBACK_ORIGIN_RULES.contains("http://127.0.0.1"))
        assertTrue(DshWebViewPolyfill.LOOPBACK_ORIGIN_RULES.contains("http://localhost"))
        assertFalse("绝不允许全局通配", DshWebViewPolyfill.LOOPBACK_ORIGIN_RULES.contains("*"))
    }

    @Test
    fun originRuleRejectsNonLoopbackAndNonHttp() {
        assertNull(DshWebViewPolyfill.originRuleForUrl(null))
        assertNull(DshWebViewPolyfill.originRuleForUrl(""))
        assertNull(DshWebViewPolyfill.originRuleForUrl("http://example.com:38501/"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("https://192.168.1.5:3080/"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("file:///android_asset/x.html"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("javascript:alert(1)"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("data:text/html,hi"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1:38501.evil.com/"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("http://127.0.0.2:38501/"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1:0/"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1:70000/"))
        assertNull(DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1:abc/"))
        // 只取 authority 头段：token 里的特殊字符不影响规则
        assertEquals(
            "http://127.0.0.1:38501",
            DshWebViewPolyfill.originRuleForUrl("http://127.0.0.1:38501/?token=a%20b|c[d]")
        )
    }

    // ---- polyfill 脚本：缺失时才定义、标记、语法约束 ---------------------------

    @Test
    fun scriptGuardsEveryApiAndNeverOverwritesNative() {
        val s = DshWebViewPolyfill.SCRIPT
        for (api in listOf("withResolvers", "try", "any", "timeout", "groupBy", "parse", "canParse")) {
            assertTrue("脚本里没有 $api 的守卫", s.contains("'$api'"))
        }
        assertTrue(s.contains("typeof Promise.withResolvers !== 'function'"))
        assertTrue(s.contains("typeof AbortSignal.any !== 'function'"))
        assertTrue(s.contains("typeof AbortSignal.timeout !== 'function'"))
        assertTrue(s.contains("typeof Promise.try !== 'function'"))
        assertTrue(s.contains("typeof Object.groupBy !== 'function'"))
        assertTrue(s.contains("typeof Map.groupBy !== 'function'"))
        assertTrue(s.contains("typeof URL.parse !== 'function'"))
        assertTrue(s.contains("typeof URL.canParse !== 'function'"))
        assertTrue("每个 polyfill 要打不可枚举标记", s.contains("Object.defineProperty(fn, '__dshPolyfill'"))
        assertTrue("标记不能是 enumerable", s.contains("{ value: true }"))
        // 114 能解析的保守语法：不出现 ?? / ?. / class fields
        assertFalse("不能用 ??", s.contains("??"))
        assertFalse("不能用 ?.", s.contains("?."))
        assertFalse("不能用 class 语法", Regex("""\bclass\s""").containsMatchIn(s))
        // 外层 IIFE + 严格模式，且不向全局赋值
        assertTrue(s.trimStart().startsWith("(function () {"))
        assertTrue(s.trimEnd().endsWith("})();"))
        assertTrue(s.contains("'use strict';"))
    }

    @Test
    fun scriptImplementsSpecKeyPoints() {
        val s = DshWebViewPolyfill.SCRIPT
        // withResolvers：new this(...)、返回三件套、this 非函数抛 TypeError
        assertTrue(s.contains("var promise = new C("))
        assertTrue(s.contains("return { promise: promise, resolve: resolve, reject: reject };"))
        assertTrue(s.contains("typeof C !== 'function'"))
        // AbortSignal.any：预检 aborted、AbortController 实现、reason 兼容、监听器清理
        assertTrue(s.contains("if (list[i].aborted) {"))
        assertTrue(s.contains("new AbortController()"))
        assertTrue(s.contains("controller.abort(reason)"))
        assertTrue(s.contains("signal.reason"))
        assertTrue(s.contains("removeEventListener('abort'"))
        assertTrue(s.contains("AbortSignal.any: every item must be an AbortSignal"))
        // groupBy：null 原型 + __proto__ 安全
        assertTrue(s.contains("var groups = Object.create(null);"))
        assertTrue(s.contains("hasOwnProperty.call(groups, propertyKey)"))
    }

    @Test
    fun polyfilledApisListIsConsistent() {
        val list = DshWebViewPolyfill.POLYFILLED_APIS
        assertTrue(list.contains("Promise.withResolvers"))
        assertTrue(list.contains("AbortSignal.any"))
        assertTrue(list.contains("AbortSignal.timeout"))
        assertTrue(list.contains("Promise.try"))
        assertTrue(list.contains("Object.groupBy"))
        assertTrue(list.contains("Map.groupBy"))
        assertTrue(list.contains("URL.parse"))
        // 列表里每个短名都要在脚本里有对应实现/守卫
        assertTrue(DshWebViewPolyfill.SCRIPT.contains("'withResolvers'"))
        assertTrue(DshWebViewPolyfill.SCRIPT.contains("'canParse'"))
    }

    // ---- 诊断：区分原生 vs polyfilled（parseProbeResult 契约不变） -------------

    @Test
    fun probePolyfilledItemsAreRecognised() {
        assertTrue(DshWebViewCompat.probeItemIsPolyfilled("Promise.withResolvers (polyfilled)"))
        assertTrue(DshWebViewCompat.probeItemIsPolyfilled("AbortSignal.any (polyfilled)"))
        assertFalse(DshWebViewCompat.probeItemIsPolyfilled("Promise.withResolvers (needs 119+)"))
        assertFalse(DshWebViewCompat.probeItemIsPolyfilled("AbortSignal.any (needs 116+)"))
    }

    @Test
    fun parseProbeResultKeepsOldContractAndHandlesPolyfilled() {
        val sep = "\u0001"
        val raw = "\"Promise.withResolvers (polyfilled)${sep}AbortSignal.any (needs 116+)\""
        val got = DshWebViewCompat.parseProbeResult(raw)
        assertEquals(2, got.size)
        assertEquals("Promise.withResolvers (polyfilled)", got[0])
        assertEquals("AbortSignal.any (needs 116+)", got[1])
        assertTrue(DshWebViewCompat.probeItemIsPolyfilled(got[0]))
        assertFalse(DshWebViewCompat.probeItemIsPolyfilled(got[1]))
        // 旧契约不变
        assertEquals(0, DshWebViewCompat.parseProbeResult("").size)
        assertEquals(0, DshWebViewCompat.parseProbeResult("null").size)
        assertEquals(listOf("A"), DshWebViewCompat.parseProbeResult("\"A\""))
    }

    // ---- 源码级接线断言（JVM 里没有可运行的 WebView） -------------------------

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            listOf(
                File(dir, "FCL/src/main/java/com/dsh/$rel"),
                File(dir, "FCL/FCL/src/main/java/com/dsh/$rel"),
                File(dir, "src/main/java/com/dsh/$rel"),
            ).firstOrNull { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("找不到 $rel")
    }

    @Test
    fun installerUsesAndroidxDocumentStartApiWithExactOriginOnly() {
        val s = source("ui/DshWebViewPolyfill.kt")
        assertTrue(s.contains("WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)"))
        assertTrue(s.contains("WebViewCompat.addDocumentStartJavaScript("))
        assertTrue("只能传精确 originRule（不允许 *）", s.contains("setOf(originRule)"))
        assertTrue("不支持/抛异常要返回 false 并记日志", s.contains("return false"))
        assertTrue(s.contains("document-start polyfill install FAILED"))
        assertTrue(s.contains("DOCUMENT_START_SCRIPT unsupported"))
        assertTrue(s.contains("onFailure") || s.contains("getOrElse"))
    }

    @Test
    fun activityInjectsBeforeEveryLoadAndResetsOnNewInstance() {
        val a = source("ui/DshWebViewActivity.kt")
        assertTrue("setupWebView 要清空按实例的注入记录", a.contains("polyfilledOrigins.clear()"))
        val setup = a.indexOf("private fun setupWebView()")
        val clear = a.indexOf("polyfilledOrigins.clear()", setup)
        assertTrue(clear in (setup + 1) until a.indexOf("val settings = webView.settings", setup))
        val load = a.indexOf("private fun loadUrlChecked(")
        val ensure = a.indexOf("val polyfillInjected = ensurePolyfillFor(url)", load)
        val pass = a.indexOf("if (compatOk)", load)
        assertTrue("loadUrlChecked 里要调 ensurePolyfillFor(url)", ensure > load)
        assertTrue("注入必须在 compatOk 直通之前（重建后的新实例也要注入）", ensure in load until pass)
        assertTrue("要把注入结果传给 ensureSupported", a.contains("polyfillInjected = polyfillInjected,"))
        assertTrue("ensurePolyfillFor 要按 origin 去重", a.contains("polyfilledOrigins.contains(originRule)"))
        assertTrue("安装失败不得记为已注入", a.contains("if (installed) polyfilledOrigins.add(originRule)"))
        // 每次 setupWebView 都走（包括 recreateWebViewOrFail 里的 setupWebView()）
        val recreate = a.indexOf("private fun recreateWebViewOrFail()")
        val recreateSetup = a.indexOf("setupWebView()", recreate)
        assertTrue(recreateSetup > recreate)
        assertTrue(a.contains("DshWebViewPolyfillInstaller.install(webView, originRule)"))
    }

    @Test
    fun ensureSupportedSkipsGateWhenPolyfillCovers() {
        val c = source("ui/DshWebViewCompat.kt")
        assertTrue(c.contains("polyfillInjected: Boolean = false"))
        assertTrue(c.contains("if (DshWebViewPolyfill.polyfillCovers(major, polyfillInjected))"))
        val covers = c.indexOf("if (DshWebViewPolyfill.polyfillCovers(major, polyfillInjected))")
        val title = c.indexOf("R.string.dsh_webview_compat_unknown_title", covers)
        assertTrue("兼容层覆盖时的 onContinue 早退必须在弹框文案之前", covers in 1 until title)
        assertTrue("仍要保留 API 探测", c.contains("probeMissingApis(probeHost)"))
        assertTrue("polyfilled 项不能算 missing", c.contains("missing.filterNot { probeItemIsPolyfilled(it) }"))
        assertTrue("兼容层自动放行不得走置 compatOk 的 onContinue", c.contains("(onPolyfillContinue ?: onContinue)()"))
        val a = source("ui/DshWebViewActivity.kt")
        assertTrue("宿主必须为自动放行传不置 compatOk 的回调", a.contains("onPolyfillContinue = {"))
        val cb = a.indexOf("onPolyfillContinue = {")
        val body = a.substring(cb, minOf(a.length, cb + 160))
        assertFalse("onPolyfillContinue 里不得置 compatOk", body.contains("compatOk = true"))
    }
}
