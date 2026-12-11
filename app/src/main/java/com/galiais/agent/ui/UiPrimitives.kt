package com.galiais.agent.ui

import android.graphics.drawable.ColorDrawable
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.solAnimatedSurface
import com.galiais.agent.ui.ds.solPressScale
import com.galiais.agent.ui.ds.solVerticalScrollFade
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 同步全屏 Dialog 独立窗口底色并去除默认暗色遮罩与切窗动画，消除打开/关闭全屏预览器与编辑器时的闪白/闪黑。 */
@Composable
fun SyncFullscreenDialogWindow(canvasColor: Color = G.canvas) {
    val view = LocalView.current
    val argb = canvasColor.toArgb()
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(argb))
            w.setDimAmount(0f)
            w.setWindowAnimations(0)
        }
    }
}

/** 透明独立窗口同步（用于独立底部抽屉/全屏弹窗内部嵌套的二次模态框，消除系统默认 60Hz dim 遮罩与切窗卡顿）。 */
@Composable
internal fun SyncTransparentModalDialogWindow() {
    val view = LocalView.current
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            w.setDimAmount(0f)
            w.setWindowAnimations(0)
        }
    }
}

@Stable
internal class InWindowModalEntry(
    val id: Any,
    onDismissRequest: () -> Unit,
    content: @Composable (requestDismiss: () -> Unit) -> Unit,
) {
    var onDismissRequest by mutableStateOf(onDismissRequest)
    var content by mutableStateOf(content)
    var dismissTrigger: (() -> Unit)? = null
}

@Stable
internal class InWindowModalHostState(val windowView: android.view.View) {
    val entries = mutableStateListOf<InWindowModalEntry>()

    fun upsert(entry: InWindowModalEntry) {
        if (entries.none { it === entry }) entries.add(entry)
    }

    fun remove(entry: InWindowModalEntry) {
        entries.remove(entry)
    }
}

internal val LocalInWindowModalHost = compositionLocalOf<InWindowModalHostState?> { null }

/** 同窗口零卡顿模态框渲染层：挂载于 Activity 顶层，避免原生 DialogWindow 创建与 SurfaceFlinger dim 掉帧。 */
@Composable
internal fun InWindowModalOverlay(host: InWindowModalHostState) {
    if (host.entries.isEmpty()) return
    val topEntry = host.entries.last()
    BackHandler(enabled = true) {
        topEntry.dismissTrigger?.invoke() ?: topEntry.onDismissRequest()
    }
    Box(modifier = Modifier.fillMaxSize().zIndex(100f)) {
        host.entries.forEach { entry ->
            key(entry.id) {
                GaliaisModalLayer(
                    onDismissRequest = { entry.onDismissRequest() },
                    onRegisterDismissTrigger = { entry.dismissTrigger = it },
                    content = { requestDismiss -> entry.content(requestDismiss) },
                )
            }
        }
    }
}

@Composable
private fun GaliaisModalLayer(
    onDismissRequest: () -> Unit,
    onRegisterDismissTrigger: ((() -> Unit)?) -> Unit = {},
    content: @Composable (requestDismiss: () -> Unit) -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    var dismissing by remember { mutableStateOf(false) }
    val scrimColor = Color.Black.copy(alpha = if (G.dark) 0.58f else 0.38f)

    KeepHighRefreshWhile(progress.isRunning)

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            progress.snapTo(1f)
        } else if (!dismissing) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 155, easing = SolMotionTokens.EaseOut),
            )
        }
    }

    val requestAnimatedDismiss: () -> Unit = {
        if (!dismissing) {
            dismissing = true
            if (reducedMotion) {
                onDismissRequest()
            } else {
                scope.launch {
                    try {
                        progress.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 105, easing = FastOutLinearInEasing),
                        )
                    } finally {
                        onDismissRequest()
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onRegisterDismissTrigger(requestAnimatedDismiss)
        onDispose { onRegisterDismissTrigger(null) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .semantics { isTraversalGroup = true },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = progress.value }
                .background(scrimColor)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        requestAnimatedDismiss()
                    }
                },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        val p = progress.value
                        alpha = p
                        val s = 0.94f + 0.06f * p
                        scaleX = s
                        scaleY = s
                    }
                    .pointerInput(Unit) {
                        // 拦截卡片区域内空白处触控，防止误透传至背板触发关闭
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                        }
                    },
            ) {
                content(requestAnimatedDismiss)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GaliaisModalCard(
    title: String,
    titleColor: Color,
    scrollable: Boolean,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)?,
    body: @Composable ColumnScope.() -> Unit,
) {
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val maxCardHeight = (screenHeight * 0.82f).coerceAtLeast(240.dp)
    val borderWidth = if (D.cardStyle == "hardware_tactile") 1.15.dp else 0.9.dp
    val borderColor = G.borderStrong.copy(alpha = if (G.dark) 0.78f else 0.62f)
    Surface(
        modifier = Modifier
            .widthIn(min = 280.dp, max = 420.dp)
            .fillMaxWidth()
            .heightIn(max = maxCardHeight),
        shape = D.dialogShape,
        color = G.surfaceElevated,
        contentColor = G.ink,
        border = BorderStroke(borderWidth, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = titleColor,
            )
            CompositionLocalProvider(LocalFlatCardContext provides true) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = body,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                dismissButton?.invoke()
                confirmButton()
            }
        }
    }
}

