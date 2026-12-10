package com.dsh

import com.dsh.core.DshPaths
import com.dsh.core.SandboxLevel
import com.dsh.core.parseSandboxProbe
import com.dsh.core.readSandboxVerdict
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * R51：`parseSandboxProbe`（纯函数）+ `readSandboxVerdict`（读盘）的解析契约。
 *
 * ## 判据为什么只信 verdict= 字段
 * 结论（full/partial/none/unknown）由 start-dsh.sh 在探测段用**它手里的**原始值
 * （`_bwrap_ok` / `_ll_rc` / `_probe_ok`）算出并写进缓存；Kotlin 侧只能读文件，
 * 在读文件时重算判据会出现"脚本判 none、Kotlin 判 unknown"的错位（PLAN §2）。
 * 所以本文件**只钉解析行为**：verdict= 的四种合法取值 + 缺键/未知值/缺行/乱码的兜底。
 * "bwrap=present 但 userns=DENIED 必须判 none"是**脚本侧**的合取判据
 * （start-dsh.sh `_bwrap_ok=1` 唯一来源是 present 且 unshare 成功；§12 的 vc 用例钉它）——
 * 用例 9 演示的是：哪怕缓存原始数据如此，解析器照样只信 verdict=，不擅自升级成 full。
 *
 * ## UNKNOWN 覆盖的三路（全部有用例）
 * 文件不存在 / verdict 键缺失（含半截文件与旧 rev 缓存）/ 取值不认识。
 * 与脚本侧 `probe_ok=0 -> unknown` 对应：**不许谎报 none**，两种方向的安全剧场都被挡住。
 */
class R51SandboxProbeTest {
    // ===== readSandboxVerdict 的磁盘前置：反射 set DshPaths（INSTANCES_DIR 是 lateinit）=====
    //
    // R2-TESTS §6.1 / R49InstallPathDivergenceTest 的同一处境：JVM 单测没有 Context，
    // 不会调 loadPaths()，直接读 INSTANCES_DIR 抛 UninitializedPropertyAccessException。
    // 用反射把字段设进临时目录，@After 复原 —— DshPaths 是进程级单例，漏了会把
    // 后面的用例带红（最难查的那种）。

    private var savedPaths: Map<java.lang.reflect.Field, Any?> = emptyMap()
    private var tmpRoot: File? = null
    private var instancesDir: File? = null

    @Before
    fun setUpDshPaths() {
        val root =
            java.nio.file.Files
                .createTempDirectory("dsh-r51-paths")
                .toFile()
        tmpRoot = root
        savedPaths =
            DshPaths::class.java.declaredFields
                .associateWith { f ->
                    f.isAccessible = true
                    runCatching { f.get(DshPaths) }.getOrNull()
                }

        fun set(name: String, value: Any) {
            val f = DshPaths::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(DshPaths, value)
        }
        instancesDir = File(root, "instances")
        set("ROOT_DIR", root.absolutePath)
        set("ROOTFS_DIR", File(root, "rootfs").absolutePath)
        set("INSTANCES_DIR", instancesDir!!.absolutePath)
        set("INSTANCES_MANIFEST", File(root, "instances.json").absolutePath)
        set("SCRIPTS_DIR", File(root, "scripts").absolutePath)
        set("NPM_CACHE_DIR", File(root, "npm-cache").absolutePath)
        set("LOG_FILE", File(root, "logs/runtime.log").absolutePath)
        set("TARBALL_CACHE_DIR", File(root, "tarballs").absolutePath)
        set("TMP_DIR", File(root, "tmp").absolutePath)
        set("isLoaded", true)
        instancesDir!!.mkdirs()
    }

    @After
    fun tearDownDshPaths() {
        savedPaths.forEach { (f, v) ->
            f.isAccessible = true
            runCatching { f.set(DshPaths, v) }
        }
        savedPaths = emptyMap()
        runCatching { tmpRoot?.deleteRecursively() }
        tmpRoot = null
        instancesDir = null
    }

