package com.galiais.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.R
import com.galiais.agent.engine.ThemeConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** 内置开源 JetBrains Mono 等宽字体（Regular + Medium），确保代码块、Diff 行号与终端在各机型拥有一致的高级排版观感。 */
val Mono: FontFamily = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_medium, FontWeight.SemiBold),
    Font(R.font.jetbrains_mono_medium, FontWeight.Bold),
)

/** 语义色彩令牌。两种设计语言都解析到同一套令牌，组件只依赖令牌。 */
@Immutable
data class GaliaisColors(
    val dark: Boolean,
    val canvas: Color,
    val surface: Color,
    val surfaceSubtle: Color,
    val surfaceFilled: Color,
    val surfaceElevated: Color,
    val border: Color,
    val borderStrong: Color,
    val ink: Color,
    val inkMuted: Color,
    val inkSubtle: Color,
    val onInk: Color,
    val accent: Color,
    val onAccent: Color,
    val accentContainer: Color,
    val onAccentContainer: Color,
    val inverseSurface: Color,
    val inverseOnSurface: Color,
    val userBubble: Color,
    val onUserBubble: Color,
    val userBubbleBorder: Color,
    val codex: Color,
    val codexTint: Color,
    val claude: Color,
    val claudeTint: Color,
    val success: Color,
    val successTint: Color,
    val warning: Color,
    val warningTint: Color,
    val danger: Color,
    val dangerTint: Color,
    val onDanger: Color,
    val codeBg: Color,
    val codeHeader: Color,
    val codeBorder: Color,
    val codeInk: Color,
    val codeMuted: Color,
    val diffAddedBg: Color,
    val diffAddedInk: Color,
    val diffRemovedBg: Color,
    val diffRemovedInk: Color,
    val diffHunkBg: Color,
    val diffHunkInk: Color,
    val onSuccess: Color = Color.White,
    val onWarning: Color = Color.White,
    val onCodex: Color = Color.White,
    val artifact: Color = Color(0xFF4F46E5),
    val artifactTint: Color = Color(0xFFEEF2FF),
    val chartSeries: List<Color> = LightChartSeries,
    val link: Color = Color(0xFF0F8A68),
    val inlineCodeBg: Color = Color(0xFFEFECE4),
    val inlineCodeFg: Color = Color(0xFF181715),
    val inlineCodeBorder: Color = Color(0xFFE3DFD6),
    val codeAccent: Color = Color(0xFF60A5FA),
    val codeSuccess: Color = Color(0xFF4ADE80),
    val codeDanger: Color = Color(0xFFF87171),
    val codeCodex: Color = Color(0xFF34D399),
) {
    // 非构造体轻量懒缓存：不参与 equals/hashCode/copy，将高频语义色对 OKLCH 对比度计算与浮层暖纸混色降为 ~6ns 查表。
    internal val toneColorCache = arrayOfNulls<com.galiais.agent.ui.ds.SolResolvedToneColors>(48)
    internal var popoverSurfaceCache: com.galiais.agent.ui.ds.SolPopoverSurfaceTokens? = null
}

/** 暗底多媒体/相机/终端浮层专用语义令牌，避免业务文件散落硬编码色值。 */
object DarkOverlayTokens {
    val backdrop = Color(0xFF0A0D14)
    val chrome = Color(0xFF121722)
    val scrim = Color(0xCC12161E)
    val scrimSoft = Color(0xAA0A0D12)
    val ink = Color(0xFFE6EDF3)
    val inkMuted = Color(0xFF9EA8B8)
    val inkSubtle = Color(0xFF8B949E)
    val trackInactive = Color(0xFF2B3445)
    val accent = Color(0xFF60A5FA)
    val success = Color(0xFF4ADE80)
    val successOnLightCode = Color(0xFF116329)
    val warning = Color(0xFFFBBF24)
    val danger = Color(0xFFF87171)
    val dangerSoft = Color(0xFFFCA5A5)
    val pointerPrimary = Color(0xFFE05A47)
    val pointerSecondary = Color(0xFF3B82F6)
    val qrCaptionOnWhite = Color(0xFF334155)
}

private val LightChartSeries = listOf(
    Color(0xFF4F46E5), // indigo
    Color(0xFF7C3AED), // violet
    Color(0xFF0284C7), // sky
    Color(0xFF059669), // emerald
    Color(0xFF0D9488), // teal
    Color(0xFFDB2777), // pink
    Color(0xFF2563EB), // blue
    Color(0xFFEA580C), // orange
)

private val DarkChartSeries = listOf(
    Color(0xFF818CF8), // indigo
    Color(0xFFA78BFA), // violet
    Color(0xFF38BDF8), // sky
    Color(0xFF34D399), // emerald
    Color(0xFF2DD4BF), // teal
    Color(0xFFF472B6), // pink
    Color(0xFF60A5FA), // blue
    Color(0xFFFB923C), // orange
)

/** 分组列表卡片位置（用于首尾大圆角 + 中间小圆角的拼接效果）。 */
enum class CardGroupPos { SINGLE, FIRST, MIDDLE, LAST }

