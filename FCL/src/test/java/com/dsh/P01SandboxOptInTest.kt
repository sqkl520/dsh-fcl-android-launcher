package com.dsh

import com.dsh.core.DshInstance
import com.dsh.core.DshInstances
import com.dsh.core.DshPaths
import com.dsh.core.ProotCommand
import com.dsh.core.SandboxLevel
import com.dsh.core.canEnableDangerFullAccess
import com.dsh.core.sandboxPermissionModeEnv
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * P0-1：无沙箱设备（verdict=none）上的显式风险开关（按实例，默认关）。
 *
 * 钉三件事：
 * 1. 纯判据 [sandboxPermissionModeEnv] / [canEnableDangerFullAccess]：只有
 *    「开关 true 且结论 NONE」才下发 DSH_PERMISSION_MODE=danger-full-access；
 *    默认 false 或结论非 NONE（FULL / PARTIAL / UNKNOWN）一个值都不加。
 * 2. 环境变量真的过得去：DSH_PERMISSION_MODE 在白名单里，且 Spec.toProcessBuilder()
 *    把它写进子进程环境（ProotCommand.build 的 argv 路径同样按 isAllowedEnvKey 过滤）。
 * 3. 持久化：Gson 往返保留字段；老 manifest 缺字段读出 false；parseManifest 不丢字段；
 *    经 DshInstances.updateConfig 改开关后落盘、且改别的字段不会把它冲掉。
 * 4. 源码级接线守卫：启动器只在 prepareLaunch 用纯判据拼 argvEnv；设置页确认后才写 true。
 */
class P01SandboxOptInTest {
    // ===== 1. 纯判据 =====

    @Test
    fun onlyEnabledAndNoneEmitsDangerFullAccess() {
        val env = sandboxPermissionModeEnv(enabled = true, level = SandboxLevel.NONE)
        assertEquals(1, env.size)
        assertEquals("danger-full-access", env["DSH_PERMISSION_MODE"])
        assertEquals(mapOf("DSH_PERMISSION_MODE" to "danger-full-access"), env)
    }

    @Test
    fun defaultOffNeverEmitsForAnyVerdict() {
        SandboxLevel.entries.forEach { level ->
            assertEquals(
                "开关 false（默认）时不得下发任何 DSH_PERMISSION_MODE（verdict=$level）",
                emptyMap<String, String>(),
                sandboxPermissionModeEnv(enabled = false, level = level)
            )
        }
    }

    @Test
    fun enabledButNonNoneVerdictNeverEmits() {
        listOf(SandboxLevel.FULL, SandboxLevel.PARTIAL, SandboxLevel.UNKNOWN).forEach { level ->
            assertEquals(
                "结论不是 NONE 时即使 manifest 被手改成 true 也不得下发（verdict=$level）",
                emptyMap<String, String>(),
                sandboxPermissionModeEnv(enabled = true, level = level)
            )
        }
    }

    @Test
    fun onlyNoneCanEnableTheSwitch() {
        assertTrue(canEnableDangerFullAccess(SandboxLevel.NONE))
        assertFalse(canEnableDangerFullAccess(SandboxLevel.FULL))
        assertFalse(canEnableDangerFullAccess(SandboxLevel.PARTIAL))
        assertFalse("UNKNOWN 不是「确认无沙箱」，不能打开", canEnableDangerFullAccess(SandboxLevel.UNKNOWN))
    }

    // ===== 2. 白名单 / 进程环境 =====

