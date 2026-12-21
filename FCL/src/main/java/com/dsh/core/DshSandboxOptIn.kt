package com.dsh.core

/**
 * P0-1：无沙箱设备（探测结论 NONE）上的显式风险开关判定（纯函数，JVM 可测）。
 *
 * 背景：dsh 默认权限模式 workspace-write 在找不到 bwrap/landlock 时**直接拒绝** bash 等命令
 * （fail closed，不是降级）。启动器不默认降低安全性：开关默认 false 时绝不下发
 * `DSH_PERMISSION_MODE`，dsh 仍按自己的默认 workspace-write 跑。
 *
 * 只有两件事同时成立才下发 `DSH_PERMISSION_MODE=danger-full-access`：
 * 1. 该实例的 [DshInstance.dangerFullAccess] 为 true（用户在实例设置里二次确认过）；
 * 2. 该实例的沙箱探测结论为 [SandboxLevel.NONE]（确实无隔离，且用户是在这个结论下确认的）。
 *
 * 结论 FULL / PARTIAL / UNKNOWN 时一律不下发：
 * - FULL / PARTIAL：设备有可用隔离，没有理由降级到无沙箱；
 * - UNKNOWN：还没有可信结论（缓存缺失、探测失败或刚被清掉），此时退回 dsh 默认的
 *   workspace-write（命令可能被拒，但这是安全的方向）。
 * 即使有人手改 manifest 把开关写成 true，只要结论不是 NONE，运行期也不会下发。
 */

const val DSH_PERMISSION_MODE_KEY = "DSH_PERMISSION_MODE"

/** dsh 的完全无沙箱权限模式值（与上游 cordis.patch.yml 的 DSH_PERMISSION_MODE 契约一致）。 */
const val DSH_PERMISSION_MODE_DANGER_FULL_ACCESS = "danger-full-access"

/**
 * 该探测结论下是否允许用户打开「无沙箱运行」开关。
 * 只有明确探到 NONE 才允许；UNKNOWN 不是「没有沙箱」，FULL/PARTIAL 已有隔离。
 */
fun canEnableDangerFullAccess(level: SandboxLevel): Boolean = level == SandboxLevel.NONE

/**
 * 决定这次启动要追加到 argvEnv 的权限模式变量。
 *
 * @return `enabled && level == NONE` 时恰有一项 `DSH_PERMISSION_MODE=danger-full-access`；
 *   其余所有组合（包括 enabled=false 的任何结论）返回空 map —— 调用方不得再自行补值。
 */
fun sandboxPermissionModeEnv(enabled: Boolean, level: SandboxLevel): Map<String, String> =
    if (enabled && canEnableDangerFullAccess(level)) {
        mapOf(DSH_PERMISSION_MODE_KEY to DSH_PERMISSION_MODE_DANGER_FULL_ACCESS)
    } else {
        emptyMap()
    }
