package com.galiais.agent

import com.galiais.agent.engine.AgentPermissionState
import com.galiais.agent.engine.MarketMcpListing
import com.galiais.agent.engine.MarketPluginListing
import com.galiais.agent.engine.MarketSkillListing
import com.galiais.agent.engine.PERMISSION_CAPABLE_AGENTS
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionMarketTest {

    @Test
    fun `market skill listing preserves repository path and install url`() {
        val json = JSONObject()
            .put("id", "skill:anthropics/skills:pdf")
            .put("skillId", "anthropics-skills-pdf")
            .put("sourceSkillId", "pdf")
            .put("name", "pdf")
            .put("description", "PDF 处理")
            .put("source", "Anthropic Skills")
            .put("repo", "anthropics/skills")
            .put("ref", "main")
            .put("path", "skills/pdf")
            .put("installUrl", "https://github.com/anthropics/skills/tree/main/skills/pdf")
            .put("homepage", "https://github.com/anthropics/skills")

        val listing = MarketSkillListing.fromJson(json)
        assertEquals("anthropics-skills-pdf", listing.skillId)
        assertEquals("pdf", listing.sourceSkillId)
        assertEquals("skills/pdf", listing.path)
        assertTrue(listing.installUrl.contains("/tree/main/skills/pdf"))
    }

    @Test
    fun `market mcp listing projects into a managed server with secrets and targets`() {
        val json = JSONObject()
            .put("id", "mcp:com.example/demo")
            .put("serverId", "market-com.example-demo")
            .put("name", "Demo MCP")
            .put("packageName", "com.example/demo")
            .put("transport", "stdio")
            .put("command", "npx")
            .put("args", JSONArray().put("-y").put("demo-mcp@1.2.0"))
            .put("env", JSONObject().put("MODE", "fast"))
            .put("secretEnvKeys", JSONArray().put("TOKEN"))
            .put("requiredEnvKeys", JSONArray().put("TOKEN"))
            .put("headers", JSONObject())

        val listing = MarketMcpListing.fromJson(json)
        val server = listing.toManagedServer(targets = listOf("pi", "omp"), scope = "project:/workspace/demo")
        assertEquals("market-com.example-demo", server.id)
        assertEquals("stdio", server.transport)
        assertEquals(listOf("-y", "demo-mcp@1.2.0"), server.args)
        assertEquals(listOf("TOKEN"), server.secretEnvKeys)
        assertEquals(mapOf("MODE" to "fast"), server.env)
        assertEquals(listOf("pi", "omp"), server.targets)
        assertEquals("project:/workspace/demo", server.scope)
        assertTrue(server.enabled)
    }

    @Test
    fun `market mcp listing supports remote transports`() {
        val listing = MarketMcpListing.fromJson(
            JSONObject()
                .put("id", "mcp:remote")
                .put("serverId", "market-remote")
                .put("name", "Remote")
                .put("transport", "http")
                .put("url", "https://example.com/mcp"),
        )
        val server = listing.toManagedServer(targets = listOf("claude"), scope = "global")
        assertEquals("http", server.transport)
        assertEquals("https://example.com/mcp", server.url)
        assertEquals(null, server.command)
    }

    @Test
    fun `market plugin listing reads package marketplace and installed state`() {
        val npm = MarketPluginListing.fromJson(
            JSONObject()
                .put("id", "npm:pi-mcp-adapter")
                .put("agent", "pi")
                .put("name", "pi-mcp-adapter")
                .put("package", "npm:pi-mcp-adapter")
                .put("version", "0.4.0")
                .put("installed", true),
        )
        assertEquals("npm:pi-mcp-adapter", npm.packageSpec)
        assertEquals("", npm.marketplace)
        assertTrue(npm.installed)

        val marketplace = MarketPluginListing.fromJson(
            JSONObject()
                .put("id", "code-review@claude-plugins-official")
                .put("agent", "claude")
                .put("name", "code-review")
                .put("marketplace", "claude-plugins-official")
                .put("marketplaceRepo", "anthropics/claude-plugins-official")
                .put("sourceName", "Claude 官方插件目录")
                .put("installed", false),
        )
        assertEquals("claude-plugins-official", marketplace.marketplace)
        assertEquals("anthropics/claude-plugins-official", marketplace.marketplaceRepo)
        assertFalse(marketplace.installed)
    }

    @Test
    fun `agent permission state labels a known preset and falls back to custom`() {
        val options = JSONArray()
            .put(JSONObject().put("id", "strict").put("label", "只读").put("description", "禁止写入"))
            .put(JSONObject().put("id", "full").put("label", "完全信任"))
        val known = AgentPermissionState.fromJson(
            JSONObject()
                .put("agent", "pi")
                .put("preset", "strict")
                .put("effective", "read, grep")
                .put("managed", true)
                .put("options", options),
        )
        assertEquals("只读", known.currentLabel)
        assertTrue(known.managed)
        assertEquals(2, known.options.size)

        val custom = AgentPermissionState.fromJson(
            JSONObject().put("agent", "opencode2").put("preset", "custom").put("options", options),
        )
        assertEquals("自定义", custom.currentLabel)
        assertFalse(custom.managed)
    }

    @Test
    fun `permission capable agents cover pi omp and opencode only`() {
        assertEquals(setOf("pi", "omp", "opencode2"), PERMISSION_CAPABLE_AGENTS)
    }
}
