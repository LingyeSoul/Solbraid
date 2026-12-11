package com.galiais.agent

import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.RemoteQrParser
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_BALANCED
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_OPTIONS
import com.galiais.agent.engine.mobile.MobileUseLogic
import com.galiais.agent.engine.mobile.MobileUseExtraOps
import com.galiais.agent.engine.mobile.MobileUseSecurityPolicy
import com.galiais.agent.engine.mobile.SensitiveReadDecision
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditBatch1M6Test {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyListDefaultsToSharedStorage() {
        val shared = temp.newFolder("shared").canonicalPath
        fun resolve(action: String, path: String) =
            MobileUseExtraOps.resolveHostPathForOperation(action, path, isRoot = true, sdcardRoot = shared)

        assertEquals(shared, resolve("list", " ").canonicalPath)
        for (action in listOf("pull", "push", "delete", "media_scan", "copy", "move")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(action, " ") }
        }
        val alias = temp.root.toPath().resolve("alias")
        Files.createSymbolicLink(alias, java.io.File(shared).toPath())
        for (action in listOf("push", "delete")) {
            for (path in listOf("/", "/sdcard/Downloads/..", "/storage/emulated/0", "/storage/self/primary",
                "/system", "/data/user/0", "/data/media/0", "/mnt/runtime/write/emulated/0", shared, alias.toString())) {
                assertThrows(SecurityException::class.java) { resolve(action, path) }
            }
        }
        val resolved = resolve("delete", alias.resolve("child").toString())
        assertEquals(java.io.File(shared, "child"), resolved.target)
        val summary = MobileUseSecurityPolicy.formatFilesApprovalDetails(resolved)
        assertTrue(summary.contains(resolved.target.absolutePath))
        assertTrue(summary.contains("递归"))
        Files.delete(alias)
        Files.createSymbolicLink(alias, temp.newFolder("other").toPath())
        assertEquals(java.io.File(shared, "child"), resolved.target)
    }

    @Test fun launchAndObservedPackagesCannotOverrideHardDenial() {
        val protectedPackage = "com.x8bit.bitwarden"
        for (packages in listOf(arrayOf(protectedPackage, "demo.editor"), arrayOf("demo.editor", protectedPackage))) {
            assertThrows(SecurityException::class.java) { MobileUseSecurityPolicy.assertNotHardDenied(*packages) }
        }
        for (mode in MOBILE_SAFETY_OPTIONS) {
            assertEquals(SensitiveReadDecision.DENY_HARD_PACKAGE,
                MobileUseSecurityPolicy.evaluateSensitiveRead(protectedPackage, mode))
            assertFalse(MobileUseSecurityPolicy.isUiWindowPackageAuthorized(protectedPackage, mode,
                authorizedPackages = setOf(protectedPackage)))
        }
    }

    @Test fun unknownForegroundAndOtherSensitiveWindowsRequireAuthorization() {
        for (mode in MOBILE_SAFETY_OPTIONS) {
            for (unknown in listOf(null, "", "  ", "unknown", "null")) {
                assertEquals(SensitiveReadDecision.DENY_UNKNOWN_FOREGROUND,
                    MobileUseSecurityPolicy.evaluateSensitiveRead(unknown, mode))
                assertEquals(SensitiveReadDecision.REQUIRE_CONFIRMATION,
                    MobileUseSecurityPolicy.evaluateSensitiveRead(unknown, mode, hasUiDriver = false))
            }
            val custom = listOf("org.example.private")
            assertFalse(MobileUseSecurityPolicy.isUiWindowPackageAuthorized(custom.single(), mode,
                custom, setOf("org.example.public")))
            assertTrue(MobileUseSecurityPolicy.isUiWindowPackageAuthorized(custom.single(), mode,
                custom, custom.toSet()))
        }
        assertTrue(MobileUseSecurityPolicy.isUiWindowPackageAuthorized("org.example.public", MOBILE_SAFETY_BALANCED))
    }

    @Test fun discardWaitFramesOnWindowAdditionRemovalOrPackageChange() {
        val original = setOf(1 to "demo.editor", 2 to "demo.keyboard")
        MobileUseSecurityPolicy.requireSameWindows(original, original.reversed().toSet())
        for (changed in listOf(original + (3 to "demo.private"), original - (2 to "demo.keyboard"),
            setOf(1 to "demo.private", 2 to "demo.keyboard"), emptySet())) {
            assertThrows(IllegalStateException::class.java) { MobileUseSecurityPolicy.requireSameWindows(original, changed) }
        }
    }

    @Test fun privilegedPollingScopesWindowIdentitiesToTheRequestedDisplay() {
        val dump = """
            Window #0 Window{ff u0 org.example.editor/Main}:
              mDisplayId=0 mOwnerUid=10124 package=org.example.editor
              mHasSurface=true
            Window #1 Window{fd u0 org.example.private/Main}:
              mDisplayId=3 mOwnerUid=10125 package=org.example.private
              mHasSurface=true
        """.trimIndent()
        assertEquals(setOf(255 to "org.example.editor"), MobileUseLogic.windowScopeFromDump(dump, 0))
        assertEquals(setOf(253 to "org.example.private"), MobileUseLogic.windowScopeFromDump(dump, 3))
        assertThrows(IllegalStateException::class.java) { MobileUseLogic.windowScopeFromDump("", 0) }
    }

    @Test fun qrTrustRequiresAnExactHttpsOriginAndServicePath() {
        for (url in listOf("https://antigravity.google.com.other.example/", "https://host.example/?x=chatgpt.com/codex",
            "https://host.example/?session=cse_fixture123", "https://claude.ai@host.example/code",
            "https://@claude.ai/code", "https://user@chatgpt.com/codex", "https://chatgpt.com:444/codex",
            "http://claude.ai/code", "https://claude.ai/code/../login", "https://chatgpt.com/codextra",
            "https://antigravity.google.com/unlisted")) {
            assertNull(RemoteQrParser.officialWebService(url))
            assertThrows(IllegalArgumentException::class.java) { RemoteQrParser.parse(url) }
        }
        for ((url, service) in listOf("https://CLAUDE.AI:443/code" to "claude", "https://chatgpt.com/codex/tasks" to "codex",
            "https://antigravity.google.com/?instance=desktop" to "antigravity")) {
            assertEquals(service, RemoteQrParser.officialWebService(url))
            assertEquals(service, (RemoteQrParser.parse(url) as ParsedRemoteQr.OpenWeb).engine)
        }
    }
}
