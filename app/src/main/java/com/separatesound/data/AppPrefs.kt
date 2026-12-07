package com.separatesound.data

import android.content.Context
import android.content.SharedPreferences
import com.separatesound.update.UpdateChannel

import org.json.JSONArray
import org.json.JSONObject

class AppPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var selectedPackages: List<String>
        get() {
            val raw = prefs.getString(KEY_SELECTED_PACKAGES, null)
            if (raw != null) {
                val arr = runCatching { JSONArray(raw) }.getOrNull()
                if (arr != null) {
                    val out = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i).trim()
                        if (pkg.isNotEmpty() && pkg !in out) out.add(pkg)
                    }
                    return out
                }
            }
            val legacy = prefs.getString(KEY_SELECTED_PACKAGE, null)?.trim().orEmpty()
            return if (legacy.isNotEmpty()) listOf(legacy) else emptyList()
        }
        set(value) {
            val clean = value.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val arr = JSONArray().apply { clean.forEach { put(it) } }
            prefs.edit()
                .putString(KEY_SELECTED_PACKAGES, arr.toString())
                .putString(KEY_SELECTED_PACKAGE, clean.firstOrNull())
                .apply()
        }

    var selectedPackage: String?
        get() = selectedPackages.firstOrNull()
        set(value) {
            val clean = value?.trim().orEmpty()
            selectedPackages = if (clean.isNotEmpty()) listOf(clean) else emptyList()
        }

    fun toggleSelectedPackage(packageName: String): List<String> {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return selectedPackages
        val cur = selectedPackages
        val updated = if (pkg in cur) {
            cur.filterNot { it == pkg }
        } else {
            cur + pkg
        }
        selectedPackages = updated
        if (pkg in updated) recordRecentPackage(pkg)
        return updated
    }

    fun removeSelectedPackage(packageName: String): List<String> {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return selectedPackages
        val updated = selectedPackages.filterNot { it == pkg }
        selectedPackages = updated
        return updated
    }

    var recentPackages: List<String>
        get() {
            val raw = prefs.getString(KEY_RECENT_PACKAGES, null) ?: return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i).trim()
                if (pkg.isNotEmpty() && pkg !in out) out.add(pkg)
            }
            return out
        }
        set(value) {
            val arr = JSONArray()
            value.distinct().take(MAX_RECENT_PACKAGES).forEach { arr.put(it) }
            prefs.edit().putString(KEY_RECENT_PACKAGES, arr.toString()).apply()
        }

    fun recordRecentPackage(packageName: String?) {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val updated = ArrayList<String>(MAX_RECENT_PACKAGES).apply {
            add(pkg)
            for (existing in recentPackages) {
                if (existing != pkg && size < MAX_RECENT_PACKAGES) {
                    add(existing)
                }
            }
        }
        recentPackages = updated
    }

    var themeMode: ThemeMode
        get() {
            val raw = prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name)
            return ThemeMode.entries.firstOrNull { it.name == raw } ?: ThemeMode.SYSTEM
        }
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

    var dynamicColor: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_COLOR, false)
        set(value) = prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, value).apply()

    var notificationMode: NotificationDisplayMode
        get() {
            val raw = prefs.getString(KEY_NOTIFICATION_MODE, NotificationDisplayMode.AUTO.name)
            return NotificationDisplayMode.entries.firstOrNull { it.name == raw }
                ?: NotificationDisplayMode.AUTO
        }
        set(value) = prefs.edit().putString(KEY_NOTIFICATION_MODE, value.name).apply()

    var notificationVolumeTarget: VolumeControlTarget
        get() {
            val raw = prefs.getString(KEY_NOTIF_VOLUME_TARGET, VolumeControlTarget.EXTERNAL_APP.name)
            return VolumeControlTarget.entries.firstOrNull { it.name == raw }
                ?: VolumeControlTarget.EXTERNAL_APP
        }
        set(value) = prefs.edit().putString(KEY_NOTIF_VOLUME_TARGET, value.name).apply()

    var perAppVolumeTargets: Map<String, VolumeControlTarget>
        get() {
            val raw = prefs.getString(KEY_PER_APP_VOLUME_TARGETS, null) ?: return emptyMap()
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
            val result = LinkedHashMap<String, VolumeControlTarget>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next().trim()
                val targetName = obj.optString(pkg)
                val target = VolumeControlTarget.entries.firstOrNull { it.name == targetName }
                if (pkg.isNotEmpty() && target != null) {
                    result[pkg] = target
                }
            }
            return result
        }
        set(value) {
            val obj = JSONObject()
            for ((pkg, target) in value) {
                if (pkg.isNotBlank()) obj.put(pkg, target.name)
            }
            prefs.edit().putString(KEY_PER_APP_VOLUME_TARGETS, obj.toString()).apply()
        }

    fun resolveVolumeTarget(packageName: String?): VolumeControlTarget {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isNotEmpty()) {
            perAppVolumeTargets[pkg]?.let { return it }
        }
        return notificationVolumeTarget
    }

    fun setPerAppVolumeTarget(packageName: String, target: VolumeControlTarget?) {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return
        val updated = perAppVolumeTargets.toMutableMap()
        if (target == null) {
            updated.remove(pkg)
        } else {
            updated[pkg] = target
        }
        perAppVolumeTargets = updated
    }

    var privilegeMode: PrivilegeMode
        get() {
            val raw = prefs.getString(KEY_PRIVILEGE_MODE, PrivilegeMode.AUTO.name)
            return PrivilegeMode.entries.firstOrNull { it.name == raw } ?: PrivilegeMode.AUTO
        }
        set(value) = prefs.edit().putString(KEY_PRIVILEGE_MODE, value.name).apply()

    var externalOutputMode: ExternalOutputMode
        get() {
            val raw = prefs.getString(KEY_OUTPUT_MODE, ExternalOutputMode.BLUETOOTH_ONLY.name)
            return ExternalOutputMode.entries.firstOrNull { it.name == raw }
                ?: ExternalOutputMode.BLUETOOTH_ONLY
        }
        set(value) = prefs.edit().putString(KEY_OUTPUT_MODE, value.name).apply()

    var routingDirection: RoutingDirection
        get() {
            val raw = prefs.getString(KEY_ROUTING_DIRECTION, RoutingDirection.EXTERNAL_DEFAULT.name)
            return RoutingDirection.entries.firstOrNull { it.name == raw }
                ?: RoutingDirection.EXTERNAL_DEFAULT
        }
        set(value) = prefs.edit().putString(KEY_ROUTING_DIRECTION, value.name).apply()

    var routeAlertsToPhone: Boolean
        get() = prefs.getBoolean(KEY_ROUTE_ALERTS_TO_PHONE, true)
        set(value) = prefs.edit().putBoolean(KEY_ROUTE_ALERTS_TO_PHONE, value).apply()

    var selectedMicKey: String?
        get() = prefs.getString(KEY_SELECTED_MIC_KEY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_SELECTED_MIC_KEY).apply()
            } else {
                prefs.edit().putString(KEY_SELECTED_MIC_KEY, value.trim()).apply()
            }
        }

    var micScope: MicScope
        get() {
            val raw = prefs.getString(KEY_MIC_SCOPE, MicScope.ALL.name)
            return MicScope.entries.firstOrNull { it.name == raw } ?: MicScope.ALL
        }
        set(value) = prefs.edit().putString(KEY_MIC_SCOPE, value.name).apply()

    var separateVolumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_SEPARATE_VOLUME, false)
        set(value) = prefs.edit().putBoolean(KEY_SEPARATE_VOLUME, value).apply()

    var useOwnAppNotificationIcon: Boolean
        get() = prefs.getBoolean(KEY_NOTIF_USE_OWN_ICON, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIF_USE_OWN_ICON, value).apply()

    var updateChannel: UpdateChannel
        get() {
            val raw = prefs.getString(KEY_UPDATE_CHANNEL, UpdateChannel.STABLE.name)
            return UpdateChannel.entries.firstOrNull { it.name == raw } ?: UpdateChannel.STABLE
        }
        set(value) = prefs.edit().putString(KEY_UPDATE_CHANNEL, value.name).apply()

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATES, value).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value).apply()

    var dismissedUpdateTag: String?
        get() = prefs.getString(KEY_DISMISSED_UPDATE_TAG, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_DISMISSED_UPDATE_TAG).apply()
            } else {
                prefs.edit().putString(KEY_DISMISSED_UPDATE_TAG, value.trim()).apply()
            }
        }

    private companion object {
        const val PREFS_NAME = "separate_sound_prefs"
        const val KEY_ENABLED = "enabled"
        const val KEY_SELECTED_PACKAGE = "selected_package"
        const val KEY_SELECTED_PACKAGES = "selected_packages"
        const val KEY_RECENT_PACKAGES = "recent_packages"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_DYNAMIC_COLOR = "dynamic_color"
        const val KEY_NOTIFICATION_MODE = "notification_mode"
        const val KEY_NOTIF_VOLUME_TARGET = "notif_volume_target"
        const val KEY_PER_APP_VOLUME_TARGETS = "per_app_volume_targets"
        const val KEY_PRIVILEGE_MODE = "privilege_mode"
        const val KEY_OUTPUT_MODE = "external_output_mode"
        const val KEY_ROUTING_DIRECTION = "routing_direction"
        const val KEY_ROUTE_ALERTS_TO_PHONE = "route_alerts_to_phone"
        const val KEY_SELECTED_MIC_KEY = "selected_mic_key"
        const val KEY_MIC_SCOPE = "mic_scope"
        const val KEY_SEPARATE_VOLUME = "separate_volume_enabled"
        const val KEY_NOTIF_USE_OWN_ICON = "notif_use_own_icon"
        const val KEY_UPDATE_CHANNEL = "update_channel"
        const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        const val KEY_DISMISSED_UPDATE_TAG = "dismissed_update_tag"
        const val MAX_RECENT_PACKAGES = 8
    }
}