/** 形状、密度、7 维外观组件令牌与代码排版令牌。 */
@Immutable
data class GaliaisDesign(
    val material: Boolean,
    val corner: Float,
    val cardStyle: String,
    val navBarStyle: String,
    val canvasTexture: String,
    val buttonStyle: String,
    val approvalStyle: String,
    val listLayout: String,
    val typographyStyle: String,
    val density: Float,
    val codeFontScale: Float,
    val codeLineNumbers: Boolean,
    val code: CodePalette,
    val inlineCodeStyle: String = "tinted_pill",
    val linkStyle: String = "underline",
    val backdropArt: String = "none",
    val backdropOpacity: Float = 0.28f,
    val customBackdropPath: String = "",
) {
    /** 把设计稿圆角映射到当前设计语言与圆角强度；≥100dp 表示胶囊。 */
    fun radius(base: Dp): Dp {
        if (base.value >= 100f) return if (corner >= 0.75f) 999.dp else (20f * corner).coerceAtLeast(3f).dp
        val snapped = if (!material) base.value else when {
            base.value <= 5f -> 4f
            base.value <= 10f -> 8f
            base.value <= 14f -> 12f
            base.value <= 20f -> 16f
            else -> 28f
        }
        return (snapped * corner).dp
    }

    fun shape(base: Dp): RoundedCornerShape = RoundedCornerShape(radius(base))
    fun space(base: Dp): Dp = (base.value * density).dp
    fun codeSize(base: Float) = (base * codeFontScale).sp

    /** R0 微圆角（静态徽标 / TagPill / SolBadge / Checkbox / Kbd），封顶 7dp 形成清晰信息标签语法。 */
    val microRadius: Dp = when {
        cardStyle == "hardware_tactile" || buttonStyle == "chamfer_tactile" -> 3.dp
        else -> radius(6.dp).coerceIn(3.dp, 7.dp)
    }
    val microShape: RoundedCornerShape = RoundedCornerShape(microRadius)

    /** R1 控件圆角（紧凑操作钮 / 交互微胶囊 / 表单选择触发器），封顶 11dp。 */
    val controlRadius: Dp = when {
        cardStyle == "hardware_tactile" || buttonStyle == "chamfer_tactile" -> 5.dp
        else -> radius(9.dp).coerceIn(4.dp, 11.dp)
    }
    val controlShape: RoundedCornerShape = RoundedCornerShape(controlRadius)

    /** R2 卡片圆角（列表卡与内容卡），封顶 16dp 杜绝高圆角主题下列表行膨胀成香肠胶囊。 */
    val cardRadius: Dp = when (cardStyle) {
        "hardware_tactile" -> radius(8.dp).coerceAtMost(8.dp)
        else -> radius(14.dp).coerceAtMost(16.dp)
    }

    val cardShape: RoundedCornerShape = RoundedCornerShape(cardRadius)
    private val cardShapeFirst: RoundedCornerShape = run {
        val big = if (cardStyle == "hardware_tactile") cardRadius else (cardRadius.value * 1.08f).coerceIn(12f, 17f).dp
        val small = if (cardStyle == "hardware_tactile") 3.dp else 5.dp
        RoundedCornerShape(topStart = big, topEnd = big, bottomStart = small, bottomEnd = small)
    }
    private val cardShapeMiddle: RoundedCornerShape = RoundedCornerShape(if (cardStyle == "hardware_tactile") 3.dp else 5.dp)
    private val cardShapeLast: RoundedCornerShape = run {
        val big = if (cardStyle == "hardware_tactile") cardRadius else (cardRadius.value * 1.08f).coerceIn(12f, 17f).dp
        val small = if (cardStyle == "hardware_tactile") 3.dp else 5.dp
        RoundedCornerShape(topStart = small, topEnd = small, bottomStart = big, bottomEnd = big)
    }

    fun cardShapeFor(pos: CardGroupPos = CardGroupPos.SINGLE): RoundedCornerShape = when (pos) {
        CardGroupPos.FIRST -> cardShapeFirst
        CardGroupPos.MIDDLE -> cardShapeMiddle
        CardGroupPos.LAST -> cardShapeLast
        CardGroupPos.SINGLE -> cardShape
    }

    val chipShape: RoundedCornerShape = when (buttonStyle) {
        "chamfer_tactile" -> RoundedCornerShape(4.dp)
        "squircle" -> RoundedCornerShape(radius(8.dp).coerceAtMost(10.dp))
        "tonal_soft" -> RoundedCornerShape(radius(8.dp).coerceAtMost(10.dp))
        else -> if (material) RoundedCornerShape(radius(8.dp).coerceAtMost(10.dp)) else shape(999.dp)
    }
    val buttonShape: RoundedCornerShape = when (buttonStyle) {
        "pill" -> shape(999.dp)
        "chamfer_tactile" -> RoundedCornerShape(5.dp)
        "squircle" -> RoundedCornerShape(radius(10.dp).coerceAtMost(12.dp))
        "tonal_soft" -> RoundedCornerShape(radius(11.dp).coerceAtMost(13.dp))
        else -> shape(999.dp)
    }
    val segmentedOuterRadius: Dp = when (buttonStyle) {
        "chamfer_tactile" -> 6.dp
        "squircle" -> radius(11.dp).coerceAtMost(12.dp)
        "tonal_soft" -> radius(12.dp).coerceAtMost(13.dp)
        else -> (if (corner >= 0.75f) radius(14.dp) else radius(12.dp)).coerceAtMost(14.dp)
    }
    val segmentedInnerRadius: Dp = (segmentedOuterRadius - 3.dp).coerceAtLeast(3.dp)
    val segmentedShape: RoundedCornerShape = RoundedCornerShape(segmentedOuterRadius)
    val segmentedInnerShape: RoundedCornerShape = RoundedCornerShape(segmentedInnerRadius)
    val floatingNavShape: RoundedCornerShape = when {
        buttonStyle == "chamfer_tactile" || cardStyle == "hardware_tactile" -> RoundedCornerShape(8.dp)
        corner >= 0.75f -> RoundedCornerShape(999.dp)
        else -> RoundedCornerShape((26f * corner).coerceAtLeast(10f).dp)
    }
    val floatingNavInnerRadius: Dp = when {
        buttonStyle == "chamfer_tactile" || cardStyle == "hardware_tactile" -> 4.dp
        corner >= 0.75f -> 999.dp
        else -> ((26f * corner).coerceAtLeast(10f) - 4f).coerceAtLeast(4f).dp
    }
    val floatingNavInnerShape: RoundedCornerShape = RoundedCornerShape(floatingNavInnerRadius)
    val fieldRadius: Dp = if (cardStyle == "hardware_tactile") 5.dp else radius(if (material) 10.dp else 11.dp).coerceAtMost(12.dp)
    val fieldShape: RoundedCornerShape = RoundedCornerShape(fieldRadius)
    val dialogShape: RoundedCornerShape =
        RoundedCornerShape(if (cardStyle == "hardware_tactile") 8.dp else radius(if (material) 22.dp else 20.dp).coerceAtMost(24.dp))

    /** R2 锚定浮层菜单圆角（封顶 14dp）及严格同心菜单项圆角（`popupRadius - 5dp`）。 */
    val popupRadius: Dp = if (cardStyle == "hardware_tactile") 6.dp else radius(13.dp).coerceIn(6.dp, 14.dp)
    val popupShape: RoundedCornerShape = RoundedCornerShape(popupRadius)
    val menuRowRadius: Dp = (popupRadius - 5.dp).coerceAtLeast(4.dp)
    val menuRowShape: RoundedCornerShape = RoundedCornerShape(menuRowRadius)

    val codeShape: RoundedCornerShape =
        RoundedCornerShape(if (cardStyle == "hardware_tactile") 5.dp else radius(11.dp).coerceAtMost(13.dp))
    val composerShape: RoundedCornerShape =
        RoundedCornerShape(if (cardStyle == "hardware_tactile") 8.dp else radius(if (material) 24.dp else 22.dp).coerceAtMost(26.dp))
    val fabShape: RoundedCornerShape = when (buttonStyle) {
        "chamfer_tactile" -> RoundedCornerShape(6.dp)
        "squircle" -> RoundedCornerShape(radius(14.dp).coerceAtMost(15.dp))
        else -> if (material) RoundedCornerShape(radius(16.dp).coerceAtMost(16.dp)) else shape(999.dp)
    }
    val sheetShape: RoundedCornerShape = when (cardStyle) {
        "hardware_tactile" -> RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)
        else -> radius(if (material) 24.dp else 22.dp).coerceAtMost(26.dp).let { RoundedCornerShape(topStart = it, topEnd = it) }
    }
    val borderWidth: Dp = if (cardStyle == "hardware_tactile") 1.25.dp else 0.75.dp
    val hairline: Dp = if (cardStyle == "hardware_tactile") 1.dp else if (material) 0.85.dp else 0.65.dp
    val borderFocused: Dp = if (cardStyle == "hardware_tactile") 1.5.dp else 1.25.dp
}

