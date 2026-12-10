package com.example.notificationreader2

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class TtsForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    private var speaker: TtsSpeaker? = null
    private val queue = SpeechQueue()
    private val isSpeaking: Boolean get() = queue.active != null
    private var destroyed = false
    private var stopping = false
    private var speakerVersion = 0L
    private var focusAttempts = 0
    private var pendingSpeakRunnable: Runnable? = null
    private val handler by lazy { android.os.Handler(mainLooper) }
    private var stopRunnable: Runnable? = null
    private var speakWatchdog: Runnable? = null
    private var retryRunnable: Runnable? = null
    private var lastStartId: Int = 0
    private var currentEnginePkg: String? = null
    private var mediaSession: MediaSession? = null
    private val externalMediaMonitors = mutableMapOf<MediaSession.Token, ExternalMediaMonitor>()
    private var externalMediaMonitoringRegistered: Boolean = false
    private var externalPauseDetectionArmed: Boolean = false
    private var armExternalPauseDetectionRunnable: Runnable? = null
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val mediaSessionManager by lazy {
        getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    }
    private val speechAudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
    private val duckingFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setForceDucking(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ change ->
                Log.d(TAG, "audio focus change=$change")
                if (hasDuckingAudioFocus && (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)) {
                    stopAllPlaybackAndSelf()
                }
            }, handler)
            .build()
    }
    private var hasDuckingAudioFocus: Boolean = false
    private val mediaSessionCallback = object : MediaSession.Callback() {
        override fun onPause() {
            stopFromMediaControl("pause")
        }

        override fun onStop() {
            stopFromMediaControl("stop")
        }
    }
    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            syncExternalMediaControllers(controllers.orEmpty())
        }
    /** API 31+ 为 [TelephonyCallback]；否则为 [PhoneStateListener] */
    private var callStateListenerHolder: Any? = null
    /** 用户解锁后清空待播队列（当前句仍播完），见 [ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled] */
    private var userUnlockReceiver: BroadcastReceiver? = null

    private var routeMonitoringRegistered = false
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (bluetoothOnly() && (removedDevices.any { AudioRouteUtils.isBluetoothOutput(it) } ||
                    !AudioRouteUtils.isBluetoothHeadsetConnected(this@TtsForegroundService))) {
                Log.d(TAG, "Bluetooth output removed: cancel playback")
                stopAllPlaybackAndSelf()
            }
        }
    }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && bluetoothOnly()) {
                stopAllPlaybackAndSelf()
            }
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private val legacyCallStateListener: PhoneStateListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            handler.post { onCallStateChangedInternal(state) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        ensureChannel()
        registerUserUnlockReceiver()
        registerRouteMonitoring()
        rebuildSpeakerIfNeeded(desired = desiredEngineFromPrefs(), force = true)
    }

    override fun onDestroy() {
        destroyed = true
        stopping = true
        ++speakerVersion
        cancelPlaybackCallbacks()
        handler.removeCallbacksAndMessages(null)
        queue.clear()
        speaker?.stopNow()
        speaker?.shutdown()
        speaker = null
        stopExternalMediaPauseMonitoring()
        releaseMediaSession()
        abandonDuckingAudioFocus()
        unregisterUserUnlockReceiver()
        unregisterCallStateListener()
        unregisterRouteMonitoring()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        val previewOwner = intent?.getStringExtra(EXTRA_PREVIEW_OWNER)
        val isPreview = action == ACTION_PREVIEW && !previewOwner.isNullOrBlank()
        val text = intent?.getStringExtra(EXTRA_TEXT).orEmpty()
        val texts = intent?.getStringArrayListExtra(EXTRA_TEXTS).orEmpty()
        val collapseKey = intent?.getStringExtra(EXTRA_COLLAPSE_KEY)
        val sourcePackage = intent?.getStringExtra(EXTRA_SOURCE_PACKAGE)
        val replacePending = intent?.getBooleanExtra(EXTRA_REPLACE_PENDING, false) ?: false
        val incoming = when {
            texts.isNotEmpty() -> texts.filter { it.isNotBlank() }
            text.isNotBlank() -> listOf(text)
            else -> emptyList()
        }
        Log.d(TAG, "onStartCommand texts=${incoming.size} textLen=${incoming.sumOf { it.length }}")

        if (action == ACTION_STOP_ALL) {
            Log.d(TAG, "stop all requested")
            stopAllPlaybackAndSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_STOP_PREVIEW) {
            if (previewOwner != null) cancelPreview(previewOwner)
            if (!isSpeaking && queue.isEmpty()) stopSelf() else speakNextIfIdle()
            return START_NOT_STICKY
        }

        stopping = false
        stopRunnable?.let { handler.removeCallbacks(it) }
        stopRunnable = null
        registerUserUnlockReceiver()
        registerRouteMonitoring()
        startForeground(NOTIF_ID, buildNotification())

        if (action == ACTION_RELOAD_ENGINE) {
            Log.d(TAG, "reload engine requested")
            val desired = intent.getStringExtra(EXTRA_ENGINE) ?: desiredEngineFromPrefs()
            rebuildSpeakerIfNeeded(desired = desired, force = true)
            // Rebuild requeues the interrupted item and invalidates its callbacks.
            speakNextIfIdle()
            return START_NOT_STICKY
        }

        if (!isPreview && !ReadAloudPrefs.isMasterEnabled(applicationContext)) {
            Log.d(TAG, "skip incoming because master switch is off")
            stopAllPlaybackAndSelf()
            return START_NOT_STICKY
        }

        if (CallStateUtils.isCallActive(applicationContext)) {
            Log.d(TAG, "skip incoming because phone call is active")
            stopAllPlaybackAndSelf()
            return START_NOT_STICKY
        }

        // 兜底：即使没有显式 reload，也确保当前 speaker 使用最新选择的引擎
        rebuildSpeakerIfNeeded(desired = desiredEngineFromPrefs(), force = false)

        if (incoming.isNotEmpty()) {
            if (isPreview) {
                cancelPreview(previewOwner!!)
                queue.enqueue(listOf(SpeechItem(null, incoming.first(), null,
                    previewOwner = previewOwner, options = SpeechSettingsPrefs.read(this))))
            } else if (ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(applicationContext) &&
                !PlaybackEnvironmentGate.shouldAcceptNewPlayback(applicationContext)
            ) {
                Log.d(TAG, "skip enqueue: screen on and unlocked")
            } else {
                enqueue(collapseKey, incoming, sourcePackage, replacePending)
            }
        }

        // 有新内容进来就取消停止计划
        stopRunnable?.let { handler.removeCallbacks(it) }
        stopRunnable = null

        speakNextIfIdle()
        return START_NOT_STICKY
    }

    private fun cancelPlaybackCallbacks() {
        pendingSpeakRunnable?.let { handler.removeCallbacks(it) }
        pendingSpeakRunnable = null
        speakWatchdog?.let { handler.removeCallbacks(it) }
        speakWatchdog = null
        retryRunnable?.let { handler.removeCallbacks(it) }
        retryRunnable = null
    }

    private fun stopAllPlaybackAndSelf() {
        if (destroyed || stopping) return
        stopping = true
        ++speakerVersion
        stopRunnable?.let { handler.removeCallbacks(it) }
        stopRunnable = null
        cancelPlaybackCallbacks()
        queue.clear()
        focusAttempts = 0
        deactivateMediaSession()
        speaker?.stopNow()
        speaker?.shutdown()
        speaker = null
        abandonDuckingAudioFocus()
        unregisterUserUnlockReceiver()
        unregisterCallStateListener()
        unregisterRouteMonitoring()
        stopSelf()
    }

    private fun bluetoothOnly() = ReadAloudPrefs.getPlaybackRouteMode(applicationContext) ==
        ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH

    private fun canContinuePlayback() =
        (ReadAloudPrefs.isMasterEnabled(applicationContext) || (queue.active?.item ?: queue.peekPending())?.previewOwner != null) &&
        !CallStateUtils.isCallActive(applicationContext) &&
        (!bluetoothOnly() || AudioRouteUtils.isBluetoothHeadsetConnected(applicationContext))

    /** Cancel only the settings screen's preview, preserving real notifications and their callbacks. */
    private fun cancelPreview(owner: String) {
        queue.discardPending { it.previewOwner == owner }
        if (queue.active?.item?.previewOwner == owner) {
            cancelPlaybackCallbacks()
            queue.interrupt(requeue = false)
            speaker?.stopNow()
            focusAttempts = 0
        }
    }

    private fun registerRouteMonitoring() {
        if (routeMonitoringRegistered) return
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler)
        ContextCompat.registerReceiver(this, noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        routeMonitoringRegistered = true
    }

    private fun unregisterRouteMonitoring() {
        if (!routeMonitoringRegistered) return
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        unregisterReceiver(noisyReceiver)
        routeMonitoringRegistered = false
    }

    private fun registerUserUnlockReceiver() {
        if (userUnlockReceiver != null) return
        userUnlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                handler.post { onUserUnlockBroadcast(intent?.action) }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                addAction(Intent.ACTION_USER_UNLOCKED)
            }
        }
        ContextCompat.registerReceiver(
            this,
            userUnlockReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun unregisterUserUnlockReceiver() {
        val r = userUnlockReceiver ?: return
        try {
            unregisterReceiver(r)
        } catch (_: Throwable) {
        }
        userUnlockReceiver = null
    }

    private fun onUserUnlockBroadcast(action: String?) {
        if (!ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(applicationContext)) return
        val ok = when (action) {
            Intent.ACTION_USER_PRESENT -> true
            Intent.ACTION_USER_UNLOCKED -> true
            else -> false
        }
        if (!ok) return
        drainPendingQueueDueToUserUnlock()
    }

    /** 解锁后不中断当前句，仅丢弃队列中尚未开始的条目 */
    private fun drainPendingQueueDueToUserUnlock() {
        val n = queue.size
        if (n == 0) return
        queue.discardPending { it.previewOwner == null }
        Log.d(TAG, "user unlocked: cleared pending queue (dropped $n)")
        syncCallStateListenerRegistration()
    }

    private fun enqueue(collapseKey: String?, texts: List<String>, sourcePackage: String?, replacePending: Boolean) {
        val items = texts.flatMap { text ->
            SpeechChunks.split(text).map { SpeechItem(collapseKey, it, sourcePackage, replacePending) }
        }
        val rejected = queue.enqueue(items)
        Log.d(TAG, "enqueue incoming=${items.size} pending=${queue.size} rejected=$rejected")
        if (rejected > 0) Log.w(TAG, "speech queue full: rejected $rejected new chunks")
        syncCallStateListenerRegistration()
    }

    private fun desiredEngineFromPrefs(): String? =
        SpeechSettingsPrefs.engine(this)

    private fun rebuildSpeakerIfNeeded(desired: String?, force: Boolean) {
        if (destroyed || stopping) return
        val normalized = desired?.takeIf { it.isNotBlank() }
        if (!force && speaker != null && normalized == currentEnginePkg) return
        cancelPlaybackCallbacks()
        queue.interrupt(requeue = true)
        val version = ++speakerVersion
        speaker?.stopNow()
        speaker?.shutdown()
        currentEnginePkg = normalized
        speaker = TtsSpeaker(this, normalized) { ready ->
            handler.post {
                if (!destroyed && !stopping && version == speakerVersion) {
                    if (ready) speakNextIfIdle() else {
                        android.widget.Toast.makeText(this, "语音引擎初始化失败，请检查中文语音设置", android.widget.Toast.LENGTH_LONG).show()
                        stopAllPlaybackAndSelf()
                    }
                }
            }
        }
    }

    private fun isSourceAllowed(sourcePackage: String?): Boolean = sourcePackage == null ||
        (ReadAloudPrefs.isReadEnabled(applicationContext, sourcePackage) &&
            ReadAloudPrefs.getNotificationTimeWindow(applicationContext, sourcePackage).containsNow())

    private fun speakNextIfIdle() {
        if (destroyed || stopping) return
        syncCallStateListenerRegistration()
        if (isSpeaking || retryRunnable != null) return
        if (!canContinuePlayback()) {
            stopAllPlaybackAndSelf()
            return
        }
        // Recheck per-app schedules as queued messages may cross a time-window boundary.
        val discarded = queue.discardPending { !isSourceAllowed(it.sourcePackage) }
        if (discarded > 0) {
            Log.d(TAG, "discard outside app playback settings count=$discarded")
            syncCallStateListenerRegistration()
        }
        if (queue.isEmpty()) {
            deactivateMediaSession()
            abandonDuckingAudioFocus()
            scheduleStop()
            return
        }
        val sp = speaker ?: run {
            rebuildSpeakerIfNeeded(desiredEngineFromPrefs(), force = true)
            return
        }
        // TtsSpeaker owns a bounded initialization retry/timeout, and calls us when ready.
        if (!sp.isReady()) return
        val active = queue.begin() ?: return
        val token = active.token
        // Preserve the short first-utterance delay required by some Xiaomi engines.
        val submit = Runnable {
            pendingSpeakRunnable = null
            if (destroyed || stopping || !queue.isCurrent(token) || speaker !== sp) return@Runnable
            if (!canContinuePlayback()) {
                stopAllPlaybackAndSelf()
                return@Runnable
            }
            if (active.item.previewOwner == null && ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(applicationContext) &&
                !PlaybackEnvironmentGate.shouldAcceptNewPlayback(applicationContext)) {
                queue.interrupt(requeue = false)
                queue.discardPending { it.previewOwner == null }
                speakNextIfIdle()
                return@Runnable
            }
            if (!isSourceAllowed(active.item.sourcePackage)) {
                queue.finish(token)
                speakNextIfIdle()
                return@Runnable
            }
            if (!requestDuckingAudioFocus()) {
                queue.interrupt(requeue = true)
                deactivateMediaSession()
                if (++focusAttempts >= 3) {
                    Log.w(TAG, "audio focus refused after 3 attempts; cancel playback")
                    stopAllPlaybackAndSelf()
                } else {
                    val retry = Runnable { retryRunnable = null; speakNextIfIdle() }
                    retryRunnable = retry
                    handler.postDelayed(retry, 500L)
                }
                return@Runnable
            }
            focusAttempts = 0
            activateMediaSessionForPlayback()
            val watchdog = Runnable {
                if (queue.isCurrent(token) && speaker === sp) {
                    Log.w(TAG, "speech timeout token=$token")
                    finishSpeech(token, sp, success = false)
                }
            }
            speakWatchdog = watchdog
            val options = active.item.options ?: SpeechSettingsPrefs.read(this)
            handler.postDelayed(watchdog, SpeechChunks.timeoutMs(active.item.text, options.rate))
            Log.d(TAG, "dequeue token=$token chars=${active.item.text.length} pending=${queue.size}")
            sp.speak(active.item.text, options) { success ->
                handler.post { finishSpeech(token, sp, success) }
            }
        }
        pendingSpeakRunnable = submit
        handler.postDelayed(submit, 80L)
    }

    private fun finishSpeech(token: Long, sp: TtsSpeaker, success: Boolean) {
        if (destroyed || stopping || speaker !== sp || !queue.isCurrent(token)) return
        cancelPlaybackCallbacks()
        Log.d(TAG, "complete token=$token success=$success pending=${queue.size}")
        if (success) {
            queue.finish(token)
            if (sp.shouldRefreshAfterSpeak()) rebuildSpeakerIfNeeded(desiredEngineFromPrefs(), force = true)
        } else {
            // Stop the actual engine BEFORE advancing; retry this chunk at most once.
            sp.stopNow()
            val retried = queue.retry(token)
            Log.w(TAG, "speech failed token=$token retry=$retried")
            deactivateMediaSession()
            abandonDuckingAudioFocus()
            if (queue.isNotEmpty()) rebuildSpeakerIfNeeded(desiredEngineFromPrefs(), force = true)
        }
        speakNextIfIdle()
    }

    /**
     * 播报期间临时对外声明为「正在播放」，让耳机暂停键优先交给本服务。
     * 它不会暂停原来的音乐；停止 TTS 并释放 duck 焦点后，音乐会恢复正常音量。
     */
    private fun activateMediaSessionForPlayback() {
        startExternalMediaPauseMonitoring()
        val session = mediaSession ?: MediaSession(this, MEDIA_SESSION_TAG).also {
            it.setCallback(mediaSessionCallback, handler)
            it.setPlaybackToLocal(speechAudioAttributes)
            mediaSession = it
        }
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .setActions(
                    PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP
                )
                .build()
        )
        session.isActive = true
        Log.d(TAG, "media session activated for TTS")
    }

    private fun deactivateMediaSession() {
        stopExternalMediaPauseMonitoring()
        val session = mediaSession ?: return
        try {
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                    .setActions(0L)
                    .build()
            )
            session.isActive = false
            Log.d(TAG, "media session deactivated")
        } catch (t: Throwable) {
            Log.w(TAG, "deactivate media session failed", t)
        }
    }

    private fun releaseMediaSession() {
        val session = mediaSession ?: return
        mediaSession = null
        try {
            session.setCallback(null)
            session.isActive = false
            session.release()
            Log.d(TAG, "media session released")
        } catch (t: Throwable) {
            Log.w(TAG, "release media session failed", t)
        }
    }

    private fun stopFromMediaControl(command: String) {
        if (!hasPlaybackWork()) {
            deactivateMediaSession()
            return
        }
        Log.d(TAG, "media control=$command: stop current TTS and clear pending=${queue.size}")
        stopAllPlaybackAndSelf()
    }

    /**
     * 部分定制系统会固定把蓝牙暂停键发给原音乐应用，即使 TTS 的会话已激活。
     * 此时通过已授权的 NotificationListener 监听原媒体会话：若它在播报期间
     * 从 PLAYING 变为 PAUSED/STOPPED，就按用户的「停止所有播报」意图处理。
     */
    private fun startExternalMediaPauseMonitoring() {
        if (externalMediaMonitoringRegistered) return
        val listenerComponent = ComponentName(this, NotificationTtsListenerService::class.java)
        try {
            mediaSessionManager.addOnActiveSessionsChangedListener(
                activeSessionsChangedListener,
                listenerComponent,
                handler
            )
            externalMediaMonitoringRegistered = true
            syncExternalMediaControllers(mediaSessionManager.getActiveSessions(listenerComponent))

            externalPauseDetectionArmed = false
            val arm = Runnable {
                armExternalPauseDetectionRunnable = null
                externalPauseDetectionArmed = hasPlaybackWork()
                Log.d(TAG, "external media pause detection armed=$externalPauseDetectionArmed")
            }
            armExternalPauseDetectionRunnable = arm
            handler.postDelayed(arm, EXTERNAL_PAUSE_ARM_DELAY_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "start external media pause monitoring failed", t)
            stopExternalMediaPauseMonitoring()
        }
    }

    private fun syncExternalMediaControllers(controllers: List<MediaController>) {
        if (!externalMediaMonitoringRegistered) return
        val externalControllers = controllers
            .filter { it.packageName != packageName }
            .associateBy { it.sessionToken }

        val removedTokens = externalMediaMonitors.keys - externalControllers.keys
        for (token in removedTokens) {
            externalMediaMonitors.remove(token)?.let { monitor ->
                try {
                    monitor.controller.unregisterCallback(monitor.callback)
                } catch (_: Throwable) {
                }
            }
        }

        for ((token, controller) in externalControllers) {
            if (externalMediaMonitors.containsKey(token)) continue
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    onExternalPlaybackStateChanged(token, state?.state ?: PlaybackState.STATE_NONE)
                }
            }
            val monitor = ExternalMediaMonitor(
                controller = controller,
                callback = callback,
                lastPlaybackState = controller.playbackState?.state ?: PlaybackState.STATE_NONE
            )
            externalMediaMonitors[token] = monitor
            try {
                controller.registerCallback(callback, handler)
                Log.d(
                    TAG,
                    "monitor external media pkg=${controller.packageName} state=${monitor.lastPlaybackState}"
                )
            } catch (t: Throwable) {
                externalMediaMonitors.remove(token)
                Log.w(TAG, "register external media callback failed pkg=${controller.packageName}", t)
            }
        }
    }

    private fun onExternalPlaybackStateChanged(token: MediaSession.Token, newState: Int) {
        val monitor = externalMediaMonitors[token] ?: return
        val oldState = monitor.lastPlaybackState
        monitor.lastPlaybackState = newState
        Log.d(
            TAG,
            "external media state pkg=${monitor.controller.packageName} $oldState->$newState " +
                "armed=$externalPauseDetectionArmed"
        )

        val stoppedByMediaControl =
            oldState == PlaybackState.STATE_PLAYING &&
                (newState == PlaybackState.STATE_PAUSED || newState == PlaybackState.STATE_STOPPED)
        if (externalPauseDetectionArmed && stoppedByMediaControl && hasPlaybackWork()) {
            Log.d(TAG, "external media paused during TTS: stop current and clear pending=${queue.size}")
            stopAllPlaybackAndSelf()
        }
    }

    private fun stopExternalMediaPauseMonitoring() {
        armExternalPauseDetectionRunnable?.let { handler.removeCallbacks(it) }
        armExternalPauseDetectionRunnable = null
        externalPauseDetectionArmed = false

        if (externalMediaMonitoringRegistered) {
            try {
                mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            } catch (t: Throwable) {
                Log.w(TAG, "remove active media sessions listener failed", t)
            }
        }
        externalMediaMonitoringRegistered = false

        for (monitor in externalMediaMonitors.values) {
            try {
                monitor.controller.unregisterCallback(monitor.callback)
            } catch (_: Throwable) {
            }
        }
        externalMediaMonitors.clear()
    }

    private fun requestDuckingAudioFocus(): Boolean {
        if (hasDuckingAudioFocus) return true
        val result = try {
            audioManager.requestAudioFocus(duckingFocusRequest)
        } catch (t: Throwable) {
            Log.w(TAG, "request audio focus failed", t)
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        hasDuckingAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (hasDuckingAudioFocus) {
            Log.d(TAG, "ducking audio focus granted")
        } else {
            Log.w(TAG, "ducking audio focus not granted result=$result")
        }
        return hasDuckingAudioFocus
    }

    private fun abandonDuckingAudioFocus() {
        if (!hasDuckingAudioFocus) return
        try {
            audioManager.abandonAudioFocusRequest(duckingFocusRequest)
        } catch (t: Throwable) {
            Log.w(TAG, "abandon audio focus failed", t)
        }
        hasDuckingAudioFocus = false
        Log.d(TAG, "ducking audio focus abandoned")
    }

    private fun hasPlaybackWork(): Boolean {
        return isSpeaking || queue.isNotEmpty()
    }

    private fun syncCallStateListenerRegistration() {
        if (hasPlaybackWork()) {
            registerCallStateListenerIfPossible()
        } else {
            unregisterCallStateListener()
        }
    }

    private fun registerCallStateListenerIfPossible() {
        if (callStateListenerHolder != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val tm = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handler.post { onCallStateChangedInternal(state) }
                    }
                }
                tm.registerTelephonyCallback(mainExecutor, cb)
                callStateListenerHolder = cb
            } else {
                @Suppress("DEPRECATION")
                tm.listen(legacyCallStateListener, PhoneStateListener.LISTEN_CALL_STATE)
                callStateListenerHolder = legacyCallStateListener
            }
            Log.d(TAG, "telephony call-state listener registered")
        } catch (t: Throwable) {
            Log.w(TAG, "register telephony listener failed", t)
        }
    }

    private fun unregisterCallStateListener() {
        val holder = callStateListenerHolder ?: return
        callStateListenerHolder = null
        val tm = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && holder is TelephonyCallback) {
                tm.unregisterTelephonyCallback(holder)
            } else if (holder is PhoneStateListener) {
                @Suppress("DEPRECATION")
                tm.listen(holder, PhoneStateListener.LISTEN_NONE)
            }
            Log.d(TAG, "telephony call-state listener unregistered")
        } catch (t: Throwable) {
            Log.w(TAG, "unregister telephony listener failed", t)
        }
    }

    private fun onCallStateChangedInternal(state: Int) {
        if (!CallStateUtils.isActiveState(state)) return
        if (!hasPlaybackWork()) return
        Log.d(TAG, "phone call state=$state: cancel TTS playback")
        stopAllPlaybackAndSelf()
    }

    private fun scheduleStop() {
        if (stopRunnable != null) return
        val r = Runnable {
            stopRunnable = null
            stopSelfResult(lastStartId)
        }
        stopRunnable = r
        // 给连续通知和短句尾音留足时间，避免服务刚空闲就回收。
        handler.postDelayed(r, 15000)
    }

    private fun buildNotification(): android.app.Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags = if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("通知朗读中")
            .setContentText("正在播报最新通知")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "通知朗读",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    companion object {
        private const val TAG = "NotifTTS_FG"
        private const val CHANNEL_ID = "notif_tts"
        private const val MEDIA_SESSION_TAG = "NotificationTtsPlayback"
        private const val EXTERNAL_PAUSE_ARM_DELAY_MS = 400L
        private const val NOTIF_ID = 1001
        private const val ACTION_RELOAD_ENGINE = "com.example.notificationreader2.action.RELOAD_ENGINE"
        private const val ACTION_STOP_ALL = "com.example.notificationreader2.action.STOP_ALL"
        private const val ACTION_PREVIEW = "com.example.notificationreader2.action.PREVIEW"
        private const val ACTION_STOP_PREVIEW = "com.example.notificationreader2.action.STOP_PREVIEW"
        private const val EXTRA_PREVIEW_OWNER = "extra_preview_owner"
        private const val EXTRA_ENGINE = "extra_engine"
        private const val EXTRA_TEXTS = "extra_texts"
        private const val EXTRA_COLLAPSE_KEY = "extra_collapse_key"
        private const val EXTRA_REPLACE_PENDING = "extra_replace_pending"
        private const val EXTRA_SOURCE_PACKAGE = "extra_source_pkg"
        const val EXTRA_TEXT = "extra_text"

        fun preview(context: Context, owner: String, text: String) {
            context.startForegroundService(Intent(context, TtsForegroundService::class.java).apply {
                action = ACTION_PREVIEW
                putExtra(EXTRA_PREVIEW_OWNER, owner)
                putExtra(EXTRA_TEXT, text)
            })
        }

        fun stopPreview(context: Context, owner: String) {
            context.startService(Intent(context, TtsForegroundService::class.java).apply {
                action = ACTION_STOP_PREVIEW
                putExtra(EXTRA_PREVIEW_OWNER, owner)
            })
        }

        fun start(context: Context, text: String) {
            val i = Intent(context, TtsForegroundService::class.java).apply {
                putExtra(EXTRA_TEXT, text)
            }
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun start(context: Context, texts: List<String>, collapseKey: String?, sourcePackage: String?, replacePending: Boolean = false) {
            if (texts.isEmpty()) return
            val i = Intent(context, TtsForegroundService::class.java).apply {
                putStringArrayListExtra(EXTRA_TEXTS, ArrayList(texts))
                putExtra(EXTRA_COLLAPSE_KEY, collapseKey)
                putExtra(EXTRA_SOURCE_PACKAGE, sourcePackage)
                putExtra(EXTRA_REPLACE_PENDING, replacePending)
            }
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun reloadEngine(context: Context, enginePkg: String?) {
            val i = Intent(context, TtsForegroundService::class.java).apply {
                action = ACTION_RELOAD_ENGINE
                putExtra(EXTRA_ENGINE, enginePkg)
            }
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stopAll(context: Context) {
            val i = Intent(context, TtsForegroundService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            context.startService(i)
        }
    }

    private data class ExternalMediaMonitor(
        val controller: MediaController,
        val callback: MediaController.Callback,
        var lastPlaybackState: Int
    )
}
