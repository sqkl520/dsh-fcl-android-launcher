package com.dsh.core

import java.io.File

/** 沙箱隔离级别。UNKNOWN 覆盖三路：文件不存在 / 缺 verdict 键 / 取值不认识。 */
enum class SandboxLevel { FULL, PARTIAL, NONE, UNKNOWN }

data class SandboxVerdict(
    val level: SandboxLevel,
    // 缓存文件全部键值；verdict=unknown（probe_ok=0）与缺 verdict 键可经 raw 区分
    val raw: Map<String, String>,
    // ISO8601；脚本 date 失败兜底字面量 unknown，归 null
    val probedAt: String?,
    // probe_rev，"结论变了再确认"的判据
    val rev: String?,
)

/**
 * 纯函数：缓存文件文本 -> verdict。不碰磁盘，便于单测。
 * 判据只读脚本写的 verdict= 字段，不在 Kotlin 重算（PLAN §2）；
 * 对 rev 无感知——按 rev 白名单门控会让 PROBE_REV 递增一次就全体误判 UNKNOWN。
 * 行解析按第一个 '=' 切分（dot_stat 失败时值是含空格/等号的错误文本），无 '=' 的行丢弃。
 * 前置条件：readSandboxVerdict 需先 DshPaths.loadPaths（INSTANCES_DIR 是 lateinit）。
 */
fun parseSandboxProbe(text: String): SandboxVerdict {
    val raw =
        text
            .lineSequence()
            .mapNotNull { l ->
                val i = l.indexOf('=')
                if (i <= 0) null else l.substring(0, i) to l.substring(i + 1)
            }.toMap()
    val level =
        when (raw["verdict"]) {
            "full" -> SandboxLevel.FULL
            "partial" -> SandboxLevel.PARTIAL
            "none" -> SandboxLevel.NONE
            // 缺键与未知取值同路兜底，必须显式存在
            else -> SandboxLevel.UNKNOWN
        }
    return SandboxVerdict(level, raw, raw["probed_at"]?.takeIf { it != "unknown" }, raw["probe_rev"])
}

fun readSandboxVerdict(instanceId: String): SandboxVerdict {
    val f = File(DshPaths.instanceHome(instanceId), ".sandbox-probe")
    if (!f.isFile) return SandboxVerdict(SandboxLevel.UNKNOWN, emptyMap(), null, null)
    val text = runCatching { f.readText() }.getOrNull()
    if (text == null) return SandboxVerdict(SandboxLevel.UNKNOWN, emptyMap(), null, null)
    return parseSandboxProbe(text)
}

/**
 * 弹框判据：NONE 且该结论 rev 未确认过。可注入 prefs 值，JVM 可测。
 *
 * rev 用**相等**判"已确认过"（不是"过时"白名单）：同一个 rev 的 NONE 结论用户确认过一次
 * 就不再弹；PROBE_REV 变了（结论重算过）才重新面对一次。rev 为 null（缓存缺失 /
 * probe_rev 键缺失）时 confirmedRev 与 currentRev 同为 null ⇒ 相等 ⇒ 不弹 —— 缺 rev 的
 * NONE 缓存本来就近乎不存在（脚本总是写 probe_rev），此时不打扰是可接受的兜底。
 */
fun sandboxAckNeeded(level: SandboxLevel, confirmedRev: String?, currentRev: String?): Boolean =
    level == SandboxLevel.NONE && confirmedRev != currentRev
