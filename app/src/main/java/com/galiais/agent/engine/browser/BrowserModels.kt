package com.galiais.agent.engine.browser

import androidx.compose.runtime.Immutable
import org.json.JSONObject

const val BROWSER_OPEN_MODE_AUTO = "auto"
const val BROWSER_OPEN_MODE_BACKGROUND = "background"
val BROWSER_OPEN_MODE_OPTIONS = setOf(BROWSER_OPEN_MODE_AUTO, BROWSER_OPEN_MODE_BACKGROUND)

const val BROWSER_SCREENSHOT_MODE_VISIBLE = "visible"
const val BROWSER_SCREENSHOT_MODE_BACKGROUND = "background"
const val BROWSER_SCREENSHOT_MODE_OFF = "off"
val BROWSER_SCREENSHOT_MODE_OPTIONS = setOf(
    BROWSER_SCREENSHOT_MODE_VISIBLE,
    BROWSER_SCREENSHOT_MODE_BACKGROUND,
    BROWSER_SCREENSHOT_MODE_OFF,
)

const val BROWSER_USER_AGENT_MOBILE = "mobile"
const val BROWSER_USER_AGENT_DESKTOP = "desktop"
val BROWSER_USER_AGENT_OPTIONS = setOf(BROWSER_USER_AGENT_MOBILE, BROWSER_USER_AGENT_DESKTOP)

/** Browser-use global configuration: panel behavior, screenshot policy, limits and UA mode. */
@Immutable
data class BrowserUseConfig(
    val enabled: Boolean = true,
    val openMode: String = BROWSER_OPEN_MODE_AUTO,
    val screenshotMode: String = BROWSER_SCREENSHOT_MODE_VISIBLE,
    val maxSessions: Int = 3,
    val maxTabsPerSession: Int = 2,
    val userAgentMode: String = BROWSER_USER_AGENT_MOBILE,
    val allowPrivateHosts: Boolean = false,
) {
    fun validated(): BrowserUseConfig = copy(
        openMode = openMode.takeIf { it in BROWSER_OPEN_MODE_OPTIONS } ?: BROWSER_OPEN_MODE_AUTO,
        screenshotMode = screenshotMode.takeIf { it in BROWSER_SCREENSHOT_MODE_OPTIONS } ?: BROWSER_SCREENSHOT_MODE_VISIBLE,
        maxSessions = maxSessions.coerceIn(1, 8),
        maxTabsPerSession = maxTabsPerSession.coerceIn(1, 4),
        userAgentMode = userAgentMode.takeIf { it in BROWSER_USER_AGENT_OPTIONS } ?: BROWSER_USER_AGENT_MOBILE,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("openMode", openMode)
        .put("screenshotMode", screenshotMode)
        .put("maxSessions", maxSessions)
        .put("maxTabsPerSession", maxTabsPerSession)
        .put("userAgentMode", userAgentMode)
        .put("allowPrivateHosts", allowPrivateHosts)

    companion object {
        fun fromJson(raw: String?): BrowserUseConfig {
            if (raw.isNullOrBlank()) return BrowserUseConfig()
            return runCatching {
                val obj = JSONObject(raw)
                BrowserUseConfig(
                    enabled = obj.optBoolean("enabled", true),
                    openMode = obj.optString("openMode", BROWSER_OPEN_MODE_AUTO).takeIf { it in BROWSER_OPEN_MODE_OPTIONS }
                        ?: BROWSER_OPEN_MODE_AUTO,
                    screenshotMode = obj.optString("screenshotMode", BROWSER_SCREENSHOT_MODE_VISIBLE)
                        .takeIf { it in BROWSER_SCREENSHOT_MODE_OPTIONS } ?: BROWSER_SCREENSHOT_MODE_VISIBLE,
                    maxSessions = obj.optInt("maxSessions", 3).coerceIn(1, 8),
                    maxTabsPerSession = obj.optInt("maxTabsPerSession", 2).coerceIn(1, 4),
                    userAgentMode = obj.optString("userAgentMode", BROWSER_USER_AGENT_MOBILE)
                        .takeIf { it in BROWSER_USER_AGENT_OPTIONS } ?: BROWSER_USER_AGENT_MOBILE,
                    allowPrivateHosts = obj.optBoolean("allowPrivateHosts", false),
                )
            }.getOrElse { BrowserUseConfig() }
        }
    }
}

/** One open browser tab exposed to the Compose panel. */
@Immutable
data class BrowserTabInfo(
    val id: String,
    val title: String,
    val url: String,
    val active: Boolean,
    val loading: Boolean,
)

/** Snapshot of the browser panel state consumed by the Compose host. */
@Immutable
data class BrowserUiState(
    val visible: Boolean = false,
    val sessionId: String = "default",
    val activeTabId: String = "",
    val tabs: List<BrowserTabInfo> = emptyList(),
    val viewGeneration: Int = 0,
    val title: String = "",
    val url: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val tabCount: Int = 0,
    val userHasControl: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
)

/** A high-risk browser action waiting for the user's explicit approval. */
@Immutable
data class BrowserApproval(
    val id: String,
    val sessionId: String,
    val action: String,
    val host: String,
    val details: String,
)

/** Compact session listing for status and settings screens. */
@Immutable
data class BrowserSessionSummary(
    val sessionId: String,
    val activeTabId: String,
    val title: String,
    val url: String,
    val tabCount: Int,
    val userHasControl: Boolean,
)
