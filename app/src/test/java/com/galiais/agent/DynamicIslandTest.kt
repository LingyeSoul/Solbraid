package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.PlanStep
import com.galiais.agent.engine.Question
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.island.DynamicIslandCapabilities
import com.galiais.agent.island.DynamicIslandConfig
import com.galiais.agent.island.DynamicIslandDesign
import com.galiais.agent.island.DynamicIslandNotificationAdapter
import com.galiais.agent.island.DynamicIslandRomSupport
import com.galiais.agent.island.DynamicIslandStateProjector
import com.galiais.agent.island.EffectiveIslandBackend
import com.galiais.agent.island.ISLAND_MODE_AUTO
import com.galiais.agent.island.ISLAND_MODE_NATIVE
import com.galiais.agent.island.ISLAND_MODE_OVERLAY
import com.galiais.agent.island.IslandCompletionBanner
import com.galiais.agent.island.IslandPhase
import com.galiais.agent.island.IslandRomFlavor
import com.galiais.agent.island.RomProbeInputs
import com.galiais.agent.ui.searchSettingsDestinations
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicIslandTest {

    private fun baseInputs() = RomProbeInputs(
        sdkInt = 36,
        manufacturer = "Google",
        brand = "google",
        displayId = "AP4A",
        hyperOsVersion = "",
        miuiVersion = "",
        oplusVersion = "",
        vivoVersion = "",
        oneUiVersion = "",
        magicVersion = "",
    )

    private fun sampleConv(
        id: String = "c1",
        engine: EngineKind = EngineKind.CODEX,
        title: String = "修复灵动岛",
        running: Boolean = true,
        items: List<TimelineItem> = emptyList(),
        plan: List<PlanStep> = emptyList(),
        updatedAt: Long = 10_000L,
        turnStartedAt: Long? = 5_000L,
        parent: ConversationKey? = null,
    ): ConversationState {
        val key = ConversationKey(engine, id)
        return ConversationState(
            summary = ConversationSummary(
                key = key,
                title = title,
                preview = "",
                cwd = "/home/agent/workspace",
                updatedAt = updatedAt,
                running = running,
                parent = parent,
            ),
            items = items,
            running = running,
            plan = plan,
            turnStartedAt = turnStartedAt,
        )
    }

    @Test
    fun detectsAllMajorRomFlavorsAccurately() {
        assertEquals(
            IslandRomFlavor.XIAOMI_HYPEROS,
            DynamicIslandRomSupport.detectRom(baseInputs().copy(manufacturer = "Xiaomi", hyperOsVersion = "OS3.0.1")).first,
        )
        assertEquals(
            IslandRomFlavor.OPPO_COLOROS,
            DynamicIslandRomSupport.detectRom(baseInputs().copy(manufacturer = "OnePlus", oplusVersion = "V16.0.0")).first,
        )
        assertEquals(
            IslandRomFlavor.VIVO_ORIGINOS,
            DynamicIslandRomSupport.detectRom(baseInputs().copy(manufacturer = "vivo", vivoVersion = "OriginOS 6")).first,
        )
        assertEquals(
            IslandRomFlavor.MEIZU_FLYME,
            DynamicIslandRomSupport.detectRom(baseInputs().copy(manufacturer = "meizu", displayId = "Flyme 12.0.1A")).first,
        )
        assertEquals(
            IslandRomFlavor.SAMSUNG_ONEUI,
            DynamicIslandRomSupport.detectRom(baseInputs().copy(manufacturer = "samsung", oneUiVersion = "80000")).first,
        )
        assertEquals(
            IslandRomFlavor.HONOR_MAGICOS,
            DynamicIslandRomSupport.detectRom(baseInputs().copy(manufacturer = "HONOR", magicVersion = "9.0")).first,
        )
        assertEquals(
            IslandRomFlavor.ANDROID_NATIVE,
            DynamicIslandRomSupport.detectRom(baseInputs()).first,
        )
    }

    @Test
    fun backendResolutionPrefersNativeIslandAndFallsBackCleanlyToOverlay() {
        val a16Ready = DynamicIslandCapabilities(
            sdkInt = 36,
            rom = IslandRomFlavor.OPPO_COLOROS,
            notificationsEnabled = true,
            supportsAndroid16LiveUpdates = true,
            canPostPromotedNotifications = true,
            canDrawOverlays = true,
        )
        val autoCfg = DynamicIslandConfig(enabled = true, mode = ISLAND_MODE_AUTO, overlayFallback = true)
        assertEquals(EffectiveIslandBackend.ANDROID_16_LIVE_UPDATES, a16Ready.resolveBackend(autoCfg))
        assertFalse(a16Ready.shouldShowOverlay(autoCfg, appInForeground = false, isPreview = false))
        assertTrue(a16Ready.shouldPostNativeNotification(autoCfg))

        val hyperReady = DynamicIslandCapabilities(
            sdkInt = 35,
            rom = IslandRomFlavor.XIAOMI_HYPEROS,
            notificationsEnabled = true,
            supportsHyperOsFocus = true,
            hasHyperOsFocusPermission = true,
        )
        assertEquals(EffectiveIslandBackend.XIAOMI_HYPER_ISLAND, hyperReady.resolveBackend(autoCfg))

        val flymeReady = DynamicIslandCapabilities(
            sdkInt = 34,
            rom = IslandRomFlavor.MEIZU_FLYME,
            notificationsEnabled = true,
            supportsFlymeLive = true,
        )
        assertEquals(EffectiveIslandBackend.MEIZU_FLYME_CAPSULE, flymeReady.resolveBackend(autoCfg))

        // 无原生权限时在 auto + overlayFallback 下自动切换悬浮灵动岛，且默认前台隐藏、后台/预览显示
        val fallbackCaps = DynamicIslandCapabilities(
            sdkInt = 35,
            rom = IslandRomFlavor.OPPO_COLOROS,
            notificationsEnabled = true,
            canDrawOverlays = true,
        )
        assertEquals(EffectiveIslandBackend.OVERLAY_FLOATING_ISLAND, fallbackCaps.resolveBackend(autoCfg))
        assertFalse(fallbackCaps.shouldShowOverlay(autoCfg, appInForeground = true, isPreview = false))
        assertTrue(fallbackCaps.shouldShowOverlay(autoCfg, appInForeground = false, isPreview = false))
        assertTrue(fallbackCaps.shouldShowOverlay(autoCfg, appInForeground = true, isPreview = true))

        // 仅原生模式绝不开启悬浮窗
        val nativeOnly = autoCfg.copy(mode = ISLAND_MODE_NATIVE)
        assertEquals(EffectiveIslandBackend.STANDARD_NOTIFICATION, fallbackCaps.resolveBackend(nativeOnly))
        assertFalse(fallbackCaps.shouldShowOverlay(nativeOnly, appInForeground = false, isPreview = false))

        // 强制悬浮模式在已授权时不重复发系统通知
        val overlayOnly = autoCfg.copy(mode = ISLAND_MODE_OVERLAY)
        assertEquals(EffectiveIslandBackend.OVERLAY_FLOATING_ISLAND, a16Ready.resolveBackend(overlayOnly))
        assertFalse(a16Ready.shouldPostNativeNotification(overlayOnly))

        // 总开关关闭时不渲染任何通道
        val disabled = autoCfg.copy(enabled = false)
        assertEquals(EffectiveIslandBackend.DISABLED, a16Ready.resolveBackend(disabled))
        assertFalse(a16Ready.shouldShowOverlay(disabled, appInForeground = false, isPreview = true))
        assertFalse(a16Ready.shouldPostNativeNotification(disabled))
    }

    @Test
    fun stateProjectorRespectsApprovalQuestionProgressAndCompletionPriority() {
        val convKey = ConversationKey(EngineKind.CODEX, "t1")
        val runningConv = sampleConv(
            id = "t1",
            running = true,
            items = listOf(
                TimelineItem.UserMessage("u1", "跑单测"),
                TimelineItem.CommandRun("cmd1", "./gradlew :app:testDebugUnitTest", null, "", null, ItemStatus.RUNNING),
            ),
            plan = listOf(
                PlanStep("分析代码", "completed"),
                PlanStep("实现适配", "completed"),
                PlanStep("运行单测", "in_progress"),
                PlanStep("构建 APK", "pending"),
            ),
        )
        val cfg = DynamicIslandConfig()

        // 1. 进行中任务：精确计算计划进度与短胶囊文本（<= 7 字符）
        val progressState = DynamicIslandStateProjector.project(
            conversations = mapOf(convKey to runningConv),
            requests = emptyList(),
            config = cfg,
            nowMs = 15_000L,
        )
        assertEquals(IslandPhase.TOOL_RUNNING, progressState.phase)
        assertEquals(50, progressState.progressPercent)
        assertEquals("2/4 步", progressState.stepSummary)
        assertTrue("Chip text too long: ${progressState.chipText}", progressState.chipText.length <= 7)
        assertTrue(progressState.subtitle.contains("gradlew"))

        // 2. 操作审批优先级高于进行中任务，并携带允许/拒绝句柄
        val approvalReq = PendingRequest.CommandApproval(
            engine = EngineKind.CODEX,
            requestId = "req-42",
            conversation = convKey,
            command = "rm -rf build/tmp",
            cwd = "/home/agent/workspace",
            reason = "清理构建缓存",
        )
        val approvalState = DynamicIslandStateProjector.project(
            conversations = mapOf(convKey to runningConv),
            requests = listOf(approvalReq),
            config = cfg,
            nowMs = 16_000L,
        )
        assertEquals(IslandPhase.APPROVAL, approvalState.phase)
        assertEquals("待审批", approvalState.chipText)
        val action = requireNotNull(approvalState.approvalAction)
        assertEquals("req-42", action.requestId)
        assertTrue(action.allowOnceSupported)

        // 3. 异步提问仅针对本次会话观察过的活跃会话触发，用户回复后自动解除
        val asyncQuestionConv = sampleConv(
            id = "t2",
            running = false,
            items = listOf(
                TimelineItem.UserMessage("u1", "加上灵动岛"),
                TimelineItem.AgentMessage(
                    id = "a1",
                    text = "请确认实现方案",
                    questions = listOf(Question("q1", "方案", "希望采用哪种灵动岛形态？", listOf("原生", "悬浮"), allowOther = true, secret = false)),
                ),
            ),
        )
        val ignoredHistory = DynamicIslandStateProjector.project(
            conversations = mapOf(asyncQuestionConv.summary.key to asyncQuestionConv),
            requests = emptyList(),
            config = cfg,
            sessionObservedKeys = emptySet(),
        )
        assertEquals(IslandPhase.IDLE, ignoredHistory.phase)

        val observedAsync = DynamicIslandStateProjector.project(
            conversations = mapOf(asyncQuestionConv.summary.key to asyncQuestionConv),
            requests = emptyList(),
            config = cfg,
            sessionObservedKeys = setOf(asyncQuestionConv.summary.key),
        )
        assertEquals(IslandPhase.QUESTION, observedAsync.phase)
        assertEquals("待回答", observedAsync.chipText)
        assertTrue(observedAsync.subtitle.contains("哪种灵动岛形态"))

        // 4. 短暂完成提示在过期后自动回归 IDLE
        val banner = IslandCompletionBanner(
            conversationKey = convKey,
            engineLabel = "Codex",
            conversationTitle = "修复灵动岛",
            failed = false,
            summary = "单元测试全部通过",
            elapsedMs = 12_000L,
            expiresAtMs = 20_000L,
        )
        val doneBefore = DynamicIslandStateProjector.project(
            conversations = emptyMap(),
            requests = emptyList(),
            config = cfg,
            completionBanner = banner,
            nowMs = 18_000L,
        )
        assertEquals(IslandPhase.COMPLETED, doneBefore.phase)
        assertEquals(100, doneBefore.progressPercent)

        val doneAfter = DynamicIslandStateProjector.project(
            conversations = emptyMap(),
            requests = emptyList(),
            config = cfg,
            completionBanner = banner,
            nowMs = 21_000L,
        )
        assertEquals(IslandPhase.IDLE, doneAfter.phase)
        assertNull(doneAfter.approvalAction)
    }

    @Test
    fun hyperIslandPayloadMatchesSchemaAndRespectsByteLimit() {
        val convKey = ConversationKey(EngineKind.CLAUDE, "c9")
        val runningConv = sampleConv(
            id = "c9",
            engine = EngineKind.CLAUDE,
            title = "非常长的会话标题".repeat(20),
            running = true,
            items = listOf(
                TimelineItem.ToolCall("tc1", "Bash", """{"command":"${"echo hello && ".repeat(40)}"}""", null, ItemStatus.RUNNING),
            ),
            plan = listOf(PlanStep("s1", "completed"), PlanStep("s2", "in_progress"), PlanStep("s3", "pending")),
        )
        val state = DynamicIslandStateProjector.project(
            conversations = mapOf(convKey to runningConv),
            requests = emptyList(),
            config = DynamicIslandConfig(),
            nowMs = 30_000L,
        )
        val jsonStr = DynamicIslandNotificationAdapter.buildHyperIslandParamJson(state)
        assertTrue("HyperIsland JSON exceeded 3072 bytes: ${jsonStr.toByteArray().size}", jsonStr.toByteArray().size < 3072)
        val root = JSONObject(jsonStr)
        val v2 = root.getJSONObject("param_v2")
        assertEquals(1, v2.getInt("protocol"))
        assertTrue(v2.getBoolean("updatable"))
        val island = v2.getJSONObject("param_island")
        assertEquals(1, island.getInt("islandProperty"))
        assertTrue(island.has("bigIslandArea"))
        assertTrue(island.has("smallIslandArea"))
        assertTrue(v2.has("baseInfo"))
        assertTrue(v2.getJSONObject("baseInfo").has("picInfo"))
        assertEquals(33, v2.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("miui.focus.pic_tracker", v2.getJSONObject("progressInfo").getString("picForward"))
    }

    @Test
    fun nativeCardCopyUsesTwoCleanLinesAndBrandMatchedAccent() {
        val convKey = ConversationKey(EngineKind.CLAUDE, "c10")
        val runningConv = sampleConv(
            id = "c10",
            engine = EngineKind.CLAUDE,
            title = "正在重构灵动岛适配",
            running = true,
            items = listOf(
                TimelineItem.CommandRun("cmd1", "./gradlew :app:testDebugUnitTest", null, "", null, ItemStatus.RUNNING),
            ),
            plan = listOf(
                PlanStep("s1", "completed"),
                PlanStep("s2", "completed"),
                PlanStep("s3", "in_progress"),
                PlanStep("s4", "pending"),
                PlanStep("s5", "pending"),
            ),
        )
        val runningState = DynamicIslandStateProjector.project(
            conversations = mapOf(convKey to runningConv),
            requests = emptyList(),
            config = DynamicIslandConfig(),
            nowMs = 20_000L,
        )
        val copy = DynamicIslandNotificationAdapter.formatNativeCardCopy(runningState)
        assertFalse("Title must strip redundant engine prefix: ${copy.title}", copy.title.startsWith("Claude Code"))
        assertTrue("Title should include compact step ratio without orphan 步: ${copy.title}", copy.title.endsWith(" · 2/5"))
        assertFalse("Subtitle should not duplicate engine prefix when brand icon shows it: ${copy.subtitle}", copy.subtitle.startsWith("Claude Code"))
        assertTrue("Subtitle should show real command: ${copy.subtitle}", copy.subtitle.contains("gradlew"))
        assertFalse("Subtitle should not duplicate [2/5 步] prefix", copy.subtitle.contains("[2/5 步]"))
        assertEquals(0xFFD97757.toInt(), DynamicIslandNotificationAdapter.accentColorFor(runningState))
        assertEquals("重构灵动岛适配", DynamicIslandNotificationAdapter.fitSingleLine("重构灵动岛适配", 9.8f))
        assertTrue(DynamicIslandNotificationAdapter.fitSingleLine("这是一个非常非常长的任务标题内容", 9.8f).endsWith("…"))
    }

    @Test
    fun settingsSearchCatalogFindsDynamicIslandByMultipleKeywords() {
        for (query in listOf("灵动岛", "超级岛", "流体云", "原子岛", "Live", "Flyme")) {
            val hits = searchSettingsDestinations(query)
            assertTrue("Expected settings/island for query='$query'", hits.any { it.route == "settings/island" })
        }
    }

    @Test
    fun redesignedIslandMetricsKeepSlimHeightAndAutoCenterOnPunchHole() {
        // Centered punch-hole phone (e.g. Redmi K70 / Pixel): slim 24..29dp height & symmetric cutout split
        val punchHole = DynamicIslandDesign.computeLayoutMetrics(
            screenWidthDp = 392f,
            cutoutWidthDp = 18f,
            cutoutHeightDp = 22f,
            cutoutTopDp = 10f,
            cutoutCentered = true,
            userOffsetYDp = 0,
        )
        assertTrue(punchHole.splitAroundCutout)
        assertEquals(25f, punchHole.collapsedHeightDp, 0.01f)
        assertEquals(24f, punchHole.cutoutGapDp, 0.01f)
        assertEquals(8.5f, punchHole.topOffsetDp, 0.01f)
        assertEquals(316f, punchHole.expandedWidthDp, 0.01f)

        // Manual offset overrides auto vertical centering
        val manual = DynamicIslandDesign.computeLayoutMetrics(
            screenWidthDp = 392f,
            cutoutWidthDp = 18f,
            cutoutHeightDp = 22f,
            cutoutTopDp = 10f,
            cutoutCentered = true,
            userOffsetYDp = 14,
        )
        assertEquals(14f, manual.topOffsetDp, 0.01f)

        // Off-center or missing cutout falls back cleanly to ultra-slim unified pill
        val offCenter = DynamicIslandDesign.computeLayoutMetrics(
            screenWidthDp = 392f,
            cutoutWidthDp = 20f,
            cutoutHeightDp = 22f,
            cutoutTopDp = 8f,
            cutoutCentered = false,
            userOffsetYDp = 0,
        )
        assertFalse(offCenter.splitAroundCutout)
        assertEquals(DynamicIslandDesign.SLIM_BASE_HEIGHT_DP, offCenter.collapsedHeightDp, 0.01f)
        assertEquals(0f, offCenter.cutoutGapDp, 0.01f)

        assertTrue(DynamicIslandDesign.isCutoutHorizontallyCentered(510, 570, 1080, 36f))
        assertFalse(DynamicIslandDesign.isCutoutHorizontallyCentered(40, 100, 1080, 36f))
        assertEquals("0:09", DynamicIslandDesign.formatCompactClock(9))
        assertEquals("12:05", DynamicIslandDesign.formatCompactClock(725))

        // Approval / completed primary pills use dark ink for crisp WCAG contrast on warm amber / emerald
        val approvalPalette = DynamicIslandDesign.paletteFor(IslandPhase.APPROVAL)
        assertEquals(0xFF090B10.toInt(), approvalPalette.primaryBtnText)
    }

    @Test
    fun midTurnBackgroundTaskErrorsDoNotMarkSucceededTurnAsFailedInCompletionSummary() {
        val k = ConversationKey(EngineKind.CLAUDE, "c-bg-ok")
        val okConv = ConversationState(
            summary = ConversationSummary(k, "构建项目", "", "/home/agent/workspace", 1000L),
            items = listOf(
                TimelineItem.UserMessage("u1", "完成构建"),
                TimelineItem.Notice("task-1", "后台任务已失败（1074s）：Background command \"Run debug assemble\" failed with exit code 144", error = true),
                TimelineItem.AgentMessage("a1", "已完成全部单测与 Debug APK 打包。", streaming = false),
            ),
            loaded = true,
            running = false,
        )
        val (okFailed, okSummary) = DynamicIslandStateProjector.buildCompletionSummary(okConv)
        assertFalse(okFailed)
        assertTrue(okSummary.contains("已完成全部单测"))

        val errConv = okConv.copy(
            items = okConv.items + TimelineItem.Notice("result-1", "Claude Code 本轮失败：HTTP 502", error = true),
        )
        val (errFailed, errSummary) = DynamicIslandStateProjector.buildCompletionSummary(errConv)
        assertTrue(errFailed)
        assertTrue(errSummary.contains("HTTP 502"))
    }
}
