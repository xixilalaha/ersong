package com.example.notificationreader2

import android.content.Context
import java.util.Calendar

object ReadAloudPrefs {
    private const val PREFS = "prefs"
    private const val KEY_MASTER_ENABLED = "read_aloud_master_enabled"
    private const val KEY_ENABLED = "read_aloud_enabled"
    private const val KEY_KNOWN = "known_notification_apps"
    private const val KEY_PLAYBACK_ROUTE = "read_aloud_playback_route"
    /** 开启后仅在锁屏界面或息屏时播报；亮屏且已解锁时不播报 */
    private const val KEY_ONLY_LOCKED_OR_SCREEN_OFF = "read_aloud_only_locked_or_screen_off"
    private const val KEY_MANUAL_INCLUDED = "read_aloud_manual_included"
    private const val KEY_HIDDEN = "read_aloud_hidden"
    private const val KEY_ANNOUNCEMENT_MODE_PREFIX = "read_aloud_announcement_mode_"
    private const val KEY_TIME_START_PREFIX = "read_aloud_time_start_"
    private const val KEY_TIME_END_PREFIX = "read_aloud_time_end_"
    /** 仅执行一次：为内置通讯应用写入默认「新消息提醒」并加入手动列表，便于首次打开即可管理 */
    private const val KEY_INITIAL_MANAGED_APPS_DONE = "read_aloud_initial_managed_apps_v1"

    enum class PlaybackRouteMode {
        /** 仅已连接蓝牙耳机等蓝牙音频设备时播报 */
        BLUETOOTH,
        /** 不按蓝牙限制，走系统默认音频输出（扬声器/有线等） */
        NORMAL
    }

    enum class AnnouncementMode {
        /** 播报应用、标题和通知正文 */
        DETAIL,
        /** 只播报应用有一条新消息 */
        TITLE_ONLY
    }

    data class ImportedConfiguration(
        val masterEnabled: Boolean,
        val onlyLockedOrScreenOff: Boolean,
        val playbackRoute: PlaybackRouteMode,
        val enabledPackages: Set<String>,
        val knownPackages: Set<String>,
        val manualIncludedPackages: Set<String>,
        val hiddenPackages: Set<String>,
        val announcementModes: Map<String, AnnouncementMode>,
    )
    // 旧版本遗留：默认全开/禁用名单；升级后统一迁移到 enabled 名单
    private const val KEY_DISABLED_LEGACY = "read_aloud_disabled"