    /** 往假实例的 home 里写一份缓存文件（路径必须走 DshPaths.instanceHome 本尊）。 */
    private fun writeCache(instanceId: String, text: String) {
        val home = DshPaths.instanceHome(instanceId)
        home.mkdirs()
        File(home, ".sandbox-probe").writeText(text)
    }

    /** 本轮真机（bwrap=absent）形状的完整 10 键缓存。 */
    private val fullRev4Cache =
        "probed_at=2026-12-08T12:34:56Z\n" +
            "probe_rev=4\n" +
            "kernel=4.14.141+\n" +
            "bwrap=absent\n" +
            "landlock_rc=na\n" +
            "dot_stat=0:1681929\n" +
            "userns=na\n" +
            "bwrap_ok=0\n" +
            "probe_ok=1\n" +
            "verdict=none\n"

    // ===== 1. 完整 rev4 缓存 =====

    @Test
    fun fullRev4CacheParsesAllKeys() {
        val v = parseSandboxProbe(fullRev4Cache)
        assertEquals(SandboxLevel.NONE, v.level)
        // 全部 10 键都进 raw（详情/日志要用原始值）
        assertEquals(10, v.raw.size)
        assertEquals("4.14.141+", v.raw["kernel"])
        assertEquals("absent", v.raw["bwrap"])
        assertEquals("1", v.raw["probe_ok"])
        // probedAt 是 ISO 字面量、rev 是 "4"
        assertEquals("2026-12-08T12:34:56Z", v.probedAt)
        assertEquals("4", v.rev)
    }

    // ===== 2. verdict 值域 → 枚举 =====

    @Test
    fun verdictValuesMapToLevels() {
        assertEquals(
            SandboxLevel.FULL,
            parseSandboxProbe(fullRev4Cache.replace("verdict=none", "verdict=full")).level
        )
        assertEquals(
            SandboxLevel.PARTIAL,
            parseSandboxProbe(fullRev4Cache.replace("verdict=none", "verdict=partial")).level
        )
        assertEquals(SandboxLevel.NONE, parseSandboxProbe(fullRev4Cache).level)
    }

    // ===== 3. 旧 rev3 缓存（6 键，无 verdict）⇒ UNKNOWN —— 本缺陷回归钉 =====

    @Test
    fun legacyRev3CacheWithoutVerdictIsUnknown() {
        // PROBE_REV=3 时代 start-dsh.sh 只写 6 键；存量安装升级 APK 后第一次读到它。
        // 缺 verdict 键 ⇒ UNKNOWN（不许因为"其他键都在"就猜一个结论）。
        val legacy =
            "probed_at=2026-11-20T10:00:00Z\n" +
                "probe_rev=3\n" +
                "kernel=4.14.141+\n" +
                "bwrap=absent\n" +
                "landlock_rc=na\n" +
                "dot_stat=0:1681929\n"
        val v = parseSandboxProbe(legacy)
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        assertEquals("3", v.rev)
    }

    // ===== 4. verdict= 未知取值 ⇒ UNKNOWN =====

    @Test
    fun unknownVerdictValueIsUnknown() {
        val v = parseSandboxProbe(fullRev4Cache.replace("verdict=none", "verdict=hardened"))
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        // 原始值仍进 raw，排查时能看到脚本到底写了什么
        assertEquals("hardened", v.raw["verdict"])
    }

    // ===== 5. 空串 / 纯乱码 ⇒ UNKNOWN 且 raw 为空 =====

    @Test
    fun emptyTextIsUnknownWithEmptyRaw() {
        val v = parseSandboxProbe("")
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        assertTrue("空文本的 raw 必须是空表", v.raw.isEmpty())
        assertNull(v.probedAt)
        assertNull(v.rev)
    }

    @Test
    fun garbageWithoutEqualsIsUnknownWithEmptyRaw() {
        val v = parseSandboxProbe("这不是缓存文件\nrandom noise\n##\n===")
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        assertTrue("无 '=' 的行全部丢弃", v.raw.isEmpty())
        // "===" 行：indexOf('=')==0 ⇒ i<=0 丢弃，不算键
    }

    // ===== 6. 半截文件（probe_rev=4 有、verdict 行缺）⇒ UNKNOWN =====

