package com.galiais.agent

import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxRuntimeTuning
import com.galiais.agent.engine.requireLinuxLogin
import com.galiais.agent.engine.rootPasswdUpdate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.GZIPOutputStream

class AuditBatch1M1Test {
    private val repo = listOf(File("."), File("..")).first { File(it, "runtime/run-linux.sh").isFile }

    private fun inTemp(block: (File) -> Unit) {
        val temp = Files.createTempDirectory("m1-test-").toFile()
        try { block(temp) } finally { deleteLocalTree(temp) }
    }

    @Test fun ordinaryLaunchChecksKernelCredentialsBeforeExec() {
        val script = File(repo, "runtime/run-linux.sh").readText()
        assertFalse(script.contains("/bin/setpriv"))
        assertTrue(script.contains("cmd package path com.galiais.agent"))
        val operations = listOf("syscall(\$prctl", "chroot(\$root)", "syscall(\$setgroups",
            "syscall(\$setresgid", "syscall(\$setresuid", "die \"credential mismatch\"", "exec {\$ARGV[0]}")
        val offsets = operations.map { script.indexOf(it) }
        assertTrue(offsets.all { it >= 0 } && offsets.zipWithNext().all { (a, b) -> a < b })
        assertTrue(script.trimEnd().endsWith("else\n    drop_and_exec \"\$env_bin\" -i \"\$@\"\nfi"))
    }

    @Test fun failedDropAndConflictingIdentitiesStopBeforeGuestExecution() {
        val launcher = File(repo, "runtime/run-linux.sh").readText()
        val validation = launcher.substring(launcher.indexOf("run_user=\""), launcher.indexOf("is_mounted() {"))
        val dispatch = launcher.substring(launcher.lastIndexOf("if test \"\$run_user\" = \"root\"; then"))
        val script = """
            set -eu
            uid=12000
            env_bin=/usr/bin/env
            root=/unused
            drop_and_exec() { echo drop; exit 126; }
            PATH=/nonexistent
            $validation
            $dispatch
        """.trimIndent()
        fun checkLaunch(user: String, uid: String, expectedOutput: String) {
            val builder = ProcessBuilder("sh", "-c", script).redirectErrorStream(true)
            builder.environment()["SOLBRAID_TARGET_USER"] = user
            builder.environment()["GALIAIS_ENV_UID"] = uid
            val proc = builder.start()
            val output = proc.inputStream.bufferedReader().use { it.readText().trim() }
            assertEquals(output, 126, proc.waitFor())
            assertTrue(output, output.contains(expectedOutput))
        }
        checkLaunch("agent", "1000", "drop")
        checkLaunch("agent", "12000", "drop")
        checkLaunch("agent", "0", "UID")
        checkLaunch("root", "12000", "UID")
    }

    @Test fun validatesSavedNamesAndLoadsOldConfigsSafely() {
        for (name in listOf("root", "_agent-2", "a".repeat(32))) assertEquals(name, requireLinuxLogin(name))
        for (name in listOf("", " agent", "Agent", "a:b", "a\nb", "a'b", "a.*", "a".repeat(33))) {
            val tuning = LinuxRuntimeTuning(defaultUser = name)
            assertTrue(runCatching { tuning.toJson() }.isFailure)
            assertTrue(runCatching { LinuxEnvConfig.defaultPrimary().copy(tuning = tuning).normalized() }.isFailure)
            assertEquals("agent", LinuxRuntimeTuning.fromJson(JSONObject().put("defaultUser", name)).defaultUser)
        }
    }