    @Test
    fun permissionModeIsAllowedAndReachesProcessEnvironment() {
        assertTrue(
            "DSH_PERMISSION_MODE 必须在 isAllowedEnvKey 白名单里，否则 argv 与 procEnv 两处过滤都会静默丢掉它",
            ProotCommand.isAllowedEnvKey("DSH_PERMISSION_MODE")
        )
        val env = sandboxPermissionModeEnv(enabled = true, level = SandboxLevel.NONE)
        val spec =
            ProotCommand.Spec(
                argv = listOf("/bin/true"),
                argvEnv = env,
                procEnv = emptyMap()
            )
        assertEquals(
            "Spec.toProcessBuilder() 必须把它写进子进程环境",
            "danger-full-access",
            spec.toProcessBuilder().environment()["DSH_PERMISSION_MODE"]
        )
        // 默认（不下发）时子进程环境里根本没有这个键
        val off =
            ProotCommand.Spec(
                argv = listOf("/bin/true"),
                argvEnv = sandboxPermissionModeEnv(enabled = false, level = SandboxLevel.NONE),
                procEnv = emptyMap()
            )
        assertFalse(off.toProcessBuilder().environment().containsKey("DSH_PERMISSION_MODE"))
    }

    @Test
    fun buildFiltersArgvEnvThroughTheSameWhitelist() {
        val src = mainSource("core/ProotCommand.kt")
        assertTrue(
            "ProotCommand.build 的 argv 路径必须按 isAllowedEnvKey 过滤 argvEnv（否则白名单只加了名字没接线）",
            src.contains("argvEnv.forEach { (k, v) -> if (isAllowedEnvKey(k)) add(\"\$k=\$v\") }")
        )
    }

    // ===== 3. 模型默认值与 manifest 往返 =====

    @Test
    fun modelDefaultsToFalse() {
        assertFalse("DshInstance.dangerFullAccess 默认必须为 false", DshInstance(id = "x", name = "x").dangerFullAccess)
    }

    @Test
    fun gsonRoundTripPreservesFlag() {
        val gson = Gson()
        val on = gson.toJson(DshInstance(id = "x", name = "x", dangerFullAccess = true))
        assertTrue("true 必须序列化进 JSON：$on", on.contains("\"dangerFullAccess\":true"))
        val back = gson.fromJson(on, DshInstance::class.java)
        assertTrue("往返后 true 不能丢", back.dangerFullAccess)

        val off = gson.toJson(DshInstance(id = "x", name = "x"))
        assertTrue("默认 false 也要落盘（显式写 false）", off.contains("\"dangerFullAccess\":false"))
    }

    @Test
    fun oldManifestWithoutFieldReadsAsFalse() {
        val old =
            """{"instances":[{"id":"inst-old","name":"old","dshVersion":"0.2.1","profile":"web","port":3080,"state":"READY"}],"selectedId":"inst-old"}"""
        val parsed = DshInstances.parseManifest(old)
        val p = parsed as DshInstances.ParsedManifest.Parsed
        assertEquals(1, p.instances.size)
        assertFalse("旧 manifest 缺 dangerFullAccess，读出必须是 false", p.instances[0].dangerFullAccess)

        // 直接 Gson 反序列化（无 Kotlin 默认值路径）也必须是基本类型默认 false
        val direct = Gson().fromJson("""{"id":"x","name":"x"}""", DshInstance::class.java)
        assertFalse("Gson 缺字段给 false，不是 null/true", direct.dangerFullAccess)
    }

    @Test
    fun parseManifestKeepsTrueFlag() {
        val on =
            """{"instances":[{"id":"inst-on","name":"on","state":"READY","dangerFullAccess":true}],"selectedId":null}"""
        val parsed = DshInstances.parseManifest(on) as DshInstances.ParsedManifest.Parsed
        assertEquals(1, parsed.instances.size)
        assertTrue("parseManifest 的字段级回填不得把 dangerFullAccess 冲掉", parsed.instances[0].dangerFullAccess)
        // 旁边的普通条目仍是 false
        val mixed =
            """{"instances":[{"id":"a","name":"a","state":"READY","dangerFullAccess":true},{"id":"b","name":"b","state":"READY"}]}"""
        val list = (DshInstances.parseManifest(mixed) as DshInstances.ParsedManifest.Parsed).instances
        assertEquals(listOf(true, false), list.map { it.dangerFullAccess })
    }