val LocalGaliaisColors = staticCompositionLocalOf { galiaisColors(ThemeConfig(), false) }
val LocalDesign = staticCompositionLocalOf { designOf(ThemeConfig(), false) }
val LocalRenderPrefs = staticCompositionLocalOf { com.galiais.agent.engine.SettingsState() }
/** 当前页面底部固定栏（底栏 / 聊天输入栏）占位高度，供全局插件悬浮层自动避让；使用 dynamic CompositionLocal 避免切页整树重组。 */
val LocalBottomChromeInset = androidx.compose.runtime.compositionLocalOf { 0.dp }
/** 悬浮式底栏遮挡高度（列表底边距与 FAB 按需叠加，使内容无缝穿透滚动至透明悬浮底栏下方）。 */
val LocalFloatingNavBottomInset = androidx.compose.runtime.compositionLocalOf { 0.dp }

val G: GaliaisColors
    @Composable get() = LocalGaliaisColors.current

val D: GaliaisDesign
    @Composable get() = LocalDesign.current

val RPrefs: com.galiais.agent.engine.SettingsState
    @Composable get() = LocalRenderPrefs.current

private val GaliaisTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.05).sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.05.sp),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp),
)

/** Material 3 官方字阶（Roboto / 系统字体），只把正文行高稍放宽以适合长文阅读。 */
private val MaterialTypography = Typography().let { t ->
    t.copy(bodyLarge = t.bodyLarge.copy(lineHeight = 24.sp))
}

/** 极客等宽排印：标题与标签采用等宽字体并启用等宽数字，正文保持舒适易读。 */
private val MonoTechTypography = GaliaisTypography.copy(
    headlineSmall = GaliaisTypography.headlineSmall.copy(fontFamily = Mono, letterSpacing = (-0.2).sp, fontFeatureSettings = "tnum"),
    titleLarge = GaliaisTypography.titleLarge.copy(fontFamily = Mono, letterSpacing = (-0.2).sp, fontFeatureSettings = "tnum"),
    titleMedium = GaliaisTypography.titleMedium.copy(fontFamily = Mono, letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
    titleSmall = GaliaisTypography.titleSmall.copy(fontFamily = Mono, letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
    labelLarge = GaliaisTypography.labelLarge.copy(fontFamily = Mono, letterSpacing = 0.15.sp, fontFeatureSettings = "tnum"),
    labelMedium = GaliaisTypography.labelMedium.copy(fontFamily = Mono, letterSpacing = 0.15.sp, fontFeatureSettings = "tnum"),
    labelSmall = GaliaisTypography.labelSmall.copy(fontFamily = Mono, letterSpacing = 0.2.sp, fontFeatureSettings = "tnum"),
)

/** 出版衬线排印（对标 Claude 书刊质感）：标题与正文采用衬线体与宽松行高，代码仍保持 JetBrains Mono。 */
private val SerifEditorialTypography = GaliaisTypography.copy(
    headlineSmall = GaliaisTypography.headlineSmall.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
    titleLarge = GaliaisTypography.titleLarge.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.15).sp),
    titleMedium = GaliaisTypography.titleMedium.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    titleSmall = GaliaisTypography.titleSmall.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    bodyLarge = GaliaisTypography.bodyLarge.copy(fontFamily = FontFamily.Serif, fontSize = 16.sp, lineHeight = 25.sp, letterSpacing = 0.05.sp),
    bodyMedium = GaliaisTypography.bodyMedium.copy(fontFamily = FontFamily.Serif, fontSize = 14.5.sp, lineHeight = 22.sp),
    bodySmall = GaliaisTypography.bodySmall.copy(fontFamily = FontFamily.Serif, fontSize = 12.5.sp, lineHeight = 19.sp),
)

/** 现代圆润排印：柔和的字距与稍舒展的行高。 */
private val RoundedTypography = GaliaisTypography.copy(
    headlineSmall = GaliaisTypography.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
    titleLarge = GaliaisTypography.titleLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
    titleMedium = GaliaisTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    bodyLarge = GaliaisTypography.bodyLarge.copy(lineHeight = 24.sp),
    labelLarge = GaliaisTypography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
)

fun designOf(config: ThemeConfig, dark: Boolean): GaliaisDesign = GaliaisDesign(
    material = config.isMaterial,
    corner = config.corner,
    cardStyle = when (config.cardStyle) {
        "auto" -> if (config.isMaterial) "filled" else "glass_hairline"
        else -> config.cardStyle
    },
    navBarStyle = when (config.navBarStyle) {
        "auto" -> if (config.isMaterial) "m3_expressive" else "floating_glass"
        else -> config.navBarStyle
    },
    canvasTexture = config.canvasTexture,
    buttonStyle = config.buttonStyle,
    approvalStyle = config.approvalStyle,
    listLayout = config.listLayout,
    typographyStyle = config.typographyStyle,
    density = when (config.density) { "compact" -> 0.82f; "relaxed" -> 1.18f; else -> 1f },
    codeFontScale = config.codeFontScale,
    codeLineNumbers = config.codeLineNumbers,
    code = CodePalettes.resolve(config.codeTheme, config.isMaterial, dark),
    inlineCodeStyle = config.inlineCodeStyle,
    linkStyle = config.linkStyle,
    backdropArt = config.backdropArt,
    backdropOpacity = config.backdropOpacity,
    customBackdropPath = config.customBackdropPath,
)

/** 双设计语言共用的状态与引擎色（与背景解耦，保证在任意主题下语义一致）。 */
private data class FixedTones(
    val codex: Color, val codexTint: Color, val claude: Color, val claudeTint: Color,
    val success: Color, val successTint: Color, val warning: Color, val warningTint: Color,
    val diffAddedBg: Color, val diffAddedInk: Color, val diffRemovedBg: Color, val diffRemovedInk: Color,
    val diffHunkBg: Color, val diffHunkInk: Color,
)

private val LightFixed = FixedTones(
    Color(0xFF0F8A68), Color(0xFFE7F5F0), Color(0xFFC86442), Color(0xFFFBEDE7),
    Color(0xFF15803D), Color(0xFFE9F7EE), Color(0xFFB45309), Color(0xFFFEF4E6),
    Color(0xFFE6F6EC), Color(0xFF166534), Color(0xFFFCEAEA), Color(0xFF991B1B), Color(0xFFEDF2FA), Color(0xFF365687),
)
private val DarkFixed = FixedTones(
    Color(0xFF34D399), Color(0xFF132C24), Color(0xFFE28462), Color(0xFF2F1D17),
    Color(0xFF4ADE80), Color(0xFF142A1E), Color(0xFFFBBF24), Color(0xFF2D2312),
    Color(0xFF132D20), Color(0xFF6EE7B7), Color(0xFF37181D), Color(0xFFFCA5A5), Color(0xFF1B2638), Color(0xFF93C5FD),
)

