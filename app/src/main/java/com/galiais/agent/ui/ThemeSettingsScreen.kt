package com.galiais.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolSingleLineText
import com.galiais.agent.ui.ds.solVerticalScrollFade
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val seedPresets = listOf(
    0xFF6750A4 to "基准紫", 0xFF0B57D0 to "谷歌蓝", 0xFF006A6A to "青碧", 0xFF386A20 to "森绿",
    0xFF7C5800 to "金穗", 0xFFB3261E to "赤红", 0xFF984061 to "玫瑰", 0xFF4355B9 to "靛青",
    0xFF8B5000 to "琥珀", 0xFF00677F to "深海", 0xFF625B71 to "雾紫", 0xFF5D5F5F to "石墨",
)

private val navBarOptions = listOf(
    "floating_glass" to "悬浮磨砂胶囊",
    "split_fab" to "分体胶囊+圆钮",
    "hardware_slots" to "机械分槽灯珠",
    "editorial_bar" to "纸感贴底",
    "m3_expressive" to "M3 Expressive",
)

private val cardOptions = listOf(
    "glass_hairline" to "纯净细边",
    "hardware_tactile" to "硬朗线框",
    "elevated" to "高对比表面",
    "grouped_expressive" to "M3 拼接分组",
    "outlined" to "极细描边",
    "filled" to "柔和填充",
)

private val textureOptions = listOf(
    "clean" to "纯净画布",
    "dot_grid" to "工程点阵",
    "paper_grain" to "柔光微渐变",
    "mesh_glow" to "顶部环境光晕",
)

private val backdropArtOptions = listOf(
    "none" to "无背景图",
    "solbraid_aurora" to "织光极夜",
    "kyoto_washi" to "京都和纸",
    "cyber_atelier" to "赛博工坊",
    "alpine_mist" to "雪岭晨雾",
    ThemeConfig.BACKDROP_CUSTOM to "自定义图片",
)

private val buttonOptions = listOf(
    "pill" to "全圆胶囊",
    "squircle" to "超椭圆",
    "chamfer_tactile" to "机械切角",
    "tonal_soft" to "轻盈色块",
)

private val approvalOptions = listOf(
    "top_glow" to "顶部细线",
    "badge_ring" to "图标徽章细框",
    "accent_rail" to "左侧强调条",
    "soft_halo" to "柔和着色卡片",
    "hazard_header" to "分舱警戒顶栏",
    "tonal_banner" to "M3 柔和容器",
)

private val listLayoutOptions = listOf(
    "cards" to "独立留白卡",
    "tree_guide" to "IDE 纵线树",
    "grouped" to "首尾圆角拼接",
)

private val typoOptions = listOf(
    "editorial" to "编辑精装",
    "serif_editorial" to "出版衬线",
    "mono_tech" to "极客等宽",
    "rounded" to "现代圆润",
)

private val inlineCodeStyleOptions = listOf(
    "tinted_pill" to "柔和胶囊",
    "soft_shadow" to "微浮雕",
    "outlined" to "轻描边",
    "plain_text" to "纯文字",
)

private val linkStyleOptions = listOf(
    "underline" to "下划线",
    "none" to "无下划线",
    "pill" to "淡底胶囊",
)

private val inlineCodeColorSwatches = listOf(
    0L to "自动",
    0xFFC96442L to "暖陶",
    0xFF4F46E5L to "靛蓝",
    0xFF0F8A68L to "碧青",
    0xFF0284C7L to "天青",
    0xFF7C3AEDL to "紫罗兰",
    0xFFBE185DL to "玫红",
    0xFFB45309L to "琥珀",
    0xFF475569L to "青灰",
)

private val linkColorSwatches = listOf(
    0L to "自动",
    0xFF2563EBL to "钴蓝",
    0xFF0F8A68L to "碧青",
    0xFF4F46E5L to "靛青",
    0xFF0284C7L to "天青",
    0xFFC96442L to "暖陶",
    0xFF7C3AEDL to "紫罗兰",
    0xFFDB2777L to "玫瑰",
    0xFFD97706L to "琥珀",
)

