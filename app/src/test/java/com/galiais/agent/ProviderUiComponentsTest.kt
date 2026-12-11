package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.formatProviderHost
import com.galiais.agent.ui.inferRemoteModelFamilies
import com.galiais.agent.ui.matchesProviderQuery
import org.junit.Assert.*
import org.junit.Test

class ProviderUiComponentsTest {

    @Test
    fun formatsProviderHostCleanlyWhilePreservingHttpWarning() {
        assertEquals("api.openai.com/v1", formatProviderHost("https://api.openai.com/v1/"))
        assertEquals("api.anthropic.com/v1", formatProviderHost("HTTPS://api.anthropic.com/v1"))
        assertEquals("http://127.0.0.1:11434/v1", formatProviderHost("http://127.0.0.1:11434/v1/"))
        assertEquals("", formatProviderHost("   "))
    }

    @Test
    fun matchesProviderQueryAcrossNameHostProtocolAndModels() {
        val provider = CustomProvider(
            id = "p-deepseek",
            name = "主力 DeepSeek",
            protocol = ProviderProtocol.OPENAI_CHAT,
            baseUrl = "https://api.deepseek.com/v1",
            authMode = ProviderAuthMode.BEARER,
            models = listOf("deepseek-chat", "deepseek-reasoner"),
        )
        assertTrue(matchesProviderQuery(provider, ""))
        assertTrue(matchesProviderQuery(provider, "主力"))
        assertTrue(matchesProviderQuery(provider, "api.deepseek.com"))
        assertTrue(matchesProviderQuery(provider, "reasoner"))
        assertTrue(matchesProviderQuery(provider, "Chat"))
        assertFalse(matchesProviderQuery(provider, "anthropic"))
    }

    @Test
    fun infersDynamicModelFamiliesOrderedByFrequency() {
        val models = listOf(
            "claude-opus-4-6",
            "claude-sonnet-4-6",
            "claude-haiku-4-5",
            "gemini-2.5-pro",
            "gemini-2.5-flash",
            "deepseek-r1",
            "custom-internal-model",
        )
        val families = inferRemoteModelFamilies(models)
        assertEquals(listOf("claude", "gemini", "deepseek"), families)
        assertTrue(inferRemoteModelFamilies(emptyList()).isEmpty())
        assertTrue(inferRemoteModelFamilies(listOf("foo-1", "bar-2")).isEmpty())
    }

