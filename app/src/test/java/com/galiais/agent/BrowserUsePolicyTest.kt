package com.galiais.agent

import com.galiais.agent.engine.browser.BROWSER_OPEN_MODE_BACKGROUND
import com.galiais.agent.engine.browser.BROWSER_SCREENSHOT_MODE_BACKGROUND
import com.galiais.agent.engine.browser.BrowserActionPolicy
import com.galiais.agent.engine.browser.BrowserFormFacts
import com.galiais.agent.engine.browser.BrowserUrlPolicy
import com.galiais.agent.engine.browser.BrowserUseConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class BrowserUsePolicyTest {
    @Test fun externalHttpsIsAllowed() {
        val result = BrowserUrlPolicy.evaluate("https://example.com/docs?q=1", allowPrivateHosts = false)
        assertTrue(result.allowed)
        assertEquals("https://example.com/docs?q=1", result.normalizedUrl)
        assertEquals(0, result.tunnelPort)
    }

    @Test fun externalCleartextHttpIsRejected() {
        val result = BrowserUrlPolicy.evaluate("http://example.com/", allowPrivateHosts = false)
        assertFalse(result.allowed)
        assertTrue(result.error.contains("明文"))
    }

    @Test fun localhostCleartextGetsATunnelPort() {
        val result = BrowserUrlPolicy.evaluate("http://localhost:5173/app", allowPrivateHosts = false)
        assertTrue(result.allowed)
        assertEquals(5173, result.tunnelPort)
        assertTrue(result.loopback)
    }

    @Test fun privateAddressIsRejectedByDefault() {
        val result = BrowserUrlPolicy.evaluate("https://192.168.1.10/admin", allowPrivateHosts = false)
        assertFalse(result.allowed)
        assertTrue(result.privateHost)
    }

    @Test fun privateAddressCanBeAllowedExplicitly() {
        val result = BrowserUrlPolicy.evaluate("https://192.168.1.10/admin", allowPrivateHosts = true)
        assertTrue(result.allowed)
        assertTrue(result.privateHost)
    }

    @Test fun credentialsAndUnsupportedSchemesAreRejected() {
        assertFalse(BrowserUrlPolicy.evaluate("https://user:pass@example.com/", allowPrivateHosts = false).allowed)
        assertFalse(BrowserUrlPolicy.evaluate("file:///sdcard/a.html", allowPrivateHosts = false).allowed)
        assertFalse(BrowserUrlPolicy.evaluate("javascript:alert(1)", allowPrivateHosts = false).allowed)
        assertFalse(BrowserUrlPolicy.evaluate("intent://scan/#Intent;end", allowPrivateHosts = false).allowed)
    }

    @Test fun sensitiveButtonLabelsAreDetected() {
        assertTrue(BrowserActionPolicy.isSensitiveLabel("立即支付"))
        assertTrue(BrowserActionPolicy.isSensitiveLabel("Delete account"))
        assertTrue(BrowserActionPolicy.isSensitiveLabel("Sign in"))
        assertFalse(BrowserActionPolicy.isSensitiveLabel("Read more"))
    }

    @Test fun formFactsForceApprovalForPasswordOrPayment() {
        assertTrue(BrowserActionPolicy.classifyClick("Next", BrowserFormFacts(hasPassword = true)).requiresApproval)
        assertTrue(BrowserActionPolicy.classifyClick("Next", BrowserFormFacts(hasPayment = true)).requiresApproval)
        assertFalse(BrowserActionPolicy.classifyClick("Search", BrowserFormFacts(hasSubmit = true, isSearch = true)).requiresApproval)
    }

    @Test fun cardNumbersUseLuhnAndPrefixChecks() {
        assertTrue(BrowserActionPolicy.looksLikeCardNumber("4242 4242 4242 4242"))
        assertFalse(BrowserActionPolicy.looksLikeCardNumber("1234 5678 9012 3456"))
        assertFalse(BrowserActionPolicy.looksLikeCardNumber("2026-12-12"))
    }

    @Test fun publicAddressClassifierRejectsPrivateAndReservedRanges() {
        assertFalse(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("10.0.0.1")))
        assertFalse(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("172.16.0.1")))
        assertFalse(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("192.168.1.1")))
        assertFalse(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("::1")))
        assertFalse(BrowserUrlPolicy.isLoopbackHost("127.example.com"))
        assertTrue(BrowserUrlPolicy.isLoopbackHost("127.0.0.1"))
        assertTrue(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("8.8.8.8")))
        assertTrue(BrowserUrlPolicy.isPublicAddress(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test fun configRoundTripsAndClampsInvalidValues() {
        val config = BrowserUseConfig(
            openMode = BROWSER_OPEN_MODE_BACKGROUND,
            screenshotMode = BROWSER_SCREENSHOT_MODE_BACKGROUND,
            maxSessions = 99,
            maxTabsPerSession = 0,
            userAgentMode = "unknown",
        ).validated()
        assertEquals(BROWSER_OPEN_MODE_BACKGROUND, config.openMode)
        assertEquals(BROWSER_SCREENSHOT_MODE_BACKGROUND, config.screenshotMode)
        assertEquals(8, config.maxSessions)
        assertEquals(1, config.maxTabsPerSession)
        assertEquals("mobile", config.userAgentMode)
        assertEquals(config, BrowserUseConfig.fromJson(config.toJson().toString()).validated())
    }
}