/** 中性基底：6 种浅色纸张色调与 6 种深色基调。 */
private data class Neutrals(
    val canvas: Color, val surface: Color, val subtle: Color, val border: Color, val borderStrong: Color,
    val ink: Color, val inkMuted: Color, val inkSubtle: Color, val onInk: Color,
)

private fun neutrals(config: ThemeConfig, dark: Boolean): Neutrals {
    val palette = if (!dark) when (config.paper) {
        "parchment" -> Neutrals(Color(0xFFFAF9F5), Color.White, Color(0xFFF2EBDF), Color(0xFFE5DED1), Color(0xFFCEC6B8),
            Color(0xFF141413), Color(0xFF5E5D59), Color(0xFF87867F), Color.White)
        "neutral" -> Neutrals(Color(0xFFF7F8FA), Color.White, Color(0xFFF3F3F3), Color(0xFFE5E5E5), Color(0xFFCDCDCD),
            Color(0xFF0D0D0D), Color(0xFF5D5D5D), Color(0xFF8A8A8A), Color.White)
        "cool" -> Neutrals(Color(0xFFF2F6FC), Color.White, Color(0xFFE7EFFA), Color(0xFFD8E2F0), Color(0xFFBECDE0),
            Color(0xFF101928), Color(0xFF596980), Color(0xFF8A9AB0), Color.White)
        "sand" -> Neutrals(Color(0xFFEAE8E0), Color(0xFFF7F6F0), Color(0xFFDFDDD4), Color(0xFFC5C2B6), Color(0xFF9E9B8F),
            Color(0xFF141412), Color(0xFF595850), Color(0xFF848279), Color.White)
        "lavender" -> Neutrals(Color(0xFFF4EFFA), Color.White, Color(0xFFEBE2F6), Color(0xFFDAD0EA), Color(0xFFC1B3D6),
            Color(0xFF1D1B20), Color(0xFF49454F), Color(0xFF7A757F), Color.White)
        "mint" -> Neutrals(Color(0xFFF2F8F5), Color.White, Color(0xFFE4F1EC), Color(0xFFD0E4DC), Color(0xFFB3CFC4),
            Color(0xFF10211B), Color(0xFF506B61), Color(0xFF819A90), Color.White)
        else -> Neutrals(Color(0xFFF8F6F1), Color.White, Color(0xFFEFECE4), Color(0xFFE3DFD6), Color(0xFFCEC9BE),
            Color(0xFF181715), Color(0xFF69655C), Color(0xFF9A9489), Color.White)
    } else when (config.darkTone) {
        "graphite" -> Neutrals(Color(0xFF212121), Color(0xFF303030), Color(0xFF414141), Color(0xFF3E3E3E), Color(0xFF565656),
            Color(0xFFFFFFFF), Color(0xFFAFAFAF), Color(0xFF8A8A8A), Color(0xFF0D0D0D))
        "charcoal" -> Neutrals(Color(0xFF1B1A19), Color(0xFF242321), Color(0xFF30302E), Color(0xFF353431), Color(0xFF4B4A46),
            Color(0xFFFAF9F5), Color(0xFF9C9A92), Color(0xFF87867F), Color(0xFF141413))
        "dim" -> Neutrals(Color(0xFF181A20), Color(0xFF22252E), Color(0xFF2C303C), Color(0xFF393E4D), Color(0xFF4C5264),
            Color(0xFFECEEF5), Color(0xFF9EA5B8), Color(0xFF6E7588), Color(0xFF16171A))
        "amoled" -> Neutrals(Color.Black, Color(0xFF0B0B0E), Color(0xFF16161C), Color(0xFF24242D), Color(0xFF373744),
            Color(0xFFF7F7FA), Color(0xFF9A9AA8), Color(0xFF636370), Color.Black)
        "midnight" -> Neutrals(Color(0xFF0B1120), Color(0xFF131C31), Color(0xFF1C2944), Color(0xFF273759), Color(0xFF3A4F7A),
            Color(0xFFEEF4FF), Color(0xFF92A6CC), Color(0xFF5C7096), Color(0xFF0B1120))
        "forest" -> Neutrals(Color(0xFF0B120F), Color(0xFF121C18), Color(0xFF1A2823), Color(0xFF263A33), Color(0xFF38544A),
            Color(0xFFECF7F1), Color(0xFF8FAE9E), Color(0xFF5B786A), Color(0xFF0B120F))
        "espresso" -> Neutrals(Color(0xFF141210), Color(0xFF1E1B18), Color(0xFF292420), Color(0xFF3B342E), Color(0xFF524940),
            Color(0xFFF4EFE8), Color(0xFFA89E91), Color(0xFF736A5F), Color(0xFF141210))
        else -> Neutrals(Color(0xFF0B0C10), Color(0xFF14161D), Color(0xFF1D202B), Color(0xFF292D3B), Color(0xFF3C4154),
            Color(0xFFF3F4F8), Color(0xFF9298AC), Color(0xFF60667A), Color(0xFF0B0C10))
    }
    // Keep editorial 3-tier hierarchy (ink > inkMuted > inkSubtle) while safeguarding legibility.
    val backgrounds = listOf(palette.canvas, palette.surface)
    val textBackground = if (dark) backgrounds.maxBy { ColorEngine.relativeLuminance(it) }
        else backgrounds.minBy { ColorEngine.relativeLuminance(it) }
    return palette.copy(
        inkMuted = ColorEngine.ensureTextContrast(palette.inkMuted, textBackground, 4.6, preferDarker = !dark),
        inkSubtle = ColorEngine.ensureTextContrast(palette.inkSubtle, textBackground, 3.2, preferDarker = !dark),
    )
}

/** 按感知亮度阈值选择前景墨色：中高饱和度品牌强调色保持清晰纯白（>=3.0:1），明亮强调色切深墨（>=6.4:1）。 */
internal fun readableOn(bg: Color): Color {
    val lum = ColorEngine.relativeLuminance(bg)
    return if (lum > 0.30) Color(0xFF111114) else Color.White
}

/** 解析行内代码胶囊与超链接的用户自定义配色（含自动 OKLCH 对比度保护，浅/深色下始终清晰不刺眼）。 */
internal data class InlineTextTokens(
    val link: Color,
    val codeBg: Color,
    val codeFg: Color,
    val codeBorder: Color,
)

