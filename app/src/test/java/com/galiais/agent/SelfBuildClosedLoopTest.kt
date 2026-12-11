package com.galiais.agent

import com.galiais.agent.engine.mobile.DeferredInstallPhase
import com.galiais.agent.engine.mobile.PendingSelfBuildInstall
import com.galiais.agent.engine.mobile.SelfBuildInstallCoordinator
import com.galiais.agent.ui.interpolateSduiTemplate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

class SelfBuildClosedLoopTest {

    private fun resolveRepoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(cur, "runtime/components.json").isFile && File(cur, "app/src/main/java").isDirectory) {
                return cur
            }
            cur = cur.parentFile ?: return@repeat
        }
        error("Unable to locate Solbraid repository root from ${System.getProperty("user.dir")}")
    }

    /**
     * Android ART 使用 ICU 正则引擎，比标准 JVM java.util.regex 更严格：
     * - 字符类外未转义的 `{`（非合法 `{m}` / `{m,}` / `{m,n}` 量词）与未转义的 `}` 会直接抛出 PatternSyntaxException，
     *   在静态初始化字段中表现为运行时 ExceptionInInitializerError 闪退（即使 JVM 单测全部通过）。
     */
    private fun findAndroidIcuRegexViolation(pattern: String): String? {
        var inCharClass = false
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                if (i + 1 < pattern.length && pattern[i + 1] == 'Q') {
                    val endQ = pattern.indexOf("\\E", i + 2)
                    i = if (endQ >= 0) endQ + 2 else pattern.length
                    continue
                }
                i += 2
                continue
            }
            if (inCharClass) {
                if (ch == ']') inCharClass = false
                i++
                continue
            }
            when (ch) {
                '[' -> {
                    inCharClass = true
                    if (i + 1 < pattern.length && pattern[i + 1] == '^') i++
                    if (i + 1 < pattern.length && pattern[i + 1] == ']') i++
                    i++
                }
                '{' -> {
                    val tail = pattern.substring(i)
                    val quant = Regex("^\\{\\d+(?:,\\d*)?\\}").find(tail)
                    if (quant == null) {
                        return "unescaped '{' at index $i (must be '\\{' or valid quantifier)"
                    }
                    i += quant.value.length
                }
                '}' -> {
                    return "unescaped '}' at index $i (must be '\\}')"
                }
                else -> i++
            }
        }
        return null
    }

    private fun unescapeKotlinString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '$' -> sb.append('$')
                    else -> {
                        sb.append('\\').append(n)
                    }
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private data class ExtractedRegexLiteral(val pattern: String, val line: Int)

    /** 线性 O(n) 扫描 Kotlin 源码中的静态 Regex("...") / Pattern.compile("...") / "...".toRegex( 字面量，避免 JVM 正则深递归栈溢出。 */
    private fun extractStaticRegexLiterals(text: String): List<ExtractedRegexLiteral> {
        val results = mutableListOf<ExtractedRegexLiteral>()
        val rawTemplateRegex = Regex("\\$(?:\\{|[A-Za-z_])")
        val quotedTemplateRegex = Regex("(?<!\\\\)\\$(?:\\{|[A-Za-z_])")
        val n = text.length
        var i = 0
        var line = 1

        fun skipWhitespace(pos: Int): Int {
            var p = pos
            while (p < n && text[p].isWhitespace()) p++
            return p
        }

        fun readTripleString(start: Int): Pair<String, Int>? {
            if (!text.startsWith("\"\"\"", start)) return null
            val end = text.indexOf("\"\"\"", start + 3)
            if (end < 0) return null
            return text.substring(start + 3, end) to (end + 3)
        }

        fun readQuotedString(start: Int): Pair<String, Int>? {
            if (start >= n || text[start] != '"') return null
            var p = start + 1
            while (p < n) {
                val c = text[p]
                if (c == '\\') {
                    p += 2
                } else if (c == '"') {
                    return text.substring(start + 1, p) to (p + 1)
                } else if (c == '\n') {
                    return null
                } else {
                    p++
                }
            }
            return null
        }

        while (i < n) {
            val c = text[i]
            if (c == '\n') {
                line++
                i++
                continue
            }
            // 跳过单行与块注释
            if (c == '/' && i + 1 < n && text[i + 1] == '/') {
                val nl = text.indexOf('\n', i + 2)
                if (nl < 0) break
                i = nl
                continue
            }
            if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                val end = text.indexOf("*/", i + 2)
                if (end < 0) break
                line += text.substring(i, end + 2).count { it == '\n' }
                i = end + 2
                continue
            }

            // 1. 匹配 Regex(...) 或 Pattern.compile(...)
            val callLen = when {
                text.startsWith("Regex(", i) && (i == 0 || !text[i - 1].isLetterOrDigit() && text[i - 1] != '_') -> 6
                text.startsWith("Pattern.compile(", i) -> 16
                else -> 0
            }
            if (callLen > 0) {
                val argStart = skipWhitespace(i + callLen)
                val triple = readTripleString(argStart)
                if (triple != null) {
                    val (raw, nextPos) = triple
                    if (!rawTemplateRegex.containsMatchIn(raw)) {
                        results += ExtractedRegexLiteral(raw, line)
                    }
                    line += text.substring(i, nextPos).count { it == '\n' }
                    i = nextPos
                    continue
                }
                val quoted = readQuotedString(argStart)
                if (quoted != null) {
                    val (raw, nextPos) = quoted
                    if (raw.isNotEmpty() && !quotedTemplateRegex.containsMatchIn(raw)) {
                        results += ExtractedRegexLiteral(unescapeKotlinString(raw), line)
                    }
                    line += text.substring(i, nextPos).count { it == '\n' }
                    i = nextPos
                    continue
                }
            }

            // 2. 匹配 "..." .toRegex( 或 """...""" .toRegex(
            if (c == '"') {
                val startLine = line
                val triple = readTripleString(i)
                if (triple != null) {
                    val (raw, nextPos) = triple
                    val after = skipWhitespace(nextPos)
                    if (text.startsWith(".toRegex(", after) && !rawTemplateRegex.containsMatchIn(raw)) {
                        results += ExtractedRegexLiteral(raw, startLine)
                    }
                    line += text.substring(i, nextPos).count { it == '\n' }
                    i = nextPos
                    continue
                }
                val quoted = readQuotedString(i)
                if (quoted != null) {
                    val (raw, nextPos) = quoted
                    val after = skipWhitespace(nextPos)
                    if (text.startsWith(".toRegex(", after) && raw.isNotEmpty() && !quotedTemplateRegex.containsMatchIn(raw)) {
                        results += ExtractedRegexLiteral(unescapeKotlinString(raw), startLine)
                    }
                    i = nextPos
                    continue
                }
            }
            i++
        }
        return results
    }

    @Test
    fun allKotlinRegexLiteralsComplyWithAndroidIcuSyntax() {
        // 1. 直接验证曾引发点击会话闪退的 SduiExtendedNodes 模板正则可正常初始化与替换
        assertEquals(
            "Solbraid=42",
            interpolateSduiTemplate("{{user.name}}={{count}}", mapOf("user.name" to "Solbraid", "count" to 42)),
        )

        // 2. 全量扫描 app/src/main/java 下所有静态 Regex / Pattern.compile / .toRegex 字面量
        val repoRoot = resolveRepoRoot()
        val srcRoot = File(repoRoot, "app/src/main/java")
        val violations = mutableListOf<String>()
        var checkedCount = 0

        srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText(Charsets.UTF_8)
            val rel = file.relativeTo(repoRoot).path
            for (lit in extractStaticRegexLiterals(text)) {
                checkedCount++
                val icuErr = findAndroidIcuRegexViolation(lit.pattern)
                if (icuErr != null) {
                    violations += "$rel:${lit.line} -> $icuErr in pattern: ${lit.pattern}"
                } else {
                    runCatching { Pattern.compile(lit.pattern) }.onFailure { err ->
                        violations += "$rel:${lit.line} -> Pattern.compile failed: ${err.message}"
                    }
                }
            }
        }

        assertTrue("Expected to scan at least 50 static regexes, got $checkedCount", checkedCount >= 50)
        assertTrue(
            "Found Android ART ICU incompatible regexes:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun selfBuildScriptsAndManifestStayInSync() {
        val repoRoot = resolveRepoRoot()
        val manifest = JSONObject(File(repoRoot, "runtime/components.json").readText(Charsets.UTF_8))
        val runtimeFiles = manifest.getJSONArray("runtimeFiles").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }
        assertTrue("components.json must bundle self-build-apk.sh", "self-build-apk.sh" in runtimeFiles)
        assertTrue("components.json must bundle self-update-watchdog.sh", "self-update-watchdog.sh" in runtimeFiles)
        assertTrue("components.json must bundle sync-hot-runtime.sh", "sync-hot-runtime.sh" in runtimeFiles)
        assertTrue("components.json must bundle sync-hot-runtime-proot.sh", "sync-hot-runtime-proot.sh" in runtimeFiles)

        val buildScript = File(repoRoot, "runtime/self-build-apk.sh").readText(Charsets.UTF_8)
        assertTrue("self-build-apk.sh must read components.json for native hydration", buildScript.contains("runtime/components.json"))
        assertTrue("self-build-apk.sh must support Toolchain Center JDK", buildScript.contains(".galiais/toolchains/java/current"))
        assertTrue("self-build-apk.sh must pass release signing property", buildScript.contains("-PsolbraidReleaseSigningProperties="))
        assertTrue("self-build-apk.sh fallback must cover proot/talloc/shmem native libs", buildScript.contains("libproot*.so") && buildScript.contains("libtalloc.so"))

        val watchdogScript = File(repoRoot, "runtime/self-update-watchdog.sh").readText(Charsets.UTF_8)
        assertTrue("watchdog must clean staged cache APK copies", watchdogScript.contains("cleanup_staged_src"))
        assertTrue("watchdog must perform post-first-frame liveness check", watchdogScript.contains("post_pid="))
        assertTrue(
            "watchdog must recover stale update.lock with kernel flock and boot_id/owner verification",
            watchdogScript.contains("acquire_update_lock") &&
                watchdogScript.contains("flock -nx") &&
                watchdogScript.contains("owner_is_live") &&
                watchdogScript.contains("boot_id"),
        )

        val gradleKts = File(repoRoot, "app/build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue(
            "build.gradle.kts must not validate debug signing props as release keystore during debug builds",
            gradleKts.contains("if (buildingRelease) explicitSigningProp"),
        )
    }

    @Test
    fun selfBuildCoordinatorLifecycleAndStagedCleanup() = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("solbraid-sb-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = AtomicInteger(0)
            val notices = mutableListOf<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 60L,
                executeInstall = { executed.incrementAndGet() },
                onNotify = { synchronized(notices) { notices += it } },
            )

            val apk1 = File(tempDir, "solbraid-1.apk").apply { writeText("apk1") }
            val apk2 = File(tempDir, "solbraid-2.apk").apply { writeText("apk2") }

            coordinator.schedule(
                PendingSelfBuildInstall(
                    id = "job-1",
                    guestApkPath = "/home/agent/app-1.apk",
                    stagedApkPath = apk1.absolutePath,
                    fileName = "app-1.apk",
                    requireConfirmation = false,
                    details = "test-1",
                    phase = DeferredInstallPhase.WAITING_FOR_IDLE,
                ),
            )
            assertEquals(DeferredInstallPhase.WAITING_FOR_IDLE, coordinator.pendingInstall.value?.phase)

            // 覆盖排程必须自动清理前一个暂存 APK
            coordinator.schedule(
                PendingSelfBuildInstall(
                    id = "job-2",
                    guestApkPath = "/home/agent/app-2.apk",
                    stagedApkPath = apk2.absolutePath,
                    fileName = "app-2.apk",
                    requireConfirmation = false,
                    details = "test-2",
                    phase = DeferredInstallPhase.WAITING_FOR_IDLE,
                ),
            )
            assertFalse("Superseded staged APK should be deleted immediately", apk1.exists())
            assertTrue("Active staged APK should still exist", apk2.exists())

            // Agent 空闲后经过 settleDelayMs 自动触发执行并清空 pendingInstall
            busy.value = false
            repeat(30) {
                if (executed.get() > 0 && coordinator.pendingInstall.value == null) return@repeat
                delay(25L)
            }
            assertEquals(1, executed.get())
            assertNull(coordinator.pendingInstall.value)

            // 取消未执行任务时必须清理暂存 APK
            busy.value = true
            val apk3 = File(tempDir, "solbraid-3.apk").apply { writeText("apk3") }
            coordinator.schedule(
                PendingSelfBuildInstall(
                    id = "job-3",
                    guestApkPath = "/home/agent/app-3.apk",
                    stagedApkPath = apk3.absolutePath,
                    fileName = "app-3.apk",
                    requireConfirmation = true,
                    details = "test-3",
                    phase = DeferredInstallPhase.WAITING_FOR_IDLE,
                ),
            )
            assertTrue(coordinator.cancel(reason = "手动取消"))
            assertFalse("Cancelled staged APK must be deleted", apk3.exists())
            assertNull(coordinator.pendingInstall.value)
            assertTrue(notices.any { it.contains("手动取消") })
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
