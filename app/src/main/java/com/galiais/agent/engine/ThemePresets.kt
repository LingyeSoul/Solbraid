package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import kotlin.math.abs
import kotlin.random.Random

/** 一套可直接套用的大师主题预设（包含全部 7 维外观组合与预览色）。 */
@Immutable
data class ThemePresetSpec(
    val id: String,
    val category: String,
    val name: String,
    val subtitle: String,
    val previewCanvas: Long,
    val previewSurface: Long,
    val previewAccent: Long,
    val config: ThemeConfig,
)

object ThemePresetCatalog {
    val CATEGORIES = listOf("全部", "艺术典藏", "微光极客", "工业硬件", "液态现代", "纸感书房", "开发者经典")

    val PRESETS: List<ThemePresetSpec> = listOf(
        // ── 艺术典藏 · Nano Banana 3 (4) ──
        ThemePresetSpec(
            "solbraid_aurora", "艺术典藏", "织光极夜 · Aurora", "织光极光 · 磨砂微光",
            0xFF0A0D18, 0xFF14161D, 0xFF6E7BF2,
            ThemeConfig(
                mode = "dark", accent = 0xFF6E7BF2, paper = "cool", darkTone = "obsidian",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "top_glow", listLayout = "cards", typographyStyle = "editorial",
                corner = 1.05f, density = "standard", codeTheme = "github-dark",
                backdropArt = "solbraid_aurora", backdropOpacity = 0.34f,
            ),
        ),
        ThemePresetSpec(
            "kyoto_washi", "艺术典藏", "京都和纸 · Washi", "和纸水墨 · 陶土书房",
            0xFFFAF7F1, 0xFFF2EBDF, 0xFFC6613F,
            ThemeConfig(
                mode = "light", accent = 0xFFC6613F, paper = "parchment", darkTone = "charcoal",
                navBarStyle = "editorial_bar", cardStyle = "outlined", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "badge_ring", listLayout = "tree_guide", typographyStyle = "serif_editorial",
                corner = 0.95f, density = "standard", codeTheme = "auto",
                backdropArt = "kyoto_washi", backdropOpacity = 0.32f,
            ),
        ),
        ThemePresetSpec(
            "cyber_atelier", "艺术典藏", "赛博工坊 · Atelier", "烟熏玻璃 · 琥珀轮廓",
            0xFF101216, 0xFF1C1F26, 0xFFF59E0B,
            ThemeConfig(
                mode = "dark", accent = 0xFFF59E0B, paper = "sand", darkTone = "graphite",
                navBarStyle = "hardware_slots", cardStyle = "glass_hairline", canvasTexture = "dot_grid",
                buttonStyle = "chamfer_tactile", approvalStyle = "top_glow", listLayout = "cards", typographyStyle = "mono_tech",
                corner = 0.55f, density = "compact", codeTheme = "one-dark",
                backdropArt = "cyber_atelier", backdropOpacity = 0.32f,
            ),
        ),
        ThemePresetSpec(
            "alpine_mist", "艺术典藏", "雪岭晨雾 · Alpine", "冰川晨雾 · 轻盈玻璃",
            0xFFEFF5FB, 0xFFFFFFFF, 0xFF0284C7,
            ThemeConfig(
                mode = "light", accent = 0xFF0284C7, paper = "cool", darkTone = "midnight",
                navBarStyle = "split_fab", cardStyle = "elevated", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "soft_halo", listLayout = "grouped", typographyStyle = "rounded",
                corner = 1.25f, density = "standard", codeTheme = "github-light",
                backdropArt = "alpine_mist", backdropOpacity = 0.34f,
            ),
        ),
        // ── 微光极客 (5) ──
        ThemePresetSpec(
            "chatgpt_graphite", "微光极客", "中性石墨 · 极简", "纯中灰 · 磨砂胶囊",
            0xFF212121, 0xFF303030, 0xFF3A83F7,
            ThemeConfig(
                mode = "system", accent = 0L, paper = "neutral", darkTone = "graphite",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "badge_ring", listLayout = "cards", typographyStyle = "editorial",
                corner = 1.05f, density = "standard", codeTheme = "auto",
            ),
        ),
        ThemePresetSpec(
            "linear_dark", "微光极客", "Linear 暗夜微光", "悬浮胶囊 · 微光边",
            0xFF0B0C10, 0xFF14161D, 0xFF6E7BF2,
            ThemeConfig(
                mode = "dark", accent = 0xFF6E7BF2, paper = "neutral", darkTone = "obsidian",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "mesh_glow",
                buttonStyle = "pill", approvalStyle = "top_glow", listLayout = "cards", typographyStyle = "editorial",
                corner = 1f, density = "standard", codeTheme = "github-dark",
            ),
        ),
        ThemePresetSpec(
            "raycast_ember", "微光极客", "Raycast 熔岩微光", "绯红极光 · 紧凑",
            0xFF0B0C10, 0xFF14161D, 0xFFF43F5E,
            ThemeConfig(
                mode = "dark", accent = 0xFFF43F5E, paper = "neutral", darkTone = "obsidian",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "mesh_glow",
                buttonStyle = "squircle", approvalStyle = "top_glow", listLayout = "cards", typographyStyle = "editorial",
                corner = 0.9f, density = "compact", codeTheme = "one-dark",
            ),
        ),
        ThemePresetSpec(
            "vercel_mono", "微光极客", "Vercel 极简黑白", "AMOLED · 极细框",
            0xFF000000, 0xFF0B0B0D, 0xFFE4E4E7,
            ThemeConfig(
                mode = "dark", accent = 0L, paper = "neutral", darkTone = "amoled",
                navBarStyle = "floating_glass", cardStyle = "outlined", canvasTexture = "clean",
                buttonStyle = "squircle", approvalStyle = "badge_ring", listLayout = "tree_guide", typographyStyle = "mono_tech",
                corner = 0.7f, density = "compact", codeTheme = "github-dark", codeLineNumbers = true,
            ),
        ),
        ThemePresetSpec(
            "geist_light", "微光极客", "Geist 霜白精密", "极简白 · 靛蓝",
            0xFFF7F8FA, 0xFFFFFFFF, 0xFF4F46E5,
            ThemeConfig(
                mode = "light", accent = 0xFF4F46E5, paper = "neutral", darkTone = "obsidian",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "clean",
                buttonStyle = "squircle", approvalStyle = "badge_ring", listLayout = "cards", typographyStyle = "editorial",
                corner = 0.9f, density = "standard", codeTheme = "github-light",
            ),
        ),
        ThemePresetSpec(
            "cyber_cyan", "微光极客", "赛博青光 HUD", "深海点阵 · 等宽",
            0xFF0B1120, 0xFF131C31, 0xFF06B6D4,
            ThemeConfig(
                mode = "dark", accent = 0xFF06B6D4, paper = "cool", darkTone = "midnight",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "dot_grid",
                buttonStyle = "squircle", approvalStyle = "top_glow", listLayout = "tree_guide", typographyStyle = "mono_tech",
                corner = 0.8f, density = "compact", codeTheme = "nord", codeLineNumbers = true,
            ),
        ),
        // ── 工业硬件 (4) ──
        ThemePresetSpec(
            "te_orange", "工业硬件", "TE 工程橙黑", "机械灯珠 · 硬影",
            0xFF000000, 0xFF0B0B0D, 0xFFFF4F1F,
            ThemeConfig(
                mode = "dark", accent = 0xFFFF4F1F, paper = "sand", darkTone = "amoled",
                navBarStyle = "hardware_slots", cardStyle = "hardware_tactile", canvasTexture = "dot_grid",
                buttonStyle = "chamfer_tactile", approvalStyle = "hazard_header", listLayout = "cards", typographyStyle = "mono_tech",
                corner = 0.4f, density = "compact", codeTheme = "one-dark", codeLineNumbers = true,
            ),
        ),
        ThemePresetSpec(
            "nothing_sand", "工业硬件", "Nothing 沙灰硬件", "灰沙点阵 · 切角",
            0xFFEAE8E0, 0xFFF7F6F0, 0xFFE54014,
            ThemeConfig(
                mode = "light", accent = 0xFFE54014, paper = "sand", darkTone = "dim",
                navBarStyle = "hardware_slots", cardStyle = "hardware_tactile", canvasTexture = "dot_grid",
                buttonStyle = "chamfer_tactile", approvalStyle = "hazard_header", listLayout = "cards", typographyStyle = "mono_tech",
                corner = 0.4f, density = "standard", codeTheme = "solarized-light",
            ),
        ),
        ThemePresetSpec(
            "crt_phosphor", "工业硬件", "CRT 荧光绿终端", "墨绿松 · 纵线树",
            0xFF0B120F, 0xFF121C18, 0xFF22C55E,
            ThemeConfig(
                mode = "dark", accent = 0xFF22C55E, paper = "mint", darkTone = "forest",
                navBarStyle = "hardware_slots", cardStyle = "hardware_tactile", canvasTexture = "dot_grid",
                buttonStyle = "chamfer_tactile", approvalStyle = "hazard_header", listLayout = "tree_guide", typographyStyle = "mono_tech",
                corner = 0.35f, density = "compact", codeTheme = "github-dark", codeLineNumbers = true,
            ),
        ),
        ThemePresetSpec(
            "amber_deck", "工业硬件", "琥珀掌机 Deck", "暖咖炭 · 琥珀金",
            0xFF141210, 0xFF1E1B18, 0xFFF59E0B,
            ThemeConfig(
                mode = "dark", accent = 0xFFF59E0B, paper = "sand", darkTone = "espresso",
                navBarStyle = "hardware_slots", cardStyle = "hardware_tactile", canvasTexture = "dot_grid",
                buttonStyle = "chamfer_tactile", approvalStyle = "hazard_header", listLayout = "cards", typographyStyle = "mono_tech",
                corner = 0.45f, density = "compact", codeTheme = "one-dark",
            ),
        ),
        // ── 液态现代 (5) ──
        ThemePresetSpec(
            "arc_spatial", "液态现代", "Arc 液态星海", "分体圆钮 · 柔影",
            0xFF0B1120, 0xFF131C31, 0xFF38BDF8,
            ThemeConfig(
                mode = "dark", accent = 0xFF38BDF8, paper = "cool", darkTone = "midnight",
                navBarStyle = "split_fab", cardStyle = "elevated", canvasTexture = "mesh_glow",
                buttonStyle = "pill", approvalStyle = "soft_halo", listLayout = "cards", typographyStyle = "rounded",
                corner = 1.3f, density = "relaxed", codeTheme = "nord",
            ),
        ),
        ThemePresetSpec(
            "ios_cloud", "液态现代", "云雾清透蓝", "冷雾蓝 · 拼接卡",
            0xFFF2F6FC, 0xFFFFFFFF, 0xFF0284C7,
            ThemeConfig(
                mode = "light", accent = 0xFF0284C7, paper = "cool", darkTone = "midnight",
                navBarStyle = "split_fab", cardStyle = "elevated", canvasTexture = "paper_grain",
                buttonStyle = "pill", approvalStyle = "soft_halo", listLayout = "grouped", typographyStyle = "rounded",
                corner = 1.3f, density = "standard", codeTheme = "github-light",
            ),
        ),
        ThemePresetSpec(
            "m3_exp_dark", "液态现代", "M3 Expressive 暗紫", "M3 · 拼接分组",
            0xFF1B1C20, 0xFF24252A, 0xFFA78BFA,
            ThemeConfig(
                style = ThemeConfig.STYLE_MATERIAL, mode = "dark", dynamicColor = false, seedColor = 0xFF6750A4, paletteStyle = "expressive",
                accent = 0xFFA78BFA, paper = "lavender", darkTone = "dim",
                navBarStyle = "m3_expressive", cardStyle = "grouped_expressive", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "tonal_banner", listLayout = "grouped", typographyStyle = "rounded",
                corner = 1.25f, density = "standard", codeTheme = "dracula",
            ),
        ),
        ThemePresetSpec(
            "m3_exp_light", "液态现代", "Material You 动态", "M3 · 壁纸动态取色",
            0xFFFEF7FF, 0xFFF4EEF8, 0xFF6750A4,
            ThemeConfig(
                style = ThemeConfig.STYLE_MATERIAL, mode = "system", dynamicColor = true, seedColor = 0xFF6750A4, paletteStyle = "tonal",
                accent = 0xFF6750A4, paper = "lavender", darkTone = "dim",
                navBarStyle = "m3_expressive", cardStyle = "grouped_expressive", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "tonal_banner", listLayout = "grouped", typographyStyle = "rounded",
                corner = 1.25f, density = "standard", codeTheme = "auto",
            ),
        ),
        ThemePresetSpec(
            "mint_breeze", "液态现代", "薄荷浮光氧", "薄荷霜 · 轻盈钮",
            0xFFF2F8F5, 0xFFFFFFFF, 0xFF059669,
            ThemeConfig(
                mode = "light", accent = 0xFF059669, paper = "mint", darkTone = "forest",
                navBarStyle = "split_fab", cardStyle = "elevated", canvasTexture = "mesh_glow",
                buttonStyle = "tonal_soft", approvalStyle = "soft_halo", listLayout = "cards", typographyStyle = "rounded",
                corner = 1.2f, density = "relaxed", codeTheme = "github-light",
            ),
        ),
        // ── 纸感书房 (4) ──
        ThemePresetSpec(
            "claude_paper", "纸感书房", "Claude 暖纸陶土", "羊皮纸 · 陶土红",
            0xFFFAF9F5, 0xFFF2EBDF, 0xFFC6613F,
            ThemeConfig(
                mode = "system", accent = 0xFFC6613F, paper = "parchment", darkTone = "charcoal",
                navBarStyle = "editorial_bar", cardStyle = "outlined", canvasTexture = "paper_grain",
                buttonStyle = "pill", approvalStyle = "badge_ring", listLayout = "tree_guide", typographyStyle = "editorial",
                corner = 1f, density = "standard", codeTheme = "auto",
            ),
        ),
        ThemePresetSpec(
            "claude_night", "纸感书房", "炭黑陶土书房", "暖炭黑 · 柔陶土",
            0xFF1B1A19, 0xFF242321, 0xFFD9855C,
            ThemeConfig(
                mode = "dark", accent = 0xFFC6613F, paper = "parchment", darkTone = "charcoal",
                navBarStyle = "editorial_bar", cardStyle = "outlined", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "accent_rail", listLayout = "tree_guide", typographyStyle = "editorial",
                corner = 1f, density = "standard", codeTheme = "one-dark",
            ),
        ),
        ThemePresetSpec(
            "emerald_craft", "纸感书房", "祖母绿工坊", "暖纸 · 翡翠绿",
            0xFFF8F6F1, 0xFFFFFFFF, 0xFF0F8A68,
            ThemeConfig(
                mode = "system", accent = 0xFF0F8A68, paper = "warm", darkTone = "obsidian",
                navBarStyle = "editorial_bar", cardStyle = "outlined", canvasTexture = "clean",
                buttonStyle = "squircle", approvalStyle = "badge_ring", listLayout = "tree_guide", typographyStyle = "editorial",
                corner = 0.9f, density = "standard", codeTheme = "auto",
            ),
        ),
        ThemePresetSpec(
            "ink_paper", "纸感书房", "纯墨宣纸极简", "暖宣纸 · 纯墨",
            0xFFF8F6F1, 0xFFFFFFFF, 0xFF181715,
            ThemeConfig(
                mode = "system", accent = 0L, paper = "warm", darkTone = "obsidian",
                navBarStyle = "editorial_bar", cardStyle = "outlined", canvasTexture = "paper_grain",
                buttonStyle = "pill", approvalStyle = "badge_ring", listLayout = "tree_guide", typographyStyle = "editorial",
                corner = 0.9f, density = "relaxed", codeTheme = "auto",
            ),
        ),
        // ── 开发者经典 (6) ──
        ThemePresetSpec(
            "tokyo_night", "开发者经典", "Tokyo Night", "深海蓝 · 霓虹蓝",
            0xFF0B1120, 0xFF131C31, 0xFF7AA2F7,
            ThemeConfig(
                mode = "dark", accent = 0xFF7AA2F7, paper = "cool", darkTone = "midnight",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "mesh_glow",
                buttonStyle = "squircle", approvalStyle = "top_glow", listLayout = "tree_guide", typographyStyle = "mono_tech",
                corner = 0.9f, density = "compact", codeTheme = "nord", codeLineNumbers = true,
            ),
        ),
        ThemePresetSpec(
            "catppuccin", "开发者经典", "Catppuccin 摩卡", "柔炭灰 · 淡紫",
            0xFF1B1C20, 0xFF24252A, 0xFFCBA6F7,
            ThemeConfig(
                mode = "dark", accent = 0xFFCBA6F7, paper = "lavender", darkTone = "dim",
                navBarStyle = "split_fab", cardStyle = "filled", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "tonal_banner", listLayout = "grouped", typographyStyle = "rounded",
                corner = 1.15f, density = "standard", codeTheme = "dracula",
            ),
        ),
        ThemePresetSpec(
            "nord_frost", "开发者经典", "Nord 北欧冰原", "极夜蓝 · 冰青",
            0xFF0B1120, 0xFF131C31, 0xFF88C0D0,
            ThemeConfig(
                mode = "dark", accent = 0xFF88C0D0, paper = "cool", darkTone = "midnight",
                navBarStyle = "editorial_bar", cardStyle = "outlined", canvasTexture = "clean",
                buttonStyle = "squircle", approvalStyle = "badge_ring", listLayout = "tree_guide", typographyStyle = "editorial",
                corner = 0.8f, density = "standard", codeTheme = "nord",
            ),
        ),
        ThemePresetSpec(
            "dracula_glow", "开发者经典", "Dracula 霓虹紫", "柔炭 · 玫瑰粉",
            0xFF1B1C20, 0xFF24252A, 0xFFEC4899,
            ThemeConfig(
                mode = "dark", accent = 0xFFEC4899, paper = "lavender", darkTone = "dim",
                navBarStyle = "floating_glass", cardStyle = "glass_hairline", canvasTexture = "mesh_glow",
                buttonStyle = "pill", approvalStyle = "soft_halo", listLayout = "cards", typographyStyle = "editorial",
                corner = 1f, density = "standard", codeTheme = "dracula",
            ),
        ),
        ThemePresetSpec(
            "gruvbox_warm", "开发者经典", "Gruvbox 复古暖", "暖咖 · 琥珀点阵",
            0xFF141210, 0xFF1E1B18, 0xFFF59E0B,
            ThemeConfig(
                mode = "dark", accent = 0xFFF59E0B, paper = "sand", darkTone = "espresso",
                navBarStyle = "editorial_bar", cardStyle = "filled", canvasTexture = "dot_grid",
                buttonStyle = "chamfer_tactile", approvalStyle = "hazard_header", listLayout = "tree_guide", typographyStyle = "mono_tech",
                corner = 0.6f, density = "compact", codeTheme = "one-dark",
            ),
        ),
        ThemePresetSpec(
            "amoled_jade", "开发者经典", "AMOLED 翡翠极夜", "纯黑省电 · 拼接",
            0xFF000000, 0xFF0B0B0D, 0xFF10B981,
            ThemeConfig(
                mode = "dark", accent = 0xFF10B981, paper = "mint", darkTone = "amoled",
                navBarStyle = "m3_expressive", cardStyle = "grouped_expressive", canvasTexture = "clean",
                buttonStyle = "pill", approvalStyle = "accent_rail", listLayout = "grouped", typographyStyle = "editorial",
                corner = 1.1f, density = "compact", codeTheme = "github-dark", codeLineNumbers = true,
            ),
        ),
    )