internal fun resolveInlineTextTokens(
    config: ThemeConfig,
    dark: Boolean,
    canvas: Color,
    surface: Color,
    surfaceSubtle: Color,
    surfaceElevated: Color,
    border: Color,
    ink: Color,
    defaultLink: Color,
): InlineTextTokens {
    val textBg = if (dark) surface else canvas
    val resolvedLink = if (config.linkColor == 0L) {
        ColorEngine.ensureTextContrast(defaultLink, textBg, minRatio = 4.5, preferDarker = !dark)
    } else {
        val raw = Color(config.linkColor.toInt())
        val lch = ColorEngine.toOklch(config.linkColor)
        val lum = ColorEngine.relativeLuminance(raw)
        val calibrated = if (dark) {
            if (lum >= 0.22) raw else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.20), 74.0)
        } else {
            if (lum <= 0.34) raw else ColorEngine.tone(lch.h, lch.c, 44.0)
        }
        ColorEngine.ensureTextContrast(calibrated, textBg, minRatio = 4.5, preferDarker = !dark)
    }
    if (config.inlineCodeColor == 0L) {
        // 默认中性柔和质感：浅色略微通透偏纸底，深色轻抬层级，避免大块生硬灰块
        val neutralBg = if (dark) {
            lerp(surface, surfaceElevated, 0.72f)
        } else {
            lerp(canvas, surfaceSubtle, 0.78f)
        }
        val neutralBorder = border.copy(alpha = if (dark) 0.72f else 0.85f)
        return InlineTextTokens(
            link = resolvedLink,
            codeBg = neutralBg,
            codeFg = ink,
            codeBorder = neutralBorder,
        )
    }
    val rawCode = Color(config.inlineCodeColor.toInt())
    val lch = ColorEngine.toOklch(config.inlineCodeColor)
    val lum = ColorEngine.relativeLuminance(rawCode)
    val calibratedFg = if (dark) {
        if (lum >= 0.22) rawCode else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.19), 75.0)
    } else {
        if (lum <= 0.32) rawCode else ColorEngine.tone(lch.h, lch.c, 42.0)
    }
    val tintBg = lerp(textBg, calibratedFg, if (dark) 0.16f else 0.10f)
    val fg = ColorEngine.ensureTextContrast(calibratedFg, tintBg, minRatio = 4.6, preferDarker = !dark)
    val tintBorder = calibratedFg.copy(alpha = if (dark) 0.34f else 0.24f)
    return InlineTextTokens(
        link = resolvedLink,
        codeBg = tintBg,
        codeFg = fg,
        codeBorder = tintBorder,
    )
}

private data class CodeSurfaceTones(
    val ink: Color,
    val muted: Color,
    val accent: Color,
    val success: Color,
    val danger: Color,
    val codex: Color,
)

private fun ensureOnCode(color: Color, code: CodePalette, minRatio: Double = 4.5): Color {
    val preferDarker = !code.dark
    val onBg = ColorEngine.ensureTextContrast(color, code.bg, minRatio = minRatio, preferDarker = preferDarker)
    return ColorEngine.ensureTextContrast(onBg, code.header, minRatio = minRatio, preferDarker = preferDarker)
}

/** 按代码块自身明暗（code.dark）校准前景语义色，避免浅底代码卡叠加暗色荧光绿或暗底代码卡叠加纯黑强调色。 */
private fun resolveCodeSurfaceTones(code: CodePalette, accent: Color, accentIsNeutral: Boolean): CodeSurfaceTones {
    val fixed = if (code.dark) DarkFixed else LightFixed
    val rawDanger = if (code.dark) Color(0xFFF87171) else Color(0xFFC63636)
    val rawAccent = if (accentIsNeutral) {
        code.function
    } else {
        val lch = ColorEngine.toOklch(accent.toArgb().toLong())
        val lum = ColorEngine.relativeLuminance(accent)
        if (code.dark) {
            if (lum >= 0.20) accent else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.20), 74.0)
        } else {
            if (lum <= 0.32) accent else ColorEngine.tone(lch.h, lch.c, 42.0)
        }
    }
    return CodeSurfaceTones(
        ink = ensureOnCode(code.ink, code, minRatio = 4.6),
        muted = ensureOnCode(code.muted, code, minRatio = 4.5),
        accent = ensureOnCode(rawAccent, code, minRatio = 4.5),
        success = ensureOnCode(fixed.success, code, minRatio = 4.5),
        danger = ensureOnCode(rawDanger, code, minRatio = 4.5),
        codex = ensureOnCode(fixed.codex, code, minRatio = 4.5),
    )
}

/** GALIAIS 编辑风：中性纸张/深色基调 + 可选强调色（默认墨色）。 */
fun galiaisColors(config: ThemeConfig, dark: Boolean): GaliaisColors {
    val n = neutrals(config, dark)
    val f = if (dark) DarkFixed else LightFixed
    val code = CodePalettes.resolve(config.codeTheme, false, dark)
    val accent: Color
    val accentContainer: Color
    val onAccentContainer: Color
    if (config.accent == 0L) {
        accent = n.ink; accentContainer = n.subtle; onAccentContainer = n.ink
    } else {
        val lch = ColorEngine.toOklch(config.accent)
        val exact = Color(config.accent.toInt())
        val lum = ColorEngine.relativeLuminance(exact)
        val rawAccent = if (dark) {
            if (lum >= 0.16) exact else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.22), 68.0)
        } else {
            if (lum in 0.03..0.28) exact else ColorEngine.tone(lch.h, lch.c, 45.0)
        }
        val accentBg = if (dark) n.surface else n.canvas
        accent = ColorEngine.ensureTextContrast(rawAccent, accentBg, minRatio = 3.15, preferDarker = !dark)
        val darkContainerTone = when (config.darkTone) {
            "amoled" -> 19.0
            "dim" -> 28.0
            else -> 24.0
        }
        val lightContainerTone = if (config.paper == "sand") 91.0 else 94.0
        accentContainer = if (dark) ColorEngine.tone(lch.h, lch.c * 0.44, darkContainerTone)
        else ColorEngine.tone(lch.h, lch.c * 0.28, lightContainerTone)
        val containerInk = if (dark) ColorEngine.tone(lch.h, lch.c, 89.0) else ColorEngine.tone(lch.h, lch.c, 26.0)
        onAccentContainer = ColorEngine.ensureTextContrast(containerInk, accentContainer, preferDarker = !dark)
    }
    val accentBubble = config.bubbleStyle == "accent"
    val filledBg = lerp(n.surface, n.subtle, if (dark) 0.52f else 0.55f)
    val elevatedBg = if (dark) lerp(n.surface, n.subtle, 0.55f) else n.surface
    val defaultLink = if (config.accent != 0L) accent else f.codex
    val inlineTokens = resolveInlineTextTokens(
        config = config,
        dark = dark,
        canvas = n.canvas,
        surface = n.surface,
        surfaceSubtle = n.subtle,
        surfaceElevated = elevatedBg,
        border = n.border,
        ink = n.ink,
        defaultLink = defaultLink,
    )
    val codeTones = resolveCodeSurfaceTones(code, accent, accentIsNeutral = config.accent == 0L)
    return GaliaisColors(
        dark = dark,
        canvas = n.canvas, surface = n.surface, surfaceSubtle = n.subtle,
        surfaceFilled = filledBg, surfaceElevated = elevatedBg,
        border = n.border, borderStrong = n.borderStrong,
        ink = n.ink, inkMuted = n.inkMuted, inkSubtle = n.inkSubtle, onInk = n.onInk,
        accent = accent, onAccent = readableOn(accent),
        accentContainer = accentContainer, onAccentContainer = onAccentContainer,
        inverseSurface = n.ink, inverseOnSurface = n.onInk,
        userBubble = if (accentBubble) (if (config.accent == 0L) n.ink else accentContainer) else n.subtle,
        onUserBubble = if (accentBubble) (if (config.accent == 0L) n.onInk else onAccentContainer) else n.ink,
        userBubbleBorder = if (accentBubble) Color.Transparent else n.border,
        codex = f.codex, codexTint = f.codexTint, claude = f.claude, claudeTint = f.claudeTint,
        success = f.success, successTint = f.successTint, warning = f.warning, warningTint = f.warningTint,
        danger = if (dark) Color(0xFFF87171) else Color(0xFFC63636),
        dangerTint = if (dark) Color(0xFF31181A) else Color(0xFFFDECEC),
        onDanger = if (dark) Color(0xFF1A0B0B) else Color.White,
        codeBg = code.bg, codeHeader = code.header, codeBorder = code.border, codeInk = codeTones.ink, codeMuted = codeTones.muted,
        diffAddedBg = f.diffAddedBg, diffAddedInk = f.diffAddedInk, diffRemovedBg = f.diffRemovedBg,
        diffRemovedInk = f.diffRemovedInk, diffHunkBg = f.diffHunkBg, diffHunkInk = f.diffHunkInk,
        onSuccess = readableOn(f.success),
        onWarning = readableOn(f.warning),
        onCodex = readableOn(f.codex),
        artifact = if (dark) Color(0xFF818CF8) else Color(0xFF4F46E5),
        artifactTint = if (dark) Color(0xFF1E2242) else Color(0xFFEEF2FF),
        chartSeries = if (dark) DarkChartSeries else LightChartSeries,
        link = inlineTokens.link,
        inlineCodeBg = inlineTokens.codeBg,
        inlineCodeFg = inlineTokens.codeFg,
        inlineCodeBorder = inlineTokens.codeBorder,
        codeAccent = codeTones.accent,
        codeSuccess = codeTones.success,
        codeDanger = codeTones.danger,
        codeCodex = codeTones.codex,
    )
}

