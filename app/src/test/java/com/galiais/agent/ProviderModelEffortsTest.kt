package com.galiais.agent

import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ModelCapability
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.parseModelCatalogCapabilities
import com.galiais.agent.engine.ServiceTierOption
import com.galiais.agent.engine.mergeReasoningEfforts
import com.galiais.agent.engine.mergeServiceTiers
import com.galiais.agent.engine.normalizeModelOptionToken
import com.galiais.agent.engine.serviceTierDisplayName
import org.junit.Assert.*
import org.junit.Test

class ProviderModelEffortsTest {
    private fun provider(protocol: ProviderProtocol = ProviderProtocol.OPENAI_RESPONSES) = CustomProvider(
        "test", "Test", protocol, "https://example.com/v1", ProviderAuthMode.NONE, listOf("gpt-6.1-sol"),
    )

    @Test fun effortOverridesSurviveSerializationIncludingExplicitlyDisabledModels() {
        val configured = provider().copy(modelEfforts = mapOf("gpt-6.1-sol" to listOf("high", "xhigh"), "no-thinking" to emptyList()))
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        assertEquals(listOf("high", "xhigh"), restored.reasoningEffortsFor("gpt-6.1-sol"))
        assertTrue(restored.reasoningEffortsFor("no-thinking").isEmpty())
        assertTrue(restored.reasoningEffortsFor("new-model").contains("xhigh"))
    }

    @Test fun suggestionsFollowSelectedProviderProtocol() {
        assertTrue(provider().reasoningEffortsFor("gpt-6.1-sol").contains("xhigh"))
        assertFalse(provider(ProviderProtocol.GOOGLE_GEMINI).reasoningEffortsFor("gemini-3-pro").contains("xhigh"))
        assertTrue(provider(ProviderProtocol.ANTHROPIC_MESSAGES).reasoningEffortsFor("claude-opus").contains("max"))
    }

    private val reported = ModelOption("gpt-6.1-sol", "GPT 6.1 Sol",
        efforts = listOf("low", "medium", "high", "xhigh", "max", "ultra"), defaultEffort = "low")

    @Test fun reportedCapabilitiesKeepHighestEffortsForOpenAiProviders() {
        for (protocol in listOf(ProviderProtocol.OPENAI_RESPONSES, ProviderProtocol.OPENAI_CHAT)) {
            val option = provider(protocol).modelOption(reported.id, listOf(reported))
            assertEquals(reported.efforts, option.efforts)
            assertEquals("low", option.defaultEffort)
        }
    }

    @Test fun aliasesResolveCapabilitiesFromTheUpstreamModel() {
        val custom = provider().copy(models = listOf("s2a-model"), modelMap = mapOf("s2a-model" to reported.id))
        val option = custom.modelOption("s2a-model", listOf(reported))
        assertEquals("s2a-model", option.id)
        assertEquals(reported.id, option.resolvedModel)
        assertEquals(reported.efforts, option.efforts)
        assertEquals(reported.efforts, custom.modelOption("s2a-model", listOf(option)).efforts)
    }

    @Test fun explicitLimitsAndDisabledReasoningOverrideReportedCapabilities() {
        for (allowed in listOf(listOf("high", "max"), emptyList())) {
            val option = provider().copy(modelEfforts = mapOf(reported.id to allowed)).modelOption(reported.id, listOf(reported))
            assertEquals(allowed, option.efforts)
            assertNull(option.defaultEffort)
        }
    }

    @Test fun modelCapabilitiesAreNotExpandedBeyondTheReportedLevels() {
        val limited = reported.copy(efforts = listOf("low", "medium", "high", "xhigh"))
        assertEquals(limited.efforts, provider().modelOption(limited.id, listOf(limited)).efforts)
        assertTrue(provider().modelOption(reported.id, listOf(reported.copy(efforts = emptyList()))).efforts.isEmpty())
    }

