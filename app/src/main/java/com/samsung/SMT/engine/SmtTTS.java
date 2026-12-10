package com.samsung.SMT.engine;

import com.samsung.SMT.ref.VoiceDataInfo;
import java.io.ByteArrayOutputStream;
import android.util.Log;

/** JNI compatibility bridge. Samsung binaries and voice data are supplied locally. */
public final class SmtTTS implements AutoCloseable {
    static { System.loadLibrary("smtloader"); }
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ID = new java.util.concurrent.atomic.AtomicInteger(1);
    private volatile long handle;
    private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    private int callbackCount;
    private volatile java.util.function.Consumer<byte[]> sink;

    public SmtTTS() {
        handle = initialize(NEXT_ID.getAndIncrement());
        if (handle == 0) throw new IllegalStateException("Native initialization returned zero");
    }
    public int openEngine(String path) { return loadEngine(handle, path); }
    public int version() { return getVersion(handle); }
    public int loadVoice(VoiceDataInfo[] data, String kind, int index) {
        return setLanguageWithFD(handle, data, "zho", "CHN", kind, index, 3, 0);
    }
    public int sampleRate() { return getSamplingRate(handle); }
    public byte[] synthesize(String text) {
        pcm.reset(); callbackCount = 0;
        int result = synthesizeStreaming(text,100,100,bytes -> pcm.write(bytes,0,bytes.length));
        Log.i("EarSongSamsungTTS", "speak=" + result + " callbacks=" + callbackCount + " pcmBytes=" + pcm.size());
        if (result != 0 || pcm.size() == 0) throw new IllegalStateException("No successful audio: " + result);
        return pcm.toByteArray();
    }
    public int synthesizeStreaming(String text, int rate, int pitch, java.util.function.Consumer<byte[]> consumer) {
        setMaxBufferSize(handle, 8192);
        int controls = setVoiceControls(handle, rate, pitch, 100f, 0);
        int silence = setEndingSilence(handle, 300);
        Log.i("EarSongSamsungTTS", "controls=" + controls + " silence=" + silence);
        sink=consumer;
        try { return speak(handle,text); } finally { sink=null; }
    }
    private void AudioCallback(int engineId, byte[] data, int start, int end, String text, int result) {
        callbackCount++;
        java.util.function.Consumer<byte[]> consumer=sink;
        if (consumer != null && data != null && data.length > 0) consumer.accept(data);
    }
    public synchronized void stop() { long value=handle; if(value!=0) stopSpeak(value); }
    @Override public synchronized void close() {
        if (handle != 0) { unloadEngine(handle); terminate(handle); handle = 0; }
    }
    private native long initialize(int id);
    private native int loadEngine(long handle, String path);
    private native int getVersion(long handle);
    private native int getSamplingRate(long handle);
    private native int setLanguageWithFD(long handle, VoiceDataInfo[] data, String language, String country, String kind, int index, int type, int flags);
    private native void setMaxBufferSize(long handle, int size);
    private native int setVoiceControls(long handle, int rate, int pitch, float volume, int effect);
    private native int setEndingSilence(long handle, int milliseconds);
    private native int speak(long handle, String text);
    private native void stopSpeak(long handle);
    private native int unloadEngine(long handle);
    private native int terminate(long handle);
}
