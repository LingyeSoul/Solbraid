package com.galiais.agent

import com.galiais.agent.engine.mobile.DeferredInstallPhase
import com.galiais.agent.engine.mobile.PendingSelfBuildInstall
import com.galiais.agent.engine.mobile.SelfBuildInstallCoordinator
import com.galiais.agent.engine.mobile.StagedApkLeases
import com.galiais.agent.engine.mobile.buildBaselineDexMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AuditBatch4M1Test {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rejectsOversizedProfileOrMetadataWithoutPublishingPartialOutput() {
        val apk = File(temp.root, "candidate.apk")
        val dm = File(temp.root, "candidate.dm")
        val chunk = ByteArray(64 * 1024)
        for (oversized in listOf("prof", "profm")) {
            ZipOutputStream(apk.outputStream()).use { out ->
                for (extension in listOf("prof", "profm")) {
                    out.putNextEntry(ZipEntry("assets/dexopt/baseline.$extension"))
                    if (extension == oversized) repeat(256) { out.write(chunk) }
                    out.write(1)
                    out.closeEntry()
                }
            }
            assertFalse(buildBaselineDexMetadata(apk, dm))
            assertFalse(dm.exists())
            assertFalse(File(dm.path + ".tmp").exists())
        }
    }

    private fun stage(name: String): List<File> =
        listOf("apk", "dm", "dm.tmp", "apk.tmp").map { ext ->
            File(temp.root, "solbraid-$name.$ext").apply { writeText(name) }
        }

    private fun pending(apk: File) = PendingSelfBuildInstall(
        id = apk.name, guestApkPath = "/original.apk", stagedApkPath = apk.path,
        fileName = apk.name, requireConfirmation = false, details = "",
        phase = DeferredInstallPhase.WAITING_FOR_IDLE,
    )

    @Test fun replacingAndCancellingDeleteOnlyTheirOwnStagedTransaction() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = SelfBuildInstallCoordinator(scope, MutableStateFlow(true), executeInstall = { error("busy") })
            val first = stage("one")
            val second = stage("two")
            coordinator.schedule(pending(first.first()))
            coordinator.schedule(pending(second.first()))
            assertTrue(first.none { it.exists() })
            assertTrue(second.all { it.exists() })
            assertTrue(coordinator.cancel())
            assertTrue(second.none { it.exists() })
        } finally {
            scope.cancel()
        }
    }

    @Test fun discardPreservesUncertainHandoffAndCleansConfirmedFailure() {
        val files = stage("handoff")
        val apk = files.first()
        val leases = StagedApkLeases()
        leases.acquire(apk)
        leases.handOff(apk)
        leases.discard(apk)
        assertTrue(files.all { it.exists() })
        leases.releaseFailedHandoff(apk)
        assertTrue(files.none { it.exists() })
    }
}