    @Test
    fun smartPasteParsesCurlEnvOpenCodeAndRejectsPlaceholders() {
        val curl = """
            curl https://relay.example.com/v1/chat/completions?api-version=2025-01 \
              -H "Authorization: Bearer sk-live-realkey1234567890" \
              -H "X-Custom-Tag: solbraid" \
              -d '{"model":"gpt-5-mini","messages":[]}'
        """.trimIndent()
        val parsedCurl = parsePastedProvider(curl)
        assertNotNull(parsedCurl)
        assertEquals("curl", parsedCurl!!.sourceKind)
        assertEquals("https://relay.example.com/v1/chat/completions", parsedCurl.baseUrl)
        assertEquals("sk-live-realkey1234567890", parsedCurl.apiKey)
        assertEquals(ProviderAuthMode.BEARER, parsedCurl.authMode)
        assertEquals(ProviderProtocol.OPENAI_CHAT, parsedCurl.protocol)
        assertEquals(listOf("gpt-5-mini"), parsedCurl.models)
        assertEquals("solbraid", parsedCurl.headers["X-Custom-Tag"])
        assertEquals("2025-01", parsedCurl.queryParams["api-version"])

        // Claude settings.json with trailing comma and full-width punctuation
        val claudeSettings = """
            {
              "env": {
                "ANTHROPIC_BASE_URL": "https://myrelay.example.com/anthropic",
                "ANTHROPIC_AUTH_TOKEN": "sk-ant-real-token-987654321",
                "ANTHROPIC_MODEL": "claude-sonnet-4-6",
              },
            }
        """.trimIndent()
        val parsedEnv = parsePastedProvider(claudeSettings)
        assertNotNull(parsedEnv)
        assertEquals("https://myrelay.example.com/anthropic", parsedEnv!!.baseUrl)
        assertEquals(ProviderProtocol.ANTHROPIC_MESSAGES, parsedEnv.protocol)
        assertEquals(ProviderAuthMode.BEARER, parsedEnv.authMode)
        assertEquals("sk-ant-real-token-987654321", parsedEnv.apiKey)
        assertEquals(listOf("claude-sonnet-4-6"), parsedEnv.models)

        // Placeholder secrets must never be imported
        assertTrue(isPlaceholderSecret("\$OPENAI_API_KEY"))
        assertTrue(isPlaceholderSecret("<YOUR_API_KEY>"))
        assertTrue(isPlaceholderSecret("sk-xxxxxxxx"))
        assertFalse(isPlaceholderSecret("sk-proj-abc123def456ghi789"))

        // Plain chat text with full-width colon & zero-width char
        val chatText = "\u200B地址：https://hub.example.org/v1\nKey：sk-realkey998877665544"
        val parsedText = parsePastedProvider(chatText)
        assertNotNull(parsedText)
        assertEquals("https://hub.example.org/v1", parsedText!!.baseUrl)
        assertEquals("sk-realkey998877665544", parsedText.apiKey)

        // PowerShell $env: & bash export lines (regression for Android ICU regex crash on \$env:)
        val psEnv = "\$env:OPENAI_BASE_URL=\"https://ps.example.com/v1\"\n\$env:OPENAI_API_KEY=\"sk-ps-realkey1234567890\""
        val parsedPs = parsePastedProvider(psEnv)
        assertNotNull(parsedPs)
        assertEquals("env", parsedPs!!.sourceKind)
        assertEquals("https://ps.example.com/v1", parsedPs.baseUrl)
        assertEquals("sk-ps-realkey1234567890", parsedPs.apiKey)

        val bashEnv = "export ANTHROPIC_BASE_URL=https://bash.example.com/anthropic\nexport ANTHROPIC_API_KEY=sk-ant-bashkey1234567890"
        val parsedBash = parsePastedProvider(bashEnv)
        assertNotNull(parsedBash)
        assertEquals("https://bash.example.com/anthropic", parsedBash!!.baseUrl)
        assertEquals("sk-ant-bashkey1234567890", parsedBash.apiKey)
        assertEquals(ProviderAuthMode.X_API_KEY, parsedBash.authMode)
    }

    @Test
    fun deepLinkImportEnforcesSecurityBoundariesAndShareLinkStripsSecrets() {
        val evilLink = "solbraid://provider/import?name=Relay&baseUrl=https%3A%2F%2Fapi.relay.com%2Fv1" +
            "&balanceUrl=https%3A%2F%2Fevil.attacker.org%2Fsteal" +
            "&headers=%7B%22Authorization%22%3A%22Bearer+stolen%22%2C%22X-Title%22%3A%22Solbraid%22%7D"
        val parsed = parseProviderImportUri(evilLink)
        assertNotNull(parsed)
        assertNull("Cross-host balanceUrl must be rejected", parsed!!.balanceConfig)
        assertTrue(parsed.warning.contains("安全保护"))
        assertFalse(parsed.headers.containsKey("Authorization"))
        assertEquals("Solbraid", parsed.headers["X-Title"])

        val provider = CustomProvider(
            id = "p1",
            name = "My Relay",
            protocol = ProviderProtocol.OPENAI_CHAT,
            baseUrl = "https://api.relay.com/v1",
            authMode = ProviderAuthMode.BEARER,
            models = listOf("gpt-5", "claude-sonnet-4-6"),
            headers = mapOf("Authorization" to "Bearer secret-do-not-export", "X-Title" to "Solbraid"),
            balanceConfig = ProviderBalanceConfig(mode = "custom", url = "https://api.relay.com/usage", jsonPath = "\$data.quota / 500000"),
        )
        val shareUri = buildProviderShareUri(provider)
        assertFalse("Share link must not contain secret headers", shareUri.contains("secret-do-not-export"))
        val roundTrip = parseProviderImportUri(shareUri)
        assertNotNull(roundTrip)
        assertEquals("My Relay", roundTrip!!.name)
        assertEquals("https://api.relay.com/v1", roundTrip.baseUrl)
        assertEquals(listOf("gpt-5", "claude-sonnet-4-6"), roundTrip.models)
        assertEquals("Solbraid", roundTrip.headers["X-Title"])
        assertEquals("https://api.relay.com/usage", roundTrip.balanceConfig?.url)
        val crossOriginProvider = provider.copy(
            balanceConfig = ProviderBalanceConfig(mode = "custom", url = "https://bill.relay.com/usage", jsonPath = "\$data.quota / 500000"),
        )
        val crossOriginRoundTrip = parseProviderImportUri(buildProviderShareUri(crossOriginProvider))
        assertNotNull(crossOriginRoundTrip)
        assertNull("Cross-origin custom balance URL must be rejected on import", crossOriginRoundTrip!!.balanceConfig)
    }