    // ===== 4. 经 DshInstances.updateConfig 持久化 =====

    @Test
    fun updateConfigPersistsFlagAndOtherEditsKeepIt() {
        val root = Files.createTempDirectory("dsh-p01-optin").toFile()
        val instancesRoot = File(root, "instances")
        val id = "inst-p01"
        try {
            assertTrue(instancesRoot.mkdirs())
            assertTrue(File(instancesRoot, id).mkdirs())
            val json = File(root, "instances.json")
            json.writeText(
                """{"instances":[{"id":"$id","name":"p01","dshVersion":"0.2.1","profile":"web","port":3080,"state":"READY"}],"selectedId":"$id"}"""
            )
            setUpPaths(instancesRoot)
            DshInstances.resetForTest()
            DshInstances.loadFrom(json)
            assertFalse("载入后默认关", DshInstances.byId(id)!!.dangerFullAccess)

            DshInstances.updateConfig(id, dangerFullAccess = true)
            assertTrue("updateConfig 后内存里应为 true", DshInstances.byId(id)!!.dangerFullAccess)
            val afterOn = awaitManifestText(root) { it.contains("\"dangerFullAccess\": true") || it.contains("\"dangerFullAccess\":true") }
            assertTrue("打开开关必须经 updateConfig 落盘：$afterOn", afterOn.isNotEmpty())
            val reOn = (DshInstances.parseManifest(afterOn) as DshInstances.ParsedManifest.Parsed).instances
            assertTrue("重新解析落盘清单仍是 true：$afterOn", reOn[0].dangerFullAccess)

            // 改别的字段（name）不得把开关冲回 false
            DshInstances.updateConfig(id, name = "renamed")
            assertTrue("改 name 不应清掉 dangerFullAccess", DshInstances.byId(id)!!.dangerFullAccess)
            val afterRename = awaitManifestText(root) { it.contains("renamed") }
            val reRename = (DshInstances.parseManifest(afterRename) as DshInstances.ParsedManifest.Parsed).instances
            assertTrue("改名落盘后开关仍为 true", reRename[0].dangerFullAccess)
            assertEquals("renamed", reRename[0].name)

            // 不传 dangerFullAccess 的 updateConfig 不得改它（null = 不改）
            DshInstances.updateConfig(id, port = 3081)
            assertTrue("不传开关时保持原值", DshInstances.byId(id)!!.dangerFullAccess)

            // 关闭直接写 false 并落盘
            DshInstances.updateConfig(id, dangerFullAccess = false)
            assertFalse("关闭后内存为 false", DshInstances.byId(id)!!.dangerFullAccess)
            val afterOff =
                awaitManifestText(root) { it.contains("\"dangerFullAccess\": false") || it.contains("\"dangerFullAccess\":false") }
            assertTrue("关闭也要落盘：$afterOff", afterOff.isNotEmpty())
            assertFalse(
                "重新解析落盘清单为 false",
                (DshInstances.parseManifest(afterOff) as DshInstances.ParsedManifest.Parsed).instances[0].dangerFullAccess
            )
        } finally {
            restorePaths()
            DshInstances.resetForTest()
            root.deleteRecursively()
        }
    }

    // ===== 5. 接线守卫（源码级，诚实标注：不是行为证据） =====

    @Test
    fun runtimeBuildsPermissionEnvFromPureDecision() {
        val src = mainSource("core/DshRuntime.kt")
        assertTrue(
            "prepareLaunch 必须用纯函数 sandboxPermissionModeEnv(instance.dangerFullAccess, readSandboxVerdict(...).level) 决定 env",
            Regex(
                """sandboxPermissionModeEnv\(\s*instance\.dangerFullAccess,\s*readSandboxVerdict\(instance\.id\)\.level\s*\)"""
            ).containsMatchIn(src)
        )
        assertTrue("argvEnv 必须拼上 permissionEnv（否则算了不用）", src.contains("val argvEnv = baseArgvEnv + permissionEnv"))
        assertTrue(
            "只允许在这一个纯判据处引入 danger-full-access 值（不得有写死的第二个下发点）",
            Regex("""["']danger-full-access["']""").findAll(src).count() == 0
        )
    }