/** Material 3：把 ColorScheme 的标准角色映射到语义令牌。 */
fun materialColors(scheme: ColorScheme, config: ThemeConfig, dark: Boolean): GaliaisColors {
    val f = if (dark) DarkFixed else LightFixed
    val code = CodePalettes.resolve(config.codeTheme, true, dark)
    val neutralBubble = config.bubbleStyle == "neutral"
    // Resolve transparency into a solid token quieter than inkMuted while staying readable.
    val inkSubtle = listOf(scheme.surface, scheme.surfaceContainerLow).fold(
        lerp(scheme.surface, scheme.onSurfaceVariant, 0.78f),
    ) { ink, background ->
        ColorEngine.ensureTextContrast(ink, background, 3.2, preferDarker = !dark)
    }
    val elevatedBg = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainerLow
    val inlineTokens = resolveInlineTextTokens(
        config = config,
        dark = dark,
        canvas = scheme.surface,
        surface = scheme.surfaceContainerLow,
        surfaceSubtle = scheme.surfaceContainerHighest,
        surfaceElevated = elevatedBg,
        border = scheme.outlineVariant,
        ink = scheme.onSurface,
        defaultLink = scheme.primary,
    )
    val codeTones = resolveCodeSurfaceTones(code, scheme.primary, accentIsNeutral = false)
    return GaliaisColors(
        dark = dark,
        canvas = scheme.surface,
        surface = scheme.surfaceContainerLow,
        surfaceSubtle = scheme.surfaceContainerHighest,
        surfaceFilled = scheme.surfaceContainer,
        surfaceElevated = elevatedBg,
        border = scheme.outlineVariant,
        borderStrong = scheme.outline,
        ink = scheme.onSurface,
        inkMuted = scheme.onSurfaceVariant,
        inkSubtle = inkSubtle,
        onInk = scheme.surface,
        accent = scheme.primary,
        onAccent = scheme.onPrimary,
        accentContainer = scheme.secondaryContainer,
        onAccentContainer = scheme.onSecondaryContainer,
        inverseSurface = scheme.inverseSurface,
        inverseOnSurface = scheme.inverseOnSurface,
        userBubble = if (neutralBubble) scheme.surfaceContainerHigh else scheme.primaryContainer,
        onUserBubble = if (neutralBubble) scheme.onSurface else scheme.onPrimaryContainer,
        userBubbleBorder = Color.Transparent,
        codex = f.codex, codexTint = f.codexTint, claude = f.claude, claudeTint = f.claudeTint,
        success = f.success, successTint = f.successTint, warning = f.warning, warningTint = f.warningTint,
        danger = scheme.error, dangerTint = scheme.errorContainer, onDanger = scheme.onError,
        codeBg = code.bg, codeHeader = code.header, codeBorder = code.border, codeInk = codeTones.ink, codeMuted = codeTones.muted,
        diffAddedBg = f.diffAddedBg, diffAddedInk = f.diffAddedInk, diffRemovedBg = f.diffRemovedBg,
        diffRemovedInk = f.diffRemovedInk, diffHunkBg = f.diffHunkBg, diffHunkInk = f.diffHunkInk,
        onSuccess = readableOn(f.success),
        onWarning = readableOn(f.warning),
        onCodex = readableOn(f.codex),
        artifact = scheme.tertiary,
        artifactTint = scheme.tertiaryContainer,
        chartSeries = if (dark) DarkChartSeries else LightChartSeries,
        link = inlineTokens.link,
        inlineCodeBg = inlineTokens.codeBg,
        inlineCodeFg = inlineTokens.codeFg,
        inlineCodeBorder = inlineTokens.codeBorder,
        codeAccent = codeTones.accent,
        codeSuccess = codeTones.success,
        codeDanger = codeTones.danger,
        codeCodex = codeTones.codex,
    )
}

/** GALIAIS 风格下也提供完整的 M3 ColorScheme 容器层级，让系统组件与自定义令牌高度统一。 */
private fun schemeFromGaliais(p: GaliaisColors): ColorScheme {
    val base = if (p.dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = p.accent, onPrimary = p.onAccent,
        primaryContainer = p.accentContainer, onPrimaryContainer = p.onAccentContainer,
        secondary = p.accent, onSecondary = p.onAccent, secondaryContainer = p.accentContainer, onSecondaryContainer = p.onAccentContainer,
        tertiary = p.artifact, onTertiary = readableOn(p.artifact), tertiaryContainer = p.artifactTint, onTertiaryContainer = p.artifact,
        background = p.canvas, onBackground = p.ink,
        surface = p.surface, onSurface = p.ink, surfaceVariant = p.surfaceSubtle, onSurfaceVariant = p.inkMuted,
        surfaceTint = Color.Transparent,
        surfaceContainerLowest = p.canvas, surfaceContainerLow = p.surface, surfaceContainer = p.surfaceFilled,
        surfaceContainerHigh = p.surfaceElevated, surfaceContainerHighest = p.surfaceSubtle,
        surfaceBright = p.surfaceElevated, surfaceDim = p.canvas,
        inverseSurface = p.inverseSurface, inverseOnSurface = p.inverseOnSurface, inversePrimary = p.accentContainer,
        outline = p.borderStrong, outlineVariant = p.border,
        error = p.danger, onError = p.onDanger, errorContainer = p.dangerTint, onErrorContainer = p.danger,
    )
}

