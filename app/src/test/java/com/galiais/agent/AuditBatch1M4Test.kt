package com.galiais.agent

import com.galiais.agent.engine.*
import java.net.URLEncoder
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuditBatch1M4Test {
    @Test fun importAndSaveRequireExactOrigin() {
        val base = "https://api.relay.co.uk/v1"
        fun draft(url: String) = parseProviderImportUri(
            "solbraid://provider/import?baseUrl=" + URLEncoder.encode(base, "UTF-8") +
                "&balanceUrl=" + URLEncoder.encode(url, "UTF-8")
        )!!
        val valid = "https://API.relay.co.uk:443/usage"
        assertTrue(isSameExactOrigin(draft(valid).balanceConfig!!.url, base))
        assertTrue(isSameExactOrigin(validateCustomBalanceUrl(valid, base), base))
        listOf("https://other.co.uk/usage", "https://bill.relay.co.uk/usage",
            "https://api.relay.co.uk:8443/usage", "http://api.relay.co.uk/usage",
            "https://u@api.relay.co.uk/usage", "https://api.relay.co.uk:0/usage").forEach {
            assertNull(draft(it).balanceConfig)
            assertTrue(runCatching { validateCustomBalanceUrl(it, base) }.isFailure)
        }
    }

    @Test fun syncPayloadKeepsSecretValuesInPrivateSection() {
        val server = ManagedMcpServer(id = "s", name = "project", scope = "project:/tmp/p",
            env = mapOf("TEST_KEY" to "private-marker", "PUBLIC" to "ok"),
            secretEnvKeys = listOf("TEST_KEY"), headers = mapOf("authorization" to "private-marker"),
            secretHeaderKeys = listOf("Authorization"))
        val secrets = JSONObject().put("s", JSONObject().put("TEST_KEY", "private-marker"))
        val payload = ExtensionRepository.syncPayload(
            ExtensionRegistry(mcpServers = listOf(server)),
            secrets,
            webSearchEnabled = false,
            webSearchConfig = null,
        )
        val registry = payload.getJSONObject("registry")
        val projected = registry.getJSONArray("mcpServers").getJSONObject(0)
        assertFalse(registry.toString().contains("private-marker"))
        assertEquals("ok", projected.getJSONObject("env").getString("PUBLIC"))
        assertEquals("TEST_KEY", projected.getJSONArray("secretEnvKeys").getString(0))
        assertEquals("Authorization", projected.getJSONArray("secretHeaderKeys").getString(0))
        assertEquals("private-marker", payload.getJSONObject("secrets").getJSONObject("s").getString("TEST_KEY"))
    }

    @Test fun keyMetadataFollowsOriginalPoolIndex() {
        val keys = providerKeyEntries(listOf("", "disabled"), "legacy", listOf(ProviderKeyMeta(), ProviderKeyMeta(enabled = false)))
        assertEquals(listOf("disabled"), keys.map { it.first })
        assertFalse(keys.single().second.enabled)
    }
}
