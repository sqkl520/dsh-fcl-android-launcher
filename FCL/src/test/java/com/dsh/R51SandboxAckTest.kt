package com.dsh

import com.dsh.core.SandboxLevel
import com.dsh.core.sandboxAckNeeded
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R51：WebView「无沙箱」确认框的弹框判据（[sandboxAckNeeded]）。
 *
 * ## 为什么单独钉这个纯函数
 * 判据的调用点在 DshWebViewActivity.maybeWarnNoSandbox —— 那是 Android Activity，
 * 本项目 JVM 测试没有 Robolectric/Mockito（R49WebViewFixTest:26-28 明说 classpath 无两者），
 * Activity 侧不可测。于是判据被抽成 core 顶层纯函数（prefs 值注入式参数），
 * 这里钉它的**全部四元组边界**：
 *
 * - 只有 NONE 弹（UNKNOWN 是"暂无数据"，拿它吓人是错的——实例页隔离行与自检警告才是它的出口）；
 * - 同 rev 确认过不再弹（prefs 里存的就是该结论 rev）；
 * - rev 变了（PROBE_REV 递增重探）重新弹；
 * - rev 为 null（缓存缺失 / probe_rev 键缺失）时 confirmedRev 与 currentRev 同为 null
 *   ⇒ 相等 ⇒ 不弹 —— 缺 rev 的 NONE 近乎不存在，此时不打扰是可接受兜底。
 *
 * 判据写错的最坏走向是两个方向都可能出现：漏弹（NONE 从未告知）或骚扰弹
 * （每次 onPageFinished 都弹）。DshWebViewActivity 侧的"先写标记再弹"防叠框纪律
 * 依赖这里"同 rev 只弹一次"的语义成立。
 */
class R51SandboxAckTest {
    @Test
    fun noneWithoutConfirmationWarns() {
        assertTrue(sandboxAckNeeded(SandboxLevel.NONE, null, "4"))
        assertTrue(sandboxAckNeeded(SandboxLevel.NONE, "3", "4"))
    }

    @Test
    fun noneWithSameRevConfirmedDoesNotWarn() {
        assertFalse(sandboxAckNeeded(SandboxLevel.NONE, "4", "4"))
    }

    @Test
    fun nonNoneLevelsNeverWarn() {
        assertFalse(sandboxAckNeeded(SandboxLevel.FULL, null, "4"))
        assertFalse(sandboxAckNeeded(SandboxLevel.PARTIAL, null, "4"))
        // UNKNOWN：缓存缺失/探测失败 ≠ 确认无隔离，不弹
        assertFalse(sandboxAckNeeded(SandboxLevel.UNKNOWN, null, "4"))
    }

    @Test
    fun revChangeReWarns() {
        // 用户确认过 rev=3 的 NONE；PROBE_REV 升到 4 重探后仍 NONE ⇒ 重新面对一次
        assertTrue(sandboxAckNeeded(SandboxLevel.NONE, "3", "4"))
    }

    @Test
    fun nullRevOnBothSidesCountsAsConfirmed() {
        // 缓存缺失 / probe_rev 键缺失（rev=null）且 prefs 里也没存过（confirmedRev=null）：
        // 相等 ⇒ 已确认 ⇒ 不弹。同 rev 复弹的骚扰方向由这里挡住。
        assertFalse(sandboxAckNeeded(SandboxLevel.NONE, null, null))
    }

    @Test
    fun confirmedNullAgainstPresentRevWarns() {
        // 一侧 null 一侧有值：不相等 ⇒ 弹（rev 语义下这是"结论变了"）。
        assertTrue(sandboxAckNeeded(SandboxLevel.NONE, "4", null))
    }
}