fun dynamicColorSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Composable
fun GaliaisTheme(
    config: ThemeConfig = ThemeConfig(),
    dark: Boolean,
    reducedMotion: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val (colors, scheme) = remember(config, dark) {
        if (config.isMaterial) {
            val s = if (config.dynamicColor && dynamicColorSupported()) {
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                ColorEngine.scheme(config.seedColor, config.paletteStyle, dark)
            }
            materialColors(s, config, dark) to s
        } else {
            val p = galiaisColors(config, dark)
            p to schemeFromGaliais(p)
        }
    }
    val design = remember(config, dark) { designOf(config, dark) }
    val shapes = remember(design) {
        Shapes(
            extraSmall = design.shape(4.dp), small = design.shape(8.dp), medium = design.shape(12.dp),
            large = design.shape(16.dp), extraLarge = design.shape(28.dp),
        )
    }
    val baseDensity = LocalDensity.current
    val scaledDensity = remember(baseDensity, config.fontScale) { Density(baseDensity.density, baseDensity.fontScale * config.fontScale) }
    val resolvedTypography = when (design.typographyStyle) {
        "serif_editorial" -> SerifEditorialTypography
        "mono_tech" -> MonoTechTypography
        "rounded" -> RoundedTypography
        else -> if (config.isMaterial) MaterialTypography else GaliaisTypography
    }
    val effectiveReducedMotion = reducedMotion ?: rememberSystemReducedMotion()
    CompositionLocalProvider(
        LocalGaliaisColors provides colors,
        LocalDesign provides design,
        LocalDensity provides scaledDensity,
        LocalReducedMotion provides effectiveReducedMotion,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = resolvedTypography,
            shapes = shapes,
            content = content,
        )
    }
}

/** 用户自定义背景图片的沙箱存储与压缩导入（支持 EXIF 旋转校正、大图安全降采样与孤立文件清理）。 */
object ThemeBackdropStore {
    private const val DIR_NAME = "theme_backdrops"
    private const val MAX_EDGE_PX = 1440

    fun backdropDir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun resolveCustomFile(context: Context, name: String): File? {
        val safe = ThemeConfig.sanitizeCustomBackdropName(name)
        if (safe.isEmpty()) return null
        val dir = backdropDir(context)
        val candidate = File(dir, safe)
        return runCatching {
            val baseCanon = dir.canonicalFile.path
            val targetCanon = candidate.canonicalFile.path
            if (targetCanon.startsWith(baseCanon + File.separator)) candidate else null
        }.getOrNull()
    }

    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        keepNames: Set<String> = emptySet(),
    ): String = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val resolver = appCtx.contentResolver

        // Pass 1: 安全探测尺寸，防止 50MP 原图直接解码 OOM
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: error("无法读取所选图片")
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        require(rawW > 0 && rawH > 0) { "所选文件不是有效图片" }

        var sample = 1
        val maxRaw = maxOf(rawW, rawH)
        while (maxRaw / (sample * 2) >= MAX_EDGE_PX) {
            sample *= 2
        }

        // 读取 EXIF 方向（API 28+ 原生支持 InputStream）
        val orientation = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        // Pass 2: 解码并按需旋转 + 等比缩放至 MAX_EDGE_PX 以内
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            ?: error("图片解码失败")
        val processed = try {
            val matrix = Matrix().apply {
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                    ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                    ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
                }
            }
            val rotated = if (!matrix.isIdentity) {
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            } else decoded
            if (rotated !== decoded) decoded.recycle()
            val curMax = maxOf(rotated.width, rotated.height)
            if (curMax > MAX_EDGE_PX) {
                val ratio = MAX_EDGE_PX.toFloat() / curMax.toFloat()
                val tw = (rotated.width * ratio).roundToInt().coerceAtLeast(1)
                val th = (rotated.height * ratio).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(rotated, tw, th, true)
                if (scaled !== rotated) rotated.recycle()
                scaled
            } else rotated
        } catch (e: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            throw e
        }

        val dir = backdropDir(appCtx).apply { mkdirs() }
        val fileName = "custom_${System.currentTimeMillis()}.jpg"
        val tmpFile = File(dir, "$fileName.tmp")
        val targetFile = File(dir, fileName)
        try {
            FileOutputStream(tmpFile).use { out ->
                check(processed.compress(Bitmap.CompressFormat.JPEG, 86, out)) { "保存背景图失败" }
                out.fd.sync()
            }
            check(tmpFile.renameTo(targetFile)) { "写入背景图文件失败" }
        } catch (e: Throwable) {
            tmpFile.delete()
            throw e
        } finally {
            if (!processed.isRecycled) processed.recycle()
        }

        // 清理多余孤立背景图，保留收藏主题引用的文件及最近 8 张
        val protectedSet = keepNames.map(ThemeConfig::sanitizeCustomBackdropName).filter(String::isNotEmpty).toSet() + fileName
        val extras = dir.listFiles()?.filter { it.isFile && it.name.startsWith("custom_") && it.name.endsWith(".jpg") && it.name !in protectedSet }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        extras.drop(8).forEach { old ->
            old.delete()
            ThemeBackdropCache.evictCustom(old.name)
        }
        fileName
    }

    fun deleteCustom(context: Context, name: String) {
        val file = resolveCustomFile(context.applicationContext, name) ?: return
        runCatching { file.delete() }
        ThemeBackdropCache.evictCustom(file.name)
    }
}

private object ThemeBackdropCache {
    private val cache = ConcurrentHashMap<String, ImageBitmap>()

    fun cacheKey(artId: String, customPath: String, thumbnail: Boolean): String = when (artId) {
        ThemeConfig.BACKDROP_CUSTOM -> "custom:${ThemeConfig.sanitizeCustomBackdropName(customPath)}:${if (thumbnail) "thumb" else "full"}"
        else -> "$artId:${if (thumbnail) "thumb" else "full"}"
    }

    fun peek(key: String): ImageBitmap? = cache[key]

    fun evictCustom(name: String) {
        val safe = ThemeConfig.sanitizeCustomBackdropName(name)
        if (safe.isEmpty()) return
        cache.remove("custom:$safe:thumb")
        cache.remove("custom:$safe:full")
    }

