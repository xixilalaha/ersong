package com.samsung.SMT.ref;

/** JNI data layout required by the installed Samsung model loader. */
public final class VoiceDataInfo {
    private final int fd;
    private final String filename;
    private final long length;
    private final long offset;
    private final int type;
    private final int version;

    public VoiceDataInfo(int fd, String filename, long length, int type, int version) {
        this.fd = fd;
        this.filename = filename;
        this.length = length;
        this.offset = 0;
        this.type = type;
        this.version = version;
    }
}
