package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.MAX_AGENT_NETWORK_RETRIES
import com.galiais.agent.engine.PAUSE_RESUME_CONTINUATION_PROMPT
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.computeAgentRetryDelayMs
import com.galiais.agent.engine.isSyntheticNetworkContinuationPrompt
import com.galiais.agent.ui.COMPOSER_STOP_HOLD_DURATION_MS
import com.galiais.agent.ui.RunningHoldOutcome
import com.galiais.agent.ui.computeCenterCropBounds
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.extractDelegationRecallPreview
import com.galiais.agent.ui.extractSubagentRecallPreview
import com.galiais.agent.ui.resolveRunningButtonHoldOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RetryPauseRecallAndThemeTest {

    @Test
    fun retryScheduleSupportsTenStrictlyIncreasingAttemptsAndPauseContinuationGuard() {
        assertEquals(10, MAX_AGENT_NETWORK_RETRIES)
        var prev = 0L
        for (attempt in 0 until 10) {
            val delay = computeAgentRetryDelayMs(attempt)
            assertTrue("Attempt $attempt delay ($delay) must be > prev ($prev)", delay > prev)
            prev = delay
        }
        assertEquals(prev, computeAgentRetryDelayMs(99))
        assertTrue(isSyntheticNetworkContinuationPrompt(PAUSE_RESUME_CONTINUATION_PROMPT))
        assertFalse(isSyntheticNetworkContinuationPrompt("请继续帮我优化主题配色"))

        val pausedState = ConversationState(
            summary = ConversationSummary(ConversationKey(EngineKind.CODEX, "s1"), "测试", "", "/workspace", 12345L),
            paused = true,
            pausedAtMs = 12345L,
        )
        assertTrue(pausedState.paused)
        assertEquals(12345L, pausedState.pausedAtMs)
    }

    @Test
    fun extractsCleanRecallPreviewsForSubagentsAndDelegationsWhileFilteringBoilerplate() {
        // Launch boilerplate & bare UUIDs must NOT render as fake recall text
        val agyBoilerplate = TimelineItem.ToolCall(
            id = "call_1",
            name = "invoke_subagent",
            input = """{"Role":"Auditor"}""",
            result = """Created the following subagent: {"conversationId":"4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac"}""",
            status = ItemStatus.COMPLETED,
        )
        assertNull(extractSubagentRecallPreview(agyBoilerplate))

        val codexBareUuid = TimelineItem.ToolCall(
            id = "act_1",
            name = "子代理完成",
            input = "reviewer",
            result = "0194b1e8-1234-7000-8000-abcdef123456",
            status = ItemStatus.COMPLETED,
        )
        assertNull(extractSubagentRecallPreview(codexBareUuid))

        // Meaningful recalled result text is extracted cleanly
        val agyWithRecall = agyBoilerplate.copy(
            result = "## 审查结论\n发现 **2 处** 空指针隐患，已定位具体行号。",
        )
        val preview = extractSubagentRecallPreview(agyWithRecall)
        assertNotNull(preview)
        assertTrue(preview!!.contains("审查结论"))
        assertTrue(preview.contains("2 处"))
        assertFalse("Markdown markers should be cleaned for 2-line preview", preview.contains("##") || preview.contains("**"))

        // Delegation result strips [子代理元信息] footer
        val delegationResult = "已完成模块重构并通过 18 项单测。\n\n---\n[子代理元信息] agent=claude · session_id=abc123 · 耗时=14s"
        val delPreview = extractDelegationRecallPreview(delegationResult)
        assertEquals("已完成模块重构并通过 18 项单测。", delPreview)
    }

    @Test
    fun nanoBananaSignatureArtThemesRoundTripAndBundleAssetsCleanly() {
        val artIds = listOf("solbraid_aurora", "kyoto_washi", "cyber_atelier", "alpine_mist")
        assertTrue("ThemePresetCatalog must feature 艺术典藏 category", "艺术典藏" in ThemePresetCatalog.CATEGORIES)

        val repoRoot = listOf(File("."), File("..")).first { File(it, "app/src/main/assets/themes").isDirectory }
        for (artId in artIds) {
            val preset = ThemePresetCatalog.PRESETS.firstOrNull { it.id == artId }
            assertNotNull("Missing signature preset $artId", preset)
            assertEquals("艺术典藏", preset!!.category)
            assertEquals(artId, preset.config.backdropArt)
            assertEquals(preset.id, ThemePresetCatalog.matchPreset(preset.config)?.id)

            // JSON round-trip & sanitization
            val restored = ThemeConfig.fromJson(preset.config.toJson().toString())
            assertEquals(artId, restored.backdropArt)
            assertEquals(preset.config.backdropOpacity, restored.backdropOpacity, 0.001f)

            val design = designOf(restored, dark = restored.mode == "dark")
            assertEquals(artId, design.backdropArt)

            // Generated Nano Banana 3 JPEG asset must exist and be lightweight (< 250 KB)
            val asset = File(repoRoot, "app/src/main/assets/themes/$artId.jpg")
            assertTrue("Missing wallpaper asset ${asset.path}", asset.isFile)
            assertTrue("Asset $artId should be non-empty and compact (<250KB)", asset.length() in 5_000L..250_000L)
        }

        // Invalid backdropArt sanitizes safely to "none" and opacity clamps to 0.08..0.75
        val bad = ThemeConfig(backdropArt = "../evil", backdropOpacity = 9.9f).sanitized()
        assertEquals("none", bad.backdropArt)
        assertEquals(0.75f, bad.backdropOpacity, 0.0001f)

        // Custom user backdrop image: valid filename round-trips; traversal/empty falls back to "none"
        val customOk = ThemeConfig(
            backdropArt = ThemeConfig.BACKDROP_CUSTOM,
            customBackdropPath = "custom_1796910000000.jpg",
            backdropOpacity = 0.45f,
        ).sanitized()
        assertEquals(ThemeConfig.BACKDROP_CUSTOM, customOk.backdropArt)
        assertEquals("custom_1796910000000.jpg", customOk.customBackdropPath)
        val customRoundTrip = ThemeConfig.fromJson(customOk.toJson().toString())
        assertEquals(ThemeConfig.BACKDROP_CUSTOM, customRoundTrip.backdropArt)
        assertEquals("custom_1796910000000.jpg", customRoundTrip.customBackdropPath)
        assertEquals(0.45f, customRoundTrip.backdropOpacity, 0.001f)

        val customTraversal = ThemeConfig(
            backdropArt = ThemeConfig.BACKDROP_CUSTOM,
            customBackdropPath = "../secret.jpg",
        ).sanitized()
        assertEquals("none", customTraversal.backdropArt)
        assertEquals("", customTraversal.customBackdropPath)

        val customEmpty = ThemeConfig(backdropArt = ThemeConfig.BACKDROP_CUSTOM, customBackdropPath = "").sanitized()
        assertEquals("none", customEmpty.backdropArt)

        // Center-crop math keeps top visual focal region anchored at y=0
        val (off, sz) = computeCenterCropBounds(720, 1280, 1080f, 1920f)
        assertEquals(0, off.y)
        assertEquals(1080, sz.width)
        assertEquals(1920, sz.height)
    }

    @Test
    fun sourceGuardsVerifyPauseResumeCompactDelegationAndRecallUi() {
        val repoRoot = listOf(File("."), File("..")).first { File(it, "app/src/main/java/com/galiais/agent/engine/ConversationRepository.kt").isFile }
        val repoSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/engine/ConversationRepository.kt").readText()
        assertTrue(repoSrc.contains("fun pause(key: ConversationKey)"))
        assertTrue(repoSrc.contains("fun resumePaused(key: ConversationKey"))
        assertTrue(repoSrc.contains("fun clearPaused(key: ConversationKey)"))

        val composerSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/ChatComposerBar.kt").readText()
        assertTrue(composerSrc.contains("contentDescription = \"轻按暂停，长按3秒停止\""))
        assertTrue(composerSrc.contains("contentDescription = \"继续执行\""))
        assertEquals(3_000L, COMPOSER_STOP_HOLD_DURATION_MS)
        assertEquals(RunningHoldOutcome.PAUSE, resolveRunningButtonHoldOutcome(heldMs = 180L, completedHold = false, releasedInside = true))
        assertEquals(RunningHoldOutcome.PAUSE, resolveRunningButtonHoldOutcome(heldMs = 2_999L, completedHold = false, releasedInside = true))
        assertEquals(RunningHoldOutcome.STOP, resolveRunningButtonHoldOutcome(heldMs = 3_000L, completedHold = false, releasedInside = true))
        assertEquals(RunningHoldOutcome.STOP, resolveRunningButtonHoldOutcome(heldMs = 3_120L, completedHold = true, releasedInside = false))
        assertEquals(RunningHoldOutcome.CANCELLED, resolveRunningButtonHoldOutcome(heldMs = 800L, completedHold = false, releasedInside = false))

        val diffSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/DiffView.kt").readText()
        assertTrue("DiffView must isolate action bar into scrollable DiffHeaderActionChip row", diffSrc.contains("DiffHeaderActionChip") && diffSrc.contains("horizontalScroll(rememberScrollState())"))
        assertTrue("DiffHeaderActionChip must prevent vertical char wrapping", diffSrc.contains("softWrap = false"))

        val timelineSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/TimelineItems.kt").readText()
        assertTrue(timelineSrc.contains("extractDelegationRecallPreview"))
        assertTrue(timelineSrc.contains("↩ 召回"))

        val turnTimelineSrc = File(repoRoot, "app/src/main/java/com/galiais/agent/ui/CodexTurnTimeline.kt").readText()
        assertTrue(turnTimelineSrc.contains("extractSubagentRecallPreview"))
        assertTrue(turnTimelineSrc.contains("↩ 召回"))
    }
}
