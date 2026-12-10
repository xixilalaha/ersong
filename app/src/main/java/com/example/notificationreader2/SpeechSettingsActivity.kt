package com.example.notificationreader2

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import java.util.UUID
import kotlin.math.roundToInt

class SpeechSettingsActivity : AppCompatActivity() {
    private val previewOwner = "settings-${UUID.randomUUID()}"
    private var previewRequested = false
    private var rendering = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_speech_settings)
        findViewById<MaterialButton>(R.id.speechBackButton).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.speechEngineButton).setOnClickListener { chooseEngine() }
        findViewById<MaterialButtonToggleGroup>(R.id.speechVoiceGroup).addOnButtonCheckedListener { _, id, checked ->
            if (checked && !rendering) SpeechSettingsPrefs.save(this,
                SpeechSettingsPrefs.read(this).copy(voice = if (id == R.id.speechVoiceB) "g02" else "l02"))
        }
        bindSlider(R.id.speechRateSlider, 0.5f, 2f) { options, value -> options.copy(rate = value) }
        bindSlider(R.id.speechPitchSlider, 0.5f, 1.5f) { options, value -> options.copy(pitch = value) }
        bindSlider(R.id.speechVolumeSlider, 0f, 1f) { options, value -> options.copy(volume = value) }
        findViewById<MaterialButton>(R.id.speechPreviewButton).setOnClickListener { preview() }
        findViewById<MaterialButton>(R.id.speechStopButton).setOnClickListener { stopPreview() }
        findViewById<MaterialButton>(R.id.speechResetButton).setOnClickListener {
            stopPreview()
            val changedEngine = SpeechSettingsPrefs.engine(this) != packageName
            SpeechSettingsPrefs.save(this, SpeechOptions())
            SpeechSettingsPrefs.setEngine(this, packageName)
            if (changedEngine) TtsForegroundService.reloadEngine(this, packageName)
            render()
        }
        render()
    }
    private fun bindSlider(id: Int, min: Float, max: Float, change: (SpeechOptions, Float) -> SpeechOptions) {
        findViewById<Slider>(id).apply {
            valueFrom = min; valueTo = max; stepSize = 0.05f; value = 1f
            setLabelFormatter { value ->
                if (id == R.id.speechVolumeSlider) getString(R.string.speech_volume_value, (value * 100).roundToInt())
                else getString(R.string.speech_rate_value, value)
            }
            addOnChangeListener { _, value, fromUser ->
                if (fromUser) { SpeechSettingsPrefs.save(this@SpeechSettingsActivity,
                    change(SpeechSettingsPrefs.read(this@SpeechSettingsActivity), value)); updateValues() }
            }
        }
    }
    private fun render() {
        rendering = true
        val options = SpeechSettingsPrefs.read(this)
        val engine = SpeechSettingsPrefs.engine(this)
        findViewById<MaterialButton>(R.id.speechEngineButton).text = engineLabel(engine)
        findViewById<MaterialButtonToggleGroup>(R.id.speechVoiceGroup).check(if (options.voice == "g02") R.id.speechVoiceB else R.id.speechVoiceA)
        findViewById<MaterialButton>(R.id.speechVoiceA).isEnabled = engine == packageName
        findViewById<MaterialButton>(R.id.speechVoiceB).isEnabled = engine == packageName
        findViewById<TextView>(R.id.speechVoiceHint).setText(if (engine == packageName) R.string.speech_apply_hint else R.string.speech_external_hint)
        findViewById<Slider>(R.id.speechRateSlider).value = options.rate
        findViewById<Slider>(R.id.speechPitchSlider).value = options.pitch
        findViewById<Slider>(R.id.speechVolumeSlider).value = options.volume
        updateValues()
        rendering = false
    }
    private fun updateValues() {
        val options = SpeechSettingsPrefs.read(this)
        findViewById<TextView>(R.id.speechRateValue).text = getString(R.string.speech_rate_value, options.rate)
        findViewById<TextView>(R.id.speechPitchValue).text = getString(R.string.speech_rate_value, options.pitch)
        findViewById<TextView>(R.id.speechVolumeValue).text = getString(R.string.speech_volume_value, (options.volume * 100).roundToInt())
    }
    private fun engineLabel(engine: String): String = if (engine == packageName) getString(R.string.builtin_samsung_engine)
        else try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(engine, 0)).toString() } catch (_: Exception) { engine }
    private fun chooseEngine() {
        val engines = (listOf(packageName) + packageManager.queryIntentServices(Intent("android.intent.action.TTS_SERVICE"), 0)
            .map { it.serviceInfo.packageName }.filter { it != "com.example.samsungttsprobe" }).distinct()
        MaterialAlertDialogBuilder(this).setTitle(R.string.speech_engine_selection)
            .setSingleChoiceItems(engines.map(::engineLabel).toTypedArray(), engines.indexOf(SpeechSettingsPrefs.engine(this))) { dialog, which ->
                stopPreview()
                SpeechSettingsPrefs.setEngine(this, engines[which])
                TtsForegroundService.reloadEngine(this, engines[which])
                render(); dialog.dismiss()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }
    private fun preview() {
        if (CallStateUtils.isCallActive(this)) { toast(R.string.speech_call_active); return }
        if (ReadAloudPrefs.getPlaybackRouteMode(this) == ReadAloudPrefs.PlaybackRouteMode.BLUETOOTH && !AudioRouteUtils.isBluetoothHeadsetConnected(this)) {
            toast(R.string.speech_bt_required); return
        }
        previewRequested = true
        TtsForegroundService.preview(this, previewOwner, getString(R.string.speech_sample))
        toast(R.string.speech_preview_queued)
    }
    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun stopPreview() {
        if (previewRequested) { TtsForegroundService.stopPreview(this, previewOwner); previewRequested = false }
    }
    override fun onStop() { stopPreview(); super.onStop() }
}
