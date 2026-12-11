package com.dsh

import com.dsh.core.UrlScanner
import com.dsh.core.adoptionPortMatches
import com.dsh.core.webUiPortAllowed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 锐评 M1（2026-12-11 / fix/retro-review-gates）：**portOf 只信 URI 权威段，不再回退正则**。
 *
 * ## 缺陷（红队锐评实测）
 *
 * 旧 `UrlScanner.portOf` 在 `java.net.URI(url).port <= 0` 时回退 `ANY_URL` 正则，对**整个 URL**
 * （含 query）再扫一次端口：
 *
 * ```
 * portOf("http://127.0.0.1/img?u=http://x:3080/x") == 3080   // 旧实现
 * ```
 *
 * 而这个请求实际发往 80。用 `portOf` 判端口的所有门（[com.dsh.core.subresourceOriginAllowed]
 * 的回环分支与同源比较、[webUiPortAllowed]、[adoptionPortMatches]）会把 query 里内嵌 URL 的
 * 3080 当成请求端口，对 `expectedPort=3080` 的页面**放行** —— 端口走私。
 *
 * ## 修复
 *
 * 删掉正则回退，`portOf` 只信 `java.net.URI`（解析不出权威段端口 → `null`，调用方按**拒**处理）。
 * 与同文件 `hostOf` 的既有先例同构：**"只取 URI、不回退正则"**——回退会把"看起来像"的值
 * 当成解析结果，正是误采信。
 *
 * ## 为什么纯 JVM 就够
 *
 * `UrlScanner.portOf` / [adoptionPortMatches] / [webUiPortAllowed] 都是纯函数（无 Android
 * 依赖），行为级断言（后两个）与单函数断言（前者）都能真跑，不需要源码文本匹配。
 */
class R52PortOfAuthorityTest {
    // ------------------------------------------------------- 核心：query 端口不得走私

    /**
     * **缺陷本体回归**：authority 缺省端口时，query 里内嵌 URL 的端口**不得**被当成请求端口。
     * 修复前这条返回 3080（`ANY_URL` 在 query 里找到 `x:3080`），门对 expectedPort=3080 放行；
     * 修复后 URI 解析不出权威段端口 → `null` → 各门按拒处理。
     */
    @Test
    fun queryEmbeddedUrlPortIsNotSmuggledOut() {
        assertNull(
            "★ 锐评 M1 缺陷本体：query 里的 :3080 不是请求端口（实际发往 80），必须返回 null",
            UrlScanner.portOf("http://127.0.0.1/img?u=http://127.0.0.1:3080/x")
        )
    }

    /** 显式权威段端口不受 query 干扰 —— 正常路径不能被这次修复误伤。 */
    @Test
    fun explicitAuthorityPortWinsOverQueryNoise() {
        assertEquals(
            "authority 段有显式端口时必须照常返回，query 里别的端口不许干扰",
            3080,
            UrlScanner.portOf("http://127.0.0.1:3080/x?u=http://evil:9999/")
        )
    }

    /** 生产真实形态（`dsh web: http://127.0.0.1:3080/?token=…`）：显式端口照常解析。 */
    @Test
    fun productionShapeStillParses() {
        assertEquals(
            "带 token query 的生产 URL 端口解析不变（DshCoreLogicTest 同形态契约）",
            3080,
            UrlScanner.portOf("http://127.0.0.1:3080/?token=_Njyw6jc9b6IRyPvWOfHu8WHsSjfLlC_lsOetmwH1oQ")
        )
    }

    // ------------------------------------------------- 缺省端口不冒充（URI 口径取严）

    /** http 缺省 80：`portOf` 返回 null（缺省端口不得冒充显式端口被门当匹配依据）。 */
    @Test
    fun httpDefaultPortIsNotInvented() {
        assertNull(
            "无 :port 的 http URL 必须返回 null（缺省 80 不冒充；与 R34 的 portless 契约一致）",
            UrlScanner.portOf("http://127.0.0.1/x")
        )
    }

    /** https 缺省 443：同样 null —— `portOf` 从不做 scheme 补全。 */
    @Test
    fun httpsDefaultPortIsNotInvented() {
        assertNull(
            "https 无 :port 同样返回 null（443 缺省不冒充）",
            UrlScanner.portOf("https://127.0.0.1/x")
        )
    }

    // -------------------------------------------- 既有契约保持（DshCoreLogicTest 已钉）

    /**
     * 原"正则也救不了 → null"的契约保持不变：非 URL 文本与空串仍返回 null。
     * （[com.dsh.DshCoreLogicTest] `ignoresUnrelatedLines` 钉了 `"no url here"`，这里重复钉住
     * 是为了把 M1 后的语义在同一文件里自足地写全。）
     */
    @Test
    fun garbageAndEmptyStillReturnNull() {
        assertNull("非 URL 文本仍是 null（原契约）", UrlScanner.portOf("no url here"))
        assertNull("空串仍是 null（原契约）", UrlScanner.portOf(""))
    }

    // ------------------------------------------------ 行为级：走 portOf 的门必须同向

    /**
     * **行为级**：[adoptionPortMatches] 走同一个 `portOf`——query 走私 URL 不得被采信。
     *
     * 修复前：`portOf` 返回 3080 == expectedPort ⇒ true（认领路径被 query 端口骗过）；
     * 修复后：null ⇒ false。
     */
    @Test
    fun adoptionGateRejectsQuerySmuggledPort() {
        assertFalse(
            "认领端口门不得被 query 里内嵌 URL 的端口骗过（锐评 M1 行为级回归）",
            adoptionPortMatches("http://127.0.0.1/img?u=http://127.0.0.1:3080/x", 3080)
        )
    }

    /**
     * **行为级**：[webUiPortAllowed] 走同一个 `portOf`——同一条走私 URL 必须拒。
     *
     * 修复前：null（单参 host 门放行）× 端口 3080 == query 赃端口 ⇒ 整门放行；
     * 修复后：端口半边 null ⇒ false。
     */
    @Test
    fun webUiPortGateRejectsQuerySmuggledPort() {
        assertFalse(
            "WebView 端口门不得被 query 里内嵌 URL 的端口骗过（锐评 M1 行为级回归）",
            webUiPortAllowed("http://127.0.0.1/img?u=http://127.0.0.1:3080/x", 3080)
        )
    }
}
