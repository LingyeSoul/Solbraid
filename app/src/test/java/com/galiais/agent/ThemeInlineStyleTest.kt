package com.galiais.agent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextDecoration
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.INLINE_PILL_CODE
import com.galiais.agent.ui.INLINE_PILL_LINK
import com.galiais.agent.ui.INLINE_PILL_TAG
import com.galiais.agent.ui.InlineRenderConfig
import com.galiais.agent.ui.buildMarkdownInlineAnnotatedString
import com.galiais.agent.ui.computeInlinePillVerticalBounds
import com.galiais.agent.ui.galiaisColors
import com.galiais.agent.ui.parseMarkdownDoc
import org.commonmark.node.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeInlineStyleTest {

    @Test
    fun themeConfigSerializesSanitizesAndMigratesInlineAndLinkFields() {
        val custom = ThemeConfig(
            inlineCodeStyle = "soft_shadow",
            inlineCodeColor = 0x00C96442L,
            linkColor = 0x002563EBL,
            linkStyle = "pill",
        ).sanitized()
        assertEquals("soft_shadow", custom.inlineCodeStyle)
        assertEquals(0xFFC96442L, custom.inlineCodeColor)
        assertEquals(0xFF2563EBL, custom.linkColor)
        assertEquals("pill", custom.linkStyle)

        val roundTrip = ThemeConfig.fromJson(custom.toJson().toString())
        assertEquals(custom.inlineCodeStyle, roundTrip.inlineCodeStyle)
        assertEquals(custom.inlineCodeColor, roundTrip.inlineCodeColor)
        assertEquals(custom.linkColor, roundTrip.linkColor)
        assertEquals(custom.linkStyle, roundTrip.linkStyle)

        // 旧版 JSON 缺省新字段时平滑迁移到默认值
        val legacy = ThemeConfig.fromJson("""{"style":"galiais","mode":"light"}""")
        assertEquals("tinted_pill", legacy.inlineCodeStyle)
        assertEquals(0L, legacy.inlineCodeColor)
        assertEquals(0L, legacy.linkColor)
        assertEquals("underline", legacy.linkStyle)

        // 非法枚举值自动回落到白名单默认值
        val invalid = ThemeConfig(inlineCodeStyle = "bad_style", linkStyle = "weird").sanitized()
        assertEquals("tinted_pill", invalid.inlineCodeStyle)
        assertEquals("underline", invalid.linkStyle)
    }

    @Test
    fun customLinkAndInlineCodeColorsKeepAccessibleContrastInLightAndDark() {
        val harshLight = ThemeConfig(
            paper = "warm",
            linkColor = 0xFFFFFF00L, // 浅底极亮黄，必须自动校准
            inlineCodeColor = 0xFFEEE8AAL,
        )
        val lightColors = galiaisColors(harshLight, dark = false)
        assertTrue(
            "Light mode link contrast should stay >= 4.5",
            ColorEngine.contrastRatio(lightColors.link, lightColors.canvas) >= 4.5,
        )
        assertTrue(
            "Light mode inline code fg contrast should stay >= 4.5",
            ColorEngine.contrastRatio(lightColors.inlineCodeFg, lightColors.inlineCodeBg) >= 4.5,
        )

        val harshDark = ThemeConfig(
            darkTone = "obsidian",
            linkColor = 0xFF0A1033L, // 深底极暗蓝，必须自动校准
            inlineCodeColor = 0xFF1A1025L,
        )
        val darkColors = galiaisColors(harshDark, dark = true)
        assertTrue(
            "Dark mode link contrast should stay >= 4.5",
            ColorEngine.contrastRatio(darkColors.link, darkColors.surface) >= 4.5,
        )
        assertTrue(
            "Dark mode inline code fg contrast should stay >= 4.5",
            ColorEngine.contrastRatio(darkColors.inlineCodeFg, darkColors.inlineCodeBg) >= 4.5,
        )
    }

    @Test
    fun inlinePillVerticalBoundsNeverTouchAcrossAdjacentLines() {
        val testLineHeights = listOf(54f, 66f, 75f, 90f)
        val minGapHalfPx = 7.5f
        for (lh in testLineHeights) {
            val codePx = lh * 0.52f
            val line0 = computeInlinePillVerticalBounds(
                lineTop = 0f,
                lineBottom = lh,
                baseline = lh * 0.68f,
                codeTextPx = codePx,
                minGapHalfPx = minGapHalfPx,
            )
            val line1 = computeInlinePillVerticalBounds(
                lineTop = lh,
                lineBottom = lh * 2f,
                baseline = lh + lh * 0.68f,
                codeTextPx = codePx,
                minGapHalfPx = minGapHalfPx,
            )
            val gap = line1.top - line0.bottom
            assertTrue(
                "Adjacent line pills must not touch (lh=$lh, gap=$gap)",
                gap >= minGapHalfPx * 2f - 0.01f,
            )
            assertTrue("Pill height must stay positive", line0.bottom - line0.top >= 2f)
        }
    }

    @Test
    fun inlineMarkdownUsesPillAnnotationsInsteadOfRawSpanBackgroundAndHonorsLinkStyle() {
        val doc = parseMarkdownDoc("检查 `bash -n a.sh` 与 [Theme.kt](file:///home/agent/Theme.kt)", renderMath = false)
        val para = doc.document.firstChild as Paragraph
        val nodes = generateSequence(para.firstChild) { it.next }.toList()

        fun renderWithLinkStyle(linkStyle: String) = buildMarkdownInlineAnnotatedString(
            nodes = nodes,
            cfg = InlineRenderConfig(
                codeBg = Color(0xFFEFECE4),
                codeFg = Color(0xFF181715),
                kbdBg = Color(0xFFE3DFD6),
                mathBg = Color(0xFFFBEDE7),
                mathFg = Color(0xFF181715),
                markBg = Color(0xFFFEF4E6),
                markFg = Color(0xFF181715),
                linkColor = Color(0xFF2563EB),
                linkStyle = linkStyle,
                mutedColor = Color(0xFF69655C),
                subtleColor = Color(0xFF9A9489),
                surfaceBg = Color.White,
                dark = false,
                fileLinkHandler = { _, _ -> },
            ),
        )

        val underlineRendered = renderWithLinkStyle("underline")
        assertTrue(underlineRendered.text.contains("\u00A0bash -n a.sh\u00A0"))
        val codePills = underlineRendered.getStringAnnotations(INLINE_PILL_TAG, 0, underlineRendered.length)
            .filter { it.item == INLINE_PILL_CODE }
        assertEquals(1, codePills.size)
        // 行内代码改由 drawInlinePills 绘制圆角胶囊，禁止在 SpanStyle 上残留直角整行 background
        val hasRawBgOnCode = underlineRendered.spanStyles.any { sp ->
            sp.start < codePills[0].end && sp.end > codePills[0].start && sp.item.background != Color.Unspecified
        }
        assertTrue("Inline code should not use raw full-height SpanStyle.background", !hasRawBgOnCode)

        val noUnderline = renderWithLinkStyle("none")
        val linkAnnsNone = noUnderline.getLinkAnnotations(0, noUnderline.length)
        assertEquals(1, linkAnnsNone.size)
        assertEquals(TextDecoration.None, linkAnnsNone[0].item.styles?.style?.textDecoration)

        val pillLink = renderWithLinkStyle("pill")
        val linkPills = pillLink.getStringAnnotations(INLINE_PILL_TAG, 0, pillLink.length)
            .filter { it.item == INLINE_PILL_LINK }
        assertEquals(1, linkPills.size)
    }
}