@Composable
internal fun GaliaisModalHostDispatch(
    onDismissRequest: () -> Unit,
    content: @Composable (requestDismiss: () -> Unit) -> Unit,
) {
    val host = LocalInWindowModalHost.current
    val currentView = LocalView.current
    val useInWindow = host != null && host.windowView === currentView
    if (useInWindow) {
        val entry = remember {
            InWindowModalEntry(
                id = Any(),
                onDismissRequest = onDismissRequest,
                content = content,
            )
        }
        SideEffect {
            entry.onDismissRequest = onDismissRequest
            entry.content = content
        }
        DisposableEffect(host, entry) {
            host.upsert(entry)
            onDispose { host.remove(entry) }
        }
    } else {
        Dialog(
            onDismissRequest = onDismissRequest,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            SyncTransparentModalDialogWindow()
            GaliaisModalLayer(
                onDismissRequest = onDismissRequest,
                content = content,
            )
        }
    }
}

/**
 * 全站统一顶栏原语（对齐 56dp 编辑风 / 64dp Material 3，消除 4 个一级 Tab 切换上下跳动）。
 */
@Composable
fun GaliaisTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    countLabel: String? = null,
    onBack: (() -> Unit)? = null,
    loading: Boolean = false,
    applyStatusBarPadding: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier.fillMaxWidth().let { if (applyStatusBarPadding) it.statusBarsPadding() else it }) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = if (D.material) 64.dp else 56.dp)
                .padding(start = if (onBack != null) 4.dp else 16.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = G.ink, modifier = Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!countLabel.isNullOrBlank()) {
                        Text(
                            text = countLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = G.inkMuted,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
        HeaderProgressSlot(loading)
    }
}

/**
 * 轻量交互动作按钮（与主/次按钮同源设计语言，36dp 舒适触控高度 + 扁平色阶按压反馈，支持 ghost 轻量文字形态）。
 */
