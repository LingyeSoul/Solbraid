package com.galiais.agent.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import com.galiais.agent.MainActivity
import com.galiais.agent.R
import com.galiais.agent.VmRuntimeActionReceiver
import com.galiais.agent.VmRuntimeService
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 系统原生灵动岛 / 实时更新通知构建器：
 * - Android 16+ (API 36+)：完整支持 Live Updates（`android.requestPromotedOngoing`、`setShortCriticalText`、`Notification.ProgressStyle`），
 *   原生覆盖 Pixel、三星 One UI Now Bar、ColorOS 16+ 流体云、HyperOS 3+ 超级岛、OriginOS 6+ 原子岛；
 * - 小米 HyperOS 2/3：附加标准 `miui.focus.param`（`param_v2` + `param_island`）与 `miui.focus.pics`；
 * - 魅族 Flyme：附加 `is_live` 与 `notification.live` 胶囊参数；
 * - 其他旧版本系统：自动优雅降级为带实时计时、进度与一键审批按钮的标准高优通知。
 */
internal object DynamicIslandNotificationAdapter {

    const val CHANNEL_ISLAND_LIVE = "solbraid-island-live"
    const val CHANNEL_ISLAND_ALERT = "solbraid-island-alert"
    const val NOTIFICATION_ID_ISLAND = 42
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    const val EXTRA_OPEN_CONV_ENGINE = "com.galiais.agent.EXTRA_OPEN_CONV_ENGINE"
    const val EXTRA_OPEN_CONV_ID = "com.galiais.agent.EXTRA_OPEN_CONV_ID"
    const val ACTION_INTERRUPT_CONV = "com.galiais.agent.INTERRUPT_CONV"
    const val ACTION_DISMISS_ISLAND = "com.galiais.agent.DISMISS_ISLAND"

    private const val COLOR_ACCENT_CLAUDE = 0xFFD97757.toInt()
    private const val COLOR_ACCENT_CODEX = 0xFF4F7CFF.toInt()
    private const val COLOR_ACCENT_BLUE = 0xFF38BDF8.toInt()
    private const val COLOR_ACCENT_AMBER = 0xFFF59E0B.toInt()
    private const val COLOR_ACCENT_GREEN = 0xFF10B981.toInt()
    private const val COLOR_ACCENT_RED = 0xFFF43F5E.toInt()
    private const val COLOR_TRACK_MUTED = 0xFF454A54.toInt()

    internal data class NativeCardCopy(
        val title: String,
        val subtitle: String,
        val chipText: String,
    )

    internal fun accentColorFor(state: DynamicIslandState): Int = when (state.phase) {
        IslandPhase.APPROVAL, IslandPhase.QUESTION -> COLOR_ACCENT_AMBER
        IslandPhase.COMPLETED -> COLOR_ACCENT_GREEN
        IslandPhase.FAILED -> COLOR_ACCENT_RED
        else -> {
            val engine = state.engineLabel.lowercase()
            when {
                "claude" in engine -> COLOR_ACCENT_CLAUDE
                "codex" in engine -> COLOR_ACCENT_CODEX
                else -> COLOR_ACCENT_BLUE
            }
        }
    }

    /** 按中英文真实视觉宽度单行截断（CJK 计 1.0，ASCII 字母/数字/符号按比例计 0.52..0.62），杜绝孤字换行。 */
    internal fun fitSingleLine(raw: String, maxCjkUnits: Float): String {
        val clean = raw.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return ""
        var width = 0f
        var cutIdx = clean.length
        for (i in clean.indices) {
            val ch = clean[i]
            val w = when {
                ch.code <= 0x7F && (ch.isUpperCase() || ch == 'W' || ch == 'M') -> 0.62f
                ch.code <= 0x7F -> 0.50f
                else -> 1.0f
            }
            if (width + w > maxCjkUnits) {
                cutIdx = i
                break
            }
            width += w
        }
        if (cutIdx >= clean.length) return clean
        val clipped = clean.substring(0, (cutIdx - 1).coerceAtLeast(1)).trimEnd(' ', '·', ':', '：', '-', '/')
        return "$clipped…"
    }

