package com.galiais.agent

import com.galiais.agent.engine.RateLimitSummary
import com.galiais.agent.engine.buildCodexGuardianAssessmentEvent
import com.galiais.agent.engine.extractClaudeCacheWrite1h
import com.galiais.agent.engine.formatClaudeStartupFailure
import com.galiais.agent.engine.isToggleableCodexFeatureName
import com.galiais.agent.engine.parseAntigravityUsageWindows
import com.galiais.agent.engine.parseClaudeRateLimitWindows
import com.galiais.agent.engine.parseCodexAccountSessions
import com.galiais.agent.engine.parseCodexBackgroundTerminals
import com.galiais.agent.engine.parseCodexDiagnosticsMetrics
import com.galiais.agent.engine.parseCodexExperimentalFeatures
import com.galiais.agent.engine.parseCodexGoalText
import com.galiais.agent.engine.parseCodexHookStarted
import com.galiais.agent.engine.parseCodexHooks
import com.galiais.agent.engine.parseCodexPlugins
import com.galiais.agent.engine.parseCodexPredictionText
import com.galiais.agent.engine.parseCodexRateLimits
import com.galiais.agent.engine.parseCodexUsageSummary
import com.galiais.agent.engine.summarizeCodexGuardianAction
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.TurnBlockIncrementalCache
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProtocolAdaptationTest {

    @Test
    fun referenceVersionsReflectLatestSyncedManifest() {
        assertEquals("2.1.336", BuildConfig.BUNDLED_CLAUDE_VERSION)
        assertEquals("1.5.24", BuildConfig.BUNDLED_ANTIGRAVITY_VERSION)
    }

    @Test
    fun codexExperimentalFeaturesIncludeCuratedStableAndDynamicBeta() {
        val data = JSONArray()
            .put(JSONObject().put("name", "memories").put("stage", "stable").put("displayName", JSONObject.NULL).put("enabled", true))
            .put(JSONObject().put("name", "multi_agent_v2").put("stage", "stable").put("enabled", false))
            .put(JSONObject().put("name", "new_beta_flag").put("stage", "beta").put("displayName", "New Beta").put("description", "desc").put("enabled", true))
            .put(JSONObject().put("name", "js_repl").put("stage", "removed").put("enabled", false))
            .put(JSONObject().put("name", "windows_sandbox").put("stage", "beta").put("displayName", "Win Sandbox").put("enabled", false))
            .put(JSONObject().put("name", "multi_agent").put("stage", "deprecated").put("enabled", false))

        val parsed = parseCodexExperimentalFeatures(data)
        val names = parsed.map { it.name }
        assertEquals(listOf("memories", "multi_agent_v2", "new_beta_flag"), names)
        assertEquals("长期记忆（Memories）", parsed[0].displayName)
        assertTrue(parsed[0].enabled)
        assertFalse(isToggleableCodexFeatureName("js_repl"))
        assertFalse(isToggleableCodexFeatureName("undo"))
        assertFalse(isToggleableCodexFeatureName("windows_sandbox"))
        assertTrue(isToggleableCodexFeatureName("memories"))
    }

    @Test
    fun codexRateLimitsAndUsageParseMultiBucketAndThreadUsage() {
        val rlRes = JSONObject()
            .put("rateLimits", JSONObject()
                .put("limitId", "codex")
                .put("primary", JSONObject().put("usedPercent", 35).put("windowDurationMins", 300).put("resetsAt", 1_796_370_000L))
                .put("secondary", JSONObject().put("usedPercent", 60).put("windowDurationMins", 10080)))
            .put("rateLimitsByLimitId", JSONObject()
                .put("codex", JSONObject().put("limitId", "codex").put("primary", JSONObject().put("usedPercent", 35)))
                .put("spark", JSONObject().put("limitId", "spark").put("limitName", "GPT-5.4 Spark")
                    .put("primary", JSONObject().put("usedPercent", 12).put("windowDurationMins", 300))))
            .put("rateLimitResetCredits", JSONObject().put("availableCount", 2L))

        val windows = parseCodexRateLimits(rlRes) { ts -> if (ts < 10_000_000_000L) ts * 1000L else ts }
        assertEquals(3, windows.size)
        assertEquals(35, windows[0].usedPercent)
        assertNotNull(windows[0].resetsAt)
        assertTrue(windows[2].label.contains("GPT-5.4 Spark"))

        val usageRes = JSONObject()
            .put("summary", JSONObject()
                .put("lifetimeTokens", 2_500_000L)
                .put("peakDailyTokens", 450_000L)
                .put("currentStreakDays", 5L)
                .put("longestStreakDays", 12L))
            .put("threadUsage", JSONObject()
                .put("nativeUsageUsdMicros", 125_000L)
                .put("groups", JSONArray().put(
                    JSONObject().put("model", "gpt-5.4").put("reasoningEffort", "high").put("totalTokens", 18_500L),
                )))
        val parsed = parseCodexUsageSummary(usageRes, rlRes)
        assertEquals(0.125, parsed.sessionCostUsd ?: -1.0, 1e-6)
        assertEquals(18_500L, parsed.threadTotalTokens)
        assertTrue(parsed.breakdown.any { it.first == "可用配额重置积分" && it.second == "2 次" })
        assertTrue(parsed.breakdown.any { it.first == "账号累计 Token" && it.second == "2.50M" })
        assertTrue(parsed.breakdown.any { it.first == "gpt-5.4 (high)" })
    }

    @Test
    fun codexDiagnosticsTerminalsGoalPredictionSessionsHooksPluginsAndGuardian() {
        val diag = parseCodexDiagnosticsMetrics(
            JSONObject().put("process", JSONObject().put("id", 4321).put("residentMemoryBytes", 64L * 1024 * 1024).put("physicalFootprintBytes", 48L * 1024 * 1024)),
        )
        assertTrue(diag.contains("PID" to "4321"))
        assertTrue(diag.contains("常驻内存" to "64 MB"))
        assertTrue(diag.contains("物理内存占用" to "48 MB"))

        val terms = parseCodexBackgroundTerminals(
            JSONObject().put("data", JSONArray().put(
                JSONObject().put("itemId", "it-1").put("processId", "proc-9").put("command", "npm run dev").put("cwd", "/w").put("osPid", 991).put("rssKb", 20480L),
            )),
        )
        assertEquals(1, terms.size)
        assertEquals("proc-9", terms[0].id)
        assertTrue(terms[0].status.contains("PID 991"))

        assertEquals("Ship v2", parseCodexGoalText(JSONObject().put("goal", JSONObject().put("objective", "Ship v2"))))
        assertEquals("Run tests", parseCodexPredictionText(JSONObject().put("result", JSONObject().put("type", "completed").put("text", "Run tests"))))
        assertNull(parseCodexPredictionText(JSONObject().put("result", JSONObject().put("type", "failed"))))

        val sessions = parseCodexAccountSessions(
            JSONObject().put("activeSessionId", "s1").put("sessions", JSONArray().put(
                JSONObject()
                    .put("sessionId", "s1")
                    .put("email", "dev@example.com")
                    .put("isActive", true)
                    .put("selectedWorkspaceAccountId", "ws-2")
                    .put("workspaces", JSONArray()
                        .put(JSONObject().put("accountId", "ws-1").put("name", "Personal"))
                        .put(JSONObject().put("accountId", "ws-2").put("name", "Team"))),
            )),
        )
        assertEquals(2, sessions.size)
        assertFalse(sessions[0].active)
        assertEquals("ws-1", sessions[0].accountId)
        assertTrue(sessions[1].active)
        assertEquals("ws-2", sessions[1].accountId)
        assertEquals("Team", sessions[1].workspaceName)

        val hooks = parseCodexHooks(
            JSONObject().put("data", JSONArray().put(
                JSONObject().put("cwd", "/w").put("hooks", JSONArray()
                    .put(JSONObject().put("key", "lint").put("eventName", "PostToolUse").put("handlerType", "command").put("command", "npm run lint").put("enabled", true))
                    .put(JSONObject().put("key", "notify").put("eventName", "Stop").put("handlerType", "mcpTool").put("server", "slack").put("tool", "post").put("enabled", false))),
            )),
        )
        assertEquals(2, hooks.size)
        assertEquals("PostToolUse", hooks[0].event)
        assertEquals("npm run lint", hooks[0].command)
        assertEquals("slack/post", hooks[1].command)
        assertFalse(hooks[1].enabled)

        val (hookId, hookLabel) = parseCodexHookStarted(
            JSONObject().put("run", JSONObject().put("id", "run-7").put("eventName", "PreToolUse").put("statusMessage", "Running security check")),
        )
        assertEquals("run-7", hookId)
        assertEquals("Running security check", hookLabel)

        val plugins = parseCodexPlugins(
            listRes = JSONObject().put("marketplaces", JSONArray().put(
                JSONObject().put("name", "official").put("path", JSONObject.NULL).put("plugins", JSONArray().put(
                    JSONObject()
                        .put("id", "pl-1")
                        .put("name", "github-helper")
                        .put("version", "1.2.0")
                        .put("installed", false)
                        .put("interface", JSONObject().put("displayName", "GitHub Helper").put("shortDescription", "PR tools")),
                )),
            )),
            installedRes = JSONObject().put("marketplaces", JSONArray().put(
                JSONObject().put("name", "official").put("plugins", JSONArray().put(
                    JSONObject().put("id", "pl-1").put("installed", true),
                )),
            )),
        )
        assertEquals(1, plugins.size)
        assertEquals("GitHub Helper", plugins[0].name)
        assertEquals("github-helper", plugins[0].pluginName)
        assertEquals("official", plugins[0].remoteMarketplaceName)
        assertTrue(plugins[0].installed)

        val guardianParams = JSONObject()
            .put("reviewId", "rev-42")
            .put("turnId", "turn-9")
            .put("targetItemId", "item-3")
            .put("decisionSource", "autoReview")
            .put("review", JSONObject().put("status", "denied").put("riskLevel", "high").put("rationale", "Writes outside workspace"))
            .put("action", JSONObject().put("type", "applyPatch").put("files", JSONArray().put("/etc/hosts")))
        assertEquals("修改文件：/etc/hosts", summarizeCodexGuardianAction(guardianParams.optJSONObject("action"), guardianParams.optJSONObject("review")))
        val ev = buildCodexGuardianAssessmentEvent(guardianParams)
        assertEquals("rev-42", ev.getString("id"))
        assertEquals("item-3", ev.getString("target_item_id"))
        assertEquals("apply_patch", ev.getJSONObject("action").getString("type"))
    }

    @Test
    fun claudeUsagePreciseStartupFailuresAndCacheWrite1h() {
        val rl = JSONObject()
            .put("five_hour", JSONObject().put("utilization", 18).put("utilization_precise", 17.6).put("resets_at", "2026-12-04T11:00:00Z"))
            .put("model_scoped", JSONArray().put(
                JSONObject().put("display_name", "Opus 4.6").put("utilization", 42).put("utilization_precise", 42.3).put("resets_at", "2026-12-10T00:00:00Z"),
            ))
            .put("extra_usage", JSONObject().put("is_enabled", true).put("utilization", 25.5).put("used_credits", 12.75).put("monthly_limit", 50.0).put("currency", "USD"))

        val windows = parseClaudeRateLimitWindows(rl)
        assertEquals(3, windows.size)
        assertEquals("17.6%", windows[0].formattedPercent())
        assertEquals("7 天 Opus 4.6 配额", windows[1].label)
        assertEquals("42.3%", windows[1].formattedPercent())
        assertTrue(windows[2].label.contains("12.75/50.00 USD"))

        val wholePrecise = RateLimitSummary("test", 20, null, 20.0)
        assertEquals("20%", wholePrecise.formattedPercent())

        val usage = JSONObject().put("cache_creation", JSONObject().put("ephemeral_1h_input_tokens", 12_345L))
        assertEquals(12_345L, extractClaudeCacheWrite1h(usage))

        val orgEnded = formatClaudeStartupFailure("org_signin_ended", "session expired")
        assertTrue(orgEnded.contains("切勿先执行退出登录"))
        val terms = formatClaudeStartupFailure("consumer_terms_review_in_terminal", "")
        assertTrue(terms.contains("claude"))
        val badCfg = formatClaudeStartupFailure(
            "config_file_invalid",
            "bad json",
            JSONObject().put("file_path", "/home/agent/.claude.json").put("backup_path", "/home/agent/.claude.json.bak"),
        )
        assertTrue(badCfg.contains("/home/agent/.claude.json"))
        assertTrue(badCfg.contains(".bak"))
    }

    @Test
    fun antigravityUsageWindowsFilterEpochResetsAndKeepPrecisePercent() {
        val quota = JSONObject().put(
            "windows",
            JSONArray()
                .put(JSONObject().put("id", "gemini-5h").put("label", "Gemini Models · 5h").put("usedPercent", 7).put("usedPercentPrecise", 7.4).put("resetTime", "2026-12-04T10:15:57Z"))
                .put(JSONObject().put("id", "3p-5h").put("label", "Claude and GPT models · 5h").put("usedPercent", 0).put("usedPercentPrecise", 0.0).put("resetTime", "1970-01-01T00:00:00Z")),
        )
        val windows = parseAntigravityUsageWindows(quota)
        assertEquals(2, windows.size)
        assertEquals("7.4%", windows[0].formattedPercent())
        assertEquals("2026-12-04 10:15", windows[0].resetsAt)
        assertEquals("0%", windows[1].formattedPercent())
        assertNull(windows[1].resetsAt)
    }

    @Test
    fun incrementalTurnBlockCachePreservesPriorTurnsOnLargeRunningConversation() {
        val cache = TurnBlockIncrementalCache()
        val items = mutableListOf<TimelineItem>()
        for (turn in 0 until 20) {
            items += TimelineItem.UserMessage("u-$turn", "Prompt $turn")
            for (step in 0 until 8) {
                items += TimelineItem.ToolCall("t-$turn-$step", "read_file", "reading $step", "ok", com.galiais.agent.engine.ItemStatus.COMPLETED)
            }
            items += TimelineItem.AgentMessage("a-$turn", "Answer $turn", streaming = false)
        }
        items += TimelineItem.UserMessage("u-live", "Running task")
        items += TimelineItem.AgentMessage("a-live", "Partial stream", streaming = true)
        assertTrue(items.size > 160)

        val first = cache.group(items, emptyMap(), running = true)
        assertEquals(21, first.size)
        assertTrue(first.last().inProgress)

        val nextItems = items.dropLast(1) + TimelineItem.AgentMessage("a-live", "Partial stream + delta", streaming = true)
        val second = cache.group(nextItems, emptyMap(), running = true)
        assertEquals(21, second.size)
        // Prior completed turns must keep identical reference to avoid LazyColumn flicker on streaming updates
        for (i in 0 until 20) {
            assertTrue("Turn $i should be reused by reference", first[i] === second[i])
        }
        assertEquals("Partial stream + delta", second.last().finalMessage?.text)
    }

    @Test
    fun authPanelHidesAutomaticallyAfterSuccessfulLogin() {
        val running = com.galiais.agent.engine.AgentAuthState(
            agentId = "antigravity",
            running = true,
            url = "https://accounts.google.com/o/oauth2/auth",
            done = false,
            ok = null,
        )
        assertTrue(running.shouldShowPanel)

        val succeeded = running.copy(running = false, done = true, ok = true)
        assertFalse(succeeded.shouldShowPanel)

        val failed = running.copy(running = false, done = true, ok = false)
        assertTrue(failed.shouldShowPanel)

        val idle = com.galiais.agent.engine.AgentAuthState(agentId = "claude")
        assertFalse(idle.shouldShowPanel)
    }

    @Test
    fun usageScreenCacheClearQuotasResetsStaleAccountQuotaAndVersion() {
        com.galiais.agent.ui.seedUsageQuotaCacheForTest(
            JSONObject().put(
                "antigravity",
                JSONObject().put("email", "acct-a@example.com").put("fiveHourUsedPercent", 12),
            ),
            accountVersion = 3L,
        )
        com.galiais.agent.ui.invalidateUsageQuotaCache()
        val (quotas, version) = com.galiais.agent.ui.readUsageQuotaCacheForTest()
        assertNull(quotas)
        assertEquals(-1L, version)
    }
}
