package com.example.notificationreader2

import android.content.Context
import android.os.ParcelFileDescriptor
import com.samsung.SMT.engine.SmtTTS
import com.samsung.SMT.ref.VoiceDataInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal object SamsungVoiceAssets {
    @Synchronized fun open(context: Context, voice: String): SmtTTS {
        require(voice == "l02" || voice == "g02")
        val version = if (voice == "l02") 312500900 else 312500000
        // These are regenerable models, not user data: exclude them from backup.
        val directory = File(context.noBackupFilesDir, "samsung_tts/$voice-$version").apply { mkdirs() }
        val names = arrayOf("cfg", "lng", "regular.ivc", "cache.tsv")
        val types = intArrayOf(4, 5, 8, 11)
        val engine = SmtTTS()
        try {
            check(engine.openEngine(context.applicationInfo.nativeLibraryDir + "/libsamsungttse.so") == 0)
            for (name in names) {
                val file = File(directory, name)
                if (file.length() > 0) continue
                val temporary = File(directory, "$name.tmp")
                context.assets.open("samsung_tts/voice-$voice/$name").use { input ->
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            val descriptors = mutableListOf<ParcelFileDescriptor>()
            try {
                for (name in names) descriptors += ParcelFileDescriptor.open(File(directory, name), ParcelFileDescriptor.MODE_READ_ONLY)
                val data = names.mapIndexed { index, name ->
                    val file = File(directory, name)
                    VoiceDataInfo(descriptors[index].detachFd(), file.absolutePath, file.length(), types[index], version)
                }.toTypedArray()
                // Native loader owns and closes detached descriptors.
                val result = engine.loadVoice(data, voice.take(1), voice.drop(1).toInt())
                if (result != 0) throw IOException("Voice loading failed: $result")
            } finally { descriptors.forEach { it.close() } }
            return engine
        } catch (error: Throwable) { engine.close(); throw error }
    }
}