    fun isMasterEnabled(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_MASTER_ENABLED, false)
    }

    fun setMasterEnabled(context: Context, enabled: Boolean) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().putBoolean(KEY_MASTER_ENABLED, enabled).apply()
    }

    fun isReadEnabled(context: Context, pkg: String): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val enabled = sp.getStringSet(KEY_ENABLED, emptySet()).orEmpty()
        // 新逻辑：默认关闭；只有在 enabled 集合里才朗读
        return enabled.contains(pkg)
    }

    fun setReadEnabled(context: Context, pkg: String, enabled: Boolean) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val set = sp.getStringSet(KEY_ENABLED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (enabled) set.add(pkg) else set.remove(pkg)
        sp.edit().putStringSet(KEY_ENABLED, set).apply()
    }

    fun getEnabledPackages(context: Context): Set<String> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        return sp.getStringSet(KEY_ENABLED, emptySet()).orEmpty()
    }

    fun getAnnouncementMode(context: Context, pkg: String): AnnouncementMode {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return when (sp.getString(announcementModeKey(pkg), null)) {
            "title_only" -> AnnouncementMode.TITLE_ONLY
            else -> AnnouncementMode.DETAIL
        }
    }

    fun setAnnouncementMode(context: Context, pkg: String, mode: AnnouncementMode) {
        if (pkg.isBlank()) return
        val value = when (mode) {
            AnnouncementMode.DETAIL -> "detail"
            AnnouncementMode.TITLE_ONLY -> "title_only"
        }
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().putString(announcementModeKey(pkg), value).apply()
    }

    fun removeAnnouncementMode(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().remove(announcementModeKey(pkg)).apply()
    }

    /** 每个应用的播报时间窗口，分钟范围为 [0, 1440]；默认全天。 */
    fun getNotificationTimeWindow(context: Context, pkg: String): NotificationTimeWindow {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val start = sp.getInt(timeStartKey(pkg), 0).coerceIn(0, 1440)
        val end = sp.getInt(timeEndKey(pkg), 1440).coerceIn(0, 1440)
        return NotificationTimeWindow(start, end)
    }

    fun setNotificationTimeWindow(context: Context, pkg: String, startMinute: Int, endMinute: Int) {
        if (pkg.isBlank()) return
        val start = startMinute.coerceIn(0, 1440)
        val end = endMinute.coerceIn(0, 1440)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(timeStartKey(pkg), start)
            .putInt(timeEndKey(pkg), end)
            .apply()
    }

    fun removeNotificationTimeWindow(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(timeStartKey(pkg))
            .remove(timeEndKey(pkg))
            .apply()
    }

    fun rememberKnownPackage(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val set = sp.getStringSet(KEY_KNOWN, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.add(pkg)) {
            sp.edit().putStringSet(KEY_KNOWN, set).apply()
        }
    }

    fun getKnownPackages(context: Context): Set<String> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        return sp.getStringSet(KEY_KNOWN, emptySet()).orEmpty()
    }

    fun clearKnownPackages(context: Context) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        sp.edit().putStringSet(KEY_KNOWN, emptySet()).apply()
    }

    fun getManualIncludedPackages(context: Context): Set<String> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        return sp.getStringSet(KEY_MANUAL_INCLUDED, emptySet()).orEmpty()
    }

    fun addManualIncludedPackages(context: Context, pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val set = sp.getStringSet(KEY_MANUAL_INCLUDED, emptySet())?.toMutableSet() ?: mutableSetOf()
        val toAdd = pkgs.filter { it.isNotBlank() }
        val changed = set.addAll(toAdd)
        val hidden = sp.getStringSet(KEY_HIDDEN, emptySet())?.toMutableSet() ?: mutableSetOf()
        val unhideChanged = hidden.removeAll(toAdd.toSet())
        if (changed || unhideChanged) {
            sp.edit()
                .putStringSet(KEY_MANUAL_INCLUDED, set)
                .putStringSet(KEY_HIDDEN, hidden)
                .apply()
        }
    }

    fun removeManualIncludedPackage(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val set = sp.getStringSet(KEY_MANUAL_INCLUDED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.remove(pkg)) sp.edit().putStringSet(KEY_MANUAL_INCLUDED, set).apply()
    }

    fun getHiddenPackages(context: Context): Set<String> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        return sp.getStringSet(KEY_HIDDEN, emptySet()).orEmpty()
    }

    fun addHiddenPackage(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val set = sp.getStringSet(KEY_HIDDEN, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.add(pkg)) sp.edit().putStringSet(KEY_HIDDEN, set).apply()
    }

    fun removeHiddenPackage(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val set = sp.getStringSet(KEY_HIDDEN, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.remove(pkg)) sp.edit().putStringSet(KEY_HIDDEN, set).apply()
    }

    fun getPlaybackRouteMode(context: Context): PlaybackRouteMode {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return when (sp.getString(KEY_PLAYBACK_ROUTE, null)) {
            "normal" -> PlaybackRouteMode.NORMAL
            else -> PlaybackRouteMode.BLUETOOTH
        }
    }

    fun setPlaybackRouteMode(context: Context, mode: PlaybackRouteMode) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val value = when (mode) {
            PlaybackRouteMode.BLUETOOTH -> "bluetooth"
            PlaybackRouteMode.NORMAL -> "normal"
        }
        sp.edit().putString(KEY_PLAYBACK_ROUTE, value).apply()
    }

    fun isOnlyLockedOrScreenOffEnabled(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_ONLY_LOCKED_OR_SCREEN_OFF, false)
    }

    fun setOnlyLockedOrScreenOffEnabled(context: Context, enabled: Boolean) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().putBoolean(KEY_ONLY_LOCKED_OR_SCREEN_OFF, enabled).apply()
    }

    fun getAnnouncementModes(context: Context, packages: Collection<String>): Map<String, AnnouncementMode> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return packages.asSequence()
            .filter { it.isNotBlank() }
            .associateWith { pkg ->
                when (sp.getString(announcementModeKey(pkg), null)) {
                    "title_only" -> AnnouncementMode.TITLE_ONLY
                    else -> AnnouncementMode.DETAIL
                }
            }
    }

    fun importConfiguration(context: Context, configuration: ImportedConfiguration) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        val editor = sp.edit()
            .putBoolean(KEY_MASTER_ENABLED, configuration.masterEnabled)
            .putBoolean(KEY_ONLY_LOCKED_OR_SCREEN_OFF, configuration.onlyLockedOrScreenOff)
            .putString(
                KEY_PLAYBACK_ROUTE,
                if (configuration.playbackRoute == PlaybackRouteMode.NORMAL) "normal" else "bluetooth"
            )
            .putStringSet(KEY_ENABLED, configuration.enabledPackages)
            .putStringSet(KEY_KNOWN, configuration.knownPackages)
            .putStringSet(KEY_MANUAL_INCLUDED, configuration.manualIncludedPackages)
            .putStringSet(KEY_HIDDEN, configuration.hiddenPackages)

        sp.all.keys
            .filter { it.startsWith(KEY_ANNOUNCEMENT_MODE_PREFIX) }
            .forEach(editor::remove)
        configuration.announcementModes.forEach { (pkg, mode) ->
            editor.putString(
                announcementModeKey(pkg),
                if (mode == AnnouncementMode.TITLE_ONLY) "title_only" else "detail"
            )
        }
        editor.apply()
    }

    /**
     * 管理「朗读应用」底部表时，始终纳入候选的常见通讯类包名（含 QQ / 微信 / 短信 / 电话相关）。
     * 与 [ensureInitialManagedAppsConfigured] 中的「首启五项」一致并含各 ROM 常见变体。
     */
    fun commonNotificationPickerPackages(): List<String> = listOf(
        "com.tencent.mobileqq",
        "com.tencent.mm",
        "com.tencent.wework",
        "com.android.incallui",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.mms",
        "com.android.contacts",
        "com.google.android.dialer",
        "com.miui.contacts",
        "com.miui.telecom",
    )

    /**
     * 首次进入应用时：将 QQ、微信、电话、电话服务、短信 五项加入手动管理列表，
     * 且若用户尚未为该包选择过播报样式，则默认为「新消息提醒」（[AnnouncementMode.TITLE_ONLY]）。
     * 不自动开启「开启通知播报」总开关，也不自动勾选各应用朗读开关。
     */
    fun ensureInitialManagedAppsConfigured(context: Context) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateIfNeeded(sp)
        if (sp.getBoolean(KEY_INITIAL_MANAGED_APPS_DONE, false)) return

        val seed = listOf(
            "com.tencent.mobileqq",
            "com.tencent.mm",
            "com.google.android.dialer",
            "com.android.phone",
            "com.android.mms",
        )
        for (pkg in seed) {
            if (sp.getString(announcementModeKey(pkg), null) == null) {
                setAnnouncementMode(context, pkg, AnnouncementMode.TITLE_ONLY)
            }
        }
        addManualIncludedPackages(context, seed)
        sp.edit().putBoolean(KEY_INITIAL_MANAGED_APPS_DONE, true).apply()
    }

    private fun migrateIfNeeded(sp: android.content.SharedPreferences) {
        if (sp.contains(KEY_ENABLED)) return
        // 默认关闭：迁移时不把旧“默认开启”状态带过来，避免用户意外播报
        sp.edit()
            .putStringSet(KEY_ENABLED, emptySet())
            .putStringSet(KEY_KNOWN, emptySet())
            .putStringSet(KEY_MANUAL_INCLUDED, emptySet())
            .putStringSet(KEY_HIDDEN, emptySet())
            .remove(KEY_DISABLED_LEGACY)
            .apply()
    }

    private fun announcementModeKey(pkg: String): String {
        return KEY_ANNOUNCEMENT_MODE_PREFIX + pkg
    }

    private fun timeStartKey(pkg: String) = KEY_TIME_START_PREFIX + pkg
    private fun timeEndKey(pkg: String) = KEY_TIME_END_PREFIX + pkg
}

data class NotificationTimeWindow(val startMinute: Int, val endMinute: Int) {
    fun containsNow(calendar: Calendar = Calendar.getInstance()): Boolean {
        if (startMinute == 0 && endMinute == 1440) return true
        val now = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        return if (startMinute < endMinute) {
            now >= startMinute && now < endMinute
        } else if (startMinute > endMinute) {
            now >= startMinute || now < endMinute
        } else {
            false
        }
    }

    fun displayText(): String {
        if (startMinute == 0 && endMinute == 1440) return "全天"
        return "${formatMinute(startMinute)}–${formatMinute(endMinute)}"
    }

    private fun formatMinute(minute: Int): String {
        if (minute == 1440) return "24:00"
        return "%02d:%02d".format(minute / 60, minute % 60)
    }
}
