package com.dsh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1：手机 guest 没有 pnpm 本体，插件安装器不能只靠 /opt/node22/bin 找到包管理器。
 *
 * 安装器在 dsh 进程里 execa('pnpm', ...)，子进程从 dsh 继承 PATH 和 COREPACK_*。
 * 这些断言钉住脚本中的装配；这里不冒充 arm64 guest 实跑，也不把首跑下载说成离线可用。
 */
class PnpmCorepackLaunchTest {
    private val script: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidates = listOf(
                File(dir, "FCL/src/main/assets/dsh/scripts/start-dsh.sh"),
                File(dir, "src/main/assets/dsh/scripts/start-dsh.sh")
            )
            candidates.firstOrNull { it.isFile }?.let { return@lazy it }
            dir = dir.parentFile
        }
        throw AssertionError("找不到 start-dsh.sh；请在仓库根或 FCL 目录下运行测试")
    }

    private val activeLines: List<String> by lazy {
        // 不能按 # 截断：${...:-$PWD}、${COREPACK_HOME:-} 里的 # 不是注释。
        script.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun indexOfLine(text: String): Int =
        activeLines.indexOfFirst { it == text }.also { assertTrue("脚本缺少有效行：$text", it >= 0) }

    @Test
    fun pnpmShimFollowsBundledBinariesAndPrecedesFallbackPath() {
        val nodePath = indexOfLine("PATH=\"/opt/node22/bin:\$PATH\"")
        val shim = indexOfLine("COREPACK_SHIMS=\"/opt/node22/lib/node_modules/corepack/shims\"")
        val guard = indexOfLine("if [ -x \"\$COREPACK_SHIMS/pnpm\" ] && ! command -v pnpm >/dev/null 2>&1; then")
        val append = indexOfLine("PATH=\"\$PATH:\$COREPACK_SHIMS\"")
        val exportPath = activeLines.withIndex().firstOrNull { it.index > append && it.value == "export PATH" }
        assertTrue("node/npm/npx 必须仍排在 corepack shims 前", nodePath < shim && shim < guard && guard < append)
        assertTrue("追加 PATH 后必须 export", exportPath != null)
        assertTrue("必须检查 shim 可执行，不能只查目录存在", activeLines.any { it.contains("[ -x \"\$COREPACK_SHIMS/pnpm\" ]") })
        assertTrue("已有 pnpm 时不能改写其解析优先级", activeLines.any { it.contains("! command -v pnpm") })
    }

    @Test
    fun corepackCacheDefaultsToInstancePrivateDirectoryAndCanBeOverridden() {
        val shims = indexOfLine("COREPACK_SHIMS=\"/opt/node22/lib/node_modules/corepack/shims\"")
        val cache = indexOfLine("if [ -z \"\${COREPACK_HOME:-}\" ]; then")
        val defaultCache = indexOfLine("COREPACK_HOME=\"\${INSTANCE_DIR:-\$PWD}/corepack\"")
        val exportCache = indexOfLine("export COREPACK_HOME")
        assertTrue("缓存配置在添加 shim 后，且须在 node 启动前", shims < cache && cache < defaultCache && defaultCache < exportCache)
        assertFalse("不能覆盖调用方显式提供的 COREPACK_HOME", activeLines.any { it.startsWith("COREPACK_HOME=") && !it.contains("INSTANCE_DIR") })
        assertFalse("不能使用共享 /tmp 作缓存", activeLines.any { it.contains("COREPACK_HOME") && it.contains("/tmp") })
    }

    @Test
    fun downloadPromptIsDisabledBeforeLaunch() {
        val prompt = indexOfLine("COREPACK_ENABLE_DOWNLOAD_PROMPT=0")
        val exportPrompt = indexOfLine("export COREPACK_ENABLE_DOWNLOAD_PROMPT")
        assertTrue(prompt < exportPrompt)
        assertTrue(activeLines.any { it.contains("COREPACK_ENABLE_DOWNLOAD_PROMPT=0") })
    }

    @Test
    fun defaultVersionIsPinnedToCorepackKnownGoodRelease() {
        val pin = indexOfLine("COREPACK_DEFAULT_TO_LATEST=0")
        val exportPin = indexOfLine("export COREPACK_DEFAULT_TO_LATEST")
        assertTrue(pin < exportPin)
    }
}
