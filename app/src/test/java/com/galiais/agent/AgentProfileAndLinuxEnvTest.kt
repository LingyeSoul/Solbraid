package com.galiais.agent

import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.AgentProfileCloneOptions
import com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
import com.galiais.agent.engine.EngineDiscoveryState
import com.galiais.agent.engine.LinuxBindMount
import com.galiais.agent.engine.LinuxDevicePassthrough
import com.galiais.agent.engine.LinuxDistroCatalog
import com.galiais.agent.engine.LinuxDistroOpsConfig
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxNetworkConfig
import com.galiais.agent.engine.LinuxRuntimeTuning
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.ui.accountAuthModeLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProfileAndLinuxEnvTest {

    @Test
    fun agentProfileJsonRoundTripAndBaseProtection() {
        val original = AgentProfile(
            id = AgentProfile.newProfileId("claude"),
            baseEngineId = "claude",
            name = "审计分身",
            groupName = "安全套装",
            badgeColorHex = "#0EA5E9",
            defaultLinuxEnvId = "lx12ab34",
            defaultCwd = "/home/agent/audit",
            providerId = "prov-1",
            model = "claude-sonnet-4-6",
            effort = "high",
            permissionMode = "plan",
            systemPromptPrefix = "只读审查模式",
            extraEnv = mapOf("AUDIT_STRICT" to "1"),
            extraCliArgs = listOf("--verbose"),
            cloneOptions = AgentProfileCloneOptions(copyConfig = true, copyAuth = false),
        ).normalized()

        val decoded = AgentProfile.fromJson(original.toJson())
        assertNotNull(decoded)
        assertEquals(original, decoded)
        assertFalse(original.isBase)
        assertTrue(original.id.startsWith("cc_"))

        // 绝不允许伪造基础三 Agent ID 覆盖基准层
        val sanitizedBase = AgentProfile.sanitizeProfileId("codex")
        assertNotEquals("codex", sanitizedBase)
        assertTrue(AgentProfile.fromJson(original.toJson().put("id", "claude")) == null)

        // AgentCatalog 动态挂载克隆同时保持基础内置 Agent 不可变
        AgentCatalog.setClonedProfiles(listOf(original))
        try {
            assertEquals(6, AgentCatalog.baseOnly().size)
            assertEquals(7, AgentCatalog.all().size)
            assertTrue(AgentCatalog.isClonedProfile(original.id))
            assertFalse(AgentCatalog.isClonedProfile("codex"))
            assertFalse(AgentCatalog.isClonedProfile("pi"))
            assertEquals("claude", AgentCatalog.baseEngineOf(original.id))
        } finally {
            AgentCatalog.setClonedProfiles(emptyList())
        }
    }

    @Test
    fun linuxEnvConfigRoundTripRecipeRedactionAndSocketPathBudget() {
        val env = LinuxEnvConfig(
            id = LinuxEnvConfig.newShortEnvId(),
            name = "Alpine 极速区",
            distroId = "alpine",
            distroVersion = "3.21",
            distroLabel = "Alpine 3.21 (musl)",
            backend = RUNTIME_MODE_ROOT,
            sourceKind = "builtin",
            isMusl = true,
            idleSleepMinutes = 15,
            mounts = listOf(LinuxBindMount(hostPath = "/sdcard/Projects", guestPath = "/mnt/projects", readOnly = true)),
            network = LinuxNetworkConfig(
                proxyMode = "custom",
                proxyUrl = "http://user:supersecret@127.0.0.1:7890",
                dnsMode = "custom",
                dnsServers = listOf("223.5.5.5", "1.1.1.1"),
                hostsEntries = listOf("127.0.0.1 dev.local"),
                hostname = "alpine-lab",
                sshdEnabled = true,
                sshdPort = 2223,
            ),
            devices = LinuxDevicePassthrough(usb = true, gpu = true, tun = true, sysMountMode = "ro", customDevNodes = listOf("/dev/net/tun")),
            tuning = LinuxRuntimeTuning(shmSizeMb = 256, hidePid = true, cpuQuotaPercent = 200, memoryMaxMb = 2048, prootNoSeccomp = false),
            distroOps = LinuxDistroOpsConfig(
                mirrorPreset = "tuna",
                envVars = mapOf("LANG" to "C.UTF-8", "API_TOKEN" to "secret-xyz", "DB_PASSWORD" to "pw123"),
            ),
        ).normalized()

        val roundTrip = LinuxEnvConfig.fromJson(env.toJson())
        assertEquals(env, roundTrip)

        // 配方 JSON 必须自动脱敏代理密码与含 TOKEN/PASSWORD 的环境变量
        val recipe = env.toRecipeJson()
        assertFalse(recipe.contains("supersecret"))
        assertFalse(recipe.contains("secret-xyz"))
        assertFalse(recipe.contains("pw123"))
        assertTrue(recipe.contains("C.UTF-8"))

        val imported = LinuxEnvConfig.fromRecipeJson(recipe)
        assertNotEquals(env.id, imported.id)
        assertFalse(imported.isDefault)
        assertEquals("alpine", imported.distroId)
        assertTrue(imported.isMusl)

        // 校验 Android AF_UNIX sun_path 108 字节硬上限安全余量
        val deepestAndroidSocket = "/data/user/999/com.galiais.agent.debug/files/lx/${env.id}/home/agent/.galiais/mux/agent-hub.sock"
        assertTrue("Unix socket path must be < 108 bytes, was ${deepestAndroidSocket.length}", deepestAndroidSocket.toByteArray().size < 108)
    }

    @Test
    fun distroCatalogCoversAllRequestedDistros() {
        val ids = LinuxDistroCatalog.FAMILIES.map { it.distroId }.toSet()
        assertTrue(
            ids.containsAll(
                setOf(
                    "ubuntu", "debian", "alpine", "arch", "fedora", "kali",
                    "rockylinux", "almalinux", "centos", "opensuse", "void",
                    "devuan", "gentoo", "oracle", "openeuler", "amazonlinux", "openwrt",
                ),
            ),
        )
        assertEquals("apk", LinuxDistroCatalog.pkgManagerFor("alpine"))
        assertEquals("apk", LinuxDistroCatalog.pkgManagerFor("openwrt"))
        assertEquals("pacman", LinuxDistroCatalog.pkgManagerFor("arch"))
        assertEquals("dnf", LinuxDistroCatalog.pkgManagerFor("fedora"))
        assertEquals("dnf", LinuxDistroCatalog.pkgManagerFor("rockylinux"))
        assertEquals("dnf", LinuxDistroCatalog.pkgManagerFor("openeuler"))
        assertEquals("zypper", LinuxDistroCatalog.pkgManagerFor("opensuse"))
        assertEquals("xbps", LinuxDistroCatalog.pkgManagerFor("void"))
        assertEquals("emerge", LinuxDistroCatalog.pkgManagerFor("gentoo"))
        assertEquals("apt", LinuxDistroCatalog.pkgManagerFor("kali"))
        assertEquals(DEFAULT_LINUX_ENV_ID, LinuxEnvConfig.defaultPrimary(RUNTIME_MODE_PROOT).id)

        // 验证多版本预设、镜像站优先级与任意自定义版本号解析
        val ubuntu = LinuxDistroCatalog.findFamily("ubuntu")!!
        assertTrue(ubuntu.versions.size >= 5)
        val u2404Tuna = LinuxDistroCatalog.resolveCustomVersion(ubuntu, "24.04", "tuna")
        assertTrue(u2404Tuna.rootfsUrlArm64.contains("mirrors.tuna.tsinghua.edu.cn/lxc-images/images/ubuntu/noble/arm64/default/"))
        assertTrue(u2404Tuna.fallbackUrlArm64.contains("partner-images.canonical.com"))

        val u2604 = LinuxDistroCatalog.resolveCustomVersion(ubuntu, "26.04", "tuna")
        assertEquals("resolute", u2604.lxcRelease)
        val uPatch = LinuxDistroCatalog.resolveCustomVersion(ubuntu, "24.04.5", "ustc")
        assertEquals("noble", uPatch.lxcRelease)
        assertTrue(uPatch.rootfsUrlArm64.contains("mirrors.ustc.edu.cn/lxc-images/images/ubuntu/noble/arm64/default/"))
        assertEquals("ubuntu:24.04.5", uPatch.defaultOciRef)

        val alpine = LinuxDistroCatalog.findFamily("alpine")!!
        val a316 = LinuxDistroCatalog.resolveCustomVersion(alpine, "v3.16.2", "tuna")
        assertEquals("3.16.2", a316.version)
        assertEquals("3.16", a316.lxcRelease)
        assertTrue(a316.isMusl)
        assertEquals("alpine:3.16.2", a316.defaultOciRef)

        val debian = LinuxDistroCatalog.findFamily("debian")!!
        val d12 = LinuxDistroCatalog.resolveCustomVersion(debian, "12.8", "official")
        assertEquals("bookworm", d12.lxcRelease)
        assertTrue(d12.rootfsUrlArm64.contains("images.linuxcontainers.org/images/debian/bookworm/arm64/default/"))

        val centos = LinuxDistroCatalog.findFamily("centos")!!
        val c9 = LinuxDistroCatalog.resolveCustomVersion(centos, "9", "tuna")
        assertEquals("9-Stream", c9.lxcRelease)
        assertEquals("quay.io/centos/centos:stream9", c9.defaultOciRef)

        // 验证 Void musl 与 Gentoo openrc / systemd 变体路径
        val voidFamily = LinuxDistroCatalog.findFamily("void")!!
        val voidMusl = LinuxDistroCatalog.resolveCustomVersion(voidFamily, "musl", "tuna")
        assertTrue(voidMusl.isMusl)
        assertTrue(voidMusl.rootfsUrlArm64.endsWith("/voidlinux/current/arm64/musl/"))

        val gentoo = LinuxDistroCatalog.findFamily("gentoo")!!
        val gOpenRc = LinuxDistroCatalog.resolveCustomVersion(gentoo, "openrc", "tuna")
        val gSystemd = LinuxDistroCatalog.resolveCustomVersion(gentoo, "systemd", "tuna")
        assertTrue(gOpenRc.rootfsUrlArm64.endsWith("/gentoo/current/arm64/openrc/"))
        assertTrue(gSystemd.rootfsUrlArm64.endsWith("/gentoo/current/arm64/systemd/"))
    }

    @Test
    fun jsonCleanStrAndAccountPoolNullGuards() {
        val obj = JSONObject()
            .put("nullVal", JSONObject.NULL)
            .put("literalNull", "null")
            .put("upperNull", "NULL")
            .put("undefVal", "undefined")
            .put("blankVal", "   ")
            .put("goodVal", "  pro  ")

        assertNull(obj.cleanStr("missing"))
        assertNull(obj.cleanStr("nullVal"))
        assertNull(obj.cleanStr("literalNull"))
        assertNull(obj.cleanStr("upperNull"))
        assertNull(obj.cleanStr("undefVal"))
        assertNull(obj.cleanStr("blankVal"))
        assertEquals("pro", obj.cleanStr("goodVal"))

        val disc = EngineDiscoveryState.fromJson(
            "antigravity",
            JSONObject()
                .put("loggedIn", true)
                .put("email", JSONObject.NULL)
                .put("plan", "null")
                .put("error", JSONObject.NULL),
        )
        assertEquals("", disc.email)
        assertEquals("", disc.plan)
        assertEquals("", disc.error)

        assertEquals("Google 个人", accountAuthModeLabel("consumer"))
        assertEquals("Google 个人", accountAuthModeLabel("oauth-personal"))
        assertEquals("Enterprise", accountAuthModeLabel("oauth-business"))
        assertEquals("Claude.ai", accountAuthModeLabel("claude.ai"))
        assertEquals("ChatGPT", accountAuthModeLabel("chatgpt"))
        assertEquals("API Key", accountAuthModeLabel("apiKey"))
        assertEquals("", accountAuthModeLabel("null"))
        assertEquals("", accountAuthModeLabel(null))
    }
}
