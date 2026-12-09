package com.galiais.agent

import com.galiais.agent.engine.debug.DebugCheckStatus
import com.galiais.agent.engine.debug.DebugHealthCheckItem
import com.galiais.agent.engine.debug.DebugOsKind
import com.galiais.agent.engine.debug.DebugParsers
import com.galiais.agent.engine.debug.DebugPrivilegeLevel
import com.galiais.agent.engine.debug.DebugRedactor
import com.galiais.agent.engine.debug.DebugTarget
import com.galiais.agent.engine.debug.DebugTargetKind
import com.galiais.agent.engine.debug.DebugWiretap
import com.galiais.agent.ui.searchSettingsDestinations
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugToolboxTest {

    @After
    fun tearDown() {
        DebugWiretap.setEnabled(false)
        DebugWiretap.clear()
    }

    @Test
    fun redactorStripsApiKeysBearerTokensPrivateKeysAndBase64() {
        val raw = """
            Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig
            api_key=sk-proj-1234567890abcdef123456
            "relaySecret":"super-secret-value-999"
            "imageBase64":"${"A".repeat(180)}"
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmU=
            -----END OPENSSH PRIVATE KEY-----
        """.trimIndent()
        val clean = DebugRedactor.redact(raw)
        assertFalse("不得泄露 Bearer token", clean.contains("eyJhbGci"))
        assertFalse("不得泄露 OpenAI key", clean.contains("1234567890abcdef"))
        assertFalse("不得泄露 relaySecret", clean.contains("super-secret-value-999"))
        assertFalse("不得泄露私钥正文", clean.contains("b3BlbnNzaC1rZXktdjE"))
        assertTrue("应包含私钥脱敏标记", clean.contains("[REDACTED_PRIVATE_KEY]"))
        assertTrue("应包含 Base64 脱敏标记", clean.contains("[REDACTED_BASE64:180B]"))
    }

    @Test
    fun crossOsParsersHandleAndroidLinuxMacOsAndWindowsOutputs() {
        // Android logcat & getprop
        val logs = DebugParsers.parseLogcat(
            """
            --------- beginning of main
            12-08 10:00:01.123  1200  1205 E GALAIS : token=sk-secret1234567890abc failed
            12-08 10:00:02.456  1200  1205 I ActivityManager: Start proc ok
            """.trimIndent(),
        )
        assertEquals(2, logs.size)
        assertEquals("E", logs[0].level)
        assertFalse(logs[0].message.contains("sk-secret1234567890abc"))

        val props = DebugParsers.parseGetprop("[ro.build.version.release]: [16]\n[ro.product.model]: [Pixel]\n")
        assertEquals(2, props.size)
        assertEquals("16", props.first { it.key == "ro.build.version.release" }.value)

        // Linux /proc/net/tcp & ss
        val procPorts = DebugParsers.parseProcNetTcp(
            "  sl  local_address rem_address   st\n   0: 0100007F:1F90 00000000:0000 0A 0:0 0:0 0 0 0 1234\n",
        )
        assertEquals(1, procPorts.size)
        assertEquals("127.0.0.1", procPorts[0].localAddress)
        assertEquals(8080, procPorts[0].port)

        val ssPorts = DebugParsers.parseSsPorts(
            "tcp LISTEN 0 128 127.0.0.1:29840 0.0.0.0:* users:((\"solbraid\",pid=4242,fd=5))\n",
        )
        assertEquals(1, ssPorts.size)
        assertEquals(29840, ssPorts[0].port)
        assertEquals(4242, ssPorts[0].pid)
        assertEquals("solbraid", ssPorts[0].processName)

        // macOS lsof & launchctl
        val macPorts = DebugParsers.parseLsofPorts(
            "COMMAND PID USER FD TYPE DEVICE SIZE/OFF NODE NAME\nnode 881 alice 12u IPv4 0x1 0t0 TCP 127.0.0.1:3000 (LISTEN)\n",
        )
        assertEquals(1, macPorts.size)
        assertEquals(3000, macPorts[0].port)
        assertEquals("node", macPorts[0].processName)

        val macSvcs = DebugParsers.parseLaunchctlServices("PID\tStatus\tLabel\n1234\t0\tcom.solbraid.desktop\n-\t0\tcom.apple.Finder\n")
        assertEquals(2, macSvcs.size)
        assertEquals("running", macSvcs[0].status)
        assertEquals("loaded", macSvcs[1].status)

        // Windows netstat & Get-Service
        val winPorts = DebugParsers.parseWindowsNetstat(
            "  TCP    0.0.0.0:29840          0.0.0.0:0              LISTENING       5120\n" +
                "  TCP    127.0.0.1:50000        127.0.0.1:443          ESTABLISHED     5120\n",
        )
        assertEquals(1, winPorts.size)
        assertEquals(29840, winPorts[0].port)
        assertEquals(5120, winPorts[0].pid)

        val winSvcs = DebugParsers.parseWindowsServices("SolbraidDesktop\tRunning\tAutomatic\tSolbraid PC Agent\n")
        assertEquals(1, winSvcs.size)
        assertEquals("SolbraidDesktop", winSvcs[0].name)
        assertEquals("Running", winSvcs[0].status)

        // Linux systemd & ps
        val systemd = DebugParsers.parseSystemdServices("docker.service loaded active running Docker Application Container Engine\n")
        assertEquals(1, systemd.size)
        assertEquals("active", systemd[0].status)

        val procs = DebugParsers.parseUnixPs("PID PPID USER %CPU RSS COMM ARGS\n900 1 agent 3.5 20480 node /usr/bin/node agent-hub.mjs\n")
        assertEquals(1, procs.size)
        assertEquals(900, procs[0].pid)
        assertEquals(20f, procs[0].memMb, 0.1f)
    }

    @Test
    fun wiretapIsZeroCostWhenDisabledAndBoundedWhenEnabled() {
        DebugWiretap.setEnabled(false)
        DebugWiretap.clear()
        DebugWiretap.record("agent-hub", "sessions/list", 10L, true)
        assertTrue("关闭时不应记录任何抓包项", DebugWiretap.entriesFlow.value.isEmpty())

        DebugWiretap.setEnabled(true)
        repeat(DebugWiretap.MAX_ENTRIES + 25) { i ->
            DebugWiretap.record("agent-hub", "m/$i", i.toLong(), true, requestParams = "{\"api_key\":\"sk-live-secret-$i\"}")
        }
        val items = DebugWiretap.entriesFlow.value
        assertEquals(DebugWiretap.MAX_ENTRIES, items.size)
        assertTrue(items.last().method == "m/${DebugWiretap.MAX_ENTRIES + 24}")
        assertFalse(items.last().requestSummary.contains("sk-live-secret-"))
    }

    @Test
    fun diagnosticReportAndSettingsSearchIncludeDebugToolbox() {
        val target = DebugTarget(
            id = "android-host",
            title = "手机本机",
            subtitle = "Android 16",
            kind = DebugTargetKind.ANDROID_HOST,
            osKind = DebugOsKind.ANDROID,
            privilege = DebugPrivilegeLevel.SHIZUKU,
            capabilities = emptySet(),
        )
        val md = DebugParsers.formatDiagnosticMarkdown(
            target = target,
            checks = listOf(DebugHealthCheckItem("权限", "Shizuku", DebugCheckStatus.OK, "在线")),
            metrics = null,
            recentLogs = emptyList(),
            wiretap = emptyList(),
        )
        assertTrue(md.contains("Solbraid 调试诊断报告"))
        assertTrue(md.contains("[正常]"))

        for (q in listOf("调试", "logcat", "Windows", "抓包", "电池")) {
            val hits = searchSettingsDestinations(q)
            assertTrue("搜索词 '$q' 应命中 settings/debug", hits.any { it.route == "settings/debug" })
        }
    }
}