@Composable
fun CompactActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    tonal: Boolean = false,
    danger: Boolean = false,
    ghost: Boolean = false,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberSolbraidHaptics()
    val isTonalStyle = d.buttonStyle == "tonal_soft"
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fg = when {
        !enabled -> g.inkSubtle
        danger -> g.danger
        primary -> if (isTonalStyle) g.onAccentContainer else g.onAccent
        tonal -> g.onAccentContainer
        ghost -> g.accent
        else -> g.ink
    }
    val baseBg = when {
        ghost -> Color.Transparent
        !enabled -> g.surfaceSubtle.copy(alpha = 0.52f)
        danger -> g.dangerTint
        primary -> if (isTonalStyle) g.accentContainer else g.accent
        tonal -> g.accentContainer
        g.dark -> g.surfaceSubtle
        else -> lerp(g.surface, g.surfaceSubtle, 0.78f)
    }
    val pressedBg = when {
        ghost && danger -> g.dangerTint.copy(alpha = 0.7f)
        ghost -> g.surfaceSubtle.copy(alpha = if (g.dark) 0.75f else 0.85f)
        else -> lerp(baseBg, if (g.dark) Color.White else g.ink, 0.08f)
    }
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = if (enabled && pressed) pressedBg else baseBg,
        animationSpec = tween(dur),
        label = "compactBg",
    )
    val fgAnimated by animateColorAsState(
        targetValue = fg,
        animationSpec = tween(dur),
        label = "compactFg",
    )
    val borderState = animateColorAsState(
        targetValue = when {
            ghost || danger || primary || tonal -> g.border.copy(alpha = 0f)
            !enabled -> g.border.copy(alpha = 0.40f)
            else -> g.border.copy(alpha = if (g.dark) 0.65f else 0.62f)
        },
        animationSpec = tween(dur),
        label = "compactBorder",
    )
    val shape = d.controlShape
    Row(
        modifier = modifier
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.96f)
            .defaultMinSize(minHeight = d.space(32.dp).coerceIn(30.dp, 36.dp))
            .alpha(if (enabled) 1f else 0.56f)
            .solAnimatedSurface(shape = shape, backgroundColor = bgState, borderColor = borderState, borderWidth = d.hairline)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (danger) haptics.reject() else haptics.clockTick()
                    onClick()
                },
            )
            .padding(horizontal = if (ghost) 9.dp else 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fgAnimated, modifier = Modifier.size(14.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = fgAnimated,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 分区标题行（自适应单行对齐 / 多动作自动流式换行）：
 * - 当标题与右侧动作按钮可共处一行（且标题至少保留 96dp 可读宽度）时，左侧标题与右侧按钮单行垂直居中两端对齐；
 * - 当右侧动作按钮较多（如 3~5 个按钮）或窄屏/大字号下无法共处一行时，标题独占首行完整展示，右侧按钮自动在标题下方按 FlowRow 流式换行排列，彻底杜绝标题被挤压成一列竖排汉字。
 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val rowScope = remember {
        object : RowScope {
            override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = this
            override fun Modifier.align(alignment: Alignment.Vertical): Modifier = this
            override fun Modifier.alignBy(alignmentLineBlock: (androidx.compose.ui.layout.Measured) -> Int): Modifier = this
            override fun Modifier.alignBy(alignmentLine: androidx.compose.ui.layout.HorizontalAlignmentLine): Modifier = this
            override fun Modifier.alignByBaseline(): Modifier = this
        }
    }
    Layout(
        modifier = modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        content = {
            if (D.material) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    color = G.accent,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                )
            } else {
                Text(
                    title,
                    style = MaterialTheme.typography.labelMedium,
                    color = G.inkMuted,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                )
            }
            rowScope.trailing()
        },
    ) { measurables, constraints ->
        val maxW = constraints.maxWidth
        val hGap = 6.dp.roundToPx()
        val vGap = 6.dp.roundToPx()
        val titleGap = 8.dp.roundToPx()
        val minTitleInlineW = 96.dp.roundToPx().coerceAtMost(maxW / 2)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)

        if (measurables.size <= 1) {
            val titleP = measurables.firstOrNull()?.measure(loose)
            val h = titleP?.height ?: 0
            return@Layout layout(maxW, h) {
                titleP?.placeRelative(0, 0)
            }
        }

        val trailingPlaceables = measurables.drop(1).map { it.measure(loose) }
        val trailingSingleRowW = trailingPlaceables.sumOf { it.width } + hGap * (trailingPlaceables.size - 1)
        val naturalTitleP = measurables[0].measure(loose)

        // 判断是否可以单行同排：所有按钮单行总宽不超限，且给标题留足自然宽度（或仅 1 个按钮且剩余宽度 >= 96dp）
        val availableForTitle = maxW - trailingSingleRowW - titleGap
        val canSingleRow = trailingSingleRowW < maxW && (
            availableForTitle >= naturalTitleP.width ||
                (trailingPlaceables.size == 1 && availableForTitle >= minTitleInlineW)
            )

        if (canSingleRow) {
            val titleP = if (naturalTitleP.width <= availableForTitle) {
                naturalTitleP
            } else {
                measurables[0].measure(loose.copy(maxWidth = availableForTitle.coerceAtLeast(0)))
            }
            val rowH = maxOf(titleP.height, trailingPlaceables.maxOfOrNull { it.height } ?: 0)
            layout(maxW, rowH) {
                titleP.placeRelative(0, (rowH - titleP.height) / 2)
                var x = (maxW - trailingSingleRowW).coerceAtLeast(titleP.width + titleGap)
                trailingPlaceables.forEach { p ->
                    p.placeRelative(x, (rowH - p.height) / 2)
                    x += p.width + hGap
                }
            }
        } else {
            // 多按钮或窄屏换行模式：首行完整显示标题，次行起按 FlowRow 自动流式排列动作按钮
            val titleP = naturalTitleP
            var curX = 0
            var curY = titleP.height + vGap
            var lineH = 0
            val positions = ArrayList<Pair<Int, Int>>(trailingPlaceables.size)
            trailingPlaceables.forEach { p ->
                if (curX > 0 && curX + p.width > maxW) {
                    curX = 0
                    curY += lineH + vGap
                    lineH = 0
                }
                positions.add(curX to curY)
                curX += p.width + hGap
                lineH = maxOf(lineH, p.height)
            }
            val totalH = curY + lineH
            layout(maxW, totalH) {
                titleP.placeRelative(0, 0)
                trailingPlaceables.forEachIndexed { idx, p ->
                    val (px, py) = positions[idx]
                    p.placeRelative(px, py)
                }
            }
        }
    }
}