    fun decode(context: Context, artId: String, customPath: String, thumbnail: Boolean): ImageBitmap? {
        if (artId.isBlank() || artId == "none" || artId !in ThemeConfig.BACKDROP_ARTS) return null
        val key = cacheKey(artId, customPath, thumbnail)
        cache[key]?.let { return it }
        return runCatching {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (thumbnail) 4 else 1
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = if (artId == ThemeConfig.BACKDROP_CUSTOM) {
                val file = ThemeBackdropStore.resolveCustomFile(context, customPath) ?: return null
                if (!file.isFile) return null
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } else {
                context.assets.open("themes/$artId.jpg").use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            }
            bmp?.asImageBitmap()?.also { img ->
                if (cache.size > 24) cache.clear()
                cache[key] = img
            }
        }.getOrNull()
    }
}

@Composable
internal fun rememberThemeBackdropImage(
    backdropArt: String,
    customBackdropPath: String = "",
    thumbnail: Boolean = false,
): ImageBitmap? {
    val context = LocalContext.current
    val safeCustom = ThemeConfig.sanitizeCustomBackdropName(customBackdropPath)
    val enabled = backdropArt != "none" &&
        backdropArt in ThemeConfig.BACKDROP_ARTS &&
        (backdropArt != ThemeConfig.BACKDROP_CUSTOM || safeCustom.isNotEmpty())
    val cacheKey = if (enabled) ThemeBackdropCache.cacheKey(backdropArt, safeCustom, thumbnail) else ""
    val initial = remember(cacheKey) {
        if (!enabled) null else ThemeBackdropCache.peek(cacheKey)
    }
    val loaded by produceState(initialValue = initial, key1 = cacheKey) {
        if (!enabled) {
            value = null
            return@produceState
        }
        ThemeBackdropCache.peek(cacheKey)?.let {
            value = it
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            ThemeBackdropCache.decode(context.applicationContext, backdropArt, safeCustom, thumbnail)
        }
    }
    return loaded
}

internal fun computeCenterCropBounds(
    srcWidth: Int,
    srcHeight: Int,
    dstWidth: Float,
    dstHeight: Float,
): Pair<IntOffset, IntSize> {
    if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0f || dstHeight <= 0f) {
        return IntOffset.Zero to IntSize(dstWidth.roundToInt().coerceAtLeast(1), dstHeight.roundToInt().coerceAtLeast(1))
    }
    val scale = maxOf(dstWidth / srcWidth.toFloat(), dstHeight / srcHeight.toFloat())
    val scaledW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
    val scaledH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
    val offsetX = ((dstWidth - scaledW) * 0.5f).roundToInt()
    val offsetY = 0 // 保留顶部视觉焦点（极光/水墨/雪岭位于画面上三分之一）
    return IntOffset(offsetX, offsetY) to IntSize(scaledW, scaledH)
}

/**
 * 画布环境背景：始终先铺满不透明 `G.canvas`（防转场闪白），再叠加 Nano Banana 3 / 用户自定义艺术背景画布（如有）与可读性柔光罩层，
 * 最后按 `D.canvasTexture` 叠加微纹理（点阵、纸感、环境光晕）。
 */
fun Modifier.galiaisCanvasBackground(): Modifier = composed {
    val g = G
    val texture = D.canvasTexture
    val backdropArt = D.backdropArt
    val customBackdropPath = D.customBackdropPath
    val backdropOpacity = D.backdropOpacity
    val backdropBmp = rememberThemeBackdropImage(backdropArt, customBackdropPath, thumbnail = false)
    drawWithCache {
        val dotColor = if (g.dark) Color.White.copy(alpha = 0.068f) else g.ink.copy(alpha = 0.072f)
        val dotSizePx = 1.65.dp.toPx()
        val dotCoords: FloatArray? = if (texture == "dot_grid") {
            val canvasW = size.width
            val canvasH = size.height
            val step = 16.dp.toPx()
            val cols = ((canvasW / step).toInt() + 1).coerceAtMost(120)
            val rows = ((canvasH / step).toInt() + 1).coerceAtMost(240)
            val buf = FloatArray(cols * rows * 2)
            var idx = 0
            var y = step * 0.5f
            while (y < canvasH && idx + 1 < buf.size) {
                var x = step * 0.5f
                while (x < canvasW && idx + 1 < buf.size) {
                    buf[idx++] = x
                    buf[idx++] = y
                    x += step
                }
                y += step
            }
            if (idx == buf.size) buf else buf.copyOf(idx)
        } else null
        val dotPaint = if (dotCoords != null) {
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = dotColor.toArgb()
                strokeWidth = dotSizePx
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
        } else null
        val backdropCrop = backdropBmp?.let { bmp ->
            computeCenterCropBounds(bmp.width, bmp.height, size.width, size.height)
        }
        val backdropScrim = if (backdropBmp != null) {
            Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to g.canvas.copy(alpha = 0.14f),
                    0.38f to g.canvas.copy(alpha = 0.42f),
                    0.78f to g.canvas.copy(alpha = 0.64f),
                    1.0f to g.canvas.copy(alpha = 0.72f),
                ),
                startY = 0f,
                endY = size.height.coerceAtLeast(1f),
            )
        } else null
        val meshPrimary = if (texture == "mesh_glow") {
            Brush.radialGradient(
                colors = listOf(
                    g.accent.copy(alpha = if (g.dark) 0.145f else 0.095f),
                    g.accent.copy(alpha = if (g.dark) 0.038f else 0.024f),
                    Color.Transparent,
                ),
                center = Offset(size.width * 0.42f, -size.height * 0.05f),
                radius = size.width.coerceAtLeast(1f) * 0.88f,
            )
        } else null
        val meshSecondary = if (texture == "mesh_glow") {
            Brush.radialGradient(
                colors = listOf(
                    g.artifact.copy(alpha = if (g.dark) 0.085f else 0.05f),
                    Color.Transparent,
                ),
                center = Offset(size.width * 0.92f, size.height * 0.12f),
                radius = size.width.coerceAtLeast(1f) * 0.62f,
            )
        } else null
        val paperBrush = if (texture == "paper_grain") {
            Brush.linearGradient(
                colors = listOf(
                    g.accent.copy(alpha = if (g.dark) 0.055f else 0.042f),
                    Color.Transparent,
                    g.ink.copy(alpha = if (g.dark) 0.025f else 0.022f),
                ),
                start = Offset(0f, 0f),
                end = Offset(size.width, size.height),
            )
        } else null
        onDrawBehind {
            drawRect(g.canvas)
            if (backdropBmp != null && backdropCrop != null) {
                drawImage(
                    image = backdropBmp,
                    dstOffset = backdropCrop.first,
                    dstSize = backdropCrop.second,
                    alpha = backdropOpacity.coerceIn(0.08f, 0.75f),
                )
                if (backdropScrim != null) drawRect(brush = backdropScrim)
            }
            if (dotCoords != null && dotPaint != null && dotCoords.isNotEmpty()) {
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawPoints(dotCoords, dotPaint)
                }
            } else if (meshPrimary != null) {
                drawRect(brush = meshPrimary)
                if (meshSecondary != null) drawRect(brush = meshSecondary)
            } else if (paperBrush != null) {
                drawRect(brush = paperBrush)
            }
        }
    }
}
