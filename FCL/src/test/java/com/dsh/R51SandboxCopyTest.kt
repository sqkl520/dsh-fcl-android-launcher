package com.dsh

import com.dsh.core.SandboxLevel
import com.dsh.fcl.androidlauncher.R
import com.dsh.ui.DshInstanceSettingAdapter
import com.dsh.ui.shell.sandboxLevelColorRes
import com.dsh.ui.shell.sandboxLevelTitleRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R51：沙箱文案三语存在性 + 级别 → 文案/颜色映射 + 只读行的可构造性。
 *
 * ## 为什么要存在性测试
 * 13 条 dsh_sandbox_* + 1 条 dsh_setting_group_sandbox 都**没有占位符**
 * （唯一的占位符 key `dsh_sandbox_reprobe_done` 已登记 DshResourceFormatTest.callSites），
 * 所以 callSites 那张表覆盖不到它们；zh-rTW 又**没有**全量 parity 门禁（存量本就不齐），
 * 漏加一个语系今天不会被任何测试发现 —— 后果是"简体用户看到一个英文错误"。
 *
 * ## 断言的是"键存在且非空"，不是断言三语措辞相等
 * 三语是**翻译关系**不是同文（与 DshResourceFormatTest 的既有口径一致）。
 *
 * ## 映射用值断言
 * [sandboxLevelTitleRes] / [sandboxLevelColorRes] 是顶层纯函数（不碰 Android 运行时），
 * JVM 直接调用断言返回值。**故意不带 else** 的 when（编译期穷尽保护）意味着新增档位时
 * 这里与编译一起红 —— 双保险。
 */
