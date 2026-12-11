package com.galiais.agent

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.CodePalettes
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.GaliaisColors
import com.galiais.agent.ui.computePopoverSideBudget
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.galiaisColors
import com.galiais.agent.ui.materialColors
import com.galiais.agent.ui.parseHexColor
import com.galiais.agent.ui.popoverVerticalPlacement
import com.galiais.agent.ui.resolveAgentAccentAndTint
import com.galiais.agent.ui.readableOn
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastAndDesignTest {
    @Test
    fun contrastRatioMatchesWcagReferencePairs() {
        assertEquals(21.0, ColorEngine.contrastRatio(Color.Black, Color.White), 1e-6)
        assertEquals(21.0, ColorEngine.contrastRatio(Color.White, Color.Black), 1e-6)
        assertEquals(1.0, ColorEngine.contrastRatio(Color(0xFF6E7BF2), Color(0xFF6E7BF2)), 1e-6)
        assertEquals(3.99847677, ColorEngine.contrastRatio(Color.Red, Color.White), 1e-6)
        assertEquals(8.59247136, ColorEngine.contrastRatio(Color.Blue, Color.White), 1e-6)
        assertEquals(4.47808945, ColorEngine.contrastRatio(Color(0xFF777777), Color.White), 1e-6)
    }

    @Test
    fun contrastAdjustmentLeavesPassingColorsUntouched() {
        val ink = Color(0xFF181715)
        val paper = Color(0xFFF8F6F1)
        for (preferDarker in listOf(false, true)) {
            assertEquals(ink, ColorEngine.ensureTextContrast(ink, paper, preferDarker = preferDarker))
        }
    }

    @Test
    fun contrastAdjustmentPreservesHueAndChromaWhileChangingLightness() {
        val samples = listOf(
            Triple(Color(0xFF6E7BF2), Color.White, true),
            Triple(Color(0xFF60667A), Color(0xFF14161D), false),
        )
        for ((original, background, darker) in samples) {
            val adjusted = ColorEngine.ensureTextContrast(original, background, preferDarker = darker)
            assertContrast("Adjusted text", adjusted, background, 4.55)
            val before = ColorEngine.toOklch(original.toArgb().toLong())
            val after = ColorEngine.toOklch(adjusted.toArgb().toLong())
            assertTrue("Lightness follows the requested direction", if (darker) after.l < before.l else after.l > before.l)
            val hueDelta = abs(before.h - after.h).let { minOf(it, 360.0 - it) }
            assertTrue("Hue is preserved within sRGB quantization: $hueDelta", hueDelta < 2.0)
            assertEquals("Chroma is preserved within sRGB quantization", before.c, after.c, 0.005)
        }
    }

    @Test
    fun contrastAdjustmentTriesTheOtherDirectionWhenNecessary() {
        val adjusted = ColorEngine.ensureTextContrast(Color(0xFF999999), Color.White, preferDarker = false)
        assertContrast("Fallback direction", adjusted, Color.White, 4.55)
    }

    @Test
    fun darkModeBrandAccentsStayReadableOnDarkSurfaces() {
        val opencode = 0xFF131010
        val darkColors = galiaisColors(ThemeConfig(), dark = true)
        val (lifted, tint) = resolveAgentAccentAndTint("opencode2", opencode, darkColors)
        assertContrast("Dark brand accent", lifted, darkColors.surface, 4.5)
        assertContrast("Dark brand accent on tinted label", lifted, tint, 4.5)
        val lightColors = galiaisColors(ThemeConfig(), dark = false)
        val (lightAccent, _) = resolveAgentAccentAndTint("opencode2", opencode, lightColors)
        assertContrast("Light brand accent", lightAccent, lightColors.surface, 4.5)
    }

    @Test
    fun readableOnKeepsCrispWhiteOnBrandAccentsAndDarkInkOnBrightTones() {
        val whiteExpected = listOf(
            Color.Black,
            Color(0xFF0B0C10),
            Color(0xFF6E7BF2), // Linear indigo
            Color(0xFFF43F5E), // Raycast crimson
            Color(0xFF0F8A68), // Codex light emerald
            Color(0xFFC86442), // Claude light terracotta
            Color(0xFF15803D), // Light success
            Color(0xFFB45309), // Light warning
        )
        for (bg in whiteExpected) {
            val fg = readableOn(bg)
            assertEquals("Expected crisp white on $bg", Color.White, fg)
            assertContrast("readableOn($bg)", fg, bg, 3.0)
        }
        val darkExpected = listOf(
            Color.White,
            Color(0xFFF8F6F1),
            Color(0xFF34D399), // Codex dark emerald
            Color(0xFFE28462), // Claude dark terracotta
            Color(0xFFFBBF24), // Dark warning
        )
        for (bg in darkExpected) {
            val fg = readableOn(bg)
            assertEquals("Expected dark ink on $bg", Color(0xFF111114), fg)
            assertContrast("readableOn($bg)", fg, bg, 4.5)
        }
        for (channel in 0..255) {
            val bg = Color(channel, channel, channel)
            assertContrast("readableOn(gray=$channel)", readableOn(bg), bg, 3.0)
        }
    }

    @Test
    fun everyPaperHasReadableTextOnCanvasAndSurface() {
        for (paper in ThemeConfig.PAPERS) {
            assertNeutralContrast(paper, galiaisColors(ThemeConfig(paper = paper), dark = false))
        }
    }

    @Test
    fun everyDarkToneHasReadableTextOnCanvasAndSurface() {
        for (tone in ThemeConfig.DARK_TONES) {
            assertNeutralContrast(tone, galiaisColors(ThemeConfig(darkTone = tone), dark = true))
        }
    }

    @Test
    fun defaultAndEveryPresetHaveAccessibleAccentPairsInBothModes() {
        val configs = listOf("default" to ThemeConfig()) + ThemePresetCatalog.PRESETS.map { it.id to it.config }
        for ((name, config) in configs) {
            for (dark in listOf(false, true)) {
                assertAccentContrast("$name dark=$dark", galiaisColors(config, dark))
                if (config.isMaterial) {
                    val scheme = ColorEngine.scheme(config.seedColor, config.paletteStyle, dark)
                    assertAccentContrast("$name Material dark=$dark", materialColors(scheme, config, dark))
                }
            }
        }
    }

    @Test
    fun materialSubtleTextIsOpaqueAndReadableAcrossPaletteStyles() {
        for (style in ThemeConfig.PALETTE_STYLES) {
            for (dark in listOf(false, true)) {
                val config = ThemeConfig(style = ThemeConfig.STYLE_MATERIAL, paletteStyle = style)
                val scheme = ColorEngine.scheme(config.seedColor, style, dark)
                val colors = materialColors(scheme, config, dark)
                assertEquals(1f, colors.inkSubtle.alpha, 0f)
                assertContrast("Material $style canvas dark=$dark", colors.inkSubtle, colors.canvas, 3.1)
                assertContrast("Material $style surface dark=$dark", colors.inkSubtle, colors.surface, 3.1)
            }
        }
    }

    @Test
    fun popoverHonorsPreferredSideWhenContentFits() {
        val anchor = IntRect(20, 240, 60, 280)
        val above = popoverVerticalPlacement(anchor, 800, 120, 460, true, 12, 6, 24)
        val below = popoverVerticalPlacement(anchor, 800, 120, 460, false, 12, 6, 24)
        assertEquals(anchor.top - 6 - 120, above.y)
        assertEquals(anchor.bottom + 6, below.y)
        assertTrue(above.maxHeight >= 120)
        assertTrue(below.maxHeight >= 120)
    }

    @Test
    fun popoverFlipsAndShrinksToTheLargerLandscapeSpace() {
        val anchor = IntRect(20, 110, 60, 150)
        val first = popoverVerticalPlacement(anchor, 300, 276, 460, true, 12, 6)
        assertEquals(132, first.maxHeight)
        val measured = popoverVerticalPlacement(anchor, 300, first.maxHeight, 460, true, 12, 6)
        assertEquals(anchor.bottom + 6, measured.y)
        assertEquals(first.maxHeight, measured.maxHeight)
        assertEquals(300 - 12, measured.y + measured.maxHeight)
    }

    @Test
    fun popoverRespectsKeyboardViewportAndExplicitHeightLimit() {
        val anchor = IntRect(20, 280, 60, 320)
        val keyboard = popoverVerticalPlacement(anchor, 360, 300, 460, false, 12, 6, 24)
        assertEquals(238, keyboard.maxHeight)
        val measured = popoverVerticalPlacement(anchor, 360, keyboard.maxHeight, 460, false, 12, 6, 24)
        assertEquals(36, measured.y)
        assertTrue(measured.y + measured.maxHeight <= 360 - 12)
        val explicit = popoverVerticalPlacement(anchor, 800, 100, 100, true, 12, 6, 24)
        assertEquals(100, explicit.maxHeight)
        assertEquals(anchor.top - 6 - 100, explicit.y)
    }

    @Test
    fun popoverBudgetsRemainBoundedInTinyAndChangingWindows() {
        for (windowHeight in listOf(0, 16, 200, 320, 480, 800)) {
            for (anchorTop in listOf(-40, 0, windowHeight / 2, windowHeight + 40)) {
                for (preferAbove in listOf(false, true)) {
                    val anchor = IntRect(0, anchorTop, 40, anchorTop + 40)
                    var height = minOf(460, (windowHeight - 48).coerceAtLeast(0))
                    repeat(3) {
                        val placement = popoverVerticalPlacement(anchor, windowHeight, height, 460, preferAbove, 12, 6, 24)
                        assertTrue("Height budget is bounded", placement.maxHeight in 0..460)
                        assertTrue("Popup remains inside the viewport", placement.y in 0..windowHeight)
                        height = placement.maxHeight
                    }
                    val stable = popoverVerticalPlacement(anchor, windowHeight, height, 460, preferAbove, 12, 6, 24)
                    assertEquals("Remeasurement converges", height, stable.maxHeight)
                    assertTrue("Measured popup stays on screen", stable.y + height <= windowHeight)
                }
            }
        }
    }

    @Test
    fun inWindowPopoverSideBudgetFitsWithinKeyboardViewportInSinglePass() {
        val anchorAboveIme = IntRect(200, 440, 360, 476)
        val imeViewportHeight = 490
        val budget = computePopoverSideBudget(
            anchorBounds = anchorAboveIme,
            windowHeight = imeViewportHeight,
            maxHeight = 460,
            marginPx = 12,
            gapPx = 6,
            topInsetPx = 24,
        )
        assertEquals(398, budget)
        val placement = popoverVerticalPlacement(anchorAboveIme, imeViewportHeight, budget, 460, true, 12, 6, 24)
        assertEquals(36, placement.y)
        assertTrue(placement.y + budget <= anchorAboveIme.top - 6)
    }

    @Test
    fun designTokensSynchronizeSegmentedAndFloatingNavGeometry() {
        val hardware = designOf(
            ThemeConfig(cardStyle = "hardware_tactile", buttonStyle = "chamfer_tactile", corner = 0.4f),
            dark = true,
        )
        assertEquals(6.dp, hardware.segmentedOuterRadius)
        assertEquals(RoundedCornerShape(6.dp), hardware.segmentedShape)
        assertEquals(RoundedCornerShape(3.dp), hardware.segmentedInnerShape)
        assertEquals(RoundedCornerShape(8.dp), hardware.floatingNavShape)

        val standardPill = designOf(
            ThemeConfig(cardStyle = "glass_hairline", buttonStyle = "pill", corner = 1f),
            dark = true,
        )
        assertEquals(14.dp, standardPill.segmentedOuterRadius)
        assertEquals(RoundedCornerShape(999.dp), standardPill.floatingNavShape)

        val sharpPill = designOf(
            ThemeConfig(cardStyle = "outlined", buttonStyle = "pill", corner = 0.4f),
            dark = false,
        )
        assertEquals(RoundedCornerShape((26f * 0.4f).dp), sharpPill.floatingNavShape)
        assertTrue(sharpPill.segmentedOuterRadius < standardPill.segmentedOuterRadius)

        val squircle = designOf(
            ThemeConfig(cardStyle = "elevated", buttonStyle = "squircle", corner = 1f),
            dark = false,
        )
        assertEquals(11.dp, squircle.segmentedOuterRadius)
        assertEquals(RoundedCornerShape(8.dp), squircle.segmentedInnerShape)

        val tonalSoft = designOf(
            ThemeConfig(cardStyle = "outlined", buttonStyle = "tonal_soft", corner = 1f),
            dark = false,
        )
        assertEquals(RoundedCornerShape(8.dp), tonalSoft.chipShape)
        assertEquals(RoundedCornerShape(11.dp), tonalSoft.buttonShape)
        assertEquals(
            "0.174.0 · Ubuntu 24.4.0 · aarch64",
            com.galiais.agent.ui.formatCodexRuntimeDetail("solbraid_android/0.174.0 (Ubuntu 24.4.0; aarch64)\nunknown (solbraid_android; 1.0.1)"),
        )
    }

    @Test
    fun harmoniousMixProducesCohesiveArchetypesAndAccessibleColors() {
        var current = ThemeConfig(mode = "dark", fontScale = 1.1f, codeFontScale = 1.05f)
        repeat(40) { idx ->
            val mixed = ThemePresetCatalog.randomHarmoniousMix(current)
            assertEquals("Preserves mode", current.mode, mixed.mode)
            assertEquals("Preserves fontScale", current.fontScale, mixed.fontScale, 1e-4f)
            assertEquals("Preserves codeFontScale", current.codeFontScale, mixed.codeFontScale, 1e-4f)
            assertEquals("Mix stays sanitized", mixed, mixed.sanitized())
            if (mixed.cardStyle == "hardware_tactile") {
                assertEquals("hardware_slots", mixed.navBarStyle)
                assertEquals("chamfer_tactile", mixed.buttonStyle)
                assertEquals("mono_tech", mixed.typographyStyle)
                assertTrue("Hardware archetype keeps sharp corners", mixed.corner <= 0.5f)
            }
            if (mixed.buttonStyle == "chamfer_tactile") {
                assertEquals("Hardware buttons stay paired with hardware cards", "hardware_tactile", mixed.cardStyle)
            }
            for (dark in listOf(false, true)) {
                val colors = galiaisColors(mixed, dark)
                assertAccentContrast("mix#$idx dark=$dark", colors)
                val accentBg = if (dark) colors.surface else colors.canvas
                assertContrast("mix#$idx accent/bg dark=$dark", colors.accent, accentBg, 3.1)
            }
            current = mixed
        }
    }

    @Test
    fun extremeCustomHexAccentsStayReadableAcrossAllLightAndDarkBases() {
        val extremeAccents = listOf(0xFFFEF08AL, 0xFFFFFFFFL, 0xFF0A0F2CL, 0xFF000000L, 0xFF00F5D4L, 0xFFFF4F1FL)
        for (hex in extremeAccents) {
            for (paper in ThemeConfig.PAPERS) {
                val c = galiaisColors(ThemeConfig(accent = hex, paper = paper), dark = false)
                assertAccentContrast("light/$paper/$hex", c)
                assertContrast("light/$paper/$hex on canvas", c.accent, c.canvas, 3.1)
            }
            for (tone in ThemeConfig.DARK_TONES) {
                val c = galiaisColors(ThemeConfig(accent = hex, darkTone = tone), dark = true)
                assertAccentContrast("dark/$tone/$hex", c)
                assertContrast("dark/$tone/$hex on surface", c.accent, c.surface, 3.1)
            }
        }
        assertEquals(0xFF0F8A68L, parseHexColor("#0F8A68"))
        assertEquals(0xFF6E7BF2L, parseHexColor("6e7bf2"))
        assertEquals(null, parseHexColor("#12345"))
    }

    @Test
    fun darkSurfaceTiersMaintainClearElevationSeparationIncludingAmoled() {
        for (tone in ThemeConfig.DARK_TONES) {
            val colors = galiaisColors(ThemeConfig(darkTone = tone), dark = true)
            val canvasLum = ColorEngine.relativeLuminance(colors.canvas)
            val surfaceLum = ColorEngine.relativeLuminance(colors.surface)
            val elevatedLum = ColorEngine.relativeLuminance(colors.surfaceElevated)
            assertTrue("$tone surface brighter than canvas", surfaceLum > canvasLum)
            assertTrue("$tone elevated brighter than surface", elevatedLum > surfaceLum)
            assertTrue("$tone chartSeries populated", colors.chartSeries.size >= 8)
        }
    }

    @Test
    fun lightPapersKeepCardSurfaceBrighterThanCanvas() {
        for (paper in ThemeConfig.PAPERS) {
            val colors = galiaisColors(ThemeConfig(paper = paper), dark = false)
            val canvasLum = ColorEngine.relativeLuminance(colors.canvas)
            val surfaceLum = ColorEngine.relativeLuminance(colors.surface)
            assertTrue("$paper surface brighter than canvas", surfaceLum > canvasLum)
            assertTrue("$paper chartSeries populated", colors.chartSeries.size >= 8)
        }
    }

    @Test
    fun darkModeAdaptsLightCodeThemesAndKeepsCodeSurfaceContrastAccessible() {
        val solarizedInDark = CodePalettes.resolve("solarized-light", material = false, dark = true)
        assertTrue("Solarized Light in dark mode adapts to dark palette", solarizedInDark.dark)
        assertEquals("solarized-dark", solarizedInDark.id)

        val githubInDark = CodePalettes.resolve("github-light", material = true, dark = true)
        assertTrue("GitHub Light in dark mode adapts to dark palette", githubInDark.dark)
        assertEquals("github-dark", githubInDark.id)

        val solarizedInLight = CodePalettes.resolve("solarized-light", material = false, dark = false)
        assertTrue("Solarized Light stays light in light mode", !solarizedInLight.dark)
        assertEquals("solarized-light", solarizedInLight.id)

        for (codeTheme in ThemeConfig.CODE_THEMES) {
            for (material in listOf(false, true)) {
                val resolvedDark = CodePalettes.resolve(codeTheme, material = material, dark = true)
                assertTrue("Dark UI never renders light code surface for $codeTheme (material=$material)", resolvedDark.dark)
                assertTrue(
                    "Dark UI code background stays dark for $codeTheme",
                    ColorEngine.relativeLuminance(resolvedDark.bg) < 0.12,
                )
            }
        }

        val configs = listOf(
            "default-neutral" to ThemeConfig(accent = 0L),
            "solarized-light" to ThemeConfig(codeTheme = "solarized-light", accent = 0xFFC6613FL),
            "github-light" to ThemeConfig(codeTheme = "github-light", accent = 0L),
            "solarized-dark" to ThemeConfig(codeTheme = "solarized-dark", accent = 0xFFE54014L),
        ) + ThemePresetCatalog.PRESETS.map { it.id to it.config }

        for ((name, cfg) in configs) {
            for (dark in listOf(false, true)) {
                val g = galiaisColors(cfg, dark)
                assertCodeSurfaceContrast("$name/galiais dark=$dark", g)
                if (dark) {
                    assertTrue("$name dark mode codeBg luminance stays low", ColorEngine.relativeLuminance(g.codeBg) < 0.12)
                }
                if (cfg.isMaterial) {
                    val scheme = ColorEngine.scheme(cfg.seedColor, cfg.paletteStyle, dark)
                    val m = materialColors(scheme, cfg, dark)
                    assertCodeSurfaceContrast("$name/material dark=$dark", m)
                }
            }
        }

        val sandPreset = ThemePresetCatalog.PRESETS.first { it.id == "nothing_sand" }.config
        assertEquals("solarized-light", sandPreset.codeTheme)
        val mixedFromSand = ThemePresetCatalog.randomHarmoniousMix(sandPreset.copy(mode = "dark"))
        assertEquals("auto", mixedFromSand.codeTheme)
    }

    private fun assertCodeSurfaceContrast(name: String, colors: GaliaisColors) {
        for ((surfaceName, bg) in listOf("codeBg" to colors.codeBg, "codeHeader" to colors.codeHeader)) {
            assertContrast("$name codeInk/$surfaceName", colors.codeInk, bg, 4.5)
            assertContrast("$name codeMuted/$surfaceName", colors.codeMuted, bg, 4.5)
            assertContrast("$name codeAccent/$surfaceName", colors.codeAccent, bg, 4.5)
            assertContrast("$name codeSuccess/$surfaceName", colors.codeSuccess, bg, 4.5)
            assertContrast("$name codeDanger/$surfaceName", colors.codeDanger, bg, 4.5)
            assertContrast("$name codeCodex/$surfaceName", colors.codeCodex, bg, 4.5)
        }
    }

    private fun assertNeutralContrast(name: String, colors: GaliaisColors) {
        for ((surfaceName, background) in listOf("canvas" to colors.canvas, "surface" to colors.surface)) {
            assertContrast("$name ink/$surfaceName", colors.ink, background, 7.0)
            assertContrast("$name inkMuted/$surfaceName", colors.inkMuted, background, 4.5)
            assertContrast("$name inkSubtle/$surfaceName", colors.inkSubtle, background, 3.1)
            assertTrue("$name primary ink stays strongest", ColorEngine.contrastRatio(colors.ink, background) > ColorEngine.contrastRatio(colors.inkMuted, background))
            assertTrue("$name muted ink stays stronger than subtle", ColorEngine.contrastRatio(colors.inkMuted, background) > ColorEngine.contrastRatio(colors.inkSubtle, background))
        }
    }

    private fun assertAccentContrast(name: String, colors: GaliaisColors) {
        assertContrast("$name accent", colors.onAccent, colors.accent, 3.0)
        assertContrast("$name accent container", colors.onAccentContainer, colors.accentContainer, 4.5)
    }

    private fun assertContrast(label: String, foreground: Color, background: Color, minimum: Double) {
        val ratio = ColorEngine.contrastRatio(foreground, background)
        assertTrue("$label: expected at least $minimum:1, got $ratio:1", ratio >= minimum)
    }
}
