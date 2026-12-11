package com.galiais.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.KeepAliveDiagnostics
import com.galiais.agent.RuntimeKeepAliveManager
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.mobile.SolbraidAccessibilityService
import com.galiais.agent.engine.mobile.SolbraidNotificationListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 系统级保活与低耗能控制中心卡片（双轨：Root chroot 系统级守护 / 免 Root PRoot 极限保活）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RuntimeKeepAliveSection(
    app: GaliaisApplication,
    settings: SettingsState,
    activeMode: String,
    rootAvailable: Boolean?,
    runtimeReady: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diag by app.runtime.keepAlive.collectAsState()
    val notifBound by SolbraidNotificationListenerService.connected.collectAsState()
    val a11yBound by SolbraidAccessibilityService.connected.collectAsState()
    val isProot = activeMode == RUNTIME_MODE_PROOT
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var showDetails by remember { mutableStateOf(false) }
    var confirmPrivAppInstall by remember { mutableStateOf(false) }
    val pickModuleApkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyLabel = "正在校验并暂存新版 APK 到系统模块…"
            val stagedFile = java.io.File(context.cacheDir, "solbraid-sysmod-update.apk")
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        stagedFile.outputStream().use { out -> input.copyTo(out) }
                    } ?: error("无法读取所选 APK 文件")
                    @Suppress("DEPRECATION")
                    val pkgInfo = context.packageManager.getPackageArchiveInfo(stagedFile.absolutePath, 0)
                        ?: error("所选文件不是有效的 Android APK")
                    check(pkgInfo.packageName == context.packageName) {
                        "包名不匹配：期望 ${context.packageName}，实际 ${pkgInfo.packageName}"
                    }
                }
                app.conversations.notify(app.runtime.installSystemModule("privapp", stagedFile.absolutePath))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("通过 APK 更新模块失败：${e.message}")
            } finally {
                runCatching { stagedFile.delete() }
                busyLabel = null
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(activeMode, rootAvailable, runtimeReady) {
        app.runtime.refreshKeepAliveDiagnostics(activeMode)
    }
    DisposableEffect(lifecycleOwner, activeMode) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                app.runtime.refreshKeepAliveDiagnostics(activeMode)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        app.conversations.notify("已复制$label")
    }

    fun launchBatteryExemption() {
        runCatching {
            context.startActivity(RuntimeKeepAliveManager.buildIgnoreBatteryOptimizationsIntent(context))
        }.onFailure {
            runCatching {
                context.startActivity(RuntimeKeepAliveManager.buildBatterySettingsFallbackIntent(context))
            }.onFailure {
                runCatching { context.startActivity(RuntimeKeepAliveManager.buildAppDetailsIntent(context)) }
                    .onFailure { err -> app.conversations.notify("无法打开系统电池设置：${err.message}") }
            }
        }
    }

    SectionLabel("后台保活")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    if (isProot) "PRoot 后台保活" else "Root 后台保活",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                )
                Text(
                    if (isProot) {
                        "配合 Shizuku 或 ADB 调整本应用的电池与后台权限。系统强行停止后需要手动打开应用。"
                    } else {
                        "隔离 Cgroup、调整进程 OOM 优先级并按需持有唤醒锁；空闲时释放本功能持有的唤醒锁与网络锁。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }

            KeepAliveStatusPills(
                diag = diag,
                isProot = isProot,
                rootAvailable = rootAvailable == true,
                systemBound = notifBound || a11yBound,
            )

            if (busyLabel != null) {
                Text(busyLabel!!, style = MaterialTheme.typography.labelSmall, color = G.accent)
            }
            diag.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(err, style = MaterialTheme.typography.labelSmall, color = G.warning)
            }

            if (!isProot) {
                // Root chroot 专属操作与细分开关
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = when {
                            busyLabel != null -> "正在处理…"
                            !settings.chrootSystemHardening -> "启用后台守护"
                            else -> "重新应用守护策略"
                        },
                        icon = GaliaisIcons.ShieldCheck,
                        solid = true,
                        enabled = rootAvailable == true && busyLabel == null,
                        onClick = {
                            scope.launch {
                                busyLabel = "正在应用后台守护策略…"
                                try {
                                    app.settings.setChrootSystemHardening(true)
                                    val msg = app.runtime.setRootSystemHardening(
                                        enabled = true,
                                        disablePhantomKiller = settings.chrootDisablePhantomKiller,
                                        startPowerGuard = settings.chrootPowerGuard,
                                    )
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("应用守护策略失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryPillButton(
                            text = "刷新诊断",
                            icon = GaliaisIcons.Refresh,
                            enabled = busyLabel == null,
                            onClick = { app.runtime.refreshKeepAliveDiagnostics(activeMode) },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = if (diag.ignoringBatteryOptimizations) "电池已豁免" else "电池优化豁免",
                            enabled = busyLabel == null,
                            onClick = ::launchBatteryExemption,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Hairline()

                SettingsToggleRow(
                    title = "进程优先级与 Cgroup 守护",
                    subtitle = "仅在运行时调整宿主与子进程 OOM 及 Cgroup，不修改系统分区；关闭后停止加固（已调整的 Cgroup 不会自动恢复）",
                    checked = settings.chrootSystemHardening,
                    enabled = busyLabel == null,
                    onCheckedChange = { enabled ->
                        app.settings.setChrootSystemHardening(enabled)
                        if (rootAvailable == true) {
                            scope.launch {
                                busyLabel = if (enabled) "正在启用守护…" else "正在关闭守护并恢复默认…"
                                try {
                                    val msg = app.runtime.setRootSystemHardening(
                                        enabled = enabled,
                                        disablePhantomKiller = settings.chrootDisablePhantomKiller,
                                        startPowerGuard = settings.chrootPowerGuard,
                                    )
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("切换守护状态失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Cpu,
                )
                Hairline()
                SettingsToggleRow(
                    title = "按需唤醒锁守卫",
                    subtitle = "空闲时休眠；后台任务运行期间持有内核 WakeLock，结束后立即释放",
                    checked = settings.chrootPowerGuard,
                    enabled = busyLabel == null,
                    onCheckedChange = { enabled ->
                        app.settings.setChrootPowerGuard(enabled)
                        if (rootAvailable == true) {
                            scope.launch {
                                busyLabel = if (enabled) "正在启动守卫…" else "正在停止守卫…"
                                try {
                                    app.runtime.setRootPowerGuard(enabled)
                                    app.conversations.notify(if (enabled) "守卫已启动" else "守卫已停止")
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("切换守卫失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Layers,
                )
                Hairline()
                SettingsToggleRow(
                    title = "解除 Android 12+ 幻影进程上限",
                    subtitle = "影响整机后台子进程策略，关闭后恢复修改前的设置",
                    checked = settings.chrootDisablePhantomKiller,
                    enabled = busyLabel == null,
                    onCheckedChange = { disable ->
                        app.settings.setChrootDisablePhantomKiller(disable)
                        if (rootAvailable == true) {
                            scope.launch {
                                busyLabel = if (disable) "正在解除幻影进程上限…" else "正在恢复原有策略…"
                                try {
                                    val msg = app.runtime.setPhantomKillerRoot(disable)
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("更新幻影进程策略失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Terminal,
                )
                Hairline()
                SettingsToggleRow(
                    title = if (diag.bootDirAvailable) "开机自启脚本 (service.d)" else "开机自动恢复",
                    subtitle = if (diag.bootDirAvailable) {
                        if (diag.bootScriptInstalled) "已安装 /data/adb/service.d/99-solbraid-chroot.sh"
                        else "安装 service.d 开机脚本，重启后自动初始化运行环境"
                    } else {
                        "重启手机后自动恢复保活策略并尝试拉起环境"
                    },
                    checked = if (diag.bootDirAvailable) diag.bootScriptInstalled else settings.bootAutoStartRuntime,
                    enabled = busyLabel == null && rootAvailable == true,
                    onCheckedChange = { enable ->
                        app.settings.setBootAutoStartRuntime(enable)
                        if (diag.bootDirAvailable) {
                            scope.launch {
                                busyLabel = if (enable) "正在安装开机脚本…" else "正在卸载开机脚本…"
                                try {
                                    val msg = app.runtime.setRootBootScript(enable)
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("更新开机脚本失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Server,
                )
                if (diag.modulesDirAvailable) {
                    Hairline()
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "系统化常驻模块 (Magisk / KernelSU)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = G.ink,
                            )
                            Text(
                                when {
                                    diag.isSystemApp && diag.isPersistentApp ->
                                        "当前已作为系统常驻应用运行（/system/priv-app）；系统常驻模式通过模块更新，重启后生效。"
                                    diag.systemModuleInstalled && diag.systemModuleMode == "privapp" ->
                                        "已安装系统应用模块（priv-app 与系统白名单），重启设备后生效；标记卸载后重启生效。"
                                    diag.systemModuleInstalled ->
                                        "已安装系统白名单模块（/system/etc/sysconfig），重启设备后生效。"
                                    diag.systemModulePendingRemove ->
                                        "已标记卸载模块，重启后生效。"
                                    else ->
                                        "通过 Systemless 模块挂载系统白名单或 priv-app（不修改只读分区）。模块安装或卸载后需重启生效；启动异常时需在安全模式或 Root 管理器中禁用或移除模块。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = G.inkMuted,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CompactActionButton(
                                text = if (diag.systemModuleInstalled && diag.systemModuleMode == "whitelist") "更新系统白名单" else "安装系统白名单",
                                tonal = diag.systemModuleInstalled && diag.systemModuleMode == "whitelist",
                                enabled = busyLabel == null && rootAvailable == true,
                                onClick = {
                                    scope.launch {
                                        busyLabel = "正在安装系统白名单模块…"
                                        try {
                                            app.conversations.notify(app.runtime.installSystemModule("whitelist"))
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            app.conversations.notify("安装失败：${e.message}")
                                        } finally {
                                            busyLabel = null
                                        }
                                    }
                                },
                            )
                            CompactActionButton(
                                text = if (diag.systemModuleInstalled && diag.systemModuleMode == "privapp") "刷新系统应用模块" else "安装系统应用模块",
                                primary = !(diag.systemModuleInstalled && diag.systemModuleMode == "privapp"),
                                tonal = diag.systemModuleInstalled && diag.systemModuleMode == "privapp",
                                enabled = busyLabel == null && rootAvailable == true,
                                onClick = { confirmPrivAppInstall = true },
                            )
                            if (diag.isSystemApp || (diag.systemModuleInstalled && diag.systemModuleMode == "privapp")) {
                                CompactActionButton(
                                    text = "从 APK 更新模块",
                                    enabled = busyLabel == null && rootAvailable == true,
                                    onClick = { pickModuleApkLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                                )
                            }
                            if (diag.systemModuleInstalled || diag.isSystemApp || diag.systemWhitelistMounted) {
                                CompactActionButton(
                                    text = "卸载模块",
                                    danger = true,
                                    enabled = busyLabel == null && rootAvailable == true,
                                    onClick = {
                                        scope.launch {
                                            busyLabel = "正在卸载系统化模块…"
                                            try {
                                                app.conversations.notify(app.runtime.removeSystemModule())
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (e: Exception) {
                                                app.conversations.notify("卸载失败：${e.message}")
                                            } finally {
                                                busyLabel = null
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                // 免 Root PRoot 保活操作区
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val primaryText = when {
                        !diag.ignoringBatteryOptimizations -> "豁免系统电池优化"
                        diag.shizukuReady -> "通过 Shizuku 配置后台权限"
                        else -> "打开应用电池与后台权限设置"
                    }
                    PrimaryPillButton(
                        text = if (busyLabel != null) "正在应用…" else primaryText,
                        solid = true,
                        enabled = busyLabel == null,
                        onClick = {
                            when {
                                !diag.ignoringBatteryOptimizations -> launchBatteryExemption()
                                diag.shizukuReady -> {
                                    scope.launch {
                                        busyLabel = "正在调整本应用的电池与后台权限…"
                                        try {
                                            val msg = app.runtime.applyProotShizukuBoost()
                                            app.conversations.notify(msg)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            app.conversations.notify("Shizuku 加固失败：${e.message}")
                                        } finally {
                                            busyLabel = null
                                        }
                                    }
                                }
                                else -> runCatching { context.startActivity(RuntimeKeepAliveManager.buildAppDetailsIntent(context)) }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (diag.shizukuReady && !diag.ignoringBatteryOptimizations) {
                            SecondaryPillButton(
                                text = "Shizuku 配置",
                                enabled = busyLabel == null,
                                onClick = {
                                    scope.launch {
                                        busyLabel = "正在通过 Shizuku 配置权限…"
                                        try {
                                            app.conversations.notify(app.runtime.applyProotShizukuBoost())
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            app.conversations.notify("Shizuku 配置失败：${e.message}")
                                        } finally {
                                            busyLabel = null
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        } else if (diag.shizukuInstalled && !diag.shizukuReady) {
                            SecondaryPillButton(
                                text = "授权 Shizuku",
                                enabled = busyLabel == null,
                                onClick = {
                                    if (!app.mobileUse.requestShizukuPermission()) {
                                        app.conversations.notify("请先在 Shizuku 中开启无线调试服务后再授权")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        SecondaryPillButton(
                            text = "复制 ADB 命令",
                            enabled = busyLabel == null,
                            onClick = { copyText("ADB 权限命令", RuntimeKeepAliveManager.adbShellBoostCommand(context.packageName)) },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "刷新诊断",
                            enabled = busyLabel == null,
                            onClick = { app.runtime.refreshKeepAliveDiagnostics(activeMode) },
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                }

                Hairline()
                SettingsToggleRow(
                    title = "开机自动恢复",
                    subtitle = "重启后尝试恢复 PRoot；受系统限制时发送通知提醒打开",
                    checked = settings.bootAutoStartRuntime,
                    onCheckedChange = app.settings::setBootAutoStartRuntime,
                    icon = GaliaisIcons.Server,
                )
            }

            // 后台运行与系统设置快捷入口（Root 与 PRoot 通用）
            Hairline()
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "后台运行设置",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                    )
                    Text(
                        "后台行为取决于系统设置；设为无限制电池策略可降低被终止的概率。通知使用权和无障碍服务用于相应操控功能。",
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactActionButton(
                        text = if (notifBound) "通知使用权（已开）" else "通知使用权",
                        tonal = notifBound,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.onFailure { err -> app.conversations.notify("无法打开通知使用权设置：${err.message}") }
                        },
                    )
                    CompactActionButton(
                        text = if (a11yBound) "无障碍服务（已开）" else "无障碍服务",
                        tonal = a11yBound,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.onFailure { err -> app.conversations.notify("无法打开无障碍设置：${err.message}") }
                        },
                    )
                    CompactActionButton(
                        text = "应用后台与电池",
                        onClick = {
                            runCatching {
                                context.startActivity(RuntimeKeepAliveManager.buildAppDetailsIntent(context))
                            }.onFailure { err -> app.conversations.notify("无法打开应用详情：${err.message}") }
                        },
                    )
                }
            }

            // 可折叠底层实时状态与指引
            Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showDetails = !showDetails }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    if (isProot) "查看说明与 ADB 命令" else "查看进程与内存状态（${diag.liveCount} 通道）",
                    style = MaterialTheme.typography.labelMedium,
                    color = G.inkMuted,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                AnimatedChevron(expanded = showDetails, tint = G.inkSubtle, size = 14.dp)
            }
            AnimatedExpandable(expanded = showDetails) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    shape = D.shape(10.dp),
                    color = G.surfaceSubtle,
                ) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!isProot) {
                            val wlText = when {
                                diag.kernelWakelockHeld -> "已持有（活跃通道：${diag.activeTurnChannels.ifBlank { "运行中" }}）"
                                diag.guardRunning -> "空闲待命（未持锁 · PID ${diag.guardPid}）"
                                else -> "未运行"
                            }
                            Text("唤醒锁守卫：$wlText", style = MaterialTheme.typography.labelSmall, color = G.ink)
                            val hostStatus = if (!diag.systemHardeningEnabled) {
                                "已关闭（OOM ${diag.appOomScoreAdj}）"
                            } else if (diag.appProcessHardened) {
                                "已启用（PID ${diag.appPid} · OOM ${diag.appOomScoreAdj}）"
                            } else {
                                "未生效（PID ${diag.appPid} · OOM ${diag.appOomScoreAdj}）"
                            }
                            Text("宿主状态：$hostStatus", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            val sysState = when {
                                diag.isSystemApp && diag.isPersistentApp -> "系统常驻应用（FLAG_SYSTEM + PERSISTENT）"
                                diag.isSystemApp -> "系统应用（FLAG_SYSTEM）"
                                diag.systemWhitelistMounted -> "系统白名单已挂载"
                                diag.systemModuleInstalled -> "模块已安装（${diag.systemModuleMode}，待重启生效）"
                                else -> "普通用户应用"
                            }
                            Text("系统化状态：$sysState", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            if (diag.sampleCgroup.isNotBlank()) {
                                Text("守护 Cgroup：${diag.sampleCgroup}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                            }
                            if (diag.channels.isEmpty()) {
                                Text("当前尚无运行中的 chroot 守护通道。", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            } else {
                                Text(
                                    "活跃通道总内存：${String.format(Locale.US, "%.1f MB", diag.totalRssMb)}",
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    color = G.accent,
                                )
                                diag.channels.forEach { ch ->
                                    Text(
                                        "${ch.name} · PID ${ch.pid} · OOM ${ch.oomScoreAdj} · ${String.format(Locale.US, "%.1f MB", ch.rssMb)} · ${if (ch.escaped) "已隔离" else "默认组"}",
                                        fontFamily = Mono,
                                        fontSize = 11.sp,
                                        color = G.inkMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        } else {
                            Text(
                                "• 空闲时释放本功能持有的唤醒锁与网络锁。\n" +
                                    "• 建议在「最近任务」锁定 Solbraid，并将电池策略设为「无限制」。\n" +
                                    "• 连接 USB 调试后可执行下方命令配置本应用的电池与后台权限：",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.inkMuted,
                            )
                            Text(
                                RuntimeKeepAliveManager.adbShellBoostCommand(context.packageName),
                                fontFamily = Mono,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = G.ink,
                            )
                        }
                    }
                }
            }
        }
    }
    if (confirmPrivAppInstall) {
        GaliaisAlertDialog(
            title = "安装系统应用模块",
            onDismissRequest = { confirmPrivAppInstall = false },
            confirmText = "安装模块",
            onConfirm = {
                confirmPrivAppInstall = false
                scope.launch {
                    busyLabel = "正在写入 Systemless 系统应用模块…"
                    try {
                        app.conversations.notify(app.runtime.installSystemModule("privapp"))
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("安装失败：${e.message}")
                    } finally {
                        busyLabel = null
                    }
                }
            },
        ) {
            Text(
                "将在 /data/adb/modules/solbraid_systemize（已挂载时写入 modules_update）生成 Systemless 模块，挂载系统 Doze 白名单、权限配置并将当前 APK 及可执行原生组件放入 /system/priv-app/Solbraid（重启后生效）。",
                style = MaterialTheme.typography.bodySmall,
                color = G.ink,
            )
            Text(
                "注意事项：系统常驻模式启用后，Android 会禁止普通覆盖安装更新；升级新版请使用「从 APK 更新模块」并重启生效，或先标记卸载重启后再常规安装。启动异常时请在安全模式或 Root 管理器中禁用或移除模块。",
                style = MaterialTheme.typography.labelSmall,
                color = G.inkMuted,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeepAliveStatusPills(
    diag: KeepAliveDiagnostics,
    isProot: Boolean,
    rootAvailable: Boolean,
    systemBound: Boolean,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (diag.isSystemApp && diag.isPersistentApp) {
            TagPill("系统常驻应用", fg = G.success, bg = G.successTint)
        } else if (diag.isSystemApp) {
            TagPill("系统应用", fg = G.success, bg = G.successTint)
        } else if (diag.systemWhitelistMounted) {
            TagPill("系统白名单生效", fg = G.success, bg = G.successTint)
        } else if (diag.systemModuleInstalled) {
            TagPill(
                text = if (diag.systemModuleMode == "privapp") "系统模块待重启" else "白名单待重启",
                fg = G.accent,
                bg = G.accentContainer,
            )
        }
        if (systemBound) {
            TagPill("系统服务已绑定", fg = G.success, bg = G.successTint)
        }
        if (!isProot) {
            val statusFailed = !diag.error.isNullOrBlank()
            if (statusFailed) {
                TagPill("Root 状态异常", fg = G.warning, bg = G.warningTint)
                TagPill(
                    text = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) "Doze 已豁免" else "Doze 未豁免",
                    fg = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) G.success else G.warning,
                    bg = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) G.successTint else G.warningTint,
                )
            } else {
                TagPill(
                    text = when {
                        !diag.systemHardeningEnabled -> "守护已关"
                        diag.appProcessHardened -> "宿主 OOM ${diag.appOomScoreAdj}"
                        else -> "守护待生效"
                    },
                    fg = if (!diag.systemHardeningEnabled) G.inkMuted else if (diag.appProcessHardened) G.success else G.warning,
                    bg = if (!diag.systemHardeningEnabled) G.surfaceSubtle else if (diag.appProcessHardened) G.successTint else G.warningTint,
                )
                if (diag.bootCircuitTripped) {
                    TagPill(
                        text = "开机脚本已暂停",
                        fg = G.warning,
                        bg = G.warningTint,
                    )
                }
                val cgOk = diag.cgroupEscaped
                TagPill(
                    text = if (diag.liveCount == 0) "Cgroup 就绪" else if (cgOk) "Cgroup 已隔离" else "Cgroup 默认",
                    fg = if (cgOk) G.success else if (diag.liveCount == 0) G.inkMuted else G.warning,
                    bg = if (cgOk) G.successTint else if (diag.liveCount == 0) G.surfaceSubtle else G.warningTint,
                )
                val oomOk = diag.oomProtected
                TagPill(
                    text = if (diag.liveCount == 0) "OOM 待启动" else if (oomOk) "子进程 OOM 保护" else "子进程默认 OOM",
                    fg = if (oomOk) G.success else if (diag.liveCount == 0) G.inkMuted else G.warning,
                    bg = if (oomOk) G.successTint else if (diag.liveCount == 0) G.surfaceSubtle else G.warningTint,
                )
                TagPill(
                    text = when {
                        diag.kernelWakelockHeld -> "持锁运行"
                        diag.guardRunning -> "守卫待命"
                        rootAvailable -> "守卫未启动"
                        else -> "需 Root 权限"
                    },
                    fg = if (diag.kernelWakelockHeld) G.accent else if (diag.guardRunning) G.success else G.inkMuted,
                    bg = if (diag.kernelWakelockHeld) G.accentContainer else if (diag.guardRunning) G.successTint else G.surfaceSubtle,
                )
                TagPill(
                    text = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) "Doze 已豁免" else "Doze 未豁免",
                    fg = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) G.success else G.warning,
                    bg = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) G.successTint else G.warningTint,
                )
                if (diag.phantomKillerExempt != null) {
                    TagPill(
                        text = if (diag.phantomKillerExempt) "幻影进程已解除" else "幻影进程受限",
                        fg = if (diag.phantomKillerExempt) G.success else G.inkMuted,
                        bg = if (diag.phantomKillerExempt) G.successTint else G.surfaceSubtle,
                    )
                }
                if (diag.bootScriptInstalled) {
                    TagPill("service.d 已安装", fg = G.accent, bg = G.accentContainer)
                }
            }
        } else {
            TagPill(
                text = if (diag.ignoringBatteryOptimizations) "电池优化已豁免" else "受电池优化限制",
                fg = if (diag.ignoringBatteryOptimizations) G.success else G.warning,
                bg = if (diag.ignoringBatteryOptimizations) G.successTint else G.warningTint,
            )
            TagPill(
                text = if (diag.backgroundRestricted) "后台受限" else "允许后台运行",
                fg = if (diag.backgroundRestricted) G.danger else G.success,
                bg = if (diag.backgroundRestricted) G.dangerTint else G.successTint,
            )
            TagPill("START_STICKY", fg = G.accent, bg = G.accentContainer)
            if (diag.shizukuReady) {
                TagPill("Shizuku 已就绪", fg = G.success, bg = G.successTint)
            } else if (diag.shizukuInstalled) {
                TagPill("Shizuku 待授权", fg = G.warning, bg = G.warningTint)
            }
            if (diag.phantomKillerExempt != null) {
                TagPill(
                    text = if (diag.phantomKillerExempt) "幻影进程已解除" else "幻影进程受限",
                    fg = if (diag.phantomKillerExempt) G.success else G.warning,
                    bg = if (diag.phantomKillerExempt) G.successTint else G.warningTint,
                )
            }
            if (diag.androidWakeLockHeld || diag.wifiLockHeld) {
                TagPill("持锁中", fg = G.accent, bg = G.accentContainer)
            } else {
                TagPill("空闲", fg = G.success, bg = G.successTint)
            }
        }
    }
}
