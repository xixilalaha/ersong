package com.example.notificationreader2

import android.app.Notification
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat

class NotificationTtsListenerService : NotificationListenerService() {

    private val handler = Handler(Looper.getMainLooper())
    private val messageTracker = NotificationMessageTracker()

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "onListenerConnected (notification access granted)")
        handler.postDelayed({ processRecentActiveNotifications() }, ACTIVE_SCAN_DELAY_MS)
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        processNotification(sbn, source = "posted")
    }

    private fun processRecentActiveNotifications() {
        val now = System.currentTimeMillis()
        val notifications = try {
            activeNotifications ?: emptyArray()
        } catch (t: Throwable) {
            Log.w(TAG, "active notification scan failed", t)
            return
        }

        Log.d(TAG, "active scan count=${notifications.size}")
        notifications
            .filter { now - it.postTime in 0..ACTIVE_NOTIFICATION_GRACE_MS }
            .sortedBy { it.postTime }
            .forEach { processNotification(it, source = "active") }
    }

    private fun processNotification(sbn: StatusBarNotification, source: String) {
        // 避免把本应用自身（前台服务通知等）再次当作要朗读的通知，造成循环触发
        if (sbn.packageName == packageName) return

        val pkg = sbn.packageName
        val notification = sbn.notification ?: return
        val isForegroundService =
            (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        Log.d(
            TAG,
            "$source raw pkg=$pkg id=${sbn.id} ongoing=${sbn.isOngoing} " +
                "foregroundService=$isForegroundService postTime=${sbn.postTime}"
        )

        // 前台服务通知只表示“应用正在运行”，不是用户收到的新消息。
        // 不直接过滤所有 ongoing 通知，避免误伤来电等真正需要播报的通知。
        if (isForegroundService) {
            Log.d(TAG, "skip foreground-service notification pkg=$pkg id=${sbn.id}")
            return
        }

        // 只在实时回调中累计。连接监听器时扫描 activeNotifications 是补播检查，
        // 同一条通知可能已经在 onNotificationPosted 中统计过，不能重复计数。
        if (source == "posted") {
            NotificationStatsPrefs.incrementNotificationCount(applicationContext, pkg)
        }

        // 记录“确实发过通知”的应用，用于管理列表数据源
        ReadAloudPrefs.rememberKnownPackage(applicationContext, pkg)
        // 已移除的应用，如果之后又真实发出通知，重新出现在底部“通知过的应用”区。
        ReadAloudPrefs.removeHiddenPackage(applicationContext, pkg)

        if (!ReadAloudPrefs.isMasterEnabled(applicationContext)) {
            Log.d(TAG, "skip master disabled pkg=$pkg")
            return
        }

        // 默认关闭：仅当用户在列表里手动开启该应用时才朗读
        if (!ReadAloudPrefs.isReadEnabled(applicationContext, pkg)) {
            Log.d(TAG, "skip disabled pkg=$pkg")
            return
        }

        val timeWindow = ReadAloudPrefs.getNotificationTimeWindow(applicationContext, pkg)
        if (!timeWindow.containsNow()) {
            Log.d(TAG, "skip outside notification time window pkg=$pkg window=${timeWindow.displayText()}")
            return
        }

        if (CallStateUtils.isCallActive(applicationContext)) {
            Log.d(TAG, "skip during phone call pkg=$pkg")
            return
        }

        // 蓝牙模式：仅连接蓝牙音频输出时才朗读；正常模式不限制路由
        if (ReadAloudPrefs.getPlaybackRouteMode(applicationContext) == ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH) {
            if (!AudioRouteUtils.isBluetoothHeadsetConnected(applicationContext)) {
                Log.d(TAG, "skip bluetooth mode without headset pkg=$pkg")
                return
            }
        }

        if (ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(applicationContext)) {
            if (!PlaybackEnvironmentGate.shouldAcceptNewPlayback(applicationContext)) {
                Log.d(TAG, "skip unlocked interactive screen pkg=$pkg")
                return
            }
        }

        Log.d(TAG, "processNotification source=$source pkg=${pkg} id=${sbn.id} ongoing=${sbn.isOngoing}")
        val extras = notification.extras ?: return

        val appName = appNameForPackage(pkg)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val reminderOnly = ReadAloudPrefs.getAnnouncementMode(applicationContext, pkg) ==
            ReadAloudPrefs.AnnouncementMode.TITLE_ONLY
        val (snapshotType, snapshot) = extractSnapshot(sbn, notification, reminderOnly)
        val trackerKey = "${sbn.key}|$snapshotType"
        val now = android.os.SystemClock.elapsedRealtime()
        val delta = messageTracker.newMessages(trackerKey, snapshot, now)
        val announcements = delta.map { message ->
            if (reminderOnly) formatNewMessageOnly(appName)
            else formatDetailed(appName, title, message.text, message.sender)
        }
        Log.d(TAG, "parsed pkg=$pkg source=$snapshotType snapshot=${snapshot.size} new=${delta.size}")
        if (announcements.isEmpty()) {
            messageTracker.remember(trackerKey, snapshot, now)
            return
        }

        // Details are deltas: append them, never replace previously queued details for this key.
        // Only the content-free reminder may coalesce pending reminders.
        try {
            TtsForegroundService.start(applicationContext, announcements, sbn.key, pkg, reminderOnly)
            messageTracker.remember(trackerKey, snapshot, now)
        } catch (e: RuntimeException) {
            // A failed service start must not mark the snapshot as delivered.
            Log.e(TAG, "cannot start notification playback pkg=$pkg", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSnapshot(
        sbn: StatusBarNotification,
        notification: Notification,
        reminderOnly: Boolean
    ): Pair<String, List<NotificationMessage>> {
        if (reminderOnly) return "reminder" to listOf(NotificationMessage("reminder", timestamp = sbn.postTime))
        val extras = notification.extras
        // The framework bundle-array parser is public only from API 30; Compat supports API 29.
        val messages = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            ?.messages.orEmpty().mapNotNull { message ->
                val text = message.text?.toString()?.trim().orEmpty()
                if (text.isBlank()) null else {
                    val person = message.person
                    val sender = person?.name?.toString().orEmpty()
                    NotificationMessage(text, sender, message.timestamp.takeIf { it > 0 },
                        person?.key ?: person?.uri ?: sender)
                }
            }
        // MessagingStyle and textLines often describe the SAME messages. Use one representation.
        if (messages.isNotEmpty()) return "messages" to messages
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            .orEmpty().mapNotNull { line ->
                line?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { NotificationMessage(it) }
            }
        if (lines.isNotEmpty()) return "lines" to lines
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        // Plain notifications expose no message ID: a new postTime is treated as a new event.
        return "plain" to if (text.isBlank()) emptyList() else
            listOf(NotificationMessage(text, timestamp = sbn.postTime, senderId = title))
    }

    private fun formatDetailed(appName: String, title: String, detail: String, sender: String): String {
        val spokenDetail = SpeechTextNormalizer.normalizeIsolatedContent(detail)
        return joinNotBlank(appName, title, sender.takeUnless { it == title }.orEmpty(), spokenDetail)
    }

    private fun formatNewMessageOnly(appName: String): String {
        return listOf(appName.trim(), "你有一条新消息")
            .filter { it.isNotBlank() }
            .joinToString(" ")
    }

    private fun joinNotBlank(vararg parts: String): String {
        return parts
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString("：")
    }

    private fun appNameForPackage(pkg: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString().trim().ifBlank { pkg }
        } catch (_: Throwable) {
            pkg
        }
    }

    companion object {
        private const val TAG = "NotifTTS"
        private const val ACTIVE_SCAN_DELAY_MS = 500L
        private const val ACTIVE_NOTIFICATION_GRACE_MS = 2 * 60 * 1000L
    }

}