class R51SandboxCopyTest {
    private companion object {
        val THREE_LOCALES = listOf("values/strings.xml", "values-zh/strings.xml", "values-zh-rTW/strings.xml")

        val STRING_RE = Regex("""<string name="([^"]+)"([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)

        fun parseStrings(file: File): Map<String, String> =
            STRING_RE.findAll(file.readText()).associate { m ->
                val name = m.groupValues[1]
                // \' 是 Android 资源里的转义写法，还原后再做非空断言
                val body = m.groupValues[3].replace("\\'", "'")
                name to body
            }

        /** 从测试运行目录向上找 `[FCL/[FCL/]]src/main/res/<rel>`（与 DshResourceFormatTest 同款）。 */
        fun resolve(rel: String): File? {
            System.getProperty("dsh.res")?.let { base ->
                val f = File(base, rel)
                if (f.isFile) return f
            }
            var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
            var depth = 0
            while (dir != null && depth < 8) {
                val candidates =
                    listOf(
                        File(dir, "FCL/FCL/src/main/res/$rel"),
                        File(dir, "FCL/src/main/res/$rel"),
                        File(dir, "src/main/res/$rel")
                    )
                candidates.firstOrNull { it.isFile }?.let { return it }
                dir = dir.parentFile
                depth++
            }
            return null
        }
    }

    /** C 包 6 键 + D 包 8 键（含组头）+ 横幅已开启语义 1 键 = 15 条全列，漏一条本测试红。 */
    private val sandboxKeys =
        listOf(
            "dsh_sandbox_level_row",
            "dsh_sandbox_level_full",
            "dsh_sandbox_level_partial",
            "dsh_sandbox_level_none",
            "dsh_sandbox_level_unknown",
            "dsh_sandbox_level_desc",
            "dsh_setting_group_sandbox",
            "dsh_sandbox_reprobe",
            "dsh_sandbox_reprobe_action",
            "dsh_sandbox_reprobe_desc",
            "dsh_sandbox_reprobe_done",
            "dsh_sandbox_none_title",
            "dsh_sandbox_none_message",
            "dsh_sandbox_banner",
            "dsh_sandbox_banner_enabled",
        )

    @Test
    fun sandboxCopyExistsInAllThreeLocales() {
        THREE_LOCALES.forEach { rel ->
            val file =
                resolve(rel)
                    ?: throw AssertionError("找不到 $rel（三语校验必须真的读到三份文件，不能跳过）")
            val strings = parseStrings(file)
            sandboxKeys.forEach { key ->
                val body =
                    strings[key]
                        ?: throw AssertionError("@string/$key 在 $rel 中缺失（三语文案必须齐全）")
                assertTrue("@string/$key 在 $rel 中是空的", body.isNotBlank())
            }
        }
    }

    /** 英文基准里必须**没有**中文（DshResourceFormatTest 同一守卫，这里只盖沙箱 14 条）。 */
    @Test
    fun englishBaselineHasNoChinese() {
        val cjk = Regex("""[一-鿿㐀-䶿]""")
        val file =
            resolve("values/strings.xml")
                ?: throw AssertionError("找不到英文基准资源")
        val strings = parseStrings(file)
        sandboxKeys.forEach { key ->
            val body =
                strings[key]
                    ?: throw AssertionError("@string/$key 在英文基准中缺失")
            assertTrue("@string/$key（英文基准）含中文字符：$body", !cjk.containsMatchIn(body))
        }
    }

    // ===== 级别 → 文案映射（值断言，四档逐个）=====

    @Test
    fun sandboxLevelTitleResMapsAllFourLevels() {
        assertEquals(R.string.dsh_sandbox_level_full, sandboxLevelTitleRes(SandboxLevel.FULL))
        assertEquals(R.string.dsh_sandbox_level_partial, sandboxLevelTitleRes(SandboxLevel.PARTIAL))
        assertEquals(R.string.dsh_sandbox_level_none, sandboxLevelTitleRes(SandboxLevel.NONE))
        assertEquals(R.string.dsh_sandbox_level_unknown, sandboxLevelTitleRes(SandboxLevel.UNKNOWN))
    }

    /** 四档必须映射到**四个不同**的 key —— 两档撞 key 时"完整"和"无"会说同一句话。 */
    @Test
    fun sandboxLevelTitlesAreDistinct() {
        val titles = SandboxLevel.entries.map { sandboxLevelTitleRes(it) }
        assertEquals("四个级别必须各有一句文案", titles.size, titles.distinct().size)
    }

    // ===== 级别 → 颜色映射：只有 NONE 用红色（#C62828/#FF8A80 暗色），其余 0 = 主题 autoTint =====

    @Test
    fun sandboxLevelColorResOnlyNoneIsRed() {
        assertEquals(R.color.dsh_log_error, sandboxLevelColorRes(SandboxLevel.NONE))
        assertEquals(0, sandboxLevelColorRes(SandboxLevel.FULL))
        assertEquals(0, sandboxLevelColorRes(SandboxLevel.PARTIAL))
        assertEquals(0, sandboxLevelColorRes(SandboxLevel.UNKNOWN))
    }

    // ===== 只读行可构造（嵌套 data class 可被 JVM 单独加载，先例 R31Fix224Test:50-51）=====

    /**
     * 与生产构造点同一形状（DshInstanceSettingPage.runRows 的沙箱行）：
     * `editable = false` 是"纯展示行"的判据 —— 适配器对它不挂点击监听，
     * onValue 的 SANDBOX_LEVEL 分支因此结构性不可达。构造结果直接钉这两个语义。
     */
    @Test
    fun sandboxRowValueIsConstructibleAndReadOnly() {
        val row =
            DshInstanceSettingAdapter.Row.Value(
                R.string.dsh_sandbox_level_row,
                R.string.dsh_sandbox_level_desc,
                { "" },
                DshInstanceSettingAdapter.Tag.SANDBOX_LEVEL,
                editable = false,
                valueColorRes = sandboxLevelColorRes(SandboxLevel.NONE)
            )
        assertFalse("沙箱行必须是只读行（editable=false）", row.editable)
        assertEquals(DshInstanceSettingAdapter.Tag.SANDBOX_LEVEL, row.tag)
        assertEquals("NONE 档的行值色必须是 dsh_log_error 红", R.color.dsh_log_error, row.valueColorRes)
        // value 是 lambda（取值函数），调用应返回构造时给的值
        assertEquals("", row.value())
    }
}