@Composable
fun ThemeSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    val t = settings.theme
    val customThemes = settings.customThemes
    val set: ((ThemeConfig) -> ThemeConfig) -> Unit = { app.settings.updateTheme(it) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importingBackdrop by remember { mutableStateOf(false) }
    val customBackdropThumb = rememberThemeBackdropImage(
        backdropArt = if (t.customBackdropPath.isNotBlank()) ThemeConfig.BACKDROP_CUSTOM else "none",
        customBackdropPath = t.customBackdropPath,
        thumbnail = true,
    )
    val backdropPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            importingBackdrop = true
            try {
                val keepNames = customThemes.mapNotNull { it.config.customBackdropPath.takeIf(String::isNotBlank) }.toSet()
                val savedName = ThemeBackdropStore.importFromUri(context, uri, keepNames = keepNames)
                set { cur ->
                    cur.copy(
                        backdropArt = ThemeConfig.BACKDROP_CUSTOM,
                        customBackdropPath = savedName,
                        backdropOpacity = cur.backdropOpacity.coerceAtLeast(0.32f),
                    )
                }
                app.conversations.notify("已应用自定义背景图片")
            } catch (e: Exception) {
                app.conversations.notify("导入背景图片失败：${e.message ?: "无法读取图片"}")
            } finally {
                importingBackdrop = false
            }
        }
    }
    fun launchBackdropPicker() {
        backdropPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    fun removeCustomBackdrop() {
        val oldPath = t.customBackdropPath
        val stillUsedBySaved = customThemes.any { it.config.customBackdropPath == oldPath }
        set { cur ->
            cur.copy(
                backdropArt = if (cur.backdropArt == ThemeConfig.BACKDROP_CUSTOM) "none" else cur.backdropArt,
                customBackdropPath = "",
            )
        }
        if (oldPath.isNotBlank() && !stillUsedBySaved) {
            ThemeBackdropStore.deleteCustom(context, oldPath)
        }
        app.conversations.notify("已移除自定义背景图片")
    }
    var hexTarget by remember { mutableStateOf<String?>(null) }
    var savingCustom by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var selectedCategory by rememberSaveable { mutableStateOf("全部") }
    var activeTab by rememberSaveable { mutableStateOf("presets") }
    var showPreview by rememberSaveable { mutableStateOf(true) }

    val matchedPreset = remember(t) { ThemePresetCatalog.matchPreset(t) }
    val categories = remember(customThemes.size) {
        if (customThemes.isNotEmpty()) ThemePresetCatalog.CATEGORIES + "我的收藏" else ThemePresetCatalog.CATEGORIES
    }
    if (selectedCategory !in categories) selectedCategory = "全部"
    val filteredPresets = remember(selectedCategory) {
        if (selectedCategory == "我的收藏") emptyList()
        else ThemePresetCatalog.PRESETS.filter { selectedCategory == "全部" || it.category == selectedCategory }
    }

    SubPageScaffold(
        title = "主题与外观",
        onBack = onBack,
        snackbar = snackbar,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            CompactActionButton(
                text = "混搭",
                icon = GaliaisIcons.Sparkles,
                ghost = true,
                onClick = { set { ThemePresetCatalog.randomHarmoniousMix(it) } },
            )
            CompactActionButton(
                text = "重置",
                ghost = true,
                onClick = { confirmReset = true },
            )
        },
    ) {
        val nextMode = when (t.mode) {
            "light" -> "dark"
            "dark" -> "system"
            else -> if (G.dark) "light" else "dark"
        }
        val modePillLabel = when (t.mode) {
            "light" -> "浅色"
            "dark" -> "深色"
            else -> if (G.dark) "自动·深" else "自动·浅"
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(G.canvas).border(0.6.dp, G.borderStrong, CircleShape))
                    Box(Modifier.size(8.dp).clip(CircleShape).background(G.surface).border(0.6.dp, G.borderStrong, CircleShape))
                    Box(Modifier.size(8.dp).clip(CircleShape).background(G.accent))
                }
                SolSingleLineText(
                    text = matchedPreset?.name ?: "自定义混搭",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                    modifier = Modifier.weight(1f),
                )
            }
            SolActionStrip(spacing = 6.dp) {
                CompactActionButton(text = modePillLabel, onClick = { set { it.copy(mode = nextMode) } })
                CompactActionButton(text = if (showPreview) "收起预览" else "预览主题", onClick = { showPreview = !showPreview })
                CompactActionButton(text = "收藏方案", tonal = true, onClick = { savingCustom = true })
            }
        }
        AnimatedExpandable(expanded = showPreview) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                ThemePreview(activeTab = activeTab)
            }
        }
        SegmentedPillBar(
            options = listOf("presets" to "预设", "color" to "色彩", "style" to "外观", "typo" to "排版"),
            selected = activeTab,
            onSelect = { activeTab = it },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        KeepAliveTabHost(activeTab = activeTab, modifier = Modifier.weight(1f).fillMaxWidth()) { tab ->
            val tabScrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .solVerticalScrollFade(tabScrollState)
                    .verticalScroll(tabScrollState)
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
            ) {
                when (tab) {
                        "presets" -> {
                            SectionLabel("主题预设（${ThemePresetCatalog.PRESETS.size} 套${if (customThemes.isNotEmpty()) " + ${customThemes.size} 收藏" else ""}）")
                            GaliaisScrollableTabBar(
                                options = categories.map { it to it },
                                selected = selectedCategory,
                                onSelect = { selectedCategory = it },
                            )
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (selectedCategory == "我的收藏" || selectedCategory == "全部") {
                                    items(customThemes, key = { "custom:${it.id}" }, contentType = { "custom-preset" }) { slot ->
                                        val dark = slot.config.mode == "dark" || (slot.config.mode == "system" && G.dark)
                                        val previewColors = remember(slot.config, dark) { galiaisColors(slot.config, dark) }
                                        val matched = t == slot.config
                                        ThemePresetCard(
                                            title = slot.name,
                                            subtitle = "我的收藏",
                                            bg = previewColors.canvas,
                                            card = previewColors.surface,
                                            accent = previewColors.accent,
                                            selected = matched,
                                            modeTag = when (slot.config.mode) { "dark" -> "深"; "light" -> "浅"; else -> "自" },
                                            presetConfig = slot.config,
                                            onClick = { if (!matched) set { slot.config } },
                                            onDelete = {
                                                app.settings.deleteCustomTheme(slot.id)
                                                app.conversations.notify("已删除「${slot.name}」")
                                            },
                                        )
                                    }
                                }
                                items(filteredPresets, key = { "preset:${it.id}" }, contentType = { "preset" }) { preset ->
                                    val matched = matchedPreset?.id == preset.id
                                    ThemePresetCard(
                                        title = preset.name,
                                        subtitle = preset.subtitle,
                                        bg = Color(preset.previewCanvas.toInt()),
                                        card = Color(preset.previewSurface.toInt()),
                                        accent = Color(preset.previewAccent.toInt()),
                                        selected = matched,
                                        modeTag = when (preset.config.mode) { "dark" -> "深"; "light" -> "浅"; else -> "自" },
                                        presetConfig = preset.config,
                                        onClick = {
                                            if (!matched) set {
                                                preset.config.copy(
                                                    fontScale = it.fontScale,
                                                    codeFontScale = it.codeFontScale,
                                                    inlineCodeStyle = it.inlineCodeStyle,
                                                    inlineCodeColor = it.inlineCodeColor,
                                                    linkColor = it.linkColor,
                                                    linkStyle = it.linkStyle,
                                                    customBackdropPath = it.customBackdropPath,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                            CrispCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(D.shape(10.dp))
                                            .background(G.surfaceSubtle)
                                            .border(0.75.dp, if (t.backdropArt == ThemeConfig.BACKDROP_CUSTOM) G.accent else G.border, D.shape(10.dp)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (customBackdropThumb != null) {
                                            Image(
                                                bitmap = customBackdropThumb,
                                                contentDescription = "自定义背景图预览",
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.matchParentSize(),
                                            )
                                        } else {
                                            Icon(GaliaisIcons.Image, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("自定义背景图片", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                        Text(
                                            when {
                                                importingBackdrop -> "正在处理并优化图片…"
                                                t.backdropArt == ThemeConfig.BACKDROP_CUSTOM -> "已启用 · 氛围浓度 ${(t.backdropOpacity * 100f).roundToInt()}%"
                                                t.customBackdropPath.isNotBlank() -> "已保存专属图片，随时可重新启用"
                                                else -> "从系统相册挑选图片作为应用背景"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = G.inkMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    CompactActionButton(
                                        text = if (t.customBackdropPath.isNotBlank()) "更换" else "选择图片",
                                        tonal = true,
                                        enabled = !importingBackdrop,
                                        onClick = { launchBackdropPicker() },
                                    )
                                }
                                if (t.customBackdropPath.isNotBlank()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        CompactActionButton(
                                            text = if (t.backdropArt == ThemeConfig.BACKDROP_CUSTOM) "暂不使用" else "启用此图",
                                            primary = t.backdropArt != ThemeConfig.BACKDROP_CUSTOM,
                                            onClick = {
                                                set { cur ->
                                                    cur.copy(
                                                        backdropArt = if (cur.backdropArt == ThemeConfig.BACKDROP_CUSTOM) "none" else ThemeConfig.BACKDROP_CUSTOM,
                                                    )
                                                }
                                            },
                                        )
                                        CompactActionButton(
                                            text = "移除图片",
                                            danger = true,
                                            onClick = { removeCustomBackdrop() },
                                        )
                                    }
                                }
                                if (t.backdropArt == ThemeConfig.BACKDROP_CUSTOM) {
                                    Spacer(Modifier.height(10.dp))
                                    ScaleSlider("背景氛围浓度", t.backdropOpacity, 0.08f, 0.75f, steps = 12) { v -> set { it.copy(backdropOpacity = v) } }
                                }
                            }
                            SectionLabel("界面风格与明暗")
                            Row(
                                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                StyleOptionCard(
                                    title = "Solbraid 模块化",
                                    subtitle = "12 套基底 + 7 维自由拼装",
                                    material = false,
                                    selected = !t.isMaterial,
                                    onClick = { set { it.copy(style = ThemeConfig.STYLE_GALIAIS) } },
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                )
                                StyleOptionCard(
                                    title = "Material 3",
                                    subtitle = "支持壁纸动态取色（Material You）",
                                    material = true,
                                    selected = t.isMaterial,
                                    onClick = { set { it.copy(style = ThemeConfig.STYLE_MATERIAL) } },
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                )
                            }
                            SegmentedPillBar(
                                options = listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色"),
                                selected = t.mode,
                                onSelect = { mode -> set { it.copy(mode = mode) } },
                            )
                        }
                        "color" -> {
                            SectionLabel("色彩与基底")
                            if (t.isMaterial) MaterialColorSection(t, set, onCustom = { hexTarget = "seed" })
                            else GaliaisColorSection(t, set, onCustom = { hexTarget = "accent" })
                            SectionLabel("行内代码与链接配色")
                            InlineTextColorCard(
                                t = t,
                                set = set,
                                onCustomLink = { hexTarget = "link" },
                                onCustomInlineCode = { hexTarget = "inlineCode" },
                                onJumpToTypo = { activeTab = "typo" },
                            )
                        }
                        "style" -> {
                            SectionLabel("外观定制")
                            CrispCard {
                                AxisChipBlock("底部导航", "5 种底栏形态", navBarOptions, D.navBarStyle) { v -> set { it.copy(navBarStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("卡片材质", "边框与表面层次", cardOptions, D.cardStyle) { v -> set { it.copy(cardStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("画布纹理", "点阵、纸感与光晕", textureOptions, t.canvasTexture) { v -> set { it.copy(canvasTexture = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("艺术背景画布", "内置典藏氛围画布或自定义相册图片", backdropArtOptions, t.backdropArt) { v ->
                                    if (v == ThemeConfig.BACKDROP_CUSTOM && t.customBackdropPath.isBlank()) {
                                        launchBackdropPicker()
                                    } else {
                                        set { it.copy(backdropArt = v) }
                                    }
                                }
                                if (t.backdropArt == ThemeConfig.BACKDROP_CUSTOM || t.customBackdropPath.isNotBlank()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        CompactActionButton(
                                            text = if (t.customBackdropPath.isNotBlank()) "更换背景图片" else "从相册选择图片",
                                            tonal = true,
                                            enabled = !importingBackdrop,
                                            onClick = { launchBackdropPicker() },
                                        )
                                        if (t.customBackdropPath.isNotBlank()) {
                                            CompactActionButton(
                                                text = "移除",
                                                danger = true,
                                                onClick = { removeCustomBackdrop() },
                                            )
                                        }
                                    }
                                }
                                if (t.backdropArt != "none") {
                                    Spacer(Modifier.height(10.dp))
                                    ScaleSlider("背景氛围浓度", t.backdropOpacity, 0.08f, 0.75f, steps = 12) { v -> set { it.copy(backdropOpacity = v) } }
                                }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("按钮形态", "轮廓与色块风格", buttonOptions, t.buttonStyle) { v -> set { it.copy(buttonStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("审批卡片", "确认卡片视觉样式", approvalOptions, t.approvalStyle) { v -> set { it.copy(approvalStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("会话列表", "卡片、树形或拼接", listLayoutOptions, t.listLayout) { v -> set { it.copy(listLayout = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("字体风格", "标题、正文与标签字形", typoOptions, t.typographyStyle) { v -> set { it.copy(typographyStyle = v) } }
                            }
                            SectionLabel("圆角与密度")
                            CrispCard {
                                OptionBlock("圆角尺度", "卡片、输入框与标签圆角") {
                                    SegmentedPillBar(
                                        options = listOf(0.4f to "锐利", 0.75f to "精密", 1f to "标准", 1.3f to "圆润"),
                                        selected = listOf(0.4f, 0.75f, 1f, 1.3f).minBy { abs(it - t.corner) },
                                        onSelect = { v -> set { it.copy(corner = v) } },
                                    )
                                }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                OptionBlock("界面密度", "列表与卡片间距") {
                                    SegmentedPillBar(
                                        options = listOf("compact" to "紧凑", "standard" to "标准", "relaxed" to "宽松"),
                                        selected = t.density,
                                        onSelect = { v -> set { it.copy(density = v) } },
                                    )
                                }
                            }
                        }
                        else -> {
                            SectionLabel("文字")
                            CrispCard {
                                ScaleSlider("界面字号", t.fontScale, 0.85f, 1.3f, steps = 8) { v -> set { it.copy(fontScale = v) } }
                                Hairline(Modifier.padding(vertical = 12.dp))
                                ScaleSlider("代码字号", t.codeFontScale, 0.8f, 1.4f, steps = 11) { v -> set { it.copy(codeFontScale = v) } }
                            }
                            SectionLabel("行内代码与链接")
                            CrispCard {
                                AxisChipBlock(
                                    title = "行内代码样式",
                                    subtitle = "圆角防粘连底纹，可切胶囊、微浮雕、描边或纯文字",
                                    options = inlineCodeStyleOptions,
                                    selected = t.inlineCodeStyle,
                                ) { v -> set { it.copy(inlineCodeStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                InlineColorSwatchBlock(
                                    title = "行内代码着色",
                                    subtitle = "自动根据深浅主题校准对比度与配套淡底色",
                                    swatches = inlineCodeColorSwatches,
                                    selected = t.inlineCodeColor,
                                    autoPreviewColor = G.surfaceSubtle,
                                    onSelect = { c -> set { it.copy(inlineCodeColor = c) } },
                                    onCustom = { hexTarget = "inlineCode" },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                InlineColorSwatchBlock(
                                    title = "链接颜色",
                                    subtitle = "作用于文件引用、网页链接与输入框预览",
                                    swatches = linkColorSwatches,
                                    selected = t.linkColor,
                                    autoPreviewColor = G.accent,
                                    onSelect = { c -> set { it.copy(linkColor = c) } },
                                    onCustom = { hexTarget = "link" },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                OptionBlock("链接样式", "选择下划线、简洁无下划线或淡底胶囊") {
                                    SegmentedPillBar(
                                        options = linkStyleOptions,
                                        selected = t.linkStyle,
                                        onSelect = { v -> set { it.copy(linkStyle = v) } },
                                    )
                                }
                            }
                            SectionLabel("代码与会话")
                            CrispCard {
                                OptionBlock(
                                    "代码配色",
                                    if (G.dark) "作用于代码块、终端输出与文件预览（深色界面下浅色方案自动适配深色版）" else "作用于代码块、终端输出与文件预览",
                                ) {
                                    LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        item(key = "auto", contentType = "code-theme") {
                                            CodeThemeCard(CodePalettes.resolve("auto", t.isMaterial, G.dark), "自动", t.codeTheme == "auto") { set { it.copy(codeTheme = "auto") } }
                                        }
                                        items(CodePalettes.all, key = { it.id }, contentType = { "code-theme" }) { p ->
                                            CodeThemeCard(p, p.label, t.codeTheme == p.id) { set { it.copy(codeTheme = p.id) } }
                                        }
                                    }
                                }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                SettingsToggleRow(
                                    title = "显示代码行号",
                                    subtitle = "在代码块与文件预览左侧显示行号",
                                    checked = t.codeLineNumbers,
                                    onCheckedChange = { v -> set { it.copy(codeLineNumbers = v) } },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                OptionBlock("用户消息样式", "自动：Solbraid 使用中性色，Material 3 使用主题色") {
                                    SegmentedPillBar(
                                        options = listOf("auto" to "自动", "neutral" to "中性", "accent" to "强调色"),
                                        selected = t.bubbleStyle,
                                        onSelect = { v -> set { it.copy(bubbleStyle = v) } },
                                    )
                                }
                            }
                        }
                    }
            }
        }
    }

    if (confirmReset) {
        GaliaisConfirmDialog(
            title = "恢复默认外观？",
            message = "将重置色彩、外观与排版设置，不影响已收藏的主题。",
            confirmText = "恢复默认",
            danger = true,
            onConfirm = {
                confirmReset = false
                app.settings.resetTheme(keepStyle = true)
                app.conversations.notify("已恢复默认外观设置")
            },
            onDismiss = { confirmReset = false },
        )
    }

    if (savingCustom) {
        TextInputDialog(
            title = "保存为我的主题",
            initial = "我的混搭 #${customThemes.size + 1}",
            onDismiss = { savingCustom = false },
            onConfirm = { name ->
                val saved = app.settings.saveCustomTheme(name, t)
                savingCustom = false
                selectedCategory = "我的收藏"
                app.conversations.notify("已保存「${saved.name}」到我的收藏")
            },
        )
    }

    hexTarget?.let { target ->
        val previewMode = when (target) {
            "seed" -> HexColorPreviewMode.SEED
            "link" -> HexColorPreviewMode.LINK
            "inlineCode" -> HexColorPreviewMode.INLINE_CODE
            else -> HexColorPreviewMode.ACCENT
        }
        val initial = when (target) {
            "seed" -> t.seedColor
            "link" -> t.linkColor.takeIf { it != 0L } ?: 0xFF2563EBL
            "inlineCode" -> t.inlineCodeColor.takeIf { it != 0L } ?: 0xFFC96442L
            else -> t.accent.takeIf { it != 0L } ?: 0xFF6E7BF2L
        }
        val dialogTitle = when (target) {
            "seed" -> "自定义主题色"
            "link" -> "自定义链接颜色"
            "inlineCode" -> "自定义行内代码颜色"
            else -> "自定义强调色"
        }
        HexColorDialog(
            title = dialogTitle,
            initial = initial,
            onDismiss = { hexTarget = null },
            themeConfig = t,
            previewMode = previewMode,
        ) { color ->
            when (target) {
                "seed" -> set { it.copy(seedColor = color, dynamicColor = false) }
                "link" -> set { it.copy(linkColor = color) }
                "inlineCode" -> set { it.copy(inlineCodeColor = color) }
                else -> set { it.copy(accent = color) }
            }
            hexTarget = null
        }
    }
}

@Composable
private fun AxisChipBlock(
    title: String,
    subtitle: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val activeLabel = options.firstOrNull { it.first == selected }?.second
    OptionBlock(
        title = title,
        subtitle = subtitle,
        trailing = activeLabel?.let { label ->
            {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = G.accent,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            options.forEach { (id, label) ->
                SelectableChip(text = label, selected = selected == id, onClick = { onSelect(id) })
            }
        }
    }
}

@Composable
private fun MaterialColorSection(t: ThemeConfig, set: ((ThemeConfig) -> ThemeConfig) -> Unit, onCustom: () -> Unit) {
    val dynamicAvailable = dynamicColorSupported()
    val dynamicActive = dynamicAvailable && t.dynamicColor
    CrispCard {
        SettingsToggleRow(
            title = "动态取色（Material You）",
            subtitle = if (dynamicAvailable) "跟随系统壁纸生成配色" else "需 Android 12+",
            checked = dynamicActive,
            enabled = dynamicAvailable,
            onCheckedChange = { v -> set { it.copy(dynamicColor = v) } },
        )
        Spacer(Modifier.height(14.dp))
        SchemeRolesStrip()
        Hairline(Modifier.padding(vertical = 14.dp))
        OptionBlock("主题色", if (dynamicActive) "关闭动态取色后生效" else "根据主题色生成界面配色") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                seedPresets.forEach { (color, label) ->
                    ColorSwatch(
                        Color(color.toInt()),
                        selected = !dynamicActive && t.seedColor == color,
                        label = label,
                        onClick = { set { it.copy(seedColor = color, dynamicColor = false) } },
                    )
                }
                val custom = seedPresets.none { it.first == t.seedColor }
                ColorSwatch(
                    if (custom) Color(t.seedColor.toInt()) else null,
                    selected = !dynamicActive && custom,
                    label = if (custom) t.seedColor.toHex() else "自定义",
                    onClick = onCustom,
                )
            }
        }
        Hairline(Modifier.padding(vertical = 14.dp))
        OptionBlock("配色风格", "调整辅助色与背景色") {
            SegmentedPillBar(
                options = listOf("tonal" to "柔和", "vibrant" to "鲜明", "expressive" to "表现", "mono" to "单色"),
                selected = t.paletteStyle,
                enabled = !dynamicActive,
                onSelect = { v -> set { it.copy(paletteStyle = v) } },
            )
        }
    }
}

@Composable
private fun GaliaisColorSection(t: ThemeConfig, set: ((ThemeConfig) -> ThemeConfig) -> Unit, onCustom: () -> Unit) {
    CrispCard {
        OptionBlock("强调色", "主按钮、选中态与焦点边框") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemePresetCatalog.ACCENT_SWATCHES.forEach { (color, label) ->
                    ColorSwatch(
                        if (color == 0L) (if (G.dark) Color(0xFFF3F4F8) else Color(0xFF151514)) else Color(color.toInt()),
                        selected = t.accent == color,
                        label = label,
                        onClick = { set { it.copy(accent = color) } },
                    )
                }
                val custom = ThemePresetCatalog.ACCENT_SWATCHES.none { it.first == t.accent }
                ColorSwatch(
                    if (custom) Color(t.accent.toInt()) else null,
                    selected = custom,
                    label = if (custom) t.accent.toHex() else "自定义",
                    onClick = onCustom,
                )
            }
        }
        Hairline(Modifier.padding(vertical = 14.dp))
        OptionBlock(
            title = "浅色纸基",
            subtitle = "浅色模式背景与卡片底色",
            trailing = {
                if (!G.dark) {
                    TagPill("当前生效", fg = G.accent, bg = G.accentContainer)
                } else {
                    CompactActionButton(text = "切至浅色", onClick = { set { it.copy(mode = "light") } })
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("暖宣纸", Color(0xFFF8F6F1), Color.White, Color(0xFFE3DFD6), t.paper == "warm", { set { it.copy(paper = "warm") } }, Modifier.weight(1f))
                    ToneOptionCard("羊皮纸", Color(0xFFFAF9F5), Color.White, Color(0xFFE5DED1), t.paper == "parchment", { set { it.copy(paper = "parchment") } }, Modifier.weight(1f))
                    ToneOptionCard("极简白", Color(0xFFF7F8FA), Color.White, Color(0xFFE5E5E5), t.paper == "neutral", { set { it.copy(paper = "neutral") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("冷雾蓝", Color(0xFFF2F6FC), Color.White, Color(0xFFD8E2F0), t.paper == "cool", { set { it.copy(paper = "cool") } }, Modifier.weight(1f))
                    ToneOptionCard("硬件灰沙", Color(0xFFEAE8E0), Color(0xFFF7F6F0), Color(0xFFC5C2B6), t.paper == "sand", { set { it.copy(paper = "sand") } }, Modifier.weight(1f))
                    ToneOptionCard("M3 浅薰", Color(0xFFFEF7FF), Color(0xFFF4EEF8), Color(0xFFD9CEE8), t.paper == "lavender", { set { it.copy(paper = "lavender") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("薄荷霜", Color(0xFFF2F8F5), Color.White, Color(0xFFD0E4DC), t.paper == "mint", { set { it.copy(paper = "mint") } }, Modifier.weight(1f))
                    Spacer(Modifier.weight(2f))
                }
            }
        }
        Hairline(Modifier.padding(vertical = 14.dp))
        OptionBlock(
            title = "深色基底",
            subtitle = "深色模式背景底色，纯黑适合 OLED",
            trailing = {
                if (G.dark) {
                    TagPill("当前生效", fg = G.accent, bg = G.accentContainer)
                } else {
                    CompactActionButton(text = "切至深色", onClick = { set { it.copy(mode = "dark") } })
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("石墨灰", Color(0xFF212121), Color(0xFF303030), Color(0xFF3E3E3E), t.darkTone == "graphite", { set { it.copy(darkTone = "graphite") } }, Modifier.weight(1f))
                    ToneOptionCard("暖炭黑", Color(0xFF1B1A19), Color(0xFF242321), Color(0xFF353431), t.darkTone == "charcoal", { set { it.copy(darkTone = "charcoal") } }, Modifier.weight(1f))
                    ToneOptionCard("曜石黑", Color(0xFF0B0C10), Color(0xFF14161D), Color(0xFF292D3B), t.darkTone == "obsidian", { set { it.copy(darkTone = "obsidian") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("柔炭灰", Color(0xFF181A20), Color(0xFF22252E), Color(0xFF393E4D), t.darkTone == "dim", { set { it.copy(darkTone = "dim") } }, Modifier.weight(1f))
                    ToneOptionCard("纯黑", Color.Black, Color(0xFF0B0B0E), Color(0xFF24242D), t.darkTone == "amoled", { set { it.copy(darkTone = "amoled") } }, Modifier.weight(1f))
                    ToneOptionCard("深海蓝", Color(0xFF0B1120), Color(0xFF131C31), Color(0xFF273759), t.darkTone == "midnight", { set { it.copy(darkTone = "midnight") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("墨绿松", Color(0xFF0B120F), Color(0xFF121C18), Color(0xFF263A33), t.darkTone == "forest", { set { it.copy(darkTone = "forest") } }, Modifier.weight(1f))
                    ToneOptionCard("暖咖炭", Color(0xFF141210), Color(0xFF1E1B18), Color(0xFF3B342E), t.darkTone == "espresso", { set { it.copy(darkTone = "espresso") } }, Modifier.weight(1f))
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun InlineColorSwatchBlock(
    title: String,
    subtitle: String,
    swatches: List<Pair<Long, String>>,
    selected: Long,
    autoPreviewColor: Color,
    trailing: (@Composable () -> Unit)? = null,
    onSelect: (Long) -> Unit,
    onCustom: () -> Unit,
) {
    OptionBlock(title = title, subtitle = subtitle, trailing = trailing) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            swatches.forEach { (color, label) ->
                ColorSwatch(
                    color = if (color == 0L) autoPreviewColor else Color(color.toInt()),
                    selected = selected == color,
                    label = label,
                    onClick = { onSelect(color) },
                )
            }
            val custom = swatches.none { it.first == selected }
            ColorSwatch(
                color = if (custom) Color(selected.toInt()) else null,
                selected = custom,
                label = if (custom) selected.toHex() else "自定义",
                onClick = onCustom,
            )
        }
    }
}

@Composable
private fun InlineTextColorCard(
    t: ThemeConfig,
    set: ((ThemeConfig) -> ThemeConfig) -> Unit,
    onCustomLink: () -> Unit,
    onCustomInlineCode: () -> Unit,
    onJumpToTypo: () -> Unit,
) {
    CrispCard {
        InlineColorSwatchBlock(
            title = "链接颜色",
            subtitle = "自定义文件链接与网页链接颜色",
            swatches = linkColorSwatches,
            selected = t.linkColor,
            autoPreviewColor = G.accent,
            trailing = {
                CompactActionButton(text = "样式设置", onClick = onJumpToTypo)
            },
            onSelect = { c -> set { it.copy(linkColor = c) } },
            onCustom = onCustomLink,
        )
        Hairline(Modifier.padding(vertical = 14.dp))
        InlineColorSwatchBlock(
            title = "行内代码着色",
            subtitle = "自定义行内代码文字与胶囊底色色调",
            swatches = inlineCodeColorSwatches,
            selected = t.inlineCodeColor,
            autoPreviewColor = G.surfaceSubtle,
            onSelect = { c -> set { it.copy(inlineCodeColor = c) } },
            onCustom = onCustomInlineCode,
        )
    }
}

@Composable
private fun OptionBlock(
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
            trailing?.invoke()
        }
        subtitle?.let {
            Spacer(Modifier.height(2.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun ScaleSlider(title: String, value: Float, min: Float, max: Float, steps: Int, onChange: (Float) -> Unit) {
    val stepSize = (max - min) / (steps + 1)
    fun snap(v: Float) = ((((v - min) / stepSize).roundToInt() * stepSize + min) * 100f).roundToInt() / 100f
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
            TagPill("${(value * 100).roundToInt()}%", fg = G.ink, bg = G.surfaceSubtle)
        }
        GaliaisSlider(
            value = value,
            onValueChange = { v -> snap(v).let { if (it != value) onChange(it) } },
            valueRange = min..max,
            steps = steps,
        )
        Row {
            Text("${(min * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, modifier = Modifier.weight(1f))
            Text("${(max * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
        }
    }
}

/** 设置页中「主题与外观」入口卡片使用的当前主题摘要。 */
fun themeSummary(t: ThemeConfig): String {
    val mode = when (t.mode) { "light" -> "浅色"; "dark" -> "深色"; else -> "跟随系统" }
    ThemePresetCatalog.matchPreset(t)?.let { return "${it.name} · $mode" }
    val nav = navBarOptions.firstOrNull { it.first == t.navBarStyle }?.second
    val card = cardOptions.firstOrNull { it.first == t.cardStyle }?.second
    val style = if (t.isMaterial) "Material 3" else "自定义混搭"
    return listOfNotNull(style, mode, nav, card).take(3).joinToString(" · ")
}
