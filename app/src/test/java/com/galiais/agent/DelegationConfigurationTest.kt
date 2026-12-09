package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.shouldShowDelegationNavigationBar
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DelegationConfigurationTest {
    private val cwd = "/home/agent/workspace/project"
    private val key = ConversationKey(EngineKind.CODEX, "parent-1")
    private val parent = ConversationState(
        summary = ConversationSummary(key, "Parent", "", cwd, 1L),
        providerId = "custom", model = "parent-model", effort = "high",
        approvalPolicy = "on-request", approvalsReviewer = "user", reasoningSummary = "detailed",
        serviceTier = "fast", collaborationMode = "plan", webSearch = "cached",
    )
    private val settings = SettingsState(
        codexProviderId = "other", codexModel = "global-model", codexEffort = "low",
        codexServiceTier = "global-tier", approvalPolicy = "never", approvalsReviewer = "auto_review",
        reasoningSummary = "none", codexCollaborationMode = "default", codexWebSearch = "live",
        claudeModel = "claude-target", claudeEffort = "medium", claudeFastMode = true,
    )
    private fun resolve(
        state: ConversationState = parent,
        defaults: SettingsState = settings,
        target: EngineKind? = null,
        provider: String? = null,
        model: String? = null,
        effort: String? = null,
        session: DelegationOverride? = null,
    ) = resolveDelegationLaunchConfig(state.summary.key.engine, state, defaults, cwd,
        target, provider, model, effort, session)

    @Test fun omittedParametersInheritAllApplicableParentSettings() {
        val cfg = resolve()
        assertEquals(EngineKind.CODEX, cfg.target)
        assertEquals("custom", cfg.providerId)
        assertEquals("parent-model", cfg.model)
        assertEquals("high", cfg.effort)
        assertEquals("on-request", cfg.permissionMode)
        assertEquals("user", cfg.approvalsReviewer)
        assertEquals("detailed", cfg.reasoningSummary)
        assertEquals("fast", cfg.serviceTier)
        assertEquals("plan", cfg.collaborationMode)
        assertEquals("cached", cfg.webSearch)
        assertTrue(cfg.inheritsParent)
        assertTrue(cfg.inheritConfiguration)
    }

    @Test fun officialParentDoesNotPickGlobalCustomProvider() {
        val cfg = resolve(state = parent.copy(providerId = null))
        assertEquals("", cfg.providerId)
        assertEquals("parent-model", cfg.model)
    }

    @Test fun nullInheritedModelSettingsStayNullInsteadOfUsingGlobals() {
        val cfg = resolve(state = parent.copy(model = null, effort = null, serviceTier = null, reasoningSummary = null))
        assertNull(cfg.model)
        assertNull(cfg.effort)
        assertNull(cfg.serviceTier)
        assertEquals(settings.reasoningSummary, cfg.reasoningSummary)
        assertTrue(cfg.inheritConfiguration)
    }

    @Test fun explicitThenSessionThenGlobalThenParentPriority() {
        val global = settings.copy(delegationDefaultModel = "global-child", delegationDefaultEffort = "medium")
        assertEquals("global-child", resolve(defaults = global).model)
        val session = DelegationOverride(model = "session-child", effort = "low")
        val sessionCfg = resolve(defaults = global, session = session)
        assertEquals("session-child", sessionCfg.model)
        assertEquals("low", sessionCfg.effort)
        val explicit = resolve(defaults = global, session = session, model = "explicit-child", effort = "max")
        assertEquals("explicit-child", explicit.model)
        assertEquals("max", explicit.effort)
        assertNull(resolve(defaults = global, session = session, model = "explicit-child").effort)
        assertEquals("parent-model", resolve(defaults = global, session = DelegationOverride()).model)
    }

    @Test fun explicitAgentDoesNotLeakOtherAgentsGlobalRoute() {
        val global = settings.copy(delegationDefaultAgent = "claude", delegationDefaultProviderId = "anthropic",
            delegationDefaultModel = "claude-child", delegationDefaultEffort = "max")
        val cfg = resolve(defaults = global, target = EngineKind.CODEX)
        assertEquals("custom", cfg.providerId)
        assertEquals("parent-model", cfg.model)
        assertEquals("high", cfg.effort)
    }

    @Test fun crossEngineUsesTargetDefaultsWithoutParentOptions() {
        val cfg = resolve(target = EngineKind.CLAUDE)
        assertEquals("", cfg.providerId)
        assertEquals("claude-target", cfg.model)
        assertEquals("medium", cfg.effort)
        assertEquals(true, cfg.fastMode)
        assertNull(cfg.serviceTier)
        assertNull(cfg.collaborationMode)
        assertNull(cfg.webSearch)
        assertEquals("default", cfg.permissionMode)
        assertFalse(cfg.inheritsParent)
    }

    @Test fun changingModelDropsIncompatibleParentEffortAndTier() {
        val cfg = resolve(model = "different-model")
        assertNull(cfg.effort)
        assertNull(cfg.serviceTier)
        assertFalse(cfg.inheritsParent)
        assertEquals("on-request", cfg.permissionMode)
    }

    @Test fun changingClaudeModelDropsFastModeAndEffort() {
        val claude = parent.copy(summary = parent.summary.copy(key = ConversationKey(EngineKind.CLAUDE, "claude-parent")),
            model = "claude-old", fastMode = true, permissionMode = "acceptEdits")
        val inherited = resolve(state = claude)
        assertEquals(true, inherited.fastMode)
        assertEquals("high", inherited.effort)
        val changed = resolve(state = claude, model = "claude-new")
        assertNull(changed.fastMode)
        assertNull(changed.effort)
        assertEquals("acceptEdits", changed.permissionMode)
    }

    @Test fun explicitOfficialProviderDoesNotRetainCustomModel() {
        val cfg = resolve(provider = "")
        assertEquals("", cfg.providerId)
        assertNull(cfg.model)
        assertNull(cfg.effort)
        assertNull(cfg.serviceTier)
    }

    @Test fun untrustedClaudeCannotInheritBypass() {
        val fullAccess = parent.copy(approvalPolicy = "never")
        assertEquals("default", resolve(state = fullAccess, target = EngineKind.CLAUDE).permissionMode)
        assertEquals("bypassPermissions", resolve(state = fullAccess,
            defaults = settings.copy(trustedProjects = setOf(cwd)), target = EngineKind.CLAUDE).permissionMode)
        assertFalse(shouldAutoApproveDelegation(EngineKind.CODEX, fullAccess, settings,
            EngineKind.CLAUDE, cwd, sessionAutoApproved = true))
    }

    @Test fun editedApprovalUsesFrozenParentAndSettings() {
        val original = resolve()
        val snapshot = DelegationApprovalSnapshot(EngineKind.CODEX, parent, settings, cwd, original, false)
        val changedParent = parent.copy(model = "changed", effort = "max", approvalPolicy = "never")
        val changedSettings = settings.copy(claudeModel = "later-default")
        assertNotEquals(snapshot.original.model, resolve(state = changedParent).model)
        val edited = snapshot.edited(DelegationOverride(model = "approved-model"))
        assertEquals("approved-model", edited.model)
        assertEquals("on-request", edited.permissionMode)
        assertEquals("custom", edited.providerId)
        assertNull(edited.effort)
        assertEquals("claude-target", snapshot.edited(DelegationOverride(agentId = "claude")).model)
        assertEquals("later-default", resolve(defaults = changedSettings, target = EngineKind.CLAUDE).model)
    }

    @Test fun resumeSnapshotKeepsChildRouteDespiteParentAndGlobalChanges() {
        val child = parent.copy(summary = parent.summary.copy(key = ConversationKey(EngineKind.CLAUDE, "child"), parent = key),
            providerId = "child-provider", model = "child-model", effort = "medium", fastMode = false)
        val original = resolve(state = child).copy(inheritsParent = false)
        val snapshot = DelegationApprovalSnapshot(EngineKind.CLAUDE, child, settings, cwd, original, true)
        val cfg = snapshot.edited(DelegationOverride("claude", "child-provider", "child-model", "medium"))
        assertEquals(EngineKind.CLAUDE, cfg.target)
        assertEquals("child-provider", cfg.providerId)
        assertEquals("child-model", cfg.model)
        assertEquals("medium", cfg.effort)
        assertFalse(cfg.inheritsParent)
    }

    @Test fun deletedDisabledAndIncompatibleProvidersAreRejected() {
        val provider = CustomProvider(id = "anthropic", name = "Anthropic", baseUrl = "https://example.com",
            protocol = ProviderProtocol.ANTHROPIC_MESSAGES, authMode = ProviderAuthMode.X_API_KEY,
            models = listOf("claude-test"))
        val state = settings.copy(providers = listOf(provider))
        assertNull(validateDelegationProvider(state, EngineKind.CLAUDE, provider.id))
        assertNotNull(validateDelegationProvider(state, EngineKind.CODEX, provider.id))
        assertNotNull(validateDelegationProvider(state, EngineKind.CLAUDE, "deleted"))
        assertNotNull(validateDelegationProvider(state.copy(providers = listOf(provider.copy(enabled = false))),
            EngineKind.CLAUDE, provider.id))
        assertNull(validateDelegationProvider(state, EngineKind.CODEX, ""))
    }

    @Test fun allSupportedEffortNamesNormalize() {
        for (effort in REASONING_EFFORT_VALUES) assertEquals(effort, normalizeDelegationEffort(" ${effort.uppercase()} "))
        for (effort in listOf(null, "", "inherit", "turbo")) assertNull(normalizeDelegationEffort(effort))
    }

    @Test fun parentRelationshipSurvivesJsonRoundTripAcrossEngines() {
        val child = parent.copy(summary = parent.summary.copy(key = ConversationKey(EngineKind.CLAUDE, "child"), parent = key))
        val restored = ConversationOptions.fromJson(JSONObject(ConversationOptions.from(child).toJson().toString()))
        assertEquals(key, restored.parent)
        assertEquals(key, restored.applyTo(child.copy(summary = child.summary.copy(parent = null))).summary.parent)
        assertEquals(child.model, restored.model)
        assertEquals(child.effort, restored.effort)
    }

    @Test fun legacyOptionsPreserveNativeParentRelationship() {
        val state = parent.copy(summary = parent.summary.copy(parent = ConversationKey(EngineKind.CLAUDE, "native-parent")))
        val legacy = ConversationOptions.fromJson(JSONObject().put("version", 1).put("model", "legacy"))
        assertEquals(state.summary.parent, legacy.applyTo(state).summary.parent)
        assertEquals("legacy", legacy.applyTo(state).model)
        assertNull(legacy.applyTo(parent).summary.parent)
    }

    @Test fun selfParentIsNotRestored() {
        val options = ConversationOptions.from(parent).copy(parent = key)
        assertNull(options.applyTo(parent).summary.parent)
    }

    @Test fun malformedParentMetadataIsRejected() {
        val invalid = listOf<Any>("parent", JSONObject().put("engine", "codex").put("id", ""),
            JSONObject().put("engine", "../bad").put("id", "p1"),
            JSONObject().put("engine", "codex").put("id", "bad\nvalue"))
        for (value in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                ConversationOptions.fromJson(JSONObject().put("version", 2).put("parent", value))
            }
        }
    }

    @Test fun delegationNavigationBarOnlyShowsInChildOrWhenSubagentsActive() {
        assertFalse(shouldShowDelegationNavigationBar(parent = null, activeRunsCount = 0))
        assertTrue(shouldShowDelegationNavigationBar(parent = key, activeRunsCount = 0))
        assertTrue(shouldShowDelegationNavigationBar(parent = null, activeRunsCount = 1))
        assertTrue(shouldShowDelegationNavigationBar(parent = key, activeRunsCount = 2))
    }

    @Test fun nonReentrantLazyRejectsCyclicReentryAndRunsOnceAcrossThreads() {
        var cyclicCount = 0
        lateinit var a: Lazy<String>
        lateinit var b: Lazy<String>
        a = nonReentrantLazy("conversations") {
            cyclicCount++
            "a:${b.value}"
        }
        b = nonReentrantLazy("dynamicIsland") {
            "b:${a.value}"
        }
        val err = assertThrows(IllegalStateException::class.java) { a.value }
        assertTrue(err.message.orEmpty().contains("循环依赖重入初始化"))
        assertEquals(1, cyclicCount)

        // 并发多线程首次读取也仅执行一次构造且返回同一引用
        val initCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val shared = nonReentrantLazy("shared") {
            Thread.sleep(20)
            "instance-${initCalls.incrementAndGet()}"
        }
        val results = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = (1..12).map {
            Thread { results += shared.value }.apply { start() }
        }
        threads.forEach { it.join() }
        assertEquals(1, initCalls.get())
        assertEquals(12, results.size)
        assertTrue(results.all { it == "instance-1" })
    }

    @Test fun parentKindDistinguishesDelegationFromForkAndRoundTrips() {
        val crossChild = parent.copy(
            summary = parent.summary.copy(
                key = ConversationKey(EngineKind.CODEX, "child-codex"),
                title = "代码深度审查",
                parent = ConversationKey(EngineKind.of("antigravity"), "parent-agy"),
                parentKind = ConversationParentKind.DELEGATION,
            ),
        )
        val restored = ConversationOptions.fromJson(JSONObject(ConversationOptions.from(crossChild).toJson().toString()))
        assertEquals(ConversationParentKind.DELEGATION, restored.parentKind)
        val applied = restored.applyTo(crossChild.copy(summary = crossChild.summary.copy(parent = null, parentKind = null)))
        assertEquals(ConversationParentKind.DELEGATION, applied.summary.parentKind)
        assertEquals(ConversationParentKind.DELEGATION, applied.summary.resolvedParentKind())

        // 兼容旧版未落盘 parentKind 的跨引擎委派会话：仍识别为子代理而非分支
        val legacyCross = ConversationSummary(
            key = ConversationKey(EngineKind.CODEX, "legacy-child"),
            title = "Solbraid 未提交改动深度审查",
            preview = "",
            cwd = cwd,
            updatedAt = 1L,
            parent = ConversationKey(EngineKind.of("antigravity"), "parent-agy"),
            parentKind = null,
        )
        assertEquals(ConversationParentKind.DELEGATION, legacyCross.resolvedParentKind())

        // 同引擎显式标记 FORK 识别为分支，显式标记 DELEGATION（如 allowDelegation=false 反推）识别为子代理
        val sameEngineFork = ConversationSummary(
            key = ConversationKey(EngineKind.CODEX, "fork-1"),
            title = "原会话（分支）",
            preview = "",
            cwd = cwd,
            updatedAt = 1L,
            parent = ConversationKey(EngineKind.CODEX, "root-1"),
            parentKind = ConversationParentKind.FORK,
        )
        assertEquals(ConversationParentKind.FORK, sameEngineFork.resolvedParentKind())

        val sameEngineSubagent = ConversationSummary(
            key = ConversationKey(EngineKind.of("antigravity"), "sub-1"),
            title = "Colab G4 GPU Deployment",
            preview = "",
            cwd = cwd,
            updatedAt = 1L,
            parent = ConversationKey(EngineKind.of("antigravity"), "root-agy"),
            parentKind = ConversationParentKind.DELEGATION,
        )
        assertEquals(ConversationParentKind.DELEGATION, sameEngineSubagent.resolvedParentKind())

        // 无父会话时即使存在 parentKind 提示也不应显示任何父子标签
        val topLevel = sameEngineSubagent.copy(parent = null)
        assertNull(topLevel.resolvedParentKind())

        // 非法 parentKind 在反序列化时必须被拒绝
        assertThrows(IllegalArgumentException::class.java) {
            ConversationOptions.fromJson(JSONObject().put("version", 2).put("parentKind", "unknown"))
        }
    }

    @Test fun delegationServiceTierSupportsUltrafastAndCustomTiersOnCustomProviders() {
        assertEquals("ultrafast", normalizeDelegationServiceTier(" ULTRAFAST "))
        assertEquals("priority", normalizeDelegationServiceTier("priority"))
        assertNull(normalizeDelegationServiceTier("inherit"))
        assertNull(normalizeDelegationServiceTier("unknown_tier"))
        assertEquals("my_tier", normalizeDelegationServiceTier("my_tier", customAllowed = listOf("my_tier")))

        val customProvider = CustomProvider(
            id = "p_codex", name = "S2A", protocol = ProviderProtocol.OPENAI_RESPONSES,
            baseUrl = "https://example.com/v1", authMode = ProviderAuthMode.BEARER,
            models = listOf("gpt-6.2-astra"),
        )
        val st = SettingsState(
            providers = listOf(customProvider),
            codexProviderId = "p_codex",
            codexModel = "gpt-6.2-astra",
            customServiceTiers = listOf("my_tier"),
            customReasoningEfforts = listOf("deep_think"),
        )
        val cfg = resolveDelegationLaunchConfig(
            from = EngineKind.of("antigravity"),
            parentState = null,
            settings = st,
            resolvedCwd = cwd,
            explicitTarget = EngineKind.CODEX,
            explicitModel = "gpt-6.2-astra",
            explicitEffort = "xhigh",
            explicitServiceTier = "ultrafast",
        )
        assertEquals(EngineKind.CODEX, cfg.target)
        assertEquals("xhigh", cfg.effort)
        assertEquals("ultrafast", cfg.serviceTier)

        val customCfg = resolveDelegationLaunchConfig(
            from = EngineKind.of("antigravity"),
            parentState = null,
            settings = st,
            resolvedCwd = cwd,
            explicitTarget = EngineKind.CODEX,
            explicitModel = "gpt-6.2-astra",
            explicitEffort = "deep_think",
            explicitServiceTier = "my_tier",
        )
        assertEquals("deep_think", customCfg.effort)
        assertEquals("my_tier", customCfg.serviceTier)
    }
}
