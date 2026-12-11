package com.galiais.agent.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ACCESSIBILITY
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_AUTO
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_SHIZUKU
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_BALANCED
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_STRICT
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_UNRESTRICTED
import com.galiais.agent.engine.mobile.MobileBackendKind
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.SolbraidAccessibilityService
import com.galiais.agent.engine.mobile.SolbraidNotificationListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Mobile-Use 双模式 AI 手机操控配置与现场自检中心（支持 Root/chroot 与 免 Root PRoot/无障碍双引擎）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileUseSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by app.settings.state.collectAsState()
    val stopping by app.mobileUse.stopping.collectAsState()
    val status by app.mobileUse.status.collectAsState()
    val rootAvail by app.runtime.rootAvailable.collectAsState()
    val a11yConn by SolbraidAccessibilityService.connected.collectAsState()
    val notifConn by SolbraidNotificationListenerService.connected.collectAsState()
    val shizukuSt by app.mobileUse.shizuku.status.collectAsState()
    val scope = rememberCoroutineScope()

    val cfg = settings.mobileUse
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var testSummary by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cfg, rootAvail, a11yConn, notifConn, shizukuSt, settings.effectiveRuntimeMode) {
        if (rootAvail == null) app.runtime.probeRoot()
        app.mobileUse.refreshStatus()
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                app.mobileUse.refreshStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun updateCfg(next: MobileUseConfig, toast: String? = null) {
        runCatching {
            app.settings.setMobileUseConfig(next.validated())
            app.mobileUse.refreshStatus()
            if (!toast.isNullOrBlank()) app.conversations.notify(toast)
        }.onFailure {
            app.conversations.notify("保存失败：${it.message}")
        }
    }

    SubPageScaffold(title = "手机操控", onBack = onBack, snackbar = snackbar, loading = busyLabel != null) {
        // 1. 急停状态卡（熔断时优先置顶）
        if (status.emergencyStopped) {
            CrispCard(
                background = G.dangerTint,
                borderColor = G.danger.copy(alpha = 0.55f),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (stopping) "正在停止" else "已停止手机操控", style = MaterialTheme.typography.titleSmall, color = G.danger, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (stopping) "等待驱动退出当前操作。" else "已暂停截屏、点击、滑动和输入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.ink,
                    )
                    PrimaryPillButton("恢复操控", enabled = !stopping, onClick = {
                        app.mobileUse.resumeFromEmergencyStop()
                        app.conversations.notify("已恢复 AI 手机操控")
                    })
                }
            }
        }

        // 2. 总开关与当前生效双后端卡片
        val ready = cfg.enabled && !status.emergencyStopped && status.activeBackend != MobileBackendKind.NONE && (cfg.allowForeground || status.displaySupported)
        val modeLabel = if (settings.effectiveRuntimeMode == RUNTIME_MODE_PROOT) "免 Root（PRoot）" else "Root（chroot）"
        CrispCard(
            background = if (ready) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (ready) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TagPill(
                        text = when {
                            !cfg.enabled -> "已关闭"
                            stopping -> "正在停止"
                            status.emergencyStopped -> "已停止"
                            ready -> "已就绪 · ${status.activeBackend.label}"
                            !cfg.allowForeground && android.os.Build.VERSION.SDK_INT < 34 -> "当前系统不支持独立副屏"
                            !cfg.allowForeground -> "副屏需要 Root 或 Shizuku"
                            else -> "待授权驱动"
                        },
                        fg = if (ready) G.success else G.warning,
                        bg = if (ready) G.successTint else G.warningTint,
                    )
                    TagPill(text = "运行模式：$modeLabel", fg = G.accent, bg = G.accentContainer)
                }
                SettingsToggleRow(
                    title = "允许 AI 操控手机",
                    subtitle = "按授权权限读取屏幕、操作应用与剪贴板",
                    checked = cfg.enabled,
                    onCheckedChange = { enabled -> updateCfg(cfg.copy(enabled = enabled)) },
                    icon = GaliaisIcons.Smartphone,
                )
                SettingsToggleRow(title = "控制当前屏幕", subtitle = "关闭则使用独立副屏（需 Android 14+ 且 Root/Shizuku）", checked = cfg.allowForeground,
                    onCheckedChange = { updateCfg(cfg.copy(allowForeground = it)) })
            }
        }

        // 3. 三级后端与扩展权限状态
        SectionLabel("驱动与权限")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val items = listOf(
                    Triple(
                        "Root 驱动",
                        status.rootAvailable,
                        if (status.rootAvailable) "已获得 Root 权限" else "未获得 Root 权限",
                    ),
                    Triple(
                        "Shizuku",
                        status.shizukuAlive && status.shizukuGranted,
                        when {
                            status.shizukuAlive && status.shizukuGranted -> "已授权（UID ${status.shizukuUid}）"
                            status.shizukuAlive -> "服务已启动，等待授权"
                            status.shizukuInstalled -> "已安装，请打开 Shizuku 启动服务"
                            else -> "未安装"
                        },
                    ),
                    Triple(
                        "无障碍服务",
                        status.accessibilityConnected,
                        when {
                            status.accessibilityConnected -> "已连接（截屏需 Android 11+）"
                            status.accessibilitySettingEnabled -> "正在重连，持续失败请重新开启"
                            else -> "请在系统设置中开启无障碍服务"
                        },
                    ),
                    Triple(
                        "通知读取与回复",
                        status.notificationListenerConnected,
                        when {
                            status.notificationListenerConnected -> "已连接，可读取通知、验证码并回复"
                            status.rootAvailable || (status.shizukuAlive && status.shizukuGranted) -> "未开启，可点击下方授权"
                            else -> "未开启，请前往系统设置授权"
                        },
                    ),
                    Triple(
                        "悬浮急停与系统设置",
                        status.accessibilityConnected || status.overlayPermissionGranted,
                        buildString {
                            append(
                                when {
                                    status.accessibilityConnected -> "胶囊就绪（无障碍浮层）"
                                    status.overlayPermissionGranted -> "胶囊就绪（悬浮窗）"
                                    else -> "通知栏急停常驻"
                                },
                            )
                            append(" · 系统设置写入：")
                            append(if (status.writeSettingsGranted || status.rootAvailable) "已就绪" else "未授权（可选）")
                        },
                    ),
                )
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        items.forEach { (title, ok, detail) ->
                            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusGlyph(
                                    visual = if (ok) StatusVisual.SUCCESS else StatusVisual.WARNING,
                                    color = if (ok) G.success else G.warning,
                                    size = 15.5.dp,
                                    modifier = Modifier.padding(top = 1.dp),
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(title, style = MaterialTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.Medium)
                                    Text(detail, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                        }
                    }
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = if (status.accessibilityConnected) "管理无障碍服务" else "开启免 Root 无障碍",
                            solid = !status.accessibilityConnected,
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }.onFailure { app.conversations.notify("无法打开无障碍设置：${it.message}") }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (status.shizukuAlive && !status.shizukuGranted) {
                            PrimaryPillButton(
                                text = "授权 Shizuku",
                                onClick = {
                                    if (!app.mobileUse.requestShizukuPermission()) {
                                        app.conversations.notify("无法发起 Shizuku 授权，请确认 Shizuku 版本 >= v11")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            SecondaryPillButton(
                                text = "刷新状态",
                                onClick = {
                                    app.runtime.probeRoot(force = true)
                                    app.mobileUse.refreshStatus()
                                },
                            )
                        }
                    }
                    val hasOptionalActions = !status.notificationListenerConnected ||
                        (!status.writeSettingsGranted && !status.rootAvailable) ||
                        (!status.overlayPermissionGranted && !status.accessibilityConnected) ||
                        (status.shizukuAlive && !status.shizukuGranted)
                    if (hasOptionalActions) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (!status.notificationListenerConnected) {
                                CompactActionButton(
                                    text = if (status.rootAvailable || (status.shizukuAlive && status.shizukuGranted)) "授权通知监听" else "开启通知使用权",
                                    tonal = true,
                                    onClick = {
                                        if (status.rootAvailable || (status.shizukuAlive && status.shizukuGranted)) {
                                            scope.launch {
                                                runCatching {
                                                    app.mobileUse.execute("notification", JSONObject().put("operation", "auto_grant"))
                                                    app.conversations.notify("已自动开启通知监听服务")
                                                }.onFailure { app.conversations.notify("自动授权失败：${it.message}") }
                                            }
                                        } else {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            }.onFailure { app.conversations.notify("无法打开通知使用权设置：${it.message}") }
                                        }
                                    },
                                )
                            }
                            if (!status.writeSettingsGranted && !status.rootAvailable) {
                                CompactActionButton(
                                    text = "系统设置写入",
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }.onFailure { app.conversations.notify("无法打开系统设置写入页：${it.message}") }
                                    },
                                )
                            }
                            if (!status.overlayPermissionGranted && !status.accessibilityConnected) {
                                CompactActionButton(
                                    text = "授予悬浮窗",
                                    onClick = {
                                        runCatching {
                                            val intent = Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(intent)
                                        }.onFailure { app.conversations.notify("无法打开悬浮窗设置：${it.message}") }
                                    },
                                )
                            }
                            if (status.shizukuAlive && !status.shizukuGranted) {
                                CompactActionButton(
                                    text = "刷新状态",
                                    onClick = {
                                        app.runtime.probeRoot(force = true)
                                        app.mobileUse.refreshStatus()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. 驱动与操作限制策略
        SectionLabel("驱动与操作限制")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("首选驱动", style = MaterialTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        MOBILE_BACKEND_AUTO to "自动路由",
                        MOBILE_BACKEND_ROOT to "Root",
                        MOBILE_BACKEND_SHIZUKU to "Shizuku",
                        MOBILE_BACKEND_ACCESSIBILITY to "无障碍",
                    ),
                    selected = cfg.preferredBackend,
                    onSelect = { updateCfg(cfg.copy(preferredBackend = it)) },
                )
                Text(
                    "自动选择可用驱动；副屏需 Root 或 Shizuku。",
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                Text("敏感界面操作", style = MaterialTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        MOBILE_SAFETY_BALANCED to "标准保护",
                        MOBILE_SAFETY_STRICT to "严格确认",
                        MOBILE_SAFETY_UNRESTRICTED to "自由执行",
                    ),
                    selected = cfg.safetyMode,
                    onSelect = { updateCfg(cfg.copy(safetyMode = it)) },
                )
                Text(
                    when (cfg.safetyMode) {
                        MOBILE_SAFETY_STRICT -> "所有交互操作均需逐次确认。"
                        MOBILE_SAFETY_UNRESTRICTED -> "允许操作安装器与权限弹窗，可随时急停。"
                        else -> "自动拦截支付、银行、安装器与授权界面。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                SettingsToggleRow(
                    title = "允许读取与回复通知",
                    subtitle = "可读取通知、提取验证码并直接回复",
                    checked = cfg.allowNotifications,
                    onCheckedChange = { updateCfg(cfg.copy(allowNotifications = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "允许执行系统命令",
                    subtitle = "需 Root/Shizuku，可读写日志、系统设置与 Shell",
                    checked = cfg.allowHostShell,
                    onCheckedChange = { updateCfg(cfg.copy(allowHostShell = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "显示悬浮急停按钮",
                    subtitle = "操作时右上角显示急停胶囊，通知栏常驻停止按钮",
                    checked = cfg.showOverlayPill,
                    onCheckedChange = { updateCfg(cfg.copy(showOverlayPill = it)) },
                )
                Hairline()
                Text("截屏最大宽度", style = MaterialTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(540 to "540px · 省流", 720 to "720px · 均衡", 1080 to "1080px · 高清").forEach { (w, lbl) ->
                        SelectableChip(
                            text = lbl,
                            selected = cfg.screenshotMaxWidth == w,
                            onClick = { updateCfg(cfg.copy(screenshotMaxWidth = w)) },
                        )
                    }
                }
            }
        }

        // 5. 现场烟测与一键急停演练
        SectionLabel("连接检查与急停")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = if (!cfg.allowForeground && status.displayId == null) "等待副屏应用启动" else "检查截屏与控件",
                        enabled = ready && busyLabel == null && (cfg.allowForeground || status.displayId != null),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                busyLabel = "正在通过 ${status.activeBackend.label} 执行截屏与 UI 树自检…"
                                try {
                                    val shot = app.mobileUse.execute("screenshot", JSONObject().put("includeImage", false).put("displayId", status.displayId))
                                    val tree = app.mobileUse.execute("ui_tree", JSONObject().put("maxNodes", 80).put("displayId", status.displayId))
                                    testSummary = buildString {
                                        appendLine("驱动后端：${shot.optString("backend")}（运行模式：${settings.effectiveRuntimeMode}）")
                                        appendLine("屏幕尺寸：${shot.optInt("screenWidth")}×${shot.optInt("screenHeight")} → 压缩 ${shot.optInt("width")}×${shot.optInt("height")}（${shot.optInt("bytes") / 1024} KB）")
                                        appendLine("容器截屏路径：${shot.optString("guestPath")}")
                                        append("前台应用：${tree.optString("packageName").ifBlank { "未知" }} · 识别到 ${tree.optInt("nodeCount")} 个可交互/文本节点")
                                    }
                                    app.conversations.notify("手机操控检查通过")
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    testSummary = "自检失败：${e.message}"
                                    app.conversations.notify("自检失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                    )
                    if (!status.emergencyStopped) {
                        SecondaryPillButton(
                            text = "立即停止",
                            danger = true,
                            onClick = {
                                app.mobileUse.triggerEmergencyStop()
                            },
                        )
                    }
                }
                if (!testSummary.isNullOrBlank()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            testSummary!!,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = Mono,
                            color = G.inkMuted,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}