    val ACCENT_SWATCHES: List<Pair<Long, String>> = listOf(
        0xFF6E7BF2L to "靛蓝",
        0xFFFF4F1FL to "炽橙",
        0xFF0EA5E9L to "天青",
        0xFFC96442L to "暖陶",
        0xFF0F8A68L to "祖母绿",
        0xFF8B5CF6L to "紫罗兰",
        0xFFF43F5EL to "绯红",
        0xFFF59E0BL to "琥珀",
        0xFF06B6D4L to "赛博青",
        0xFF22C55EL to "荧光绿",
        0xFFEC4899L to "霓虹粉",
        0L to "极简墨",
    )

    /** 判断当前主题是否精确命中某套内置预设（忽略用户自行微调的字号）。 */
    fun matchPreset(c: ThemeConfig): ThemePresetSpec? = PRESETS.firstOrNull { p ->
        val x = p.config
        c.style == x.style &&
            c.accent == x.accent &&
            c.paper == x.paper &&
            c.darkTone == x.darkTone &&
            c.navBarStyle == x.navBarStyle &&
            c.cardStyle == x.cardStyle &&
            c.canvasTexture == x.canvasTexture &&
            c.backdropArt == x.backdropArt &&
            c.buttonStyle == x.buttonStyle &&
            c.approvalStyle == x.approvalStyle &&
            c.listLayout == x.listLayout &&
            c.typographyStyle == x.typographyStyle &&
            abs(c.corner - x.corner) < 0.06f &&
            (!c.isMaterial || (c.dynamicColor == x.dynamicColor && c.seedColor == x.seedColor))
    }