/** 统一底部抽屉脚手架：固定 titleLarge 顶栏 + 单层可滚正文 + Hairline 吸底操作栏 + 单次 ime.union(navigationBars) 避让。 */
@Composable
fun GaliaisSheetScaffold(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    scrollable: Boolean = true,
    headerAction: @Composable (() -> Unit)? = null,
    footer: @Composable (RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) {
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                headerAction?.invoke()
                IconButton(onClick = onDismiss) {
                    Icon(GaliaisIcons.Close, contentDescription = "关闭", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
            }
            val scrollState = if (scrollable) rememberScrollState() else null
            if (scrollState != null && scrollState.value > 0) {
                Hairline()
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .let { m ->
                        if (scrollState != null) {
                            m.solVerticalScrollFade(
                                state = scrollState,
                                topFadeHeight = 0.dp,
                                bottomFadeHeight = if (footer != null) 12.dp else 0.dp,
                            ).verticalScroll(scrollState)
                        } else m
                    }
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (footer == null) 20.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = content,
            )
            if (footer != null) {
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = footer,
                )
            }
        }
    }
}

/** 统一主题化对话框（同窗口 120Hz GPU 零卡顿渲染 + 独立窗口零动画回退，自动应用主题圆角、描边与滚动保护）。 */
@Composable
fun GaliaisAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    danger: Boolean = false,
    dismissText: String? = "取消",
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisModalHostDispatch(onDismissRequest = onDismissRequest) { requestDismiss ->
        GaliaisModalCard(
            title = title,
            titleColor = if (danger) G.danger else G.ink,
            scrollable = scrollable,
            confirmButton = {
                CompactActionButton(
                    text = confirmText,
                    primary = !danger,
                    danger = danger,
                    enabled = confirmEnabled,
                    onClick = onConfirm,
                )
            },
            dismissButton = dismissText?.let { label ->
                {
                    CompactActionButton(
                        text = label,
                        onClick = requestDismiss,
                    )
                }
            },
            body = content,
        )
    }
}

/** 统一主题化对话框（兼容自定义 confirmButton / dismissButton / text 插槽，同窗口 120Hz 渲染零卡顿）。 */
@Composable
fun GaliaisAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    titleColor: Color? = null,
    scrollable: Boolean = true,
    text: @Composable () -> Unit,
) {
    GaliaisModalHostDispatch(onDismissRequest = onDismissRequest) { _ ->
        GaliaisModalCard(
            title = title,
            titleColor = titleColor ?: G.ink,
            scrollable = scrollable,
            confirmButton = confirmButton,
            dismissButton = dismissButton,
        ) {
            text()
        }
    }
}

/** 统一二次确认弹窗（区分危险红色与中性强调色，短文案免 ScrollState 开销）。 */
@Composable
fun GaliaisConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    danger: Boolean = false,
    confirmEnabled: Boolean = true,
    dismissText: String? = "取消",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    GaliaisAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        confirmText = confirmText,
        onConfirm = onConfirm,
        confirmEnabled = confirmEnabled,
        danger = danger,
        dismissText = dismissText,
        scrollable = message.length > 260,
    ) {
        Text(message, style = MaterialTheme.typography.bodyMedium, color = G.inkMuted)
    }
}