    @Test
    fun settingsPageConfirmsBeforePersistingTrue() {
        val page = mainSource("ui/shell/DshInstanceSettingPage.kt")
        assertTrue("设置页必须有 DANGER_FULL_ACCESS 开关行", page.contains("Tag.DANGER_FULL_ACCESS"))
        assertTrue("打开必须走二次确认", page.contains("confirmEnableDangerFullAccess("))
        val confirmBody = braceBody(page, "private fun confirmEnableDangerFullAccess(")
        assertTrue("确认框必须是 ALERT 级", confirmBody.contains("FCLAlertDialog.AlertLevel.ALERT"))
        assertTrue("只有确认回调里才 updateConfig(dangerFullAccess = true)", confirmBody.contains("dangerFullAccess = true"))
        assertTrue("确认后要提示运行中重启生效（toastSaveOutcome 内调 toastRestartToApplyIfRunning）", confirmBody.contains("toastSaveOutcome("))
        val switchBody = braceBody(page, "private fun onSwitch(")
        assertTrue("关闭可直接写 false", switchBody.contains("dangerFullAccess = false"))
        assertTrue("打开不能绕过确认直接写 true", !switchBody.contains("dangerFullAccess = true"))
    }

    @Test
    fun webViewWarningStillUsesRevAckAndPointsAtInstanceSettings() {
        val activity = mainSource("ui/DshWebViewActivity.kt")
        assertTrue("仍须经 sandboxAckNeeded（rev 只弹一次）", activity.contains("sandboxAckNeeded("))
        assertTrue("新告警应带「去实例设置」入口", activity.contains("R.string.dsh_sandbox_none_go_settings"))
        assertTrue(
            "跳转必须落到实例详情的配置段",
            activity.contains("DshInstanceDetailPage.TAB_CONFIG")
        )
    }

    @Test
    fun newCopyExistsInAllLocales() {
        val keys =
            listOf(
                "dsh_sandbox_none_go_settings",
                "dsh_sandbox_none_enabled_message",
                "dsh_danger_full_access_title",
                "dsh_danger_full_access_desc",
                "dsh_danger_full_access_unavailable",
                "dsh_danger_full_access_inactive",
                "dsh_danger_full_access_confirm_message",
                "dsh_danger_full_access_confirm_action"
            )
        val cjk = Regex("""[一-鿿㐀-䶿]""")
        listOf("values/strings.xml", "values-zh/strings.xml", "values-zh-rTW/strings.xml").forEach { rel ->
            val file = resolveRes(rel) ?: throw AssertionError("找不到 $rel")
            val strings = parseStrings(file)
            keys.forEach { key ->
                val body = strings[key] ?: throw AssertionError("@string/$key 在 $rel 缺失")
                assertTrue("@string/$key 在 $rel 为空", body.isNotBlank())
                assertFalse("@string/$key 不应带占位符", body.contains('%'))
            }
            if (rel == "values/strings.xml") {
                keys.forEach { key ->
                    assertFalse("@string/$key 英文基准不应含中文", cjk.containsMatchIn(strings[key]!!))
                }
            }
        }
        // 主告警文案必须解释错配并指向有风险开关
        val en = parseStrings(resolveRes("values/strings.xml")!!)
        val msg = en["dsh_sandbox_none_message"]!!
        assertTrue("英文告警须说明默认 workspace-write 会拒命令", msg.contains("workspace-write"))
        assertTrue("英文告警须指向 danger-full-access 开关", msg.contains("danger-full-access"))
        val zh = parseStrings(resolveRes("values-zh/strings.xml")!!)["dsh_sandbox_none_message"]!!
        assertTrue("中文告警须说明默认 workspace-write 会拒命令", zh.contains("workspace-write"))
        assertTrue("中文告警须指向 danger-full-access 开关", zh.contains("danger-full-access"))
        assertTrue("中文告警须提示 token/API Key 风险", zh.contains("API Key"))
    }

