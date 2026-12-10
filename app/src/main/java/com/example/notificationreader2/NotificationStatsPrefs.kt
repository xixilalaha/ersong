package com.example.notificationreader2

import android.content.Context

/** 保存每个外部应用被系统分发给通知监听器的通知次数。 */
object NotificationStatsPrefs {
    private const val PREFS = "notification_stats"
    private const val KEY_COUNT_PREFIX = "count_"

    fun incrementNotificationCount(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = countKey(pkg)
        val next = sp.getLong(key, 0L).coerceAtLeast(0L) + 1L
        sp.edit().putLong(key, next).apply()
    }

    fun getNotificationCount(context: Context, pkg: String): Long {
        if (pkg.isBlank()) return 0L
        return context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(countKey(pkg), 0L)
            .coerceAtLeast(0L)
    }

    private fun countKey(pkg: String): String = KEY_COUNT_PREFIX + pkg
}
