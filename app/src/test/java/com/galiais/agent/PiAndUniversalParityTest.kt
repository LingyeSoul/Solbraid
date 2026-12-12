package com.galiais.agent

import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.AgentProtocol
import com.galiais.agent.engine.BuiltInAgents
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.SlashCommand
import com.galiais.agent.engine.parseAgentSlashCommand
import com.galiais.agent.ui.ComposerPrimaryAction
import com.galiais.agent.ui.builtInSlashCommands
import com.galiais.agent.ui.computeComposerState
import com.galiais.agent.ui.disambiguateSkillAliases
import com.galiais.agent.ui.effortLabel
import com.galiais.agent.ui.matchesSlashQuery
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PiAndUniversalParityTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (File(dir, "app/src/main/java").isDirectory) return dir
            dir = dir.parentFile ?: return@repeat
        }
        return File(System.getProperty("user.dir") ?: ".").absoluteFile
    }

    @Test
    fun piManifestProtocolAndCloneFamilyAreWired() {
        val pi = AgentCatalog.find("pi")
        assertNotNull(pi)
        assertEquals(AgentProtocol.PI_RPC, pi!!.protocol)
        assertFalse("Pi is installed on-demand via npm", pi.preinstalled)
        assertEquals("@earendil-works/pi-coding-agent", pi.install.packageName)
        assertTrue(pi.capabilities.steer)
        assertTrue(pi.capabilities.fork)
        assertTrue(pi.capabilities.archive)
        assertTrue(pi.capabilities.models)
        assertTrue(pi.capabilities.effort)

        val piBase = EngineKind.PI
        val piClone = EngineKind.of("pi_work")
        assertTrue(piBase.isPiFamily)
        assertTrue(piClone.isPiFamily)
        assertEquals("pi", piBase.baseEngineId)
        assertEquals("pi", piClone.baseEngineId)
        assertEquals("pi", AgentCatalog.baseEngineOf("pi_work"))
        assertTrue(AgentCatalog.isClonedProfile("pi_work"))

        val key = ConversationKey(piBase, "sess-123")
        assertEquals("sb://s/pi/sess-123", key.shortSessionLink)
        assertEquals(key, ConversationKey.parseSessionLink("sb://s/pi/sess-123"))
    }

    @Test
    fun universalSteerAndQueueWorkAcrossAllAgents() {
        for (manifest in BuiltInAgents.ALL) {
            assertTrue("${manifest.id} must support universal steer", manifest.capabilities.steer)
            assertTrue("${manifest.id} catalog capabilities must enable steer", AgentCatalog.capabilitiesOf(manifest.engineKind).steer)
        }
        val agy = EngineKind.of("antigravity")
        for (engine in listOf(EngineKind.CODEX, EngineKind.CLAUDE, agy, EngineKind.PI, EngineKind.of("custom_acp"))) {
            val runningSteer = computeComposerState(running = true, canSteerMode = true, hasText = true)
            assertEquals("${engine.id} steer primary action", ComposerPrimaryAction.STEER, runningSteer.primaryAction)
            assertTrue("${engine.id} canSteer send", runningSteer.canSendPrimary)
            assertTrue("${engine.id} canQueue while steering", runningSteer.canQueue)

            val runningNoSteer = computeComposerState(running = true, canSteerMode = false, hasText = true)
            assertTrue("${engine.id} canQueue even without steer", runningNoSteer.canQueue)
        }
        assertEquals("关闭", effortLabel("off"))
    }

    @Test
    fun slashCommandsMaintainCrossAgentParityAndGateOnlyExclusiveFeatures() {
        val universal = setOf(
            "usage", "context", "compact", "queue", "rewind", "clear",
            "artifact", "agents", "add-dir", "doctor", "review", "diff", "preview", "export",
        )
        val agy = EngineKind.of("antigravity")
        val engines = listOf(EngineKind.CODEX, EngineKind.CLAUDE, agy, EngineKind.PI)
        val byEngine = engines.associateWith { builtInSlashCommands(it).map { cmd -> cmd.name }.toSet() }

        for ((engine, cmds) in byEngine) {
            for (name in universal) {
                assertTrue("${engine.id} missing universal command /$name", name in cmds)
            }
            assertTrue("${engine.id} must include /tui", "tui" in cmds)
        }

        // 严格校验各 Agent 真正独占的指令不会泄露到其他 Agent
        assertTrue("memory" in byEngine[EngineKind.CODEX]!!)
        assertFalse("memory" in byEngine[EngineKind.CLAUDE]!!)
        assertFalse("memory" in byEngine[EngineKind.PI]!!)

        assertTrue("reload" in byEngine[EngineKind.CLAUDE]!!)
        assertFalse("reload" in byEngine[EngineKind.CODEX]!!)
        assertFalse("reload" in byEngine[EngineKind.PI]!!)

        assertTrue("credits" in byEngine[agy]!!)
        assertTrue("swarm" in byEngine[agy]!!)
        assertFalse("credits" in byEngine[EngineKind.PI]!!)
        assertFalse("swarm" in byEngine[EngineKind.CODEX]!!)
    }

    @Test
    fun agentSkillCommandsKeepFriendlyAliasAndNativeHint() {
        val parsed = parseAgentSlashCommand(
            JSONObject()
                .put("name", "pua")
                .put("description", "高绩效文化技能")
                .put("aliases", JSONArray().put("skill:pua"))
                .put("input", JSONObject().put("hint", "[mode]")),
        )
        assertNotNull(parsed)
        assertEquals("pua", parsed!!.name)
        assertEquals(listOf("skill:pua"), parsed.aliases)
        assertEquals("[mode]", parsed.argumentHint)
        assertTrue(parsed.matchesSlashQuery("pua"))
        assertTrue(parsed.matchesSlashQuery("/skill:pua"))
        assertTrue(parsed.matchesSlashQuery("技能"))
        assertFalse(parsed.matchesSlashQuery("unrelated"))
    }

    @Test
    fun collidingSkillAliasesFallBackToCanonicalName() {
        val builtIn = listOf(
            SlashCommand("plan", "切换计划与协作模式", localAction = "plan"),
            SlashCommand("review", "审查代码改动", localAction = "review"),
        )
        val dynamic = listOf(
            SlashCommand("plan", "方案技能", aliases = listOf("skill:plan")),
            SlashCommand("review", "审查技能", aliases = listOf("skill:review")),
            SlashCommand("pua", "高绩效文化技能", aliases = listOf("skill:pua")),
        )
        val resolved = disambiguateSkillAliases(builtIn, dynamic)
        assertEquals(listOf("skill:plan", "skill:review", "pua"), resolved.map { it.name })
        assertEquals(emptyList<String>(), resolved.first().aliases)
    }

    @Test
    fun deleteModalAndConversationListEliminatePerRowDialogAndBlockingIpc() {
        val root = repoRoot()
        val listSrc = File(root, "app/src/main/java/com/galiais/agent/ui/ConversationListScreen.kt").readText()
        val rowBody = listSrc
            .substringAfter("private fun ConversationRow(")
            .substringBefore("\n@Composable")
        assertFalse("ConversationRow must not collect app.settings.state per row", rowBody.contains("app.settings.state.collectAsState()"))
        assertFalse("ConversationRow must not mount GaliaisConfirmDialog inside every row", rowBody.contains("GaliaisConfirmDialog("))

        val repoSrc = File(root, "app/src/main/java/com/galiais/agent/engine/ConversationRepository.kt").readText()
        assertTrue("ConversationRepository must guard optimistic delete against concurrent refresh", repoSrc.contains("deletingConversations"))
        assertTrue("ConversationRepository must provide universal steerQueuedNow", repoSrc.contains("suspend fun steerQueuedNow("))
        assertTrue("ConversationRepository must auto-drain universal FIFO queue", repoSrc.contains("scheduleAutoDrainQueue("))
    }

    @Test
    fun officialPiIconAndAllFourAgentEcosystemUisAreComplete() {
        val root = repoRoot()
        val piDrawable = File(root, "app/src/main/res/drawable/ic_agent_pi.xml")
        assertTrue("Official Pi vector icon must exist", piDrawable.isFile)
        val piXml = piDrawable.readText()
        assertTrue(piXml.contains("#E48A7A"))
        assertTrue(piXml.contains("#4F8EB3"))
        assertTrue(piXml.contains("#EAB65D"))

        val iconsSrc = File(root, "app/src/main/java/com/galiais/agent/ui/AgentIcons.kt").readText()
        assertTrue("AgentIcons must render official ic_agent_pi drawable", iconsSrc.contains("R.drawable.ic_agent_pi"))

        val engineScreensSrc = File(root, "app/src/main/java/com/galiais/agent/ui/SettingsEngineScreens.kt").readText()
        assertTrue("Codex detail must support toggleable native plugins", engineScreensSrc.contains("setNativePluginEnabled("))
        assertTrue("Codex detail must inspect plugin details", engineScreensSrc.contains("readNativePluginDetail("))
        assertTrue("Claude detail must mount ClaudeEcosystemSection", engineScreensSrc.contains("ClaudeEcosystemSection("))

        val detailSheetsSrc = File(root, "app/src/main/java/com/galiais/agent/ui/AgentDetailSheets.kt").readText()
        assertTrue("Universal detail (Antigravity & Pi) must mount UniversalAgentEcosystemSection", detailSheetsSrc.contains("UniversalAgentEcosystemSection("))

        val editorsASrc = File(root, "app/src/main/java/com/galiais/agent/ui/ExtensionEditorsA.kt").readText()
        assertTrue("TargetAgentsPicker must include Pi", editorsASrc.contains("\"pi\" to \"Pi\""))

        val listJson = org.json.JSONObject(
            """
            {
              "marketplaces": [{
                "name": "official",
                "plugins": [{
                  "id": "demo@official",
                  "name": "demo",
                  "installed": true,
                  "enabled": false,
                  "interface": {"displayName": "Demo Plugin", "shortDescription": "Demo desc", "category": "dev"}
                }]
              }]
            }
            """.trimIndent(),
        )
        val parsed = com.galiais.agent.engine.parseCodexPlugins(listJson, null)
        assertEquals(1, parsed.size)
        assertEquals("Demo Plugin", parsed[0].name)
        assertEquals("official", parsed[0].marketplaceName)
        assertFalse(parsed[0].enabled)

        val detailJson = org.json.JSONObject(
            """
            {
              "plugin": {
                "summary": {"id": "demo@official", "name": "demo"},
                "skills": [{"name": "skill-a"}],
                "mcpServers": ["mcp-a"],
                "hooks": [{"event": "PreToolUse"}],
                "apps": [{"name": "github"}]
              }
            }
            """.trimIndent(),
        )
        val detail = com.galiais.agent.engine.parseCodexPluginDetail(detailJson)
        assertNotNull(detail)
        assertEquals(listOf("skill-a"), detail!!.skills)
        assertEquals(listOf("mcp-a"), detail.mcpServers)
        assertEquals(listOf("PreToolUse"), detail.hooks)
        assertEquals(listOf("github"), detail.apps)

        // Codex 0.175 Apps/Connectors 解析
        val appsJson = org.json.JSONObject(
            """
            {
              "data": [{
                "id": "conn-gh",
                "name": "GitHub",
                "description": "Code & PR connector",
                "isAccessible": true,
                "isEnabled": true,
                "installUrl": "https://github.com"
              }]
            }
            """.trimIndent(),
        )
        val apps = com.galiais.agent.engine.parseCodexApps(appsJson)
        assertEquals(1, apps.size)
        assertEquals("GitHub", apps[0].name)
        assertTrue(apps[0].isAccessible)

        // Claude 2.1.341 highlights 推理摘要档位与子代理进度摘要
        val claudeSummaryIds = com.galiais.agent.ui.reasoningSummaryOptions(EngineKind.CLAUDE).map { it.first }
        assertTrue("highlights" in claudeSummaryIds)
        val claudeHostSrc = File(root, "runtime/claude-host.mjs").readText()
        assertTrue(claudeHostSrc.contains("agentProgressSummaries"))
        assertTrue(claudeHostSrc.contains("\"highlights\""))

        // 跨引擎 !cmd 原生快捷 Shell、Antigravity 压缩恢复与 Pi 原生设置/凭据
        val repoSrc = File(root, "app/src/main/java/com/galiais/agent/engine/ConversationRepository.kt").readText()
        assertTrue(repoSrc.contains("runShellCommand("))
        assertTrue(repoSrc.contains("runPiBash("))
        val ecoCardsSrc = File(root, "app/src/main/java/com/galiais/agent/ui/AgentEcosystemCards.kt").readText()
        assertTrue(ecoCardsSrc.contains("agyMcpAction("))
        assertTrue(ecoCardsSrc.contains("patchPiSettings("))
        assertTrue(ecoCardsSrc.contains("setPiAuthKey("))
    }
}