    @Test fun highestOverrideSurvivesProviderReload() {
        val configured = provider().copy(modelEfforts = mapOf(reported.id to listOf("max", "ultra")))
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        assertEquals(listOf("max", "ultra"), restored.modelOption(reported.id, listOf(reported)).efforts)
    }

    @Test fun manualModelListUsesNativeCapabilitiesWithoutAddingModels() {
        val custom = provider().copy(models = listOf("s2a-model"), modelMap = mapOf("s2a-model" to reported.id))
        val result = custom.configuredModels(listOf(reported, reported.copy(id = "unconfigured")))
        assertEquals(listOf("s2a-model"), result.map { it.id })
        assertEquals(reported.efforts, result.single().efforts)
    }

    @Test fun mappedOverridesApplyToManualModels() {
        val alias = reported.copy(id = "alias", resolvedModel = reported.id)
        val custom = provider().copy(models = listOf(alias.id), modelMap = mapOf(alias.id to reported.id),
            modelEfforts = mapOf(reported.id to listOf("max")))
        assertEquals(listOf("max"), custom.configuredModels(listOf(reported)).single().efforts)
    }

    @Test fun customEffortsAndUltrafastServiceTiersSurviveSerializationAndMerge() {
        val configured = provider().copy(
            modelEfforts = mapOf("gpt-6.1-sol" to listOf("high", "deep_think", "turbo-1")),
            modelServiceTiers = mapOf("gpt-6.1-sol" to listOf("priority", "ultrafast", "custom_fast")),
        )
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        assertEquals(listOf("high", "deep_think", "turbo-1"), restored.reasoningEffortsFor("gpt-6.1-sol"))
        val tiers = restored.serviceTiersFor("gpt-6.1-sol")
        assertEquals(listOf("priority", "ultrafast", "custom_fast"), tiers.map { it.id })
        assertEquals(listOf("Fast", "Ultrafast", "custom_fast"), tiers.map { it.name })

        // 默认合并内置 Fast / Ultrafast / Flex 及用户自定义速度档位
        val mergedTiers = mergeServiceTiers(
            reported = listOf(ServiceTierOption("priority", "Fast")),
            extraCustomIds = listOf("batch_v2", "ultrafast", "bad value!"),
        )
        assertEquals(listOf("priority", "ultrafast", "flex", "batch_v2"), mergedTiers.map { it.id })
        assertEquals("Ultrafast", serviceTierDisplayName("ultrafast"))
        assertEquals("Fast", serviceTierDisplayName("priority"))
        assertEquals("Flex", serviceTierDisplayName("flex"))
        assertEquals("batch_v2", serviceTierDisplayName("batch_v2"))

        // Token 校验与去重
        assertEquals("custom_1.0", normalizeModelOptionToken("  custom_1.0  "))
        assertNull(normalizeModelOptionToken("bad/path"))
        assertNull(normalizeModelOptionToken("has space"))
        assertEquals(listOf("low", "high", "deep"), mergeReasoningEfforts(listOf("low", "high"), listOf("deep", "high", "bad/id")))
    }

    @Test fun nonOpenAiProtocolsDoNotAdvertiseOpenAiServiceTiersUnlessExplicitlyConfigured() {
        val anthropic = provider(ProviderProtocol.ANTHROPIC_MESSAGES)
        val gemini = provider(ProviderProtocol.GOOGLE_GEMINI)
        assertTrue(anthropic.serviceTiersFor("claude-sonnet").isEmpty())
        assertTrue(gemini.serviceTiersFor("gemini-3-pro").isEmpty())
        assertFalse(anthropic.hasExplicitServiceTiers("claude-sonnet"))

        val explicitAnthropic = anthropic.copy(modelServiceTiers = mapOf("claude-sonnet" to listOf("ultrafast")))
        assertTrue(explicitAnthropic.hasExplicitServiceTiers("claude-sonnet"))
        assertEquals(listOf("ultrafast"), explicitAnthropic.serviceTiersFor("claude-sonnet").map { it.id })

        val openAi = provider(ProviderProtocol.OPENAI_RESPONSES)
        assertEquals(listOf("priority", "ultrafast", "flex"), openAi.serviceTiersFor("gpt-6.2-astra").map { it.id })
    }
}

