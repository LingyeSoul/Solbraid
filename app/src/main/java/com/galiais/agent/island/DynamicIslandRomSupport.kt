package com.galiais.agent.island

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings

internal data class RomProbeInputs(
    val sdkInt: Int,
    val manufacturer: String,
    val brand: String,
    val displayId: String,
    val hyperOsVersion: String,
    val miuiVersion: String,
    val oplusVersion: String,
    val vivoVersion: String,
    val oneUiVersion: String,
    val magicVersion: String,
)

internal object DynamicIslandRomSupport {

    internal fun detectRom(inputs: RomProbeInputs): Pair<IslandRomFlavor, String> {
        val mfr = inputs.manufacturer.lowercase()
        val brand = inputs.brand.lowercase()
        val display = inputs.displayId.lowercase()
        return when {
            inputs.hyperOsVersion.isNotBlank() ->
                IslandRomFlavor.XIAOMI_HYPEROS to "HyperOS ${inputs.hyperOsVersion}"
            inputs.miuiVersion.isNotBlank() || mfr in setOf("xiaomi", "redmi", "poco") || brand in setOf("xiaomi", "redmi", "poco") ->
                IslandRomFlavor.XIAOMI_HYPEROS to inputs.miuiVersion.ifBlank { "HyperOS" }
            inputs.oplusVersion.isNotBlank() || mfr in setOf("oppo", "oneplus", "realme") || brand in setOf("oppo", "oneplus", "realme") ->
                IslandRomFlavor.OPPO_COLOROS to inputs.oplusVersion.ifBlank { "ColorOS" }
            inputs.vivoVersion.isNotBlank() || mfr in setOf("vivo", "iqoo") || brand in setOf("vivo", "iqoo") ->
                IslandRomFlavor.VIVO_ORIGINOS to inputs.vivoVersion.ifBlank { "OriginOS" }
            "flyme" in display || mfr == "meizu" || brand == "meizu" ->
                IslandRomFlavor.MEIZU_FLYME to inputs.displayId.take(28)
            inputs.oneUiVersion.isNotBlank() || mfr == "samsung" || brand == "samsung" ->
                IslandRomFlavor.SAMSUNG_ONEUI to inputs.oneUiVersion.ifBlank { "One UI" }
            inputs.magicVersion.isNotBlank() || mfr == "honor" || brand == "honor" ->
                IslandRomFlavor.HONOR_MAGICOS to inputs.magicVersion.ifBlank { "MagicOS" }
            else -> IslandRomFlavor.ANDROID_NATIVE to "Android ${Build.VERSION.RELEASE.orEmpty()}".trim()
        }
    }

    private val staticRom by lazy {
        val inputs = RomProbeInputs(
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            displayId = Build.DISPLAY.orEmpty(),
            hyperOsVersion = getSystemProperty("ro.mi.os.version.name"),
            miuiVersion = getSystemProperty("ro.miui.ui.version.name"),
            oplusVersion = getSystemProperty("ro.build.version.oplusrom").ifBlank { getSystemProperty("ro.build.version.opporom") },
            vivoVersion = getSystemProperty("ro.vivo.os.version").ifBlank { getSystemProperty("ro.iqoo.os.version") },
            oneUiVersion = getSystemProperty("ro.build.version.oneui"),
            magicVersion = getSystemProperty("ro.build.version.magic"),
        )
        detectRom(inputs)
    }

    fun probe(context: Context): DynamicIslandCapabilities {
        val (rom, romVer) = staticRom
        val nm = context.getSystemService(NotificationManager::class.java)
        val notifEnabled = runCatching { nm?.areNotificationsEnabled() != false }.getOrDefault(true)
        val supportsA16 = Build.VERSION.SDK_INT >= 36
        val canPostPromoted = if (supportsA16 && nm != null) {
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
        } else false
        val isPrivApp = runCatching {
            val flags = context.applicationInfo.flags
            (flags and ApplicationInfo.FLAG_SYSTEM) != 0 || (flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }.getOrDefault(false)
        val supportsHyperOsFocus = rom == IslandRomFlavor.XIAOMI_HYPEROS && Build.VERSION.SDK_INT >= 33
        val hasHyperFocusPerm = if (supportsHyperOsFocus) {
            probeXiaomiFocusPermission(context)
        } else false
        val supportsFlymeLive = rom == IslandRomFlavor.MEIZU_FLYME && Build.VERSION.SDK_INT >= 31
        val canDrawOverlays = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        return DynamicIslandCapabilities(
            sdkInt = Build.VERSION.SDK_INT,
            rom = rom,
            romVersion = romVer,
            notificationsEnabled = notifEnabled,
            supportsAndroid16LiveUpdates = supportsA16,
            canPostPromotedNotifications = canPostPromoted,
            supportsHyperOsFocus = supportsHyperOsFocus,
            hasHyperOsFocusPermission = hasHyperFocusPerm,
            supportsFlymeLive = supportsFlymeLive,
            canDrawOverlays = canDrawOverlays,
            isPrivilegedSystemApp = isPrivApp,
        )
    }

    /** 查询小米澎湃 OS 系统 ContentProvider 焦点通知 / 超级岛授权状态。 */
    private fun probeXiaomiFocusPermission(context: Context): Boolean = runCatching {
        val uri = Uri.parse("content://miui.statusbar.notification.public")
        val extras = Bundle().apply { putString("package", context.packageName) }
        val res = context.contentResolver.call(uri, "canShowFocus", null, extras)
        res?.getBoolean("canShowFocus", false) ?: false
    }.getOrDefault(false)

    fun buildPromotedNotificationSettingsIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= 36) {
            val promoted = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (promoted.resolveActivity(context.packageManager) != null) return promoted
        }
        return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildOverlayPermissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun getSystemProperty(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.trim().orEmpty()
    }.getOrDefault("")
}
