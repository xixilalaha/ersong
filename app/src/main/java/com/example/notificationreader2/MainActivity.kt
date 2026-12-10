package com.example.notificationreader2

import android.content.DialogInterface
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import android.app.TimePickerDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.textfield.TextInputEditText
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textview.MaterialTextView
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private val requestPostNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val requestReadPhoneState =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val exportConfigLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) exportConfiguration(uri)
        }

    private val importConfigLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importConfiguration(uri)
        }

    private lateinit var adapter: AppToggleAdapter
    private var audioManager: AudioManager? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var syncingMasterSwitch: Boolean = false
    private var syncingLockedScreenSwitch: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ReadAloudPrefs.ensureInitialManagedAppsConfigured(this)

        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestPostNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.READ_PHONE_STATE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestReadPhoneState.launch(android.Manifest.permission.READ_PHONE_STATE)
        }

        setupMasterSwitch()
        setupOnlyLockedOrScreenOffSwitch()

        findViewById<View>(R.id.notificationStatusCard).setOnClickListener {
            openNotificationAccessSettings()
        }
        findViewById<View>(R.id.ttsStatusCard).setOnClickListener {
            showTtsEnginePicker()
        }
        findViewById<View>(R.id.audioStatusCard).setOnClickListener {
            showPlaybackModePicker()
        }
        findViewById<MaterialButton>(R.id.manageAppsButton).setOnClickListener {
            showManageAppsBottomSheet()
        }
        findViewById<MaterialButton>(R.id.exportConfigButton).setOnClickListener {
            exportConfigLauncher.launch("notification-reader-config.json")
        }
        findViewById<MaterialButton>(R.id.importConfigButton).setOnClickListener {
            importConfigLauncher.launch(arrayOf("application/json", "text/json", "*/*"))
        }

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        updateStatusUi()
    }

    override fun onStart() {
        super.onStart()
        val am = audioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                updateStatusUi()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                updateStatusUi()
            }
        }
        deviceCallback = cb
        am.registerAudioDeviceCallback(cb, null)
        updateStatusUi()
    }

    override fun onStop() {
        val am = audioManager
        val cb = deviceCallback
        if (am != null && cb != null) {
            am.unregisterAudioDeviceCallback(cb)
        }
        deviceCallback = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updateStatusUi()
    }

    private fun updateStatusUi() {
        val masterSwitch = findViewById<SwitchMaterial>(R.id.masterReadSwitch)
        val masterEnabled = ReadAloudPrefs.isMasterEnabled(this)
        if (masterSwitch.isChecked != masterEnabled) {
            syncingMasterSwitch = true
            masterSwitch.isChecked = masterEnabled
            syncingMasterSwitch = false
        }

        val lockedSwitch = findViewById<SwitchMaterial>(R.id.onlyLockedOrScreenOffSwitch)
        val lockedPref = ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(this)
        if (lockedSwitch.isChecked != lockedPref) {
            syncingLockedScreenSwitch = true
            lockedSwitch.isChecked = lockedPref
            syncingLockedScreenSwitch = false
        }

        val tv = findViewById<com.google.android.material.textview.MaterialTextView>(R.id.headsetStatusText)
        val audioModeTitle = findViewById<com.google.android.material.textview.MaterialTextView>(R.id.audioModeTitleText)
        when (ReadAloudPrefs.getPlaybackRouteMode(this)) {
            ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH -> {
                audioModeTitle.setText(R.string.read_aloud_mode_bluetooth)
                val connected = AudioRouteUtils.isBluetoothHeadsetConnected(this)
                tv.setText(if (connected) R.string.bt_headset_connected else R.string.bt_headset_disconnected)
            }
            ReadAloudPrefs.PlaybackRouteMode.NORMAL -> {
                audioModeTitle.setText(R.string.read_aloud_mode_normal)
                tv.setText(R.string.normal_mode_broadcast_status)
            }
        }

        val notifTv = findViewById<com.google.android.material.textview.MaterialTextView>(R.id.notifAccessStatusText)
        notifTv.text = if (isNotificationListenerEnabled()) "已开启" else "未开启"

        val ttsTv = findViewById<com.google.android.material.textview.MaterialTextView>(R.id.ttsEngineStatusText)
        ttsTv.text = buildTtsEngineStatusText()
    }

    private fun setupMasterSwitch() {
        val masterSwitch = findViewById<SwitchMaterial>(R.id.masterReadSwitch)
        masterSwitch.isChecked = ReadAloudPrefs.isMasterEnabled(this)
        masterSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (syncingMasterSwitch) return@setOnCheckedChangeListener

            if (isChecked) {
                val missingPermissions = getMissingRequiredPermissions()
                if (missingPermissions.isNotEmpty()) {
                    syncingMasterSwitch = true
                    masterSwitch.isChecked = false
                    syncingMasterSwitch = false
                    ReadAloudPrefs.setMasterEnabled(this, false)
                    showMissingPermissionsDialog(missingPermissions)
                    return@setOnCheckedChangeListener
                }
                ReadAloudPrefs.setMasterEnabled(this, true)
                Toast.makeText(this, "通知播报已开启", Toast.LENGTH_SHORT).show()
            } else {
                ReadAloudPrefs.setMasterEnabled(this, false)
                TtsForegroundService.stopAll(this)
                Toast.makeText(this, "通知播报已关闭", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupOnlyLockedOrScreenOffSwitch() {
        val sw = findViewById<SwitchMaterial>(R.id.onlyLockedOrScreenOffSwitch)
        sw.isChecked = ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(this)
        sw.setOnCheckedChangeListener { _, isChecked ->
            if (syncingLockedScreenSwitch) return@setOnCheckedChangeListener
            ReadAloudPrefs.setOnlyLockedOrScreenOffEnabled(this, isChecked)
        }
    }

    private fun openNotificationAccessSettings() {
        startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun showTtsEnginePicker() {
        val services = packageManager.queryIntentServices(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            0
        )
        val items = services
            .mapNotNull { it.serviceInfo?.packageName }
            .distinct()
            .map { pkg ->
                val label = try {
                    val ai = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(ai).toString()
                } catch (_: Throwable) {
                    pkg
                }
                label to pkg
            }
            .sortedBy { it.first }

        if (items.isEmpty()) {
            Toast.makeText(
                this,
                "未找到可用的 TTS 引擎，请先安装一个（例如 Google 文字转语音）后再试。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val current = getSharedPreferences("prefs", MODE_PRIVATE).getString("tts_engine", null)
            ?: Settings.Secure.getString(contentResolver, "tts_default_synth")
        val labels = items.map { (label, pkg) -> "$label\n$pkg" }.toTypedArray()
        var selected = items.indexOfFirst { it.second == current }.coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.pick_tts_engine))
            .setSingleChoiceItems(labels, selected) { _, which -> selected = which }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val enginePkg = items[selected].second
                getSharedPreferences("prefs", MODE_PRIVATE)
                    .edit()
                    .putString("tts_engine", enginePkg)
                    .commit()
                TtsForegroundService.reloadEngine(this, enginePkg)
                updateStatusUi()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportConfiguration(uri: Uri) {
        val enabled = ReadAloudPrefs.getEnabledPackages(this)
        val known = ReadAloudPrefs.getKnownPackages(this)
        val manual = ReadAloudPrefs.getManualIncludedPackages(this)
        val hidden = ReadAloudPrefs.getHiddenPackages(this)
        val configuredPackages = enabled + known + manual + hidden
        val announcementModes = ReadAloudPrefs.getAnnouncementModes(this, configuredPackages)
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val json = JSONObject()
            .put("schemaVersion", 1)
            .put("exportedAt", System.currentTimeMillis())
            .put("masterEnabled", ReadAloudPrefs.isMasterEnabled(this))
            .put("onlyLockedOrScreenOff", ReadAloudPrefs.isOnlyLockedOrScreenOffEnabled(this))
            .put(
                "playbackRoute",
                if (ReadAloudPrefs.getPlaybackRouteMode(this) == ReadAloudPrefs.PlaybackRouteMode.NORMAL) {
                    "normal"
                } else {
                    "bluetooth"
                }
            )
            .put("ttsEngine", prefs.getString("tts_engine", null) ?: JSONObject.NULL)
            .put("enabledPackages", JSONArray(enabled.sorted()))
            .put("knownPackages", JSONArray(known.sorted()))
            .put("manualIncludedPackages", JSONArray(manual.sorted()))
            .put("hiddenPackages", JSONArray(hidden.sorted()))

        val modesJson = JSONObject()
        announcementModes.toSortedMap().forEach { (pkg, mode) ->
            modesJson.put(
                pkg,
                if (mode == ReadAloudPrefs.AnnouncementMode.TITLE_ONLY) "title_only" else "detail"
            )
        }
        json.put("announcementModes", modesJson)

        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                output.writer(Charsets.UTF_8).use { writer -> writer.write(json.toString(2)) }
            } ?: throw IllegalStateException("无法打开文件")
            Toast.makeText(this, "配置已导出", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "配置导出失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importConfiguration(uri: Uri) {
        try {
            val content = contentResolver.openInputStream(uri)?.use { input ->
                input.reader(Charsets.UTF_8).readText()
            } ?: throw IllegalStateException("无法读取文件")
            val json = JSONObject(content)
            if (json.optInt("schemaVersion", 1) != 1) throw IllegalArgumentException("不支持的配置版本")

            fun readPackages(key: String): Set<String> {
                val array = json.optJSONArray(key) ?: JSONArray()
                return buildSet {
                    for (index in 0 until array.length()) {
                        array.optString(index).trim().takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }

            val modeJson = json.optJSONObject("announcementModes") ?: JSONObject()
            val modes = buildMap {
                modeJson.keys().forEach { pkg ->
                    val mode = when (modeJson.optString(pkg)) {
                        "title_only" -> ReadAloudPrefs.AnnouncementMode.TITLE_ONLY
                        "detail" -> ReadAloudPrefs.AnnouncementMode.DETAIL
                        else -> null
                    }
                    if (mode != null && pkg.isNotBlank()) put(pkg, mode)
                }
            }
            val ttsEngine = if (json.has("ttsEngine") && !json.isNull("ttsEngine")) {
                json.optString("ttsEngine").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val configuration = ReadAloudPrefs.ImportedConfiguration(
                masterEnabled = json.optBoolean("masterEnabled", false),
                onlyLockedOrScreenOff = json.optBoolean("onlyLockedOrScreenOff", false),
                playbackRoute = if (json.optString("playbackRoute") == "normal") {
                    ReadAloudPrefs.PlaybackRouteMode.NORMAL
                } else {
                    ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH
                },
                enabledPackages = readPackages("enabledPackages"),
                knownPackages = readPackages("knownPackages"),
                manualIncludedPackages = readPackages("manualIncludedPackages"),
                hiddenPackages = readPackages("hiddenPackages"),
                announcementModes = modes,
            )
            ReadAloudPrefs.importConfiguration(this, configuration)
            getSharedPreferences("prefs", MODE_PRIVATE).edit().apply {
                if (ttsEngine == null) remove("tts_engine") else putString("tts_engine", ttsEngine)
            }.apply()
            if (ttsEngine != null) TtsForegroundService.reloadEngine(this, ttsEngine)
            updateStatusUi()
            Toast.makeText(this, "配置已导入", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "配置文件无效，未修改当前设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPlaybackModePicker() {
        val modes = arrayOf(
            getString(R.string.read_aloud_mode_bluetooth),
            getString(R.string.read_aloud_mode_normal)
        )
        val current = when (ReadAloudPrefs.getPlaybackRouteMode(this)) {
            ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH -> 0
            ReadAloudPrefs.PlaybackRouteMode.NORMAL -> 1
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.read_aloud_mode_title))
            .setSingleChoiceItems(modes, current) { dialog, which ->
                val mode = if (which == 0) {
                    ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH
                } else {
                    ReadAloudPrefs.PlaybackRouteMode.NORMAL
                }
                ReadAloudPrefs.setPlaybackRouteMode(this, mode)
                updateStatusUi()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun getMissingRequiredPermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (!isNotificationListenerEnabled()) {
            missing.add(getString(R.string.permission_notification_access))
        }
        val phoneStateGranted = ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!phoneStateGranted) {
            missing.add(getString(R.string.permission_read_phone_state))
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                missing.add(getString(R.string.permission_post_notifications))
            }
        }
        return missing
    }

    private fun showMissingPermissionsDialog(missingPermissions: List<String>) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.missing_permissions_title)
            .setMessage(
                getString(
                    R.string.missing_permissions_message,
                    missingPermissions.joinToString(separator = "\n") { "· $it" }
                )
            )
            .setPositiveButton(R.string.open_settings) { _, _ ->
                if (!isNotificationListenerEnabled()) {
                    startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } else if (ContextCompat.checkSelfPermission(
                        this,
                        android.Manifest.permission.READ_PHONE_STATE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestReadPhoneState.launch(android.Manifest.permission.READ_PHONE_STATE)
                } else if (Build.VERSION.SDK_INT >= 33) {
                    openAppNotificationSettings()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openAppNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val me = "$packageName/${NotificationTtsListenerService::class.java.name}"
        return enabled.split(":").any { it.equals(me, ignoreCase = true) }
    }

    private fun buildTtsEngineStatusText(): String {
        val prefEngine = getSharedPreferences("prefs", MODE_PRIVATE).getString("tts_engine", null)
        val defaultEngine = Settings.Secure.getString(contentResolver, "tts_default_synth")
        val pkg = prefEngine ?: defaultEngine
        if (pkg.isNullOrBlank()) return getString(R.string.tts_engine_unknown)

        val label = try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            pkg
        }
        return label
    }

    private fun showNotificationTimeDialog(pkg: String, onSaved: () -> Unit = {}) {
        val content = LayoutInflater.from(this)
            .inflate(R.layout.dialog_notification_time, null, false)
        val startButton = content.findViewById<MaterialButton>(R.id.startTimeButton)
        val endButton = content.findViewById<MaterialButton>(R.id.endTimeButton)
        val allDaySwitch = content.findViewById<SwitchMaterial>(R.id.allDaySwitch)
        val current = ReadAloudPrefs.getNotificationTimeWindow(this, pkg)
        var startMinute = current.startMinute
        var endMinute = current.endMinute

        fun formatTime(minute: Int): String {
            if (minute == 1440) return "24:00"
            return "%02d:%02d".format(minute / 60, minute % 60)
        }
        fun updateTimeButtons() {
            startButton.text = formatTime(startMinute)
            endButton.text = formatTime(endMinute)
        }
        fun pickTime(initialMinute: Int, onSelected: (Int) -> Unit) {
            val safeMinute = initialMinute.coerceIn(0, 1439)
            TimePickerDialog(
                this,
                { _, hour, minute -> onSelected(hour * 60 + minute) },
                safeMinute / 60,
                safeMinute % 60,
                true
            ).show()
        }
        startButton.setOnClickListener {
            pickTime(startMinute) {
                startMinute = it
                updateTimeButtons()
            }
        }
        endButton.setOnClickListener {
            pickTime(if (endMinute == 1440) 0 else endMinute) {
                endMinute = it
                updateTimeButtons()
            }
        }
        updateTimeButtons()
        allDaySwitch.isChecked = current.startMinute == 0 && current.endMinute == 1440
        fun updatePickerEnabled() {
            startButton.isEnabled = !allDaySwitch.isChecked
            endButton.isEnabled = !allDaySwitch.isChecked
            startButton.alpha = if (allDaySwitch.isChecked) 0.55f else 1f
            endButton.alpha = if (allDaySwitch.isChecked) 0.55f else 1f
        }
        allDaySwitch.setOnCheckedChangeListener { _, _ -> updatePickerEnabled() }
        updatePickerEnabled()

        MaterialAlertDialogBuilder(this)
            .setTitle("设置播报时间")
            .setView(content)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (allDaySwitch.isChecked) {
                    ReadAloudPrefs.setNotificationTimeWindow(this, pkg, 0, 1440)
                } else {
                    ReadAloudPrefs.setNotificationTimeWindow(this, pkg, startMinute, endMinute)
                }
                onSaved()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showManageAppsBottomSheet() {
        val view = LayoutInflater.from(this).inflate(R.layout.bottom_sheet_manage_apps, null, false)
        val emptyText = view.findViewById<com.google.android.material.textview.MaterialTextView>(R.id.emptyText)
        val list = view.findViewById<RecyclerView>(R.id.appList)
        val addBtn = view.findViewById<MaterialButton>(R.id.addAppButton)
        val closeBtn = view.findViewById<MaterialButton>(R.id.closeButton)
        val toggleNotifiedBtn = view.findViewById<MaterialButton>(R.id.toggleNotifiedAppsButton)
        val clearNotifiedBtn = view.findViewById<MaterialButton>(R.id.clearNotifiedAppsButton)
        val searchEdit = view.findViewById<TextInputEditText>(R.id.manageSearchEdit)
        val searchLayout = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.manageSearchLayout)

        lateinit var adapter: AppToggleAdapter
        var showNotifiedApps = false
        var searchQuery = ""
        val launcherApps = getSystemService(LauncherApps::class.java)
        val commonNotificationPkgs = ReadAloudPrefs.commonNotificationPickerPackages()
        val manageListCollator = Collator.getInstance(Locale.CHINA).apply {
            strength = Collator.PRIMARY
        }
        fun compareManageAppItems(a: AppToggleItem, b: AppToggleItem): Int {
            val byName = manageListCollator.compare(a.appName, b.appName)
            if (byName != 0) return byName
            return a.packageName.compareTo(b.packageName)
        }

        fun fallbackAppName(pkg: String): String {
            return when (pkg) {
                "com.tencent.mobileqq" -> "QQ"
                "com.tencent.mm" -> "微信"
                "com.tencent.wework" -> "企业微信"
                "com.android.incallui" -> "来电界面"
                "com.android.server.telecom" -> "系统通话"
                "com.android.phone" -> "电话服务"
                "com.android.mms" -> "短信"
                "com.android.contacts" -> "通讯录与拨号"
                "com.google.android.dialer" -> "电话"
                "com.miui.contacts" -> "通讯录与拨号"
                "com.miui.telecom" -> "小米通话组件"
                else -> pkg
            }
        }

        fun getAppLabel(pkg: String): String {
            return try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Throwable) {
                fallbackAppName(pkg)
            }
        }

        fun getAppIcon(pkg: String) = try {
            packageManager.getApplicationIcon(pkg)
        } catch (_: Throwable) {
            null
        }

        fun isLaunchableForCurrentUser(pkg: String): Boolean {
            if (pkg.isBlank() || pkg == packageName) return false

            val enabledSetting = try {
                packageManager.getApplicationEnabledSetting(pkg)
            } catch (_: Throwable) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            if (enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
            ) {
                return false
            }

            val ai = try {
                packageManager.getApplicationInfo(pkg, 0)
            } catch (_: Throwable) {
                null
            } ?: return false
            if (!ai.enabled) return false

            if (android.os.Build.VERSION.SDK_INT >= 24 &&
                (ai.flags and android.content.pm.ApplicationInfo.FLAG_SUSPENDED) != 0
            ) {
                return false
            }

            return true
        }

        fun getVisibleLauncherPackages(): List<String> {
            val launcherAppPkgs = try {
                launcherApps
                    .getActivityList(null, android.os.Process.myUserHandle())
                    .mapNotNull { it.applicationInfo?.packageName }
            } catch (_: Throwable) {
                emptyList()
            }

            val launcherIntentPkgs = try {
                packageManager
                    .queryIntentActivities(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                        0
                    )
                    .mapNotNull { it.activityInfo?.packageName }
            } catch (_: Throwable) {
                emptyList()
            }

            val installedLaunchablePkgs = try {
                packageManager
                    .getInstalledApplications(0)
                    .mapNotNull { it.packageName }
                    .filter { packageManager.getLaunchIntentForPackage(it) != null }
            } catch (_: Throwable) {
                emptyList()
            }

            // 来电/通讯类通知经常不是桌面图标所属包发出的，尤其是 MIUI。
            // 加入“已真实发过通知的包”和常见通讯包，避免用户只能选到通讯录却选不到实际通知源。
            val knownNotificationPkgs = ReadAloudPrefs.getKnownPackages(this).toList()

            return (
                launcherAppPkgs +
                    launcherIntentPkgs +
                    installedLaunchablePkgs +
                    knownNotificationPkgs +
                    commonNotificationPkgs
                )
                .asSequence()
                .filter { isLaunchableForCurrentUser(it) }
                .distinct()
                .toList()
        }

        fun refresh() {
            val hiddenPkgs = ReadAloudPrefs.getHiddenPackages(this)
            val manualIncluded = ReadAloudPrefs.getManualIncludedPackages(this)
            val enabledPkgs = ReadAloudPrefs.getEnabledPackages(this)
            val knownPkgs = ReadAloudPrefs.getKnownPackages(this)

            // 以 Launcher “可见应用”作为“允许展示白名单”：
            // - 被隐藏/无桌面入口的应用永远不展示（即使被手动添加/曾经开启）
            val launcherPkgs = (
                getVisibleLauncherPackages() +
                    commonNotificationPkgs +
                    ReadAloudPrefs.getKnownPackages(this)
                )
                .distinct()

            val launcherSet = launcherPkgs.toSet()
            fun matchesSearch(item: AppToggleItem): Boolean {
                val query = searchQuery.trim()
                return query.isBlank() ||
                    item.appName.contains(query, ignoreCase = true) ||
                    item.packageName.contains(query, ignoreCase = true)
            }

            val selectedPkgs = (manualIncluded + enabledPkgs)
                .asSequence()
                .filter { it.isNotBlank() }
                .filter { it in launcherSet }
                .filter { it !in hiddenPkgs }
                .distinct()
                .toList()

            fun buildToggleItem(p: String, allowUnselectedSystem: Boolean): AppToggleItem? {
                val ai = try {
                    packageManager.getApplicationInfo(p, 0)
                } catch (_: Throwable) {
                    // 可能是瞬态包/卸载中，直接跳过
                    null
                }
                // 已卸载应用可能仍存在于历史通知/手动管理记录中，不再展示到应用列表。
                if (ai == null) return null
                if (!ai.enabled) return null

                val enabled = ReadAloudPrefs.isReadEnabled(this, p)
                // 默认隐藏系统应用/系统组件（列表更聚焦）；但如果用户已手动开启朗读，则保留展示，避免“开了却找不到”
                val isSystem =
                    (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystemApp =
                    (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val manuallyIncluded = manualIncluded.contains(p)
                if (
                    !allowUnselectedSystem &&
                    isSystem &&
                    !isUpdatedSystemApp &&
                    !enabled &&
                    !manuallyIncluded
                ) {
                    return null
                }

                return AppToggleItem(
                    packageName = p,
                    appName = getAppLabel(p),
                    icon = getAppIcon(p),
                    enabled = enabled,
                    announcementMode = ReadAloudPrefs.getAnnouncementMode(this, p),
                    notificationTimeWindow = ReadAloudPrefs.getNotificationTimeWindow(this, p),
                    notificationCount = NotificationStatsPrefs.getNotificationCount(this, p)
                )
            }

            val selectedItems = selectedPkgs.mapNotNull { p ->
                buildToggleItem(p, allowUnselectedSystem = false)
            }.filter(::matchesSearch).sortedWith(::compareManageAppItems)

            val notifiedItems = knownPkgs
                .asSequence()
                .filter { it.isNotBlank() }
                .filter { it in launcherSet }
                .filter { it !in hiddenPkgs }
                .filter { it !in selectedPkgs }
                .distinct()
                .mapNotNull { p -> buildToggleItem(p, allowUnselectedSystem = true) }
                .filter(::matchesSearch)
                .sortedWith(::compareManageAppItems)
                .toList()

            emptyText.visibility =
                if (selectedItems.isEmpty() && notifiedItems.isEmpty()) View.VISIBLE else View.GONE

            toggleNotifiedBtn.visibility = if (notifiedItems.isEmpty()) View.GONE else View.VISIBLE
            clearNotifiedBtn.visibility = if (notifiedItems.isEmpty()) View.GONE else View.VISIBLE
            toggleNotifiedBtn.text = getString(
                if (showNotifiedApps) R.string.hide_notified_apps else R.string.show_notified_apps,
                notifiedItems.size
            )
            adapter.submitSections(
                selectedItems = selectedItems,
                notifiedItems = if (showNotifiedApps) notifiedItems else emptyList()
            )
        }

        adapter = AppToggleAdapter(
            onToggle = { pkg, enabled ->
                ReadAloudPrefs.setReadEnabled(this, pkg, enabled)
                if (enabled) {
                    ReadAloudPrefs.addManualIncludedPackages(this, listOf(pkg))
                    refresh()
                }
            },
            onModeChange = { pkg, mode ->
                ReadAloudPrefs.setAnnouncementMode(this, pkg, mode)
            },
            onTimeChange = { pkg ->
                showNotificationTimeDialog(pkg) { refresh() }
            },
            onLongPress = { pkg ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("移除应用")
                    .setMessage("确定将该应用从列表中移除吗？（将加入隐藏名单；如已开启朗读，也会同时关闭）")
                    .setPositiveButton("移除") { _, _ ->
                        ReadAloudPrefs.removeManualIncludedPackage(this, pkg)
                        ReadAloudPrefs.setReadEnabled(this, pkg, false)
                        ReadAloudPrefs.removeAnnouncementMode(this, pkg)
                        ReadAloudPrefs.removeNotificationTimeWindow(this, pkg)
                        ReadAloudPrefs.addHiddenPackage(this, pkg)
                        refresh()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        )
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                refresh()
            }
        })
        fun focusSearch() {
            searchEdit.requestFocus()
            searchEdit.post {
                val inputMethod = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                inputMethod.showSoftInput(searchEdit, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        searchEdit.setOnClickListener { focusSearch() }
        searchLayout.setOnClickListener { focusSearch() }
        toggleNotifiedBtn.setOnClickListener {
            showNotifiedApps = !showNotifiedApps
            refresh()
        }
        clearNotifiedBtn.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.clear_notified_apps_title)
                .setMessage(R.string.clear_notified_apps_message)
                .setPositiveButton(R.string.clear_notified_apps) { _, _ ->
                    ReadAloudPrefs.clearKnownPackages(this)
                    showNotifiedApps = false
                    refresh()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        fun openManualAddDialog() {
            val manualDialogPickView =
                LayoutInflater.from(this).inflate(R.layout.dialog_pick_apps, null, false)
            val rv = manualDialogPickView.findViewById<RecyclerView>(R.id.pickAppList)
            val pickSearchEdit =
                manualDialogPickView.findViewById<TextInputEditText>(R.id.pickAppSearchEdit)
            val loadingText =
                manualDialogPickView.findViewById<MaterialTextView>(R.id.pickAppLoadingText)
            val lm = LinearLayoutManager(this)
            rv.layoutManager = lm
            rv.visibility = View.GONE
            pickSearchEdit.isEnabled = false

            val pickAdapter = PickAppAdapter(emptyList())
            rv.adapter = pickAdapter

            pickSearchEdit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    pickAdapter.filter(s?.toString().orEmpty())
                    lm.scrollToPositionWithOffset(0, 0)
                }
            })

            val loadExecutor = Executors.newSingleThreadExecutor()
            val mainHandler = Handler(Looper.getMainLooper())
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.pick_apps_to_add))
                .setView(manualDialogPickView)
                .setPositiveButton(getString(R.string.add_selected)) { _, _ ->
                    val selected = pickAdapter.getSelectedPackages()
                    ReadAloudPrefs.addManualIncludedPackages(this, selected)
                    refresh()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false
            dialog.setOnDismissListener {
                loadExecutor.shutdownNow()
            }

            loadExecutor.execute {
                val manualIncluded = ReadAloudPrefs.getManualIncludedPackages(this)
                val hiddenPkgs = ReadAloudPrefs.getHiddenPackages(this)
                val appNameCollator = Collator.getInstance(Locale.CHINA).apply {
                    strength = Collator.PRIMARY
                }

                val launcherPkgs = (
                    getVisibleLauncherPackages() +
                        commonNotificationPkgs +
                        ReadAloudPrefs.getKnownPackages(this)
                    )
                    .distinct()

                val hiddenSet = hiddenPkgs.toSet()
                val pickItems = launcherPkgs
                    .asSequence()
                    .filter { pkg -> pkg !in hiddenSet || pkg in commonNotificationPkgs }
                    .filter { it !in manualIncluded }
                    .map { p ->
                        PickAppItem(packageName = p, appName = getAppLabel(p))
                    }
                    .sortedWith { a, b ->
                        val nameCompare = appNameCollator.compare(a.appName, b.appName)
                        if (nameCompare != 0) nameCompare else a.packageName.compareTo(b.packageName)
                    }
                    .toList()

                mainHandler.post {
                    if (!dialog.isShowing) return@post
                    if (pickItems.isEmpty()) {
                        Toast.makeText(this, "没有可添加的应用（已全部在列表或被过滤）。", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                        return@post
                    }

                    pickAdapter.submitItems(pickItems)
                    loadingText.visibility = View.GONE
                    rv.visibility = View.VISIBLE
                    pickSearchEdit.isEnabled = true
                    dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = true
                }
            }
        }

        addBtn.setOnClickListener { openManualAddDialog() }
        refresh()

        val dialog = BottomSheetDialog(this)
        dialog.setContentView(view)
        closeBtn.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }
}