    // ===== 工具 =====

    private fun mainSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 8) {
            val candidates =
                listOf(
                    File(dir, "FCL/FCL/src/main/java/com/dsh/$rel"),
                    File(dir, "FCL/src/main/java/com/dsh/$rel"),
                    File(dir, "src/main/java/com/dsh/$rel")
                )
            candidates.firstOrNull { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("找不到 FCL/src/main/java/com/dsh/$rel")
    }

    private fun resolveRes(rel: String): File? {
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

    private fun parseStrings(file: File): Map<String, String> {
        val re = Regex("""<string name="([^"]+)"([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        return re.findAll(file.readText()).associate { m ->
            m.groupValues[1] to m.groupValues[3].replace("\\'", "'")
        }
    }

    /** 切出从 `signature` 所在行起的第一个平衡花括号块（R51SandboxWiringTest 同款）。 */
    private fun braceBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        if (start < 0) throw AssertionError("找不到声明 `$signature`")
        val braceStart = text.indexOf('{', start)
        if (braceStart < 0) throw AssertionError("`$signature` 没有方法体")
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
        throw AssertionError("`$signature` 的花括号没有闭合")
    }

    private var savedPaths: Map<java.lang.reflect.Field, Any?> = emptyMap()

    private fun setUpPaths(instancesRoot: File) {
        savedPaths =
            DshPaths::class.java.declaredFields.associateWith { f ->
                f.isAccessible = true
                runCatching { f.get(DshPaths) }.getOrNull()
            }

        fun set(name: String, value: Any) {
            val f = DshPaths::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(DshPaths, value)
        }
        val root = instancesRoot.parentFile!!
        set("ROOT_DIR", root.absolutePath)
        set("ROOTFS_DIR", File(root, "rootfs").absolutePath)
        set("INSTANCES_DIR", instancesRoot.absolutePath)
        set("INSTANCES_MANIFEST", File(root, "instances.json").absolutePath)
        set("SCRIPTS_DIR", File(root, "scripts").absolutePath)
        set("NPM_CACHE_DIR", File(root, "npm-cache").absolutePath)
        set("LOG_FILE", File(root, "logs/runtime.log").absolutePath)
        set("TARBALL_CACHE_DIR", File(root, "tarballs").absolutePath)
        set("TMP_DIR", File(root, "tmp").absolutePath)
        set("isLoaded", true)
    }

    private fun restorePaths() {
        savedPaths.forEach { (f, v) ->
            f.isAccessible = true
            runCatching { f.set(DshPaths, v) }
        }
        savedPaths = emptyMap()
    }

    private fun manifestTextOf(root: File): String {
        val target = File(root, "instances.json")
        val tmp = File(root, "instances.json.tmp")
        // Windows JVM 上 renameTo 不能覆盖已存在的目标，writeManifest 会保留完整的 .tmp 并抛错
        // （见既有 DshInstancesPersistenceTest 的同一处理）；取较新的那一份，两个平台读同一结果。
        val targetText = if (target.isFile) runCatching { target.readText() }.getOrDefault("") else ""
        val tmpText = if (tmp.isFile) runCatching { tmp.readText() }.getOrDefault("") else ""
        return when {
            tmp.isFile && (!target.isFile || tmp.lastModified() >= target.lastModified()) -> tmpText
            else -> targetText
        }
    }

    private fun awaitManifestText(root: File, timeoutMs: Long = 8_000, predicate: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            last = manifestTextOf(root)
            if (last.isNotEmpty() && predicate(last)) return last
            Thread.sleep(25)
        }
        return last
    }
}