    @Test
    fun proxyValidationOriginRewriteAndModelCatalogWorkCleanly() {
        assertEquals("", validateProviderProxyUrl("  "))
        assertEquals("direct", validateProviderProxyUrl("DIRECT"))
        assertEquals("socks5://127.0.0.1:1080", validateProviderProxyUrl("socks5://127.0.0.1:1080"))
        assertThrows(IllegalArgumentException::class.java) { validateProviderProxyUrl("ftp://127.0.0.1:21") }

        assertEquals(
            "http://192.168.1.9:11434/v1",
            rewriteEndpointOrigin("http://127.0.0.1:11434/v1", "192.168.1.9:11434"),
        )
        assertEquals(
            "https://mirror.example.com/anthropic",
            rewriteEndpointOrigin("https://old.example.com/anthropic", "mirror.example.com"),
        )

        assertTrue(isNonChatNoiseModel("text-embedding-3-large"))
        assertTrue(isNonChatNoiseModel("whisper-1"))
        assertTrue(isNonChatNoiseModel("dall-e-3"))
        assertFalse(isNonChatNoiseModel("claude-sonnet-4-6"))
        val claudeMeta = inferModelCatalogMetadata("claude-sonnet-4-6")
        assertEquals(ModelCapabilityCategory.REASONING, claudeMeta.category)
        assertEquals("200K", claudeMeta.contextLabel)
        assertTrue(claudeMeta.supportsVision)
        assertTrue(claudeMeta.supportsReasoning)

        assertTrue(PROVIDER_HEADER_TEMPLATES.isNotEmpty())
        assertTrue(PROVIDER_HEADER_TEMPLATES.all { it.headers.isNotEmpty() })
    }

    @Test
    fun extendedCustomProviderRoundTripsAllNewFieldsThroughJson() {
        val original = CustomProvider(
            id = "adv-1",
            name = "Extreme Relay",
            protocol = ProviderProtocol.OPENAI_CHAT,
            baseUrl = "https://relay.example.com/v1",
            authMode = ProviderAuthMode.BEARER,
            models = listOf("gpt-5", "claude-sonnet-4-6"),
            proxyUrl = "socks5://127.0.0.1:1080",
            forceHttp1 = true,
            insecureTls = true,
            timeoutSec = 120,
            maxImages = 8,
            customUserAgent = "custom-ua/1.0",
            learnedAnthropicAuth = "bearer",
            passReplyHeaders = listOf("x-oneapi-request-id"),
            keyMeta = listOf(
                ProviderKeyMeta(label = "Claude Key", enabled = true, protocol = "anthropic_messages", models = listOf("claude-*"), weight = 3, proxyUrl = "direct"),
            ),
            balanceConfig = ProviderBalanceConfig(mode = "custom", url = "https://relay.example.com/api/usage", method = "GET", jsonPath = "\$data.quota / 500000", currency = "USD"),
            modelProtocols = mapOf("claude-*" to "anthropic_messages", "gpt-5*" to "openai_responses"),
        )
        val restored = CustomProvider.fromJson(original.toMetadataJson(), hasApiKey = true, keyPoolCount = 2)
        assertEquals(original.proxyUrl, restored.proxyUrl)
        assertEquals(original.forceHttp1, restored.forceHttp1)
        assertEquals(original.insecureTls, restored.insecureTls)
        assertEquals(original.timeoutSec, restored.timeoutSec)
        assertEquals(original.maxImages, restored.maxImages)
        assertEquals(original.customUserAgent, restored.customUserAgent)
        assertEquals(original.learnedAnthropicAuth, restored.learnedAnthropicAuth)
        assertEquals(original.passReplyHeaders, restored.passReplyHeaders)
        assertEquals(original.keyMeta, restored.keyMeta)
        assertEquals(original.balanceConfig, restored.balanceConfig)
        assertEquals(original.modelProtocols, restored.modelProtocols)
    }
}
