package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ServiceTierOption
import com.galiais.agent.engine.TokenUsage
import com.galiais.agent.engine.fs.RootFsDaemon
import com.galiais.agent.engine.reconcileOfficialConversationModelAfterAccountSwitch
import com.galiais.agent.ui.AccountTierTone
import com.galiais.agent.ui.accountTierLabel
import com.galiais.agent.ui.accountTierTone
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AccountTierAndModelSyncTest {
    @get:Rule val temp = TemporaryFolder()

    private val repo = generateSequence(File(".").canonicalFile) { it.parentFile }
        .first { File(it, "runtime/run-linux.sh").isFile }

    @Test
    fun tierLabelsAndTonesNormalizeAllProviders() {
        assertEquals("Ultra", accountTierLabel("g1-ultra-tier"))
        assertEquals("Ultra", accountTierLabel("Google AI Ultra"))
        assertEquals(AccountTierTone.PREMIUM, accountTierTone("Ultra"))

        assertEquals("Pro", accountTierLabel("g1-pro-tier"))
        assertEquals("Pro", accountTierLabel("Google AI Pro"))
        assertEquals(AccountTierTone.PAID, accountTierTone("Pro"))

        assertEquals("Free", accountTierLabel("free-tier"))
        assertEquals("Free", accountTierLabel("legacy-tier"))
        assertEquals(AccountTierTone.STANDARD, accountTierTone("Free"))

        assertEquals("Max 20x", accountTierLabel("default_claude_max_20x"))
        assertEquals("Max 5x", accountTierLabel("default_claude_max_5x"))
        assertEquals("Max", accountTierLabel("max"))
        assertEquals(AccountTierTone.PREMIUM, accountTierTone("Max 20x"))

        assertEquals("Plus", accountTierLabel("plus"))
        assertEquals(AccountTierTone.PAID, accountTierTone("Plus"))

        assertEquals("", accountTierLabel("Antigravity"))
        assertEquals("", accountTierLabel("null"))
        assertEquals("", accountTierLabel(null))
    }

    @Test
    fun accountSwitchReconcilesOfficialSessionModelAndPreservesCustomAndRunning() {
        val key = ConversationKey(EngineKind.of("antigravity"), "conv-1")
        val summary = ConversationSummary(key = key, title = "Test", preview = "", cwd = "/home/agent/workspace", updatedAt = 1L)
        val freeModels = listOf(
            ModelOption(
                id = "gemini-3-flash",
                label = "Gemini 3 Flash",
                isDefault = true,
                efforts = listOf("low", "medium", "high"),
                defaultEffort = "medium",
                serviceTiers = listOf(ServiceTierOption("flex", "Flex")),
            ),
        )

        val official = ConversationState(
            summary = summary,
            providerId = null,
            running = false,
            model = "claude-opus-4-6-thinking",
            effort = "high",
            serviceTier = "priority",
            tokenUsage = TokenUsage(totalTokens = 5_000L, inputTokens = 4_000L, contextWindow = 200_000L),
        )
        val updated = reconcileOfficialConversationModelAfterAccountSwitch(
            state = official,
            newModels = freeModels,
            explicitDefaultModel = "gemini-3-flash",
            explicitDefaultEffort = "medium",
            forceAdoptDefault = true,
        )
        assertNotNull(updated)
        assertEquals("gemini-3-flash", updated!!.model)
        assertEquals("medium", updated.effort)
        assertNull(updated.serviceTier)
        assertEquals(1_048_576L, updated.tokenUsage?.contextWindow)

        // Custom-provider session must remain untouched
        val custom = official.copy(providerId = "custom-provider-1")
        assertNull(
            reconcileOfficialConversationModelAfterAccountSwitch(
                state = custom,
                newModels = freeModels,
                explicitDefaultModel = "gemini-3-flash",
                forceAdoptDefault = true,
            ),
        )

        // Running session must remain untouched
        val running = official.copy(running = true)
        assertNull(
            reconcileOfficialConversationModelAfterAccountSwitch(
                state = running,
                newModels = freeModels,
                explicitDefaultModel = "gemini-3-flash",
                forceAdoptDefault = true,
            ),
        )
    }

    @Test
    fun androidSecurityAndCompatibilityAuditRegressions() {
        val rootFs = File(repo, "app/src/main/java/com/galiais/agent/engine/fs/RootFsDaemon.kt").readText()
        assertFalse("RootFsDaemon must not use bare exec 7< (broken by mksh FD_CLOEXEC)", rootFs.contains("exec 7<"))
        assertFalse("RootFsDaemon must not use bare exec 8< (broken by mksh FD_CLOEXEC)", rootFs.contains("exec 8<"))
        assertFalse("RootFsDaemon must use Toybox-compatible stat -L -c", rootFs.contains("stat -Lc"))
        assertTrue("RootFsDaemon must include Toybox fallback for mv -fT", rootFs.contains("mv -fT --"))
        assertTrue("RootFsDaemon must include Toybox fallback for ln -T", rootFs.contains("set -C; cat --"))

        val target = temp.newFile("demo.txt").apply { writeText("v1") }
        val work = temp.newFolder("work")
        val proc = ProcessBuilder(
            "sh", "-c",
            "__target=\$1\n__work=\$2\n" + RootFsDaemon.backupBeforeCommitScript,
            "test", target.path, work.path,
        ).redirectErrorStream(true).start()
        assertEquals(proc.inputStream.bufferedReader().readText(), 0, proc.waitFor())
        assertEquals("v1", File(temp.root, "demo.txt.bak").readText())

        val keepAlive = File(repo, "app/src/main/java/com/galiais/agent/RuntimeKeepAliveManager.kt").readText()
        assertTrue(keepAlive.contains("self-update-watchdog.sh"))
        assertTrue(keepAlive.contains("base64 -d"))
        assertTrue(keepAlive.contains("unzip -p \$apk"))

        val vmService = File(repo, "app/src/main/java/com/galiais/agent/VmRuntimeService.kt").readText()
        val prootGuestSection = vmService.substringAfter("private fun copyProotGuestAssets()").substringBefore("private fun copyRuntimeAsset(")
        assertTrue(prootGuestSection.contains("env-pty-bridge.mjs"))
        assertTrue(prootGuestSection.contains("terminal-hub.mjs"))

        val mobile = File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileUseEngine.kt").readText()
        assertTrue(mobile.contains("RuntimeKeepAliveManager.trustedHostScriptCommand"))
        assertTrue(mobile.contains("mFocusedApp="))
        assertFalse(mobile.contains("SolbraidAccessibilityService.instance!!.dumpUiTree"))

        val mainActivity = File(repo, "app/src/main/java/com/galiais/agent/MainActivity.kt").readText()
        val onNewIntentSection = mainActivity.substringAfter("override fun onNewIntent").substringBefore("private fun handleIncomingShareIntent")
        assertTrue(onNewIntentSection.contains("writeSelfUpdateHealthHeartbeat"))
    }
}