    @Test fun passwdUpdateMatchesWholeFieldAndPreservesModeAndOtherRows() = inTemp { dir ->
        val passwd = File(dir, "passwd")
        val sibling = "agent2:x:8:9:Other:/home/agent2:/bin/sh\n"
        passwd.writeText(sibling + "agent:!:10:11:Name:/home/custom:/bin/bash\n")
        val mode = PosixFilePermissions.fromString("rw-r-----")
        Files.setPosixFilePermissions(passwd.toPath(), mode)
        for (name in listOf("agent", "extra", "extra")) {
            val process = ProcessBuilder("sh", "-c", rootPasswdUpdate(dir, name, 12000, "/bin/sh"))
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, process.waitFor())
        }
        assertEquals(sibling + "agent:!:12000:12000:Name:/home/custom:/bin/bash\n" +
            "extra:x:12000:12000:Agent:/home/extra:/bin/sh\n", passwd.readText())
        assertEquals(mode, Files.getPosixFilePermissions(passwd.toPath()))
    }

    // Minimal empty-file ustar records, with the same checksum a real tar writer emits.
    private fun archive(file: File, vararg entries: Triple<String, Char, String>) {
        GZIPOutputStream(file.outputStream()).use { out ->
            for ((path, type, link) in entries) {
                val header = ByteArray(512)
                fun field(offset: Int, text: String) = text.toByteArray().copyInto(header, offset)
                field(0, path)
                field(100, "0000755")
                field(148, "        ")
                header[156] = type.code.toByte()
                field(157, link)
                val checksum = header.sumOf { it.toInt() and 255 }
                field(148, checksum.toString(8).padStart(6, '0') + "\u0000 ")
                out.write(header)
            }
            out.write(ByteArray(1024))
        }
    }

    @Test fun archiveAcceptsGuestLinksAndRegularHardlinkTargets() = inTemp { dir ->
        val input = File(dir, "input.tgz")
        val stage = File(dir, "stage").apply { mkdir() }
        archive(input, Triple("usr/tool", '0', ""), Triple("tool", '2', "/usr/tool"), Triple("copy", '1', "usr/tool"))
        unpackLocalTar(input, stage, RunControl())
        assertEquals(File(stage, "usr/tool"), File(stage, "tool").canonicalFile)
        assertEquals(File(stage, "usr/tool"), File(stage, "copy").canonicalFile)
    }

    @Test fun archiveRejectsLinkParentsLinkLeavesAndIndirectHardlinks() = inTemp { dir ->
        val input = File(dir, "input.tgz")
        for (entry in listOf(Triple("alias/file", '0', ""), Triple("alias", '0', ""), Triple("copy", '1', "alias"))) {
            val stage = Files.createTempDirectory(dir.toPath(), "stage-").toFile()
            archive(input, Triple("real", '5', ""), Triple("alias", '2', "real"), entry)
            assertTrue(runCatching { unpackLocalTar(input, stage, RunControl()) }.isFailure)
            assertFalse(File(stage, "real/file").exists())
        }
    }

    @Test fun invalidArchiveKeepsThePublishedTreeAndCleansStaging() = inTemp { dir ->
        val input = File(dir, "input.tgz")
        val target = File(dir, "env").apply { mkdir() }
        val keep = File(target, "keep").apply { writeText("before") }
        archive(input, Triple("real", '5', ""), Triple("alias", '2', "real"), Triple("alias/new", '0', ""))
        assertTrue(runCatching { extractManagedTar(dir, input, target, RunControl()) }.isFailure)
        assertEquals("before", keep.readText())
        assertEquals(setOf("input.tgz", "env"), dir.list()!!.toSet())
    }

    @Test fun replacementAndDeletionUnlinkDirectoryLinksAndEnforceAnchor() = inTemp { dir ->
        val managed = File(dir, "managed").apply { mkdir() }
        val external = File(dir, "external").apply { mkdir() }
        val keep = File(external, "keep").apply { writeText("keep") }
        val target = File(managed, "env").apply { mkdir() }
        Files.createSymbolicLink(File(target, "link").toPath(), external.toPath())
        assertTrue(runCatching { deleteManagedTree(managed, File(target, "link/keep")) }.isFailure)
        assertTrue(runCatching { deleteManagedTree(managed, managed) }.isFailure)
        assertTrue(runCatching { deleteManagedTree(managed, keep) }.isFailure)
        val stage = File(managed, "stage").apply { mkdir() }
        publishLocalTree(managed, stage, target)
        assertTrue(target.list()!!.isEmpty())
        deleteManagedTree(managed, target)
        assertEquals("keep", keep.readText())
    }

    @Test fun guestAssetsAndPrivilegedBootEntriesHaveDistinctSources() {
        val proot = File(repo, "runtime/run-proot.sh").readText()
        assertFalse(proot.contains("\$base/vm-runtime:"))
        assertTrue(proot.contains("\$base/proot-archives:/opt/galiais-codex/vm-runtime"))
        assertTrue(proot.contains("\$base/proot-guest:/opt/galiais-codex/android"))
        val keepalive = File(repo, "runtime/chroot-keepalive.sh").readText()
        assertFalse(keepalive.contains("\$base/vm-runtime/"))
        assertTrue(keepalive.contains("verify_host_entries"))
        assertTrue(keepalive.contains("0:0:700"))
        val manager = File(repo, "app/src/main/java/com/galiais/agent/RuntimeKeepAliveManager.kt").readText()
        assertTrue(manager.contains("unzip -p \$apk"))
        assertTrue(manager.contains("sha256sum"))
        assertTrue(manager.contains("--migrate-boot-entries"))
    }
}
