package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.SELF_BUILD_HEAP_OPTIONS
import com.galiais.agent.engine.SelfBuildConfig
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.engine.mobile.watchdogPhaseLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 本机纯本地 ARM64 APK 自迭代配置与运维中心：默认关闭，全部权限护栏、目录、构建与看门狗参数完全自由配置。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SelfBuildSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()

    val saved = settings.selfBuild
    var repoDir by remember(saved.repoDir) { mutableStateOf(saved.repoDir) }
    var androidHome by remember(saved.androidHome) { mutableStateOf(saved.androidHome) }
    var javaHome by remember(saved.javaHome) { mutableStateOf(saved.javaHome) }
    var aapt2Path by remember(saved.aapt2Path) { mutableStateOf(saved.aapt2Path) }
    var signingPropertiesPath by remember(saved.signingPropertiesPath) { mutableStateOf(saved.signingPropertiesPath) }
    var timeoutText by remember(saved.watchdogTimeoutSec) { mutableStateOf(saved.watchdogTimeoutSec.toString()) }
    var customGradleArgs by remember(saved.customGradleArgs) { mutableStateOf(saved.customGradleArgs) }

    var statusJson by remember { mutableStateOf<JSONObject?>(null) }
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var lastApkPath by remember { mutableStateOf<String?>(null) }
    var lastOutputTail by remember { mutableStateOf<String?>(null) }
    var confirmDialog by remember { mutableStateOf<String?>(null) }
    var showWatchdogLog by remember { mutableStateOf(false) }

    fun persistAndSync(next: SelfBuildConfig, toast: String? = null) {
        try {
            val validated = next.validated()
            app.settings.setSelfBuildConfig(validated)
            scope.launch {
                runCatching { app.conversations.syncSelfBuildConfigNow() }
                    .onFailure { if (runtime.ready && app.runtime.hubAvailable) app.conversations.notify("已保存本地设置，但同步运行环境失败：${it.message}") }
            }
            if (!toast.isNullOrBlank()) app.conversations.notify(toast)
        } catch (e: Exception) {
            app.conversations.notify("配置校验失败：${e.message}")
        }
    }

    fun refreshStatus(silent: Boolean = false) {
        if (!runtime.ready || !app.runtime.hubAvailable) return
        scope.launch {
            if (!silent) busyLabel = "正在检测本机编译工具链…"
            try {
                statusJson = app.runtime.hubRequest("selfBuild/status", jsonOf("repoDir" to saved.repoDir), timeoutMs = 25_000)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (!silent) app.conversations.notify("工具链体检失败：${e.message}")
            } finally {
                if (!silent) busyLabel = null
            }
        }
    }

    LaunchedEffect(runtime.ready, app.runtime.hubAvailable, saved.repoDir, saved.androidHome, saved.javaHome, saved.aapt2Path, saved.signingPropertiesPath) {
        if (runtime.ready && app.runtime.hubAvailable) {
            runCatching { app.conversations.syncSelfBuildConfigNow() }
            refreshStatus(silent = true)
        }
    }

    val hasTextChanges = repoDir != saved.repoDir ||
        androidHome != saved.androidHome ||
        javaHome != saved.javaHome ||
        aapt2Path != saved.aapt2Path ||
        signingPropertiesPath != saved.signingPropertiesPath ||
        timeoutText != saved.watchdogTimeoutSec.toString() ||
        customGradleArgs != saved.customGradleArgs

    SubPageScaffold(title = "本机构建 APK", onBack = onBack, snackbar = snackbar, loading = busyLabel != null) {
        // 1. 总开关（默认关闭）
        CrispCard(
            background = if (saved.enabled) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (saved.enabled) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TagPill(
                        text = if (saved.enabled) "已启用" else "已关闭（默认）",
                        fg = if (saved.enabled) G.accent else G.inkMuted,
                        bg = if (saved.enabled) G.accentContainer else G.surfaceSubtle,
                    )
                    TagPill(
                        text = if (saved.watchdogEnabled) "看门狗 ${saved.watchdogTimeoutSec}s" else "无看门狗",
                        fg = if (saved.watchdogEnabled) G.success else G.warning,
                        bg = if (saved.watchdogEnabled) G.successTint else G.warningTint,
                    )
                }
                SettingsToggleRow(
                    title = "启用本机构建与更新",
                    subtitle = "使用本机 JDK 与 Android SDK 编译安装 APK，崩溃自动回滚",
                    checked = saved.enabled,
                    onCheckedChange = { enabled -> persistAndSync(saved.copy(enabled = enabled)) },
                    icon = GaliaisIcons.Cpu,
                )
            }
        }

        AnimatedExpandable(expanded = saved.enabled) {
            Column(verticalArrangement = Arrangement.spacedBy(D.space(12.dp))) {
                // 2. Agent 构建与安装权限
                SectionLabel("构建与安装权限")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SettingsToggleRow(
                            title = "允许 Agent 触发编译",
                            subtitle = "关闭时仅允许在此页手动编译",
                            checked = saved.allowAgentBuild,
                            onCheckedChange = { persistAndSync(saved.copy(allowAgentBuild = it)) },
                        )
                        Hairline()
                        SettingsToggleRow(
                            title = "允许 Agent 触发安装",
                            subtitle = "编译后按下方策略执行安装",
                            checked = saved.allowAgentApply,
                            onCheckedChange = { persistAndSync(saved.copy(allowAgentApply = it)) },
                        )
                        AnimatedExpandable(expanded = saved.allowAgentApply) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("安装确认策略", style = MaterialTheme.typography.labelMedium, color = G.ink)
                                SegmentedPillBar(
                                    options = listOf(
                                        com.galiais.agent.engine.SELF_BUILD_CONFIRM_DIALOG to "弹窗确认",
                                        com.galiais.agent.engine.SELF_BUILD_CONFIRM_AUTO to "自动安装",
                                        com.galiais.agent.engine.SELF_BUILD_CONFIRM_MANUAL to "仅手动",
                                    ),
                                    selected = saved.installConfirmMode,
                                    onSelect = { persistAndSync(saved.copy(installConfirmMode = it)) },
                                )
                                Text(
                                    when (saved.installConfirmMode) {
                                        com.galiais.agent.engine.SELF_BUILD_CONFIRM_AUTO ->
                                            "校验通过并等待当前回复结束后自动安装重启。"
                                        com.galiais.agent.engine.SELF_BUILD_CONFIRM_MANUAL ->
                                            "仅保留编译后的 APK，需手动触发安装。"
                                        else ->
                                            "编译完成后弹窗确认，再执行安装重启。"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                )
                            }
                        }
                        Hairline()
                        SettingsToggleRow(
                            title = "编译前运行单元测试",
                            subtitle = "测试失败时中止打包",
                            checked = saved.runUnitTests,
                            onCheckedChange = { persistAndSync(saved.copy(runUnitTests = it)) },
                        )
                        Hairline()
                        SettingsToggleRow(
                            title = "启动健康检查与自动回滚",
                            subtitle = "新版本启动超时或崩溃时自动回滚",
                            checked = saved.watchdogEnabled,
                            onCheckedChange = { persistAndSync(saved.copy(watchdogEnabled = it)) },
                        )
                    }
                }

                // 3. 构建与看门狗参数
                SectionLabel("构建与看门狗参数")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("目标 ABI 架构", style = MaterialTheme.typography.labelMedium, color = G.ink)
                        SegmentedPillBar(
                            options = listOf("arm64-v8a" to "仅 arm64-v8a", "arm64-v8a,x86_64" to "arm64 + x86_64"),
                            selected = saved.targetAbis,
                            onSelect = { persistAndSync(saved.copy(targetAbis = it)) },
                        )
                        Hairline()
                        Text("构建变体（Variant）", style = MaterialTheme.typography.labelMedium, color = G.ink)
                        SegmentedPillBar(
                            options = listOf("debug" to "Debug 调试版", "release" to "Release 发布版"),
                            selected = saved.variant,
                            onSelect = { persistAndSync(saved.copy(variant = it)) },
                        )
                        Hairline()
                        Text("Gradle JVM 堆内存上限", style = MaterialTheme.typography.labelMedium, color = G.ink)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SELF_BUILD_HEAP_OPTIONS.sorted().forEach { mb ->
                                SelectableChip(
                                    text = "${mb} MB",
                                    selected = saved.gradleHeapMb == mb,
                                    onClick = { persistAndSync(saved.copy(gradleHeapMb = mb)) },
                                )
                            }
                        }
                        Hairline()
                        Text("看门狗心跳超时（10–120 秒）", style = MaterialTheme.typography.labelMedium, color = G.ink)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(10, 20, 30, 60).forEach { sec ->
                                SelectableChip(
                                    text = "${sec}s",
                                    selected = saved.watchdogTimeoutSec == sec,
                                    onClick = {
                                        timeoutText = sec.toString()
                                        persistAndSync(saved.copy(watchdogTimeoutSec = sec))
                                    },
                                )
                            }
                        }
                        GaliaisTextField(
                            value = timeoutText,
                            onValueChange = { s -> timeoutText = s.filter { it.isDigit() }.take(3) },
                            label = { Text("自定义看门狗超时（秒）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = customGradleArgs,
                            onValueChange = { customGradleArgs = it },
                            label = { Text("附加 Gradle 参数（可选，如 --offline --stacktrace）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // 4. 工具链与目录配置
                SectionLabel("工具链与目录路径")
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        GaliaisTextField(
                            value = signingPropertiesPath,
                            onValueChange = { signingPropertiesPath = it },
                            label = { Text("签名配置文件路径") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("签名配置文件（含 storeFile、密码与别名）请存放在项目外私有目录，安装前校验证书。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        GaliaisTextField(
                            value = repoDir,
                            onValueChange = { repoDir = it },
                            label = { Text("Solbraid 源码仓库目录") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = androidHome,
                            onValueChange = { androidHome = it },
                            label = { Text("Android SDK 目录（ANDROID_HOME）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = javaHome,
                            onValueChange = { javaHome = it },
                            label = { Text("JDK 17 目录（留空自动检测）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = aapt2Path,
                            onValueChange = { aapt2Path = it },
                            label = { Text("原生 ARM64 aapt2 路径（留空自动检测）") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PrimaryPillButton(
                                text = "保存全部配置",
                                enabled = hasTextChanges,
                                onClick = {
                                    val sec = timeoutText.toIntOrNull() ?: saved.watchdogTimeoutSec
                                    persistAndSync(
                                        saved.copy(
                                            repoDir = repoDir,
                                            androidHome = androidHome,
                                            javaHome = javaHome,
                                            aapt2Path = aapt2Path,
                                            signingPropertiesPath = signingPropertiesPath,
                                            watchdogTimeoutSec = sec,
                                            customGradleArgs = customGradleArgs,
                                        ),
                                        toast = "已保存构建配置",
                                    )
                                },
                            )
                            SecondaryPillButton(
                                text = "恢复默认",
                                onClick = { confirmDialog = "reset" },
                            )
                        }
                    }
                }
            }
        }

        // 5. 本机工具链体检与手动运维
        SectionLabel("工具链体检与手动操作")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val st = statusJson
                if (!runtime.ready || !app.runtime.hubAvailable) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            when {
                                runtime.busy -> "运行环境准备中…"
                                !runtime.ready -> "运行环境未启动，启动后可检测工具链并编译。"
                                else -> "服务暂未连接，请重启运行环境。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        if (!runtime.ready && !runtime.busy && runtime.bound) {
                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        } else if (runtime.ready && !app.runtime.hubAvailable) {
                            TagPill("重启恢复", fg = G.danger, bg = G.dangerTint, onClick = app.runtime::restart)
                        }
                    }
                } else if (st != null) {
                    val checks = listOf(
                        Triple("CPU 架构", !st.cleanStr("arch").isNullOrBlank(), st.cleanStr("arch") ?: "unknown"),
                        Triple("JDK 17+", st.optBoolean("javaOk"), st.cleanStr("javaHome") ?: "未检测到"),
                        Triple("Android SDK 36", st.optBoolean("platform36Ok"), st.cleanStr("androidHome") ?: "未配置"),
                        Triple("原生 ARM64 aapt2", st.optBoolean("aapt2Ok"), st.cleanStr("aapt2Bin") ?: "未检测到"),
                        Triple("源码仓库", st.optBoolean("repoOk"), st.cleanStr("repoDir") ?: "未检测到"),
                        Triple("签名配置", st.optBoolean("keystoreOk"), if (st.optBoolean("keystoreOk")) "已配置，安装前校验证书" else "请配置原签名密钥"),
                        Triple("内置原生组件", st.optBoolean("nativeOfflineHydratable"), if (st.optBoolean("nativeOfflineHydratable")) "/opt/galiais-native 可用" else "不可用"),
                    )
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            checks.forEach { (label, ok, detail) ->
                                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    StatusGlyph(
                                        visual = if (ok) StatusVisual.SUCCESS else StatusVisual.WARNING,
                                        color = if (ok) G.success else G.warning,
                                        size = 14.5.dp,
                                        modifier = Modifier.padding(top = 1.dp),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(label, style = MaterialTheme.typography.labelSmall, color = G.ink, fontWeight = FontWeight.Medium)
                                        Text(detail, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                    }
                                }
                            }
                            val wdObj = st.optJSONObject("watchdogStatus")
                            val wdDetail = wdObj?.cleanStr("detail").orEmpty()
                            val wdPhase = wdObj?.cleanStr("phase").orEmpty()
                            val wdTs = wdObj?.optLong("ts", 0L) ?: 0L
                            val wdTx = wdObj?.cleanStr("txId").orEmpty()
                            val wdTargetVer = wdObj?.optLong("targetVersionCode", 0L) ?: 0L
                            val wdDmSubmitted = wdObj?.optBoolean("dmSubmitted", false) == true
                            val wdActive = st.optBoolean("watchdogActive", false)
                            val wdActivePid = st.optInt("watchdogActivePid", 0)
                            val hasBackup = st.optBoolean("hasBackup", false)
                            val backupVer = st.optLong("backupVersionCode", 0L)
                            val backupSizeBytes = st.optLong("backupSizeBytes", 0L)
                            val diskFreeMb = st.optLong("diskFreeMb", 0L)
                            val hbObj = st.optJSONObject("heartbeat")
                            val hbVerName = hbObj?.cleanStr("versionName").orEmpty()
                            val hbVerCode = hbObj?.optLong("versionCode", 0L) ?: 0L
                            val hbPid = hbObj?.optInt("pid", 0) ?: 0
                            val wdLogTail = st.optString("watchdogLogTail", "").trim()
                            Hairline()
                            Text("启动看门狗与回滚状态", style = MaterialTheme.typography.labelSmall, color = G.ink, fontWeight = FontWeight.Medium)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TagPill(
                                    text = if (wdActive) "看门狗运行中 · PID $wdActivePid" else "看门狗就绪",
                                    fg = if (wdActive) G.accent else G.success,
                                    bg = if (wdActive) G.accentContainer else G.successTint,
                                )
                                if (wdPhase.isNotBlank()) {
                                    val phaseColor = when {
                                        wdObj?.optBoolean("rolledBack") == true -> G.warning
                                        wdObj?.optBoolean("ok") == true -> G.success
                                        wdPhase.contains("fail", ignoreCase = true) || wdPhase == "error" || wdPhase == "insufficient_space" -> G.danger
                                        else -> G.inkMuted
                                    }
                                    val phaseBg = when {
                                        wdObj?.optBoolean("rolledBack") == true -> G.warningTint
                                        wdObj?.optBoolean("ok") == true -> G.successTint
                                        wdPhase.contains("fail", ignoreCase = true) || wdPhase == "error" || wdPhase == "insufficient_space" -> G.dangerTint
                                        else -> G.surface
                                    }
                                    TagPill(text = watchdogPhaseLabel(wdPhase), fg = phaseColor, bg = phaseBg)
                                }
                                TagPill(
                                    text = if (hasBackup) {
                                        buildString {
                                            append("回滚点")
                                            if (backupVer > 0L) append(" v$backupVer")
                                            if (backupSizeBytes > 0L) append(" · %.0fMB".format(backupSizeBytes / (1024.0 * 1024.0)))
                                        }
                                    } else "无回滚点",
                                    fg = if (hasBackup) G.success else G.inkMuted,
                                    bg = if (hasBackup) G.successTint else G.surface,
                                )
                                if (wdDmSubmitted) {
                                    TagPill(text = "含 .dm 优化", fg = G.accent, bg = G.accentContainer)
                                }
                                if (diskFreeMb > 0L) {
                                    val lowSpace = diskFreeMb < 2048L
                                    val spaceLabel = if (diskFreeMb >= 1024L) {
                                        "可用 %.1f GB".format(diskFreeMb / 1024.0)
                                    } else {
                                        "可用 ${diskFreeMb} MB"
                                    }
                                    TagPill(
                                        text = spaceLabel,
                                        fg = if (lowSpace) G.warning else G.inkMuted,
                                        bg = if (lowSpace) G.warningTint else G.surface,
                                    )
                                }
                            }
                            if (wdDetail.isNotBlank()) {
                                val metaParts = buildList {
                                    if (wdTs > 0L) add(UiTimeFormat.formatMonthDayTimeSec(wdTs))
                                    if (wdTargetVer > 0L) add("v$wdTargetVer")
                                    if (wdTx.isNotBlank()) add(wdTx.take(8))
                                }
                                if (metaParts.isNotEmpty()) {
                                    Text(
                                        metaParts.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = Mono,
                                        color = G.inkSubtle,
                                    )
                                }
                                Text(
                                    wdDetail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when {
                                        wdObj?.optBoolean("rolledBack") == true -> G.warning
                                        wdObj?.optBoolean("ok") == true -> G.success
                                        wdPhase.contains("fail", ignoreCase = true) || wdPhase == "error" || wdPhase == "insufficient_space" -> G.danger
                                        else -> G.inkMuted
                                    },
                                )
                            }
                            if (hbVerCode > 0L || hbPid > 0) {
                                Text(
                                    buildString {
                                        append("当前心跳：")
                                        if (hbVerName.isNotBlank()) append("$hbVerName ")
                                        if (hbVerCode > 0L) append("(v$hbVerCode)")
                                        if (hbPid > 0) append(" · PID $hbPid")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = Mono,
                                    color = G.inkSubtle,
                                )
                            }
                            if (wdLogTail.isNotBlank()) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("看门狗运行日志", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                    TagPill(
                                        text = if (showWatchdogLog) "收起日志" else "展开日志",
                                        fg = G.accent,
                                        bg = G.accentContainer,
                                        onClick = { showWatchdogLog = !showWatchdogLog },
                                    )
                                }
                                AnimatedExpandable(expanded = showWatchdogLog) {
                                    Surface(
                                        Modifier.fillMaxWidth().padding(top = 4.dp),
                                        shape = D.shape(8.dp),
                                        color = G.codeBg,
                                    ) {
                                        Text(
                                            wdLogTail,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = Mono,
                                            color = G.codeInk,
                                            modifier = Modifier.padding(8.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (busyLabel != null) {
                    Text(busyLabel!!, style = MaterialTheme.typography.bodySmall, color = G.accent)
                }
                val canOperate = saved.enabled && runtime.ready && app.runtime.hubAvailable && busyLabel == null
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "编译并安装 APK",
                        solid = true,
                        enabled = canOperate,
                        onClick = {
                            scope.launch {
                                busyLabel = "正在本地编译并通过校验后自动触发安装…"
                                try {
                                    val res = app.runtime.hubRequest(
                                        "selfBuild/buildAndApply",
                                        jsonOf("repoDir" to saved.repoDir, "variant" to saved.variant, "abis" to saved.targetAbis),
                                        timeoutMs = 920_000,
                                    )
                                    lastApkPath = res.optString("apkPath").takeIf { it.isNotBlank() }
                                    lastOutputTail = res.optString("outputTail").takeIf { it.isNotBlank() }
                                    val sec = (res.optLong("durationMs") / 1000L).coerceAtLeast(1)
                                    app.conversations.notify(res.optString("message").ifBlank { "编译成功（${sec}s），正在触发安装…" })
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("编译或安装失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryPillButton(
                            text = "仅编译 APK",
                            enabled = canOperate,
                            onClick = {
                                scope.launch {
                                    busyLabel = "正在手机端本地执行 Gradle 编译…"
                                    try {
                                        val res = app.runtime.hubRequest(
                                            "selfBuild/build",
                                            jsonOf("repoDir" to saved.repoDir, "variant" to saved.variant, "abis" to saved.targetAbis),
                                            timeoutMs = 920_000,
                                        )
                                        lastApkPath = res.optString("apkPath").takeIf { it.isNotBlank() }
                                        lastOutputTail = res.optString("outputTail").takeIf { it.isNotBlank() }
                                        val sec = (res.optLong("durationMs") / 1000L).coerceAtLeast(1)
                                        app.conversations.notify("本地编译成功（耗时 ${sec}s）：${lastApkPath ?: "已输出"}")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        app.conversations.notify("本地编译失败：${e.message}")
                                    } finally {
                                        busyLabel = null
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "初始化工具链",
                            enabled = canOperate,
                            onClick = {
                                scope.launch {
                                    busyLabel = "正在初始化 ARM64 工具链与离线资产…"
                                    try {
                                        val res = app.runtime.hubRequest("selfBuild/bootstrap", jsonOf("repoDir" to saved.repoDir), timeoutMs = 480_000)
                                        statusJson = res
                                        lastOutputTail = res.optString("outputTail").takeIf { it.isNotBlank() }
                                        app.conversations.notify("工具链初始化完成")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        app.conversations.notify("初始化失败：${e.message}")
                                    } finally {
                                        busyLabel = null
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "刷新体检",
                            enabled = runtime.ready && app.runtime.hubAvailable && busyLabel == null,
                            onClick = { refreshStatus(silent = false) },
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                    if (!lastApkPath.isNullOrBlank() || statusJson?.optBoolean("hasBackup") == true || settings.effectiveRuntimeMode != com.galiais.agent.engine.RUNTIME_MODE_PROOT) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!lastApkPath.isNullOrBlank()) {
                                SecondaryPillButton(
                                    text = "安装刚编译 APK",
                                    enabled = canOperate,
                                    onClick = { confirmDialog = "apply" },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (statusJson?.optBoolean("hasBackup") == true) {
                                SecondaryPillButton(
                                    text = "回滚上一稳定版",
                                    enabled = canOperate,
                                    danger = true,
                                    onClick = { confirmDialog = "rollback" },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (settings.effectiveRuntimeMode != com.galiais.agent.engine.RUNTIME_MODE_PROOT) {
                                SecondaryPillButton(
                                    text = "清理看门狗缓存",
                                    enabled = canOperate,
                                    onClick = {
                                        scope.launch {
                                            busyLabel = "正在清理看门狗残留事务与孤儿备份…"
                                            try {
                                                val res = app.runtime.hubRequest("selfBuild/cleanup", jsonOf(), timeoutMs = 20_000)
                                                val freeMb = res.optLong("diskFreeMb", 0L)
                                                app.conversations.notify(
                                                    if (freeMb > 0L) "已清理看门狗残留目录（可用空间 %.1f GB）".format(freeMb / 1024.0)
                                                    else "已清理看门狗残留目录",
                                                )
                                                refreshStatus(silent = true)
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (e: Exception) {
                                                app.conversations.notify("清理看门狗缓存失败：${e.message}")
                                            } finally {
                                                busyLabel = null
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                if (!saved.enabled) {
                    Text("请先开启上方总开关。", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                }
                if (!lastOutputTail.isNullOrBlank()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            lastOutputTail!!.takeLast(900),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = Mono,
                            color = G.inkMuted,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }
    }

    if (confirmDialog == "apply" && !lastApkPath.isNullOrBlank()) {
        val isProot = settings.effectiveRuntimeMode == com.galiais.agent.engine.RUNTIME_MODE_PROOT
        GaliaisConfirmDialog(
            title = "安装自编译 APK？",
            message = if (isProot) {
                "将通过系统安装器安装：$lastApkPath"
            } else {
                "将安装 $lastApkPath 并重启应用。" +
                    if (saved.watchdogEnabled) "已启用自动回滚（${saved.watchdogTimeoutSec}s）。"
                    else "当前未启用自动回滚，异常时需手动回滚。"
            },
            confirmText = if (isProot) "打开系统安装器" else "确认安装并重启",
            onConfirm = {
                val apk = lastApkPath!!
                confirmDialog = null
                scope.launch {
                    busyLabel = if (isProot) "正在调起 Android 系统安装器…" else "正在移交独立看门狗安装 APK…"
                    try {
                        val res = app.runtime.hubRequest("selfBuild/apply", jsonOf("apkPath" to apk, "confirmInstall" to true), timeoutMs = 30_000)
                        val mode = res.optString("mode")
                        app.conversations.notify(
                            if (mode == "android_system_installer") "已调起 Android 系统安装器，请在弹窗中确认安装"
                            else "已移交看门狗安装，应用即将自动重启…",
                        )
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("触发安装失败：${e.message}")
                    } finally {
                        busyLabel = null
                    }
                }
            },
            onDismiss = { confirmDialog = null },
        )
    }

    if (confirmDialog == "rollback") {
        GaliaisConfirmDialog(
            title = "确认回滚到上一稳定版本？",
            message = "将使用 last-known-good.apk 覆盖安装当前版本并重启 Solbraid。",
            confirmText = "确认回滚",
            danger = true,
            onConfirm = {
                confirmDialog = null
                scope.launch {
                    busyLabel = "正在触发回滚安装…"
                    try {
                        app.runtime.hubRequest("selfBuild/rollback", jsonOf("confirmRollback" to true), timeoutMs = 30_000)
                        app.conversations.notify("已触发回滚，应用即将自动重启…")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("回滚失败：${e.message}")
                    } finally {
                        busyLabel = null
                    }
                }
            },
            onDismiss = { confirmDialog = null },
        )
    }

    if (confirmDialog == "reset") {
        GaliaisConfirmDialog(
            title = "恢复默认构建设置？",
            message = "将清空自定义路径与 Gradle 参数，并关闭本机构建。",
            confirmText = "恢复默认",
            danger = true,
            onConfirm = {
                confirmDialog = null
                val def = SelfBuildConfig()
                repoDir = def.repoDir
                androidHome = def.androidHome
                javaHome = def.javaHome
                aapt2Path = def.aapt2Path
                signingPropertiesPath = def.signingPropertiesPath
                timeoutText = def.watchdogTimeoutSec.toString()
                customGradleArgs = def.customGradleArgs
                persistAndSync(def, toast = "已恢复默认配置（默认关闭）")
            },
            onDismiss = { confirmDialog = null },
        )
    }
}