/** 统一空态占位卡片（默认居中大卡，compact=true 为图标锚定的紧凑行内轻卡）。 */
@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    if (compact) {
        CrispCard(modifier = modifier, padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(D.shape(10.dp))
                        .background(G.surfaceSubtle)
                        .border(0.65.dp, G.border.copy(alpha = 0.78f), D.shape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                    if (description.isNotBlank()) {
                        Text(description, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    }
                }
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    CompactActionButton(text = actionLabel, tonal = true, onClick = onAction)
                }
            }
        }
        return
    }
    CrispCard(modifier = modifier, padding = PaddingValues(horizontal = 20.dp, vertical = 28.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(D.shape(12.dp))
                    .background(G.surfaceSubtle)
                    .border(0.65.dp, G.border.copy(alpha = 0.78f), D.shape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(22.dp))
            }
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, textAlign = TextAlign.Center)
            Text(description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, textAlign = TextAlign.Center)
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(Modifier.height(4.dp))
                PrimaryPillButton(actionLabel, onClick = onAction)
            }
        }
    }
}

/**
 * 纯函数计算 KeepAliveTabHost 叠化透明度对（`outgoingAlpha` / `incomingAlpha`）：
 * 入场线性/缓出拉升，退场二次缓入延迟消隐，保证任意时刻 `outgoing + incoming >= 1f`，
 * 彻底消除传统等速率 Crossfade 中段发暗闪底的问题。
 */
internal fun computeKeepAliveCrossfadeAlphas(progress: Float): Pair<Float, Float> {
    val t = progress.coerceIn(0f, 1f)
    val incoming = t
    val outgoing = (1f - t * t).coerceIn(0f, 1f)
    return outgoing to incoming
}

@Stable
private class KeepAliveTabTransitionState<T : Any>(initial: T) {
    var current: T = initial
    var outgoing: T? by mutableStateOf(null)
    var pendingStart: Boolean by mutableStateOf(false)
    var generation: Int by mutableIntStateOf(0)
    val progress = Animatable(1f)
}

/**
 * 通用懒挂载保活标签宿主（支持一级底栏与任意二级分段子页）：
 * - 每个 Tab 仅在首次访问时挂载，切换离开后保留组合槽位、LazyListState 与滚动位置；
 * - 默认（`crossfadeOutgoing = false`）仅对当前活跃页做 110ms GPU 轻柔入场，避免透明背景卡片页叠加旧页造成文字与卡片重影残影；
 * - 显式传入 `crossfadeOutgoing = true`（不透明全铺卡片场景）时启用 `computeKeepAliveCrossfadeAlphas` 无暗底叠化；
 * - 静止态仅测量并放置当前活跃 Tab，隐藏页零绘制、零触控拦截、零无障碍穿透；减弱动效模式自动降级为瞬时切换。
 */