class ProviderModelCapabilityTest {
    private fun provider() = CustomProvider(
        "cap", "Capabilities", ProviderProtocol.OPENAI_CHAT, "https://example.com/v1",
        ProviderAuthMode.NONE, listOf("claude-sonnet-4-6", "unknown-model"),
    )

    @Test fun explicitCapabilitiesSurviveSerializationAndMergeWithInference() {
        val configured = provider().copy(
            modelCapabilities = mapOf(
                "claude-sonnet-4-6" to ModelCapability(contextWindow = 200_000, maxOutputTokens = 64_000, inputTypes = listOf("text", "image")),
            ),
        )
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        val claude = restored.capabilityFor("claude-sonnet-4-6")
        assertEquals(200_000L, claude.contextWindow)
        assertEquals(64_000L, claude.maxOutputTokens)
        assertEquals(listOf("text", "image"), claude.inputTypes)
        assertEquals(true, claude.supportsReasoning)

        val unknown = restored.capabilityFor("unknown-model")
        assertNull(unknown.contextWindow)
        assertEquals(listOf("text"), unknown.inputTypes)
    }

    @Test fun modelOptionExposesEditedCapabilities() {
        val option = provider().copy(
            modelCapabilities = mapOf("claude-sonnet-4-6" to ModelCapability(contextWindow = 123_456, maxOutputTokens = 7_890, inputTypes = listOf("text", "image"))),
        ).modelOption("claude-sonnet-4-6")
        assertEquals(123_456L, option.contextWindow)
        assertEquals(7_890L, option.maxOutputTokens)
        assertEquals(listOf("text", "image"), option.inputTypes)
    }

    @Test fun catalogCapabilitiesBeatInferenceAndExplicitEditsWin() {
        val catalog = listOf(ModelOption(
            "mystery-llm", "mystery-llm",
            contextWindow = 200_000, maxOutputTokens = 32_000, inputTypes = listOf("text", "image"),
        ))
        val base = provider().copy(models = listOf("mystery-llm"))
        val fromCatalog = base.modelOption("mystery-llm", catalog)
        assertEquals(200_000L, fromCatalog.contextWindow)
        assertEquals(32_000L, fromCatalog.maxOutputTokens)
        assertEquals(listOf("text", "image"), fromCatalog.inputTypes)

        val edited = base.copy(
            modelCapabilities = mapOf("mystery-llm" to ModelCapability(contextWindow = 100_000, inputTypes = listOf("text"))),
        ).modelOption("mystery-llm", catalog)
        assertEquals(100_000L, edited.contextWindow)
        assertEquals(32_000L, edited.maxOutputTokens)
        assertEquals(listOf("text"), edited.inputTypes)
    }

    @Test fun fetchedCatalogMetadataParsesIntoCapabilities() {
        val catalog = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "m1").put("contextWindow", 128_000).put("maxOutputTokens", 16_000)
                .put("inputTypes", org.json.JSONArray().put("text").put("image")).put("supportsReasoning", true))
        val parsed = parseModelCatalogCapabilities(catalog)
        assertEquals(128_000L, parsed.getValue("m1").contextWindow)
        assertEquals(16_000L, parsed.getValue("m1").maxOutputTokens)
        assertEquals(listOf("text", "image"), parsed.getValue("m1").inputTypes)
        assertEquals(true, parsed.getValue("m1").supportsReasoning)
    }

    @Test fun inputTypesAlwaysIncludeTextAndRejectUnknownKinds() {
        assertEquals(listOf("text", "image"), ModelCapability.normalizeInputTypes(listOf("IMAGE", "bogus")))
        assertEquals(listOf("text", "audio", "video"), ModelCapability.normalizeInputTypes(listOf("audio", "video")))
        assertTrue(ModelCapability.normalizeInputTypes(listOf("bogus")).isEmpty())
    }
}