    /** 按视觉原型随机生成和谐的 7 维混搭配置（保持几何、材质与排印风格一致，保留当前明暗模式与字号）。 */
    fun randomHarmoniousMix(base: ThemeConfig): ThemeConfig {
        val archetypes = listOf(
            // 微光极客
            {
                base.copy(
                    style = ThemeConfig.STYLE_GALIAIS,
                    accent = listOf(0xFF6E7BF2L, 0xFFF43F5EL, 0xFF06B6D4L, 0xFF8B5CF6L, 0xFF0EA5E9L, 0L).random(),
                    paper = listOf("neutral", "cool").random(),
                    darkTone = listOf("obsidian", "midnight", "amoled").random(),
                    navBarStyle = listOf("floating_glass", "split_fab").random(),
                    cardStyle = listOf("glass_hairline", "outlined").random(),
                    canvasTexture = listOf("mesh_glow", "clean", "dot_grid").random(),
                    buttonStyle = listOf("pill", "squircle").random(),
                    approvalStyle = listOf("top_glow", "badge_ring").random(),
                    listLayout = listOf("cards", "tree_guide").random(),
                    typographyStyle = listOf("editorial", "mono_tech").random(),
                    corner = listOf(0.75f, 1.0f).random(),
                    density = listOf("compact", "standard").random(),
                    codeTheme = "auto",
                    backdropArt = "none",
                )
            },
            // 工业硬件
            {
                base.copy(
                    style = ThemeConfig.STYLE_GALIAIS,
                    accent = listOf(0xFFFF4F1FL, 0xFFF59E0BL, 0xFF22C55EL, 0xFF06B6D4L, 0L).random(),
                    paper = listOf("sand", "neutral").random(),
                    darkTone = listOf("amoled", "espresso", "forest", "obsidian").random(),
                    navBarStyle = "hardware_slots",
                    cardStyle = "hardware_tactile",
                    canvasTexture = listOf("dot_grid", "clean").random(),
                    buttonStyle = "chamfer_tactile",
                    approvalStyle = listOf("hazard_header", "accent_rail").random(),
                    listLayout = listOf("cards", "tree_guide").random(),
                    typographyStyle = "mono_tech",
                    corner = 0.4f,
                    density = listOf("compact", "standard").random(),
                    codeTheme = "auto",
                    backdropArt = "none",
                )
            },
            // 液态现代
            {
                base.copy(
                    style = ThemeConfig.STYLE_GALIAIS,
                    accent = listOf(0xFF0EA5E9L, 0xFF0F8A68L, 0xFF8B5CF6L, 0xFFEC4899L, 0xFF6E7BF2L).random(),
                    paper = listOf("cool", "mint", "lavender").random(),
                    darkTone = listOf("midnight", "dim", "forest").random(),
                    navBarStyle = listOf("split_fab", "floating_glass", "m3_expressive").random(),
                    cardStyle = listOf("elevated", "filled", "grouped_expressive").random(),
                    canvasTexture = listOf("mesh_glow", "paper_grain", "clean").random(),
                    buttonStyle = listOf("pill", "tonal_soft").random(),
                    approvalStyle = listOf("soft_halo", "tonal_banner").random(),
                    listLayout = listOf("cards", "grouped").random(),
                    typographyStyle = "rounded",
                    corner = listOf(1.0f, 1.3f).random(),
                    density = listOf("standard", "relaxed").random(),
                    codeTheme = "auto",
                    backdropArt = "none",
                )
            },
            // 纸感书房
            {
                base.copy(
                    style = ThemeConfig.STYLE_GALIAIS,
                    accent = listOf(0xFFC96442L, 0xFF0F8A68L, 0xFFF59E0BL, 0L).random(),
                    paper = listOf("warm", "sand", "mint").random(),
                    darkTone = listOf("espresso", "obsidian", "dim").random(),
                    navBarStyle = "editorial_bar",
                    cardStyle = listOf("outlined", "filled").random(),
                    canvasTexture = listOf("paper_grain", "clean").random(),
                    buttonStyle = listOf("pill", "squircle").random(),
                    approvalStyle = listOf("badge_ring", "accent_rail").random(),
                    listLayout = listOf("tree_guide", "cards").random(),
                    typographyStyle = "editorial",
                    corner = listOf(0.75f, 1.0f).random(),
                    density = listOf("standard", "relaxed").random(),
                    codeTheme = "auto",
                    backdropArt = "none",
                )
            },
        )
        repeat(6) {
            val candidate = archetypes[Random.nextInt(archetypes.size)]().sanitized()
            if (candidate != base) return candidate
        }
        return archetypes[Random.nextInt(archetypes.size)]().sanitized()
    }
}
