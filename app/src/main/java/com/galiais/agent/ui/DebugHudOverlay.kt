package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.debug.DebugMetricSnapshot
import com.galiais.agent.engine.debug.DebugWiretap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 可选的应用内轻量开发性能/功耗角标 HUD：
 * - 仅在 `settings.debugHudEnabled == true` 时挂载，关闭时零重组、零耗电；
 * - 仅在 `Lifecycle.State.RESUMED` 期间以 1.2s 低频采集，退后台自动 0 唤醒；
 * - 支持自由拖动位置，点击直达调试工具箱。
 */
@Composable
fun DebugHudOverlay(
    app: GaliaisApplication,
    onOpenDebugToolbox: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val wiretapOn by DebugWiretap.enabledFlow.collectAsState()
    val wiretapEntries by DebugWiretap.entriesFlow.collectAsState()
    var metrics by remember { mutableStateOf<DebugMetricSnapshot?>(null) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                metrics = withContext(Dispatchers.IO) {
                    runCatching { app.debugToolbox.collectAndroidMetricsSync() }.getOrNull()
                }
                delay(1200L)
            }
        }
    }

    val m = metrics
    val maText = m?.batteryCurrentMa?.let { v ->
        val sign = if (v >= 0f) "+" else ""
        "$sign%.0fmA".format(Locale.US, v)
    } ?: "--mA"
    val tempText = m?.batteryTempC?.let { "%.1f°".format(Locale.US, it) } ?: ""
    val tierText = m?.refreshTier?.take(4) ?: "IDLE"
    val memText = m?.memUsedMb?.let { "${it}M" } ?: ""
    val dotColor = when {
        (m?.batteryTempC ?: 0f) >= 43f -> G.danger
        m?.batteryCharging == true -> G.success
        else -> G.accent
    }

    Surface(
        modifier = modifier
            .statusBarsPadding()
            .padding(top = 6.dp, end = 8.dp)
            .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    offsetX += dragAmount.x
                    offsetY += dragAmount.y
                }
            },
        shape = D.chipShape,
        color = G.surfaceElevated.copy(alpha = 0.92f),
        border = BorderStroke(0.75.dp, G.borderStrong),
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .clickable(onClick = onOpenDebugToolbox)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
            Text(
                text = buildString {
                    append(maText)
                    if (tempText.isNotEmpty()) append(" $tempText")
                    append(" · ").append(tierText)
                    if (memText.isNotEmpty()) append(" · ").append(memText)
                    if (wiretapOn) append(" · RPC:${wiretapEntries.size}")
                },
                fontFamily = Mono,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                color = G.ink,
                maxLines = 1,
            )
            Icon(
                imageVector = GaliaisIcons.Close,
                contentDescription = "关闭调试浮窗",
                tint = G.inkMuted,
                modifier = Modifier
                    .size(12.dp)
                    .clickable { app.settings.setDebugHudEnabled(false) },
            )
        }
    }
}
