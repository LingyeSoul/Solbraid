package com.galiais.agent

import com.galiais.agent.ui.computeKeepAliveCrossfadeAlphas
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UiTransitionAndTabStabilityTest {

    private fun uiFile(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/galiais/agent/ui/$relativePath"),
            File("app/src/main/java/com/galiais/agent/ui/$relativePath"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate ui/$relativePath from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun slidingIndicatorBoundsAreContinuousClampedAndProportional() {
        // Basic 4-slot layout with gap
        val (left0, width0) = computeSlidingIndicatorBoundsPx(
            containerWidthPx = 406f,
            slotCount = 4,
            gapPx = 2f,
            animatedIndex = 0f,
        )
        assertEquals(0f, left0, 1e-3f)
        assertEquals(100f, width0, 1e-3f)

        val (leftMid, widthMid) = computeSlidingIndicatorBoundsPx(
            containerWidthPx = 406f,
            slotCount = 4,
            gapPx = 2f,
            animatedIndex = 1.5f,
        )
        assertEquals(153f, leftMid, 1e-3f) // 1.5 * (100 + 2)
        assertEquals(100f, widthMid, 1e-3f)

        val (leftLast, widthLast) = computeSlidingIndicatorBoundsPx(
            containerWidthPx = 406f,
            slotCount = 4,
            gapPx = 2f,
            animatedIndex = 3f,
        )
        assertEquals(306f, leftLast, 1e-3f)
        assertEquals(100f, widthLast, 1e-3f)

        // Clamping out-of-range indices
        val (clampedNegLeft, _) = computeSlidingIndicatorBoundsPx(406f, 4, 2f, -2f)
        val (clampedHighLeft, _) = computeSlidingIndicatorBoundsPx(406f, 4, 2f, 99f)
        assertEquals(0f, clampedNegLeft, 1e-3f)
        assertEquals(306f, clampedHighLeft, 1e-3f)

        // Zero-width / invalid slot count safety
        val (zeroLeft, zeroWidth) = computeSlidingIndicatorBoundsPx(0f, 4, 2f, 2f)
        assertEquals(0f, zeroLeft, 1e-3f)
        assertEquals(0f, zeroWidth, 1e-3f)
    }

    @Test
    fun keepAliveCrossfadeAlphasGuaranteeZeroMidTransitionDip() {
        val (startOut, startIn) = computeKeepAliveCrossfadeAlphas(0f)
        assertEquals(1f, startOut, 1e-5f)
        assertEquals(0f, startIn, 1e-5f)

        val (endOut, endIn) = computeKeepAliveCrossfadeAlphas(1f)
        assertEquals(0f, endOut, 1e-5f)
        assertEquals(1f, endIn, 1e-5f)

        for (step in 0..100) {
            val t = step / 100f
            val (outgoing, incoming) = computeKeepAliveCrossfadeAlphas(t)
            assertTrue("outgoing alpha out of [0,1] at t=$t: $outgoing", outgoing in 0f..1f)
            assertTrue("incoming alpha out of [0,1] at t=$t: $incoming", incoming in 0f..1f)
            assertTrue(
                "Crossfade opacity sum dipped below 1.0 at t=$t (out=$outgoing, in=$incoming)",
                outgoing + incoming >= 1f - 1e-5f,
            )
        }

        // Clamping safety
        assertEquals(1f to 0f, computeKeepAliveCrossfadeAlphas(-0.5f))
        assertEquals(0f to 1f, computeKeepAliveCrossfadeAlphas(1.5f))
    }

    @Test
    fun motionPrimitivesUseWellDampedSpringAndStableGraphicsLayer() {
        val motion = uiFile("Motion.kt")
        assertFalse(
            "BouncyPressSpring must not use severely under-damped 0.5f / 10_000f spring",
            motion.contains("dampingRatio = 0.5f"),
        )
        assertTrue(
            "bouncyPressScale must keep graphicsLayer node attached across enabled state toggles",
            motion.contains("scaleState.value"),
        )

        val solPrimitives = uiFile("ds/SolPrimitives.kt")
        assertTrue(
            "SolPrimitives must provide draw-phase solAnimatedSurface modifier",
            solPrimitives.contains("fun Modifier.solAnimatedSurface("),
        )
        assertTrue(
            "solPressScale must read scaleState.value inside graphicsLayer draw block",
            solPrimitives.contains("scaleState.value"),
        )
    }

    @Test
    fun segmentedBarsAndBottomNavAvoidBoxWithConstraintsIndicatorFlyIn() {
        val components = uiFile("Components.kt")
        val segStart = components.indexOf("fun <T> SegmentedPillBar(")
        val segEnd = components.indexOf("fun <T> GaliaisScrollableTabBar(", segStart)
        assertTrue("SegmentedPillBar block not found", segStart >= 0 && segEnd > segStart)
        val segBlock = components.substring(segStart, segEnd)
        assertFalse(
            "SegmentedPillBar must not use BoxWithConstraints indicator subcomposition",
            segBlock.contains("BoxWithConstraints"),
        )
        assertTrue(
            "SegmentedPillBar must draw sliding indicator via drawBehind + computeSlidingIndicatorBoundsPx",
            segBlock.contains("computeSlidingIndicatorBoundsPx") && segBlock.contains("drawBehind"),
        )

        val galiaisApp = uiFile("GaliaisApp.kt")
        val barStart = galiaisApp.indexOf("fun GaliaisBottomBar(")
        val barEnd = galiaisApp.indexOf("private fun FloatingDockTrack(", barStart)
        assertTrue("GaliaisBottomBar block not found", barStart >= 0 && barEnd > barStart)
        val bottomBarSection = galiaisApp.substring(barStart)
        assertFalse(
            "GaliaisBottomBar and FloatingDockTrack must not use BoxWithConstraints for sliding indicator",
            bottomBarSection.contains("BoxWithConstraints"),
        )
        assertTrue(
            "GaliaisBottomBar must use computeSlidingIndicatorBoundsPx",
            bottomBarSection.contains("computeSlidingIndicatorBoundsPx"),
        )
    }

    @Test
    fun keepAliveTabHostAndCoreScreensPreventTabFlickerAndTeardown() {
        val uiPrimitives = uiFile("UiPrimitives.kt")
        assertTrue(
            "KeepAliveTabTransitionState.pendingStart must be observable snapshot state",
            uiPrimitives.contains("var pendingStart: Boolean by mutableStateOf(false)"),
        )
        assertTrue(
            "KeepAliveTabHost must read transition.progress.value before branching on pendingStart",
            uiPrimitives.contains("val rawProgress = transition.progress.value"),
        )

        val usageScreen = uiFile("UsageScreen.kt")
        assertFalse(
            "UsageScreen must not destroy LazyColumn with key(mainTab)",
            usageScreen.contains("key(mainTab)"),
        )
        assertTrue(
            "UsageScreen must isolate per-tab results and keep tabs alive in KeepAliveTabHost",
            usageScreen.contains("val tabResults = remember") && usageScreen.contains("KeepAliveTabHost("),
        )

        val sshScreen = uiFile("SshScreen.kt")
        assertTrue(
            "SshScreen must host its 4 sections in KeepAliveTabHost",
            sshScreen.contains("KeepAliveTabHost(") && sshScreen.contains("activeTab = section"),
        )

        val themeSettings = uiFile("ThemeSettingsScreen.kt")
        val themeHostIdx = themeSettings.indexOf("KeepAliveTabHost(")
        val themeScrollIdx = themeSettings.indexOf("val tabScrollState = rememberScrollState()")
        assertTrue(
            "ThemeSettingsScreen must create independent scroll state inside KeepAliveTabHost",
            themeHostIdx >= 0 && themeScrollIdx > themeHostIdx,
        )

        val extensionsScreen = uiFile("ExtensionsScreen.kt")
        val extHostIdx = extensionsScreen.indexOf("KeepAliveTabHost(")
        val extScrollIdx = extensionsScreen.indexOf("val tabScrollState = rememberScrollState()")
        assertTrue(
            "ExtensionsScreen must create independent scroll state inside KeepAliveTabHost",
            extHostIdx >= 0 && extScrollIdx > extHostIdx,
        )
    }
}
