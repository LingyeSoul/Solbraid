package com.galiais.agent

import com.galiais.agent.engine.LinuxManagedService
import com.galiais.agent.engine.requireServiceId
import com.galiais.agent.engine.stopEnvironmentProcesses
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.TimeUnit

class AuditBatch3M1Test {
    @Test fun serviceIdsAreCheckedWhenLoadingHistoricalConfig() {
        val service = JSONObject().put("name", "worker").put("command", "true")
        assertNotNull(LinuxManagedService.fromJson(service))
        for (id in listOf("../escape", "a;b", "nested/path", "a".repeat(65), "")) {
            assertNull(LinuxManagedService.fromJson(service.put("id", id)))
            assertThrows(IllegalArgumentException::class.java) { requireServiceId(id) }
        }
        assertEquals("Worker_2-x", LinuxManagedService.fromJson(service.put("id", "Worker_2-x"))?.id)
    }

    @Test fun lostWriteReceiptNeverEntersShellFallback() {
        var sends = 0
        var fallbacks = 0
        fun write(connected: Boolean) {
            RuntimeKeepAliveManager.tryDaemon<Unit>(false, { connected }) {
                sends++
                throw java.io.EOFException()
            } ?: run { fallbacks++ }
        }
        write(false)
        assertEquals(0, sends)
        assertEquals(1, fallbacks)
        assertThrows(IllegalStateException::class.java) { write(true) }
        assertEquals(1, sends)
        assertEquals(1, fallbacks)
        assertNull(RuntimeKeepAliveManager.tryDaemon<Unit>(true, { true }) { throw java.io.EOFException() })
    }

    @Test fun stopWaitsForEveryHandleAndFailsBeforeDestructiveWork() {
        fun handle(exits: Boolean) = object : ManagedProcess {
            override val process = ProcessBuilder("sleep", "30").start()
            override fun acknowledge(reader: BufferedReader) = Unit
            override fun close(graceSeconds: Long) {
                if (exits) {
                    process.destroy()
                    assertTrue(process.waitFor(2, TimeUnit.SECONDS))
                }
            }
        }
        val stuck = handle(false)
        val normal = handle(true)
        val closed = mutableListOf<ManagedProcess>()
        try {
            assertThrows(IllegalStateException::class.java) {
                stopEnvironmentProcesses(listOf(stuck, normal), closed::add)
            }
            assertEquals(listOf(normal), closed)
            assertFalse(normal.process.isAlive)
            assertTrue(stuck.process.isAlive)
        } finally {
            stuck.process.destroyForcibly().waitFor()
            normal.process.destroyForcibly().waitFor()
        }
        val manager = source("engine/LinuxEnvManager.kt")
        for ((begin, end) in listOf("suspend fun deleteEnv(" to "deleteManagedTree(", "suspend fun restoreSnapshot(" to "switchSnapshotRoot(")) {
            assertTrue(manager.substringAfter(begin).substringBefore(end).contains("stopEnvLocked(envId)"))
        }
        assertTrue(manager.substringAfter("private suspend fun stopEnvLocked").substringBefore("phase = \"stopped\"").contains("checkRestoreIdle(root, env)"))
    }

    private fun source(name: String): String {
        val repo = generateSequence(File(".").canonicalFile) { it.parentFile }.first { File(it, "runtime/run-linux.sh").isFile }
        return File(repo, "app/src/main/java/com/galiais/agent/$name").readText()
    }

    @Test(timeout = 15000) fun legacyCleanupUsesPreEofIdentitiesAfterWrapperExits() {
        val managed = source("ManagedRootProcess.kt")
        for ((owner, capture) in listOf("class ManagedRootProcess(" to "snapshotOnly = true", "class ManagedLocalProcess(" to "captureLocalProcessTree(group.toInt())")) {
            assertTrue(managed.substringAfter(owner).substringAfter("override fun close(graceSeconds").substringBefore("process.outputStream.close()").contains(capture))
        }

        fun command(script: String): String {
            val proc = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
            val result = proc.inputStream.bufferedReader().readText()
            assertEquals(result, 0, proc.waitFor())
            return result.trim()
        }
        val wrapper = ProcessBuilder("sh", "-c", "sleep 30 >/dev/null 2>&1 & echo \$\$ \$!; read finished").start()
        val (pid, child) = wrapper.inputStream.bufferedReader().readLine().split(' ').map(String::toLong)
        try {
            val start = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19].toLong()
            val entries = command(buildRootVerifyAndKillCommand(pid, "test", false, snapshotOnly = true, leaderStart = start))
            assertTrue(entries.split(' ').any { it.startsWith("$child:") })
            wrapper.outputStream.close()
            assertTrue(wrapper.waitFor(2, TimeUnit.SECONDS))
            command(buildRootVerifyAndKillCommand(pid, "test", false, retained = "$child:0", leaderStart = start))
            val stat = File("/proc/$child/stat")
            assertTrue(stat.isFile && stat.readText().substringAfterLast(") ").first() != 'Z')
            command(buildRootVerifyAndKillCommand(pid, "test", false, retained = entries, leaderStart = start))
            assertFalse(stat.isFile && stat.readText().substringAfterLast(") ").first() != 'Z')
        } finally {
            wrapper.destroyForcibly()
            ProcessHandle.of(child).ifPresent { it.destroyForcibly() }
        }
    }
}
