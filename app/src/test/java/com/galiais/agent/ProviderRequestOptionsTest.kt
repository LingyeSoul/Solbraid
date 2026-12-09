package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderRequestOptionsTest {
    @Test fun completeOptionsSurviveMetadataExportAndImport() {
        val settings = ProviderRequestOptions.fromFields("non_stream", mapOf(
            "temperature" to "0.4", "maxOutputTokens" to "8192", "topP" to "0.9", "seed" to "-17",
            "stop" to "[\"END\",\"\\nUser:\"]", "parallelToolCalls" to "false", "reasoningEffort" to "high",
            "serviceTier" to "ultrafast",
        ), mapOf("google_gemini" to "{\"generationConfig\":{\"responseMimeType\":\"application/json\"}}"))
        val p = CustomProvider("params", "Parameters", ProviderProtocol.OPENAI_CHAT, "https://relay.example/v1", ProviderAuthMode.BEARER, listOf("model"), requestOptions = settings)
        val restored = parseProvidersBundleJson(p.toMetadataJson().toString()).first.single()
        assertEquals(settings, restored.requestOptions)
        assertEquals("non_stream", p.toGatewayJson(null).getJSONObject("requestOptions").getString("streamMode"))
        assertEquals(false, JSONObject(settings.parametersJson).get("parallelToolCalls"))
    }

    @Test fun unsetParametersPreserveAgentDefaults() {
        val options = ProviderRequestOptions.fromFields("auto", mapOf("temperature" to "", "store" to ""), emptyMap())
        assertFalse(options.configured)
        val legacy = CustomProvider.fromJson(JSONObject().put("id", "legacy").put("protocol", "openai_chat"), false)
        assertEquals(ProviderRequestOptions(), legacy.requestOptions)
    }

    @Test fun invalidNumericAndStructuredValuesCannotBeSaved() {
        for ((field, value) in listOf("temperature" to "NaN", "topP" to "1.5", "topK" to "1.5", "maxOutputTokens" to "0", "seed" to "2147483648", "stop" to "[1]", "stop" to "[\"\"]", "reasoningEffort" to "unknown")) {
            assertTrue("$field=$value", runCatching { ProviderRequestOptions.fromFields("auto", mapOf(field to value), emptyMap()) }.isFailure)
        }
    }

    @Test fun protocolOverridesPreserveAgentContentAndTransportOwnership() {
        for (key in listOf("model", "messages", "tools", "stream", "stream_options")) {
            assertTrue(key, runCatching { ProviderRequestOptions.fromFields("auto", emptyMap(), mapOf("openai_chat" to "{\"$key\":false}")) }.isFailure)
        }
        assertTrue(runCatching { ProviderRequestOptions.fromFields("auto", emptyMap(), mapOf("google_gemini" to "[]")) }.isFailure)
        assertTrue(runCatching { ProviderRequestOptions.fromFields("auto", emptyMap(), mapOf("openai_chat" to "{\"text\":{\"__proto__\":{}}}")) }.isFailure)
    }
}
