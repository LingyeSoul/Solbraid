package com.galiais.agent

import com.galiais.agent.engine.mobile.computeFileSha256Hex
import com.galiais.agent.engine.mobile.extractLastJsonObject
import com.galiais.agent.engine.mobile.formatWatchdogOutcomeNotice
import com.galiais.agent.engine.mobile.isWatchdogTerminalPhase
import com.galiais.agent.engine.mobile.parseSelfBuildHostStatus
import com.galiais.agent.engine.mobile.watchdogPhaseLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SelfBuildWatchdogHardeningTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun extractLastJsonObjectIgnoresLeadingWarnings() {
        val raw = """
            WARNING: linker warning on stdout
            not-json line
            {"ok":true,"txId":"tx-99","spawned":true}
        """.trimIndent()
        val parsed = extractLastJsonObject(raw)
        assertNotNull(parsed)
        assertEquals("tx-99", parsed!!.optString("txId"))
        assertNull(extractLastJsonObject("plain stderr without json"))
    }

    @Test
    fun parseSelfBuildHostStatusExtractsEnrichedDiagnostics() {
        val raw = """
            [notice] diagnostic banner
            {"status":{"txId":"tx-1","phase":"healthy","ok":true,"rolledBack":false,"dmSubmitted":true,"detail":"ok","ts":1700000000000},"heartbeat":{"versionName":"1.0.4","versionCode":14,"pid":4242},"hasBackup":true,"backupApk":"/data/adb/solbraid-self-update/backup-old/base.apk","backupGeneration":"backup-old","backupVersionCode":13,"backupSizeBytes":600000000,"backupCreatedTs":1699999000000,"active":true,"activePid":9001,"activeTxId":"tx-1","diskFreeMb":24576,"logFile":"/data/adb/solbraid-self-update/watchdog.log","logTail":"[1] ok\n[2] done"}
        """.trimIndent()
        val parsed = parseSelfBuildHostStatus(raw)
        assertTrue(parsed.optBoolean("hasBackup"))
        assertEquals(13L, parsed.optLong("backupVersionCode"))
        assertEquals(600000000L, parsed.optLong("backupSizeBytes"))
        assertTrue(parsed.optBoolean("watchdogActive"))
        assertEquals(9001, parsed.optInt("watchdogActivePid"))
        assertEquals("tx-1", parsed.optString("watchdogActiveTxId"))
        assertEquals(24576L, parsed.optLong("diskFreeMb"))
        assertEquals("[1] ok\n[2] done", parsed.optString("watchdogLogTail"))
        assertEquals("healthy", parsed.optJSONObject("watchdogStatus")?.optString("phase"))
        assertEquals(14L, parsed.optJSONObject("heartbeat")?.optLong("versionCode"))
    }

    @Test
    fun formatWatchdogOutcomeNoticeHandlesPostHandoffAndStartupRollback() {
        val now = 1_700_000_100_000L
        val failed = JSONObject()
            .put("txId", "tx-a")
            .put("phase", "backup_failed")
            .put("ok", false)
            .put("rolledBack", false)
            .put("detail", "pm path 失败")
            .put("ts", now - 5_000L)

        // Matching txId notifies user immediately
        val postNotice = formatWatchdogOutcomeNotice(failed, expectedTxId = "tx-a", nowMs = now)
        assertNotNull(postNotice)
        assertTrue(postNotice!!.contains("旧版备份失败"))
        assertTrue(postNotice.contains("pm path 失败"))
        // Non-matching txId is ignored
        assertNull(formatWatchdogOutcomeNotice(failed, expectedTxId = "tx-other", nowMs = now))

        // Startup notice triggers on recent automatic rollback, ignores stale or healthy
        val autoRollback = JSONObject()
            .put("txId", "tx-b")
            .put("phase", "rolled_back")
            .put("ok", false)
            .put("rolledBack", true)
            .put("detail", "新版本启动异常，已自动回滚")
            .put("ts", now - 30_000L)
        assertEquals(
            "新版本启动异常，已自动回滚",
            formatWatchdogOutcomeNotice(autoRollback, expectedTxId = null, nowMs = now),
        )
        assertNull(
            formatWatchdogOutcomeNotice(
                autoRollback.put("ts", now - 10 * 60_000L),
                expectedTxId = null,
                nowMs = now,
            ),
        )
        val healthy = JSONObject()
            .put("txId", "tx-c")
            .put("phase", "healthy")
            .put("ok", true)
            .put("rolledBack", false)
            .put("ts", now - 1_000L)
        assertNull(formatWatchdogOutcomeNotice(healthy, expectedTxId = null, nowMs = now))
        assertNull(formatWatchdogOutcomeNotice(healthy, expectedTxId = "tx-c", nowMs = now))
    }

    @Test
    fun streamingSha256AndFrameWaitAndPhaseLabelsMatchSpec() {
        val f = File(temp.root, "sample.bin").apply { writeText("solbraid-watchdog") }
        assertEquals(
            "14206a0b905905be2182113d7def78e2763439c6c8dc42d932ffb6a6dda762d8",
            computeFileSha256Hex(f),
        )
        assertEquals(6_000L, resolveHeartbeatFrameWaitMs(isInteractive = true))
        assertEquals(1_200L, resolveHeartbeatFrameWaitMs(isInteractive = false))
        assertEquals("空间不足", watchdogPhaseLabel("insufficient_space"))
        assertEquals("候选包校验失败", watchdogPhaseLabel("stage_failed"))
        assertTrue(isWatchdogTerminalPhase("backup_failed"))
        assertTrue(isWatchdogTerminalPhase("healthy"))
        assertFalse(isWatchdogTerminalPhase("verifying"))
    }
}