@Composable
fun <T : Any> KeepAliveTabHost(
    activeTab: T,
    modifier: Modifier = Modifier,
    validTabs: Set<T>? = null,
    crossfadeOutgoing: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    val visited = remember { LinkedHashSet<T>() }
    visited.add(activeTab)
    if (validTabs != null) {
        visited.retainAll(validTabs)
    }
    val orderedTabs = visited.toList()
    val activeSlot = orderedTabs.indexOf(activeTab).coerceAtLeast(0)

    val reducedMotion = LocalReducedMotion.current
    val transition = remember { KeepAliveTabTransitionState(activeTab) }
    if (transition.current != activeTab) {
        val prev = transition.current
        transition.current = activeTab
        if (reducedMotion || prev !in visited) {
            transition.outgoing = null
            transition.pendingStart = false
        } else {
            transition.outgoing = prev
            transition.pendingStart = true
            transition.generation++
        }
    }
    if (validTabs != null && transition.outgoing != null && transition.outgoing !in validTabs) {
        transition.outgoing = null
        transition.pendingStart = false
    }

    LaunchedEffect(transition.generation, reducedMotion) {
        if (reducedMotion || transition.outgoing == null) {
            transition.pendingStart = false
            transition.outgoing = null
            transition.progress.snapTo(1f)
            return@LaunchedEffect
        }
        val myGen = transition.generation
        transition.progress.snapTo(0f)
        transition.pendingStart = false
        try {
            transition.progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = if (crossfadeOutgoing) 135 else 110,
                    easing = GaliaisMotion.SnappyEaseOut,
                ),
            )
        } finally {
            if (transition.generation == myGen) {
                transition.outgoing = null
                transition.pendingStart = false
            }
        }
    }

    val outgoingTab = transition.outgoing
    val outgoingSlot = if (outgoingTab != null && outgoingTab != activeTab) orderedTabs.indexOf(outgoingTab) else -1
    val isTransitioning = outgoingSlot >= 0

    val parentPageActive = LocalPageAnimationsActive.current
    Layout(
        modifier = modifier.clipToBounds(),
        content = {
            orderedTabs.forEach { tabKey ->
                key(tabKey) {
                    CompositionLocalProvider(LocalPageAnimationsActive provides (parentPageActive && tabKey == activeTab)) {
                        Box(propagateMinConstraints = true) {
                            content(tabKey)
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val activeMeasurable = measurables.getOrNull(activeSlot)
        val activePlaceable = activeMeasurable?.measure(constraints)
        val outgoingPlaceable = if (crossfadeOutgoing && isTransitioning) measurables.getOrNull(outgoingSlot)?.measure(constraints) else null
        val width = activePlaceable?.width ?: constraints.minWidth
        val height = activePlaceable?.height ?: constraints.minHeight
        layout(width, height) {
            if (isTransitioning && crossfadeOutgoing && outgoingPlaceable != null) {
                outgoingPlaceable.placeRelativeWithLayer(0, 0) {
                    val rawProgress = transition.progress.value
                    val t = if (transition.pendingStart) 0f else rawProgress
                    alpha = computeKeepAliveCrossfadeAlphas(t).first
                }
                activePlaceable?.placeRelativeWithLayer(0, 0) {
                    val rawProgress = transition.progress.value
                    val t = if (transition.pendingStart) 0f else rawProgress
                    alpha = computeKeepAliveCrossfadeAlphas(t).second
                }
            } else if (isTransitioning) {
                activePlaceable?.placeRelativeWithLayer(0, 0) {
                    val rawProgress = transition.progress.value
                    val t = if (transition.pendingStart) 0f else rawProgress
                    alpha = 0.25f + 0.75f * t
                }
            } else {
                activePlaceable?.placeRelative(0, 0)
            }
        }
    }
}

/** 索引重载版保活标签宿主（用于一级底栏等按索引管理的动态槽位）。 */
@Composable
fun KeepAliveTabHost(
    activeTab: Int,
    tabCount: Int,
    modifier: Modifier = Modifier,
    content: @Composable (Int) -> Unit,
) {
    val safeCount = tabCount.coerceAtLeast(1)
    val safeActive = activeTab.coerceIn(0, safeCount - 1)
    val valid = androidx.compose.runtime.remember(safeCount) { (0 until safeCount).toSet() }
    KeepAliveTabHost(
        activeTab = safeActive,
        modifier = modifier,
        validTabs = valid,
        content = content,
    )
}

/** 全站共享线程安全时间格式化池：彻底消除列表滚动/高频重组中反复分配 SimpleDateFormat 带来的 GC 抖动。 */
object UiTimeFormat {
    private val dateIso = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    private val monthDayTime = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    private val monthDayTimeSec = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    private val timeSec = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    private val fullDateTime = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    fun formatDateIso(millis: Long): String = dateIso.get()!!.format(Date(millis))
    fun parseDateIso(day: String): Date? = runCatching { dateIso.get()!!.parse(day) }.getOrNull()
    fun formatMonthDayTime(millis: Long): String = monthDayTime.get()!!.format(Date(millis))
    fun formatMonthDayTimeSec(millis: Long): String = monthDayTimeSec.get()!!.format(Date(millis))
    fun formatTimeSec(millis: Long): String = timeSec.get()!!.format(Date(millis))
    fun formatFullDateTime(millis: Long): String = fullDateTime.get()!!.format(Date(millis))
}

/** 全站统一下拉选择字段（替代 4 种风格分裂的选择框）。 */
@Composable
fun PickerField(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "点击选择",
    enabled: Boolean = true,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label.isNotBlank()) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = G.inkMuted, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = D.fieldShape,
            color = if (enabled) G.surface else G.surfaceSubtle.copy(alpha = 0.62f),
            border = BorderStroke(D.borderWidth, G.borderStrong.copy(alpha = if (enabled) 0.65f else 0.40f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = value.ifBlank { placeholder },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (value.isNotBlank()) G.ink else G.inkSubtle,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(GaliaisIcons.ChevronDown, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** 终端暗色语义令牌：避免浅色主题下默认深墨色 G.accent 在 #0B0E14 黑曜石终端底色上隐身（对比度仅 1.1:1）。 */
internal fun darkTerminalGaliaisColors(): GaliaisColors = galiaisColors(
    com.galiais.agent.engine.ThemeConfig(darkTone = "obsidian", accent = 0xFF7AA2F7L),
    dark = true,
)
