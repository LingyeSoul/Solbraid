package com.galiais.agent

import com.galiais.agent.engine.runDrained
import com.galiais.agent.engine.switchSnapshotRoot
import com.galiais.agent.engine.mobile.StagedApkLeases
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditBatch2M1Test {
    @get:Rule val temp = TemporaryFolder()
    private val repo = generateSequence(File(".").canonicalFile) { it.parentFile }
        .first { File(it, "runtime/self-update-watchdog.sh").isFile }
    private val watchdog get() = File(repo, "runtime/self-update-watchdog.sh").readText()

    @Test(timeout = 8000) fun bothPipesDrainEvenAfterCaptureLimit() {
        val started = System.nanoTime()
        val proc = ProcessBuilder("sh", "-c", "head -c 1000000 /dev/zero >&2; head -c 1000000 /dev/zero").start()
        val result = runDrained(proc, started, 5)
        assertEquals(0, result.code)
        assertEquals(512000, result.stdout.length)
        assertEquals(256000, result.stderr.length)
    }

    @Test(timeout = 4000) fun blockedHandshakeUsesLaunchDeadline() {
        val started = System.nanoTime()
        val proc = ProcessBuilder("sleep", "12").start()
        try {
            assertEquals(124, runDrained(proc, started, 1, acknowledge = { it.readLine() }).code)
            assertTrue(proc.waitFor(1, TimeUnit.SECONDS))
        } finally { proc.destroyForcibly() }
    }

    @Test fun failedSecondRenameRestoresOldTree() {
        val root = temp.newFolder("root")
        File(root, "old").writeText("original")
        val backup = File(temp.root, "root.pre-restore.test")
        assertThrows(java.nio.file.NoSuchFileException::class.java) {
            switchSnapshotRoot(root, File(temp.root, "missing"), backup)
        }
        assertEquals("original", File(root, "old").readText())
        assertFalse(backup.exists())
        val stage = temp.newFolder("stage")
        File(stage, "new").writeText("updated")
        switchSnapshotRoot(root, stage, backup)
        assertFalse(File(root, "old").exists())
        assertTrue(File(root, "new").isFile)
        assertTrue(File(backup, "old").isFile)
    }

    @Test fun stagedPairSurvivesPruningAndUncertainHandoff() {
        val source = File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileUseEngine.kt").readText()
        val status = source.substringAfter("fun selfBuildHostStatus()").substringBefore("fun rollbackSelfBuildApk(")
        assertFalse(status.contains("prune"))
        assertFalse(status.contains("stagedLeases"))
        val leases = StagedApkLeases()
        val apk = File(temp.root, "solbraid-test.apk")
        val dm = File(temp.root, "solbraid-test.dm")
        leases.acquire(apk)
        for (file in listOf(apk, dm)) {
            file.writeText("data")
            assertTrue(file.setLastModified(1000))
        }
        leases.prune(temp.root)
        assertTrue(apk.exists() && dm.exists())
        leases.handOff(apk)
        leases.discard(apk)
        StagedApkLeases().prune(temp.root)
        assertTrue(apk.exists() && dm.exists())
        for (file in listOf(apk, dm)) assertTrue(file.setLastModified(1000))
        StagedApkLeases().prune(temp.root)
        assertFalse(apk.exists() || dm.exists())
    }

    private fun shell(script: String) {
        val p = ProcessBuilder("sh", "-eu", "-c", script).directory(temp.root).redirectErrorStream(true).start()
        assertTrue(p.waitFor(5, TimeUnit.SECONDS))
        assertEquals(p.inputStream.bufferedReader().readText(), 0, p.exitValue())
    }

    @Test fun heartbeatRejectsDifferentVersionTransactionAndProcessInstance() {
        val functions = watchdog.substringAfter("heartbeat_instance() {").substringBefore("cleanup_staged_src()")
        shell("""
            heartbeat_instance() {$functions
            PKG=mock
            TX_ID=abc
            TARGET_VERSION=5
            HEARTBEAT_FILE=heartbeat
            TIMEOUT_SEC=5
            LOG_FILE=log
            ACTIVITY=mock
            pidof() { echo @@; }
            expected_start=§(cut -d ' ' -f22 /proc/@@/stat)
            heartbeat() {
                printf '{"txId":"%s","ok":1,"versionCode":%s,"pid":%s,"processStartTime":%s}' "§1" "§2" "§3" "§4" > heartbeat
            }
            am() { heartbeat abc 5 @@ "§expected_start"; }
            sleep() { :; }
            launch_and_verify
            heartbeat wrong 5 @@ "§expected_start"
            if heartbeat_instance; then exit 1; fi
            heartbeat abc 50 @@ "§expected_start"
            if heartbeat_instance; then exit 1; fi
            heartbeat abc 5 1 "§expected_start"
            if heartbeat_instance; then exit 1; fi
            sleep() { heartbeat abc 5 @@ 1; }
            if launch_and_verify; then exit 1; fi
        """.trimIndent().replace("§", "$").replace("@@", "$$"))
    }

    @Test fun watchdogRefusesUntrustedTreesAndLinkedFiles() {
        val checks = watchdog.substringAfter("trusted_directory() {").substringBefore("[ \"\$(id -u)\"")
        shell("""
            trusted_directory() {$checks
            mkdir private
            stat() { case "§2" in %u) echo 123 ;; %a) echo 700 ;; esac; }
            if trusted_directory private; then exit 1; fi
            stat() { case "§2" in %u) echo 0 ;; %a) echo 770 ;; esac; }
            if trusted_directory private; then exit 1; fi
            ln -s private link
            if trusted_directory link || regular_or_absent link; then exit 1; fi
            if regular_or_absent private; then exit 1; fi
        """.trimIndent().replace("§", "$"))
    }

    @Test fun generatedBootTransactionKeepsStrikesUntilVerified() {
        val script = File(repo, "runtime/chroot-keepalive.sh").readText()
        val policy = script.substringAfter("apply_system_policy() {").substringBefore("\n}")
        assertFalse(policy.contains("boot_circuit_file"))
        val template = script.substringAfter("cat > \"\$tmp_boot\" <<EOF\n").substringBefore("\nEOF")
        val body = template.substringAfter("    strikes=0").substringBefore("\n) >/dev/null")
            .replace("\\\$", "\$").replace("/system/bin/sh", "sh")
        shell("""
            boot_circuit_file=strikes
            hardening_disabled_file=disabled
            host_dir=.
            base=.
            sleep() { :; }
            printf '%s\n' 'case "§1" in --verify-boot-health) test -e healthy ;; *) true ;; esac' > chroot-keepalive.sh
            attempt() ( strikes=0
            $body
            )
            if attempt; then exit 1; fi
            test "§(cat strikes)" = 1
            touch healthy
            attempt
            test ! -e strikes
            rm healthy
            if attempt || attempt; then exit 1; fi
            touch healthy
            attempt
            test "§(cat strikes)" = 2
        """.trimIndent().replace("§", "$"))
    }
}