    internal fun formatNativeCardCopy(state: DynamicIslandState): NativeCardCopy {
        val engine = state.engineLabel.trim().ifBlank { "Solbraid" }
        val stepRatio = state.stepSummary?.trim()
            ?.removeSuffix("步")
            ?.replace(" ", "")
            ?.takeIf { it.isNotEmpty() }
        val rawTitle = state.title.trim()
        val strippedTitle = rawTitle
            .removePrefix("$engine · ")
            .removePrefix("$engine·")
            .removePrefix("Solbraid · ")
            .trim()
            .ifBlank { state.conversationTitle.ifBlank { state.chipText.ifBlank { "运行中" } } }

        // 严格控制在 <= 9.8 个汉字视觉宽度内，保证在 ColorOS 16 大号粗体标题栏永远一行居中不折行
        val headline = if (stepRatio != null && state.isOngoing && !strippedTitle.contains(stepRatio)) {
            val suffix = " · $stepRatio"
            val suffixUnits = suffix.length * 0.52f
            val base = fitSingleLine(strippedTitle, (9.8f - suffixUnits).coerceAtLeast(5.0f))
            "$base$suffix"
        } else {
            fitSingleLine(strippedTitle, 9.8f)
        }

        // 左侧品牌大图标已清晰标明 Claude / Codex / Antigravity，副标题直接呈现真实任务动作，严格单行不断词
        val rawSub = state.subtitle.trim()
            .let { s -> state.stepSummary?.let { st -> s.removePrefix("[$st] ").trim() } ?: s }
            .removePrefix("$engine · ")
            .removePrefix("$engine·")
            .trim()
            .ifBlank { state.conversationTitle.ifBlank { engine } }
        val subtitle = fitSingleLine(rawSub, 14.2f)

        val chip = state.chipText.trim().ifBlank {
            when (state.phase) {
                IslandPhase.APPROVAL -> "待审批"
                IslandPhase.QUESTION -> "待回答"
                IslandPhase.COMPLETED -> "已完成"
                IslandPhase.FAILED -> "异常"
                else -> "运行中"
            }
        }.take(6)
        return NativeCardCopy(
            title = headline,
            subtitle = subtitle,
            chipText = chip,
        )
    }

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        // Android 16 Live Updates 禁止 IMPORTANCE_MIN；使用 IMPORTANCE_DEFAULT + 静音实现无打扰胶囊常驻
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ISLAND_LIVE, "Agent 灵动岛实况", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Agent 思考、工具执行、进度与实时耗时状态胶囊"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ISLAND_ALERT, "Agent 审批与提问提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Agent 请求操作审批或等待你回答时立即置顶弹窗提醒"
                setShowBadge(true)
            },
        )
    }

    fun accentColorFor(phase: IslandPhase): Int = when (phase) {
        IslandPhase.APPROVAL, IslandPhase.QUESTION -> COLOR_ACCENT_AMBER
        IslandPhase.COMPLETED -> COLOR_ACCENT_GREEN
        IslandPhase.FAILED -> COLOR_ACCENT_RED
        else -> COLOR_ACCENT_BLUE
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_ISLAND) }
    }

    fun post(
        context: Context,
        state: DynamicIslandState,
        capabilities: DynamicIslandCapabilities,
        alertNow: Boolean,
    ) {
        if (!state.isActive) {
            cancel(context)
            return
        }
        ensureChannels(context)
        val notification = buildNotification(context, state, capabilities, alertNow)
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID_ISLAND, notification)
        }
    }

    fun buildOpenConversationIntent(context: Context, state: DynamicIslandState): Intent =
        Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            state.conversationKey?.let { key ->
                putExtra(EXTRA_OPEN_CONV_ENGINE, key.engine.id)
                putExtra(EXTRA_OPEN_CONV_ID, key.id)
            }
        }

    internal fun buildNotification(
        context: Context,
        state: DynamicIslandState,
        capabilities: DynamicIslandCapabilities,
        alertNow: Boolean,
    ): Notification {
        val channelId = if (state.isUrgent) CHANNEL_ISLAND_ALERT else CHANNEL_ISLAND_LIVE
        val iconRes = if (state.phase == IslandPhase.APPROVAL || state.phase == IslandPhase.QUESTION) {
            R.drawable.ic_notif_approval
        } else {
            R.drawable.ic_notif_runtime
        }
        val accentColor = accentColorFor(state)
        val copy = formatNativeCardCopy(state)
        val openPi = PendingIntent.getActivity(
            context,
            420,
            buildOpenConversationIntent(context, state),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val largeIcon = createAgentBrandIcon(context, state, iconRes, preRounded = false)

        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setLargeIcon(largeIcon)
            .setColor(accentColor)
            .setContentTitle(copy.title)
            .setContentText(copy.subtitle)
            .setContentIntent(openPi)
            .setOngoing(state.isOngoing)
            .setAutoCancel(!state.isOngoing)
            .setOnlyAlertOnce(!alertNow)
            .setCategory(if (state.isUrgent) Notification.CATEGORY_STATUS else Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_notif_runtime)
                    .setContentTitle("Solbraid")
                    .setContentText(DynamicIslandStateProjector.publicStatus(state.phase))
                    .build(),
            )

        // 严格保持 2 行清爽结构：不设 setSubText（避免 ColorOS 16 堆出第 3 行），不设 Chronometer（避免覆盖正文）
        builder.setShowWhen(true)
        builder.setWhen(
            if (state.startedAtMs > 0L && state.isOngoing) state.startedAtMs
            else state.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )

        if (!state.isOngoing) {
            builder.setTimeoutAfter(if (state.phase == IslandPhase.FAILED) 6500L else 5500L)
        }

        // Android 16+ (API 36+) 原生 Live Updates / ColorOS 16 流体云规范
        val promotedExtras = Bundle().apply {
            if (state.isOngoing) putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }
        builder.addExtras(promotedExtras)

        if (Build.VERSION.SDK_INT >= 36) {
            if (copy.chipText.isNotEmpty()) builder.setShortCriticalText(copy.chipText)
            val showProgressBar = state.phase in setOf(
                IslandPhase.THINKING,
                IslandPhase.TOOL_RUNNING,
                IslandPhase.RESPONDING,
                IslandPhase.COMPLETED,
            )
            if (showProgressBar) {
                // 纯净连续的圆角进度条：使用不可见非空占位图标屏蔽系统默认纸飞机，避免各 ROM 锚点差异导致圆点偏高错位
                val style = Notification.ProgressStyle()
                    .setProgressTrackerIcon(createInvisibleTrackerIcon())
                val pct = if (state.phase == IslandPhase.COMPLETED) 100 else state.progressPercent
                if (pct != null) {
                    val clamped = pct.coerceIn(4, 100)
                    style.addProgressSegment(Notification.ProgressStyle.Segment(clamped).setColor(accentColor))
                    if (clamped < 100) {
                        style.addProgressSegment(Notification.ProgressStyle.Segment(100 - clamped).setColor(COLOR_TRACK_MUTED))
                    }
                    style.setProgress(clamped)
                    style.setStyledByProgress(true)
                } else {
                    style.addProgressSegment(Notification.ProgressStyle.Segment(100).setColor(accentColor))
                    style.setProgressIndeterminate(true)
                }
                builder.setStyle(style)
            } else {
                builder.setStyle(Notification.BigTextStyle().bigText(copy.subtitle))
            }
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(copy.subtitle))
            if (state.phase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING)) {
                val pct = state.progressPercent
                if (pct != null) builder.setProgress(100, pct.coerceIn(0, 100), false)
                else builder.setProgress(0, 0, true)
            }
        }

        attachActions(context, builder, state, openPi)

        // 厂商原生实况通知扩展协议
        when (capabilities.rom) {
            IslandRomFlavor.XIAOMI_HYPEROS -> {
                val focusIcon = createAgentBrandIcon(context, state, iconRes, preRounded = true)
                val trackerIcon = createInvisibleTrackerIcon()
                val hyperExtras = Bundle().apply {
                    putString("miui.focus.param", buildHyperIslandParamJson(state))
                    putString("miui.focus.ticker", "Solbraid · ${copy.chipText}")
                    putBundle(
                        "miui.focus.pics",
                        Bundle().apply {
                            putParcelable("miui.focus.pic_app", focusIcon)
                            putParcelable("miui.focus.pic_tracker", trackerIcon)
                        },
                    )
                }
                builder.addExtras(hyperExtras)
            }
            IslandRomFlavor.MEIZU_FLYME -> {
                val flymeLive = Bundle().apply {
                    putBoolean("is_live", true)
                    putInt("live_operation", 0)
                    putInt("live_type", 1)
                    putInt("capsule_status", 1)
                    putInt("capsule_type", 1)
                    putString("capsule_content", state.chipText.ifBlank { "运行中" })
                    putInt("capsule_bg_color", accentColor)
                    putInt("capsule_content_color", Color.WHITE)
                    putParcelable("capsule_icon", Icon.createWithResource(context, iconRes))
                }
                builder.addExtras(
                    Bundle().apply {
                        putBoolean("is_live", true)
                        putBundle("notification.live", flymeLive)
                    },
                )
            }
            else -> Unit
        }

        return builder.build()
    }

    private fun approvalAction(label: String, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(null, label, intent).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAuthenticationRequired(true)
        }.build()

    private fun attachActions(
        context: Context,
        builder: Notification.Builder,
        state: DynamicIslandState,
        openPi: PendingIntent,
    ) {
        when (state.phase) {
            IslandPhase.APPROVAL -> {
                val action = state.approvalAction
                if (state.isPreview) {
                    val dismissPi = PendingIntent.getBroadcast(
                        context,
                        424,
                        Intent(context, VmRuntimeActionReceiver::class.java).setAction(ACTION_DISMISS_ISLAND),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(approvalAction("允许本次", dismissPi))
                    builder.addAction(approvalAction("拒绝", dismissPi))
                } else if (action != null) {
                    val conversation = state.conversationKey
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || conversation == null) {
                        builder.addAction(Notification.Action.Builder(null, "打开会话审批", openPi).build())
                        return
                    }
                    fun decisionIntent(decision: String): Intent =
                        Intent(context, VmRuntimeActionReceiver::class.java)
                            .setAction(decision)
                            .setData(android.net.Uri.Builder().scheme("solbraid-approval")
                                .appendPath(action.engineId).appendPath(conversation.id).appendPath(action.requestId).build())
                            .putExtra(VmRuntimeService.EXTRA_ENGINE, action.engineId)
                            .putExtra(VmRuntimeService.EXTRA_CONVERSATION_ID, conversation.id)
                            .putExtra(VmRuntimeService.EXTRA_REQ_ID, action.requestId)
                    if (action.allowOnceSupported) {
                        val approvePi = PendingIntent.getBroadcast(
                            context,
                            421,
                            decisionIntent(VmRuntimeService.APPROVE_REQ),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        )
                        builder.addAction(approvalAction("允许本次", approvePi))
                    }
                    val denyPi = PendingIntent.getBroadcast(
                        context,
                        422,
                        decisionIntent(VmRuntimeService.DENY_REQ),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(approvalAction("拒绝", denyPi))
                }
            }
            IslandPhase.QUESTION -> {
                builder.addAction(Notification.Action.Builder(null, "立即回复", openPi).build())
            }
            // 运行中点击卡片本体即直达会话，不附加臃肿的宽灰底「查看会话」按钮，保持紧凑原生比例
            else -> Unit
        }
    }

    private val brandIconCache = ConcurrentHashMap<String, Icon>()
    private val invisibleTrackerIcon: Icon by lazy {
        val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        bmp.setPixel(4, 4, 0x01FFFFFF)
        Icon.createWithBitmap(bmp)
    }

    /**
     * 渲染原生流体云 / 灵动岛左侧真实品牌图标（144×144，按引擎 + 圆角模式永久复用，零重复 PNG 解码与 Bitmap 分配）：
     * - `preRounded = false` 时满幅填充柔和底色，交由 ColorOS 16 / Android 16 原生超椭圆裁切，边缘零黑缝；
     * - 保持 19% 光学留白让 Claude / Codex / Antigravity / Qwen 标志居中舒展呼吸。
     */
    private fun createAgentBrandIcon(
        context: Context,
        state: DynamicIslandState,
        fallbackRes: Int,
        preRounded: Boolean = false,
    ): Icon = runCatching {
        val engine = state.engineLabel.lowercase()
        val (drawableRes, tileBg, fullBleed) = when {
            "claude" in engine -> Triple(R.drawable.agent_claude, 0xFFF6F0E8.toInt(), false)
            "codex" in engine -> Triple(R.drawable.agent_codex, 0xFFEEF3FF.toInt(), false)
            "antigravity" in engine -> Triple(R.drawable.agent_antigravity, 0xFFF2F5FA.toInt(), false)
            "gemini" in engine -> Triple(R.drawable.agent_gemini, 0xFF1A1E2E.toInt(), true)
            "opencode" in engine -> Triple(R.drawable.ic_agent_opencode, 0xFF131010.toInt(), true)
            "omp" in engine -> Triple(R.drawable.ic_agent_omp, 0xFF0F0A14.toInt(), false)
            "pi" in engine -> Triple(R.drawable.ic_agent_pi, 0xFF111111.toInt(), false)
            "qwen" in engine -> Triple(R.drawable.agent_qwen, 0xFFEFF3FF.toInt(), false)
            "aider" in engine -> Triple(R.drawable.agent_aider, 0xFFF4F6F8.toInt(), false)
            else -> Triple(R.drawable.ic_solbraid_brand, 0xFFFAF9F5.toInt(), true)
        }
        val cacheKey = "$drawableRes:$tileBg:$fullBleed:$preRounded"
        brandIconCache[cacheKey]?.let { return@runCatching it }
        val size = 144
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (preRounded) {
            val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
            val clipPath = Path().apply { addRoundRect(rect, size * 0.24f, size * 0.24f, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)
        }
        canvas.drawColor(tileBg)

        val src = BitmapFactory.decodeResource(context.resources, drawableRes)
        if (src != null) {
            val pad = if (fullBleed) 0f else size * 0.19f
            val dst = RectF(pad, pad, size - pad, size - pad)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(src, null, dst, paint)
            src.recycle()
        }
        if (preRounded) canvas.restore()
        val icon = Icon.createWithBitmap(bmp)
        brandIconCache.putIfAbsent(cacheKey, icon) ?: icon
    }.getOrElse { Icon.createWithResource(context, fallbackRes) }

    /**
     * 不可见非空占位进度滑块（中心 1px 为 0.4% 透明度，全局单例缓存零重复分配）：
     * 既能屏蔽 ColorOS 16 / Android 16 系统默认的纸飞机图标，又避免因不同 ROM 底部锚点偏移导致滑块圆点悬浮错位，
     * 最终呈现一根纯净、无断点、严丝合缝的圆角连续进度条。
     */
    private fun createInvisibleTrackerIcon(): Icon = invisibleTrackerIcon

    /** 构建符合小米澎湃 OS 2/3 超级岛（HyperIsland）规范且严格小于 3072 字节的 `miui.focus.param` JSON。 */
    internal fun buildHyperIslandParamJson(state: DynamicIslandState): String {
        val accentHex = String.format("#%06X", 0xFFFFFF and accentColorFor(state))
        val copy = formatNativeCardCopy(state)
        val chip = copy.chipText.take(6)
        val rightTitle = (state.stepSummary?.replace(" ", "") ?: chip).take(6)

        val picRef = JSONObject().put("type", 1).put("pic", "miui.focus.pic_app")
        val bigIslandArea = JSONObject()
            .put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", picRef)
                    .put(
                        "textInfo",
                        JSONObject()
                            .put("title", state.engineLabel.ifBlank { "Solbraid" }.take(10))
                            .put("narrowFont", true),
                    ),
            )
            .put(
                "textInfo",
                JSONObject()
                    .put("title", rightTitle)
                    .put("highlightColor", accentHex)
                    .put("narrowFont", true),
            )
        val smallIslandArea = JSONObject()
            .put("picInfo", picRef)
            .put("combinePicInfo", JSONObject().put("picInfo", picRef))
        val paramIsland = JSONObject()
            .put("islandProperty", 1)
            .put("highlightColor", accentHex)
            .put("bigIslandArea", bigIslandArea)
            .put("smallIslandArea", smallIslandArea)

        val baseInfo = JSONObject()
            .put("type", 1)
            .put("picInfo", picRef)
            .put("title", copy.title)
            .put("content", copy.subtitle)
            .put("subTitle", state.stepSummary ?: state.engineLabel.ifBlank { "Solbraid" })
            .put("colorTitle", "#111318")
            .put("colorTitleDark", "#F3F4F8")
            .put("colorContent", "#5D6475")
            .put("colorContentDark", "#A1A7B8")

        val paramV2 = JSONObject()
            .put("protocol", 1)
            .put("business", "solbraid_agent")
            .put("ticker", "Solbraid · $chip")
            .put("tickerPic", "miui.focus.pic_app")
            .put("aodTitle", chip)
            .put("aodPic", "miui.focus.pic_app")
            .put("enableFloat", true)
            .put("updatable", true)
            .put("islandFirstFloat", state.isUrgent)
            .put("filterWhenNoPermission", false)
            .put("timeout", if (state.isOngoing) 600 else 6)
            .put("baseInfo", baseInfo)
            .put("param_island", paramIsland)

        state.progressPercent?.let { pct ->
            paramV2.put(
                "progressInfo",
                JSONObject()
                    .put("progress", pct.coerceIn(0, 100))
                    .put("colorProgress", accentHex)
                    .put("picForward", "miui.focus.pic_tracker"),
            )
        }
        return JSONObject().put("param_v2", paramV2).toString()
    }
}