    @Test
    fun truncatedCacheMissingVerdictLineIsUnknown() {
        // tmp+mv 之前的旧写法（{} > file 是 O_TRUNC）被低内存 SIGKILL 留下的半截文件。
        // 新鲜度判据（mtime+probe_rev）不校验键完整性 —— 这类文件会通过缓存判据被读到。
        val truncated =
            "probed_at=2026-12-08T12:34:56Z\n" +
                "probe_rev=4\n" +
                "kernel=4.14.141+\n" +
                "bwrap=absent\n"
        val v = parseSandboxProbe(truncated)
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        assertEquals("4", v.rev)
    }

    // ===== 7. probed_at=unknown ⇒ probedAt=null（原始值仍在 raw）=====

    @Test
    fun probedAtLiteralUnknownBecomesNull() {
        val v = parseSandboxProbe(fullRev4Cache.replace("probed_at=2026-12-08T12:34:56Z", "probed_at=unknown"))
        assertNull("脚本 date 失败兜底字面量 unknown 归 null", v.probedAt)
        assertEquals("unknown", v.raw["probed_at"])
    }

    // ===== 8. 值里含 '=' 或空格 ⇒ 按第一个 '=' 切分不丢值 =====

    @Test
    fun valueWithEqualsAndSpacesSurvivesFirstEqualsSplit() {
        // dot_stat 探测失败时值是 stat 的错误文本（"Not a directory" 之类），可能含空格；
        // 其他键值也可能撞上 '='。解析按第一个 '=' 切分，其余 '=' 全归值。
        val v = parseSandboxProbe("dot_stat=Not a directory: x=1\nverdict=none\n")
        assertEquals("Not a directory: x=1", v.raw["dot_stat"])
        assertEquals(SandboxLevel.NONE, v.level)
    }

    // ===== 9. 原始数据与 verdict 矛盾时，解析器只信 verdict= =====

    @Test
    fun parserTrustsVerdictFieldOverRawData() {
        // bwrap 二进制存在但 userns 被禁（本轮修的缺陷形态）。合取判据在脚本侧：
        // start-dsh.sh 只在 present && unshare 成功时写 bwrap_ok=1；§12 的 vc 用例钉判据。
        // 这里钉解析侧：只要脚本写的是 verdict=none，UI 就不得显示成 FULL。
        val cache =
            fullRev4Cache
                .replace("bwrap=absent", "bwrap=present")
                .replace("userns=na", "userns=DENIED")
                .replace("landlock_rc=na", "landlock_rc=125")
        val v = parseSandboxProbe(cache)
        assertEquals("判据在脚本侧算好；Kotlin 只信 verdict=", SandboxLevel.NONE, v.level)
        assertEquals("DENIED", v.raw["userns"])
        assertEquals("0", v.raw["bwrap_ok"])
    }

    // ===== 10/11. readSandboxVerdict：缺文件 / 读失败 =====

    @Test
    fun missingCacheFileIsUnknownWithEmptyRaw() {
        val v = readSandboxVerdict("inst-no-such-instance")
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        assertTrue(v.raw.isEmpty())
        assertNull(v.probedAt)
        assertNull(v.rev)
    }

    @Test
    fun unreadableCacheFileIsUnknown() {
        // File.readText 对目录抛 IOException ⇒ runCatching 兜成 UNKNOWN（不冒泡崩页面）。
        val home = DshPaths.instanceHome("inst-r51-dir")
        home.mkdirs()
        File(home, ".sandbox-probe").mkdirs()
        val v = readSandboxVerdict("inst-r51-dir")
        assertEquals(SandboxLevel.UNKNOWN, v.level)
        assertTrue(v.raw.isEmpty())
    }

    @Test
    fun readSandboxVerdictParsesWhatTheScriptWrote() {
        writeCache("inst-r51-full", fullRev4Cache)
        val v = readSandboxVerdict("inst-r51-full")
        assertEquals(SandboxLevel.NONE, v.level)
        assertEquals("4", v.rev)
        assertEquals("2026-12-08T12:34:56Z", v.probedAt)
    }
}
