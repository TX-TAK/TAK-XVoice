package com.atakmap.android.xv.usbspike;

final class UsbIso {
    static {
        System.loadLibrary("usbiso");
    }

    private UsbIso() {}

    /** Streams pcm out; pktLen = bytes per 1 ms packet. Returns bytes sent or -errno. */
    static native int play(int fd, int ep, byte[] pcm, int pktLen);

    /** Fills out from the IN endpoint. Returns bytes captured or -errno. */
    static native int record(int fd, int ep, byte[] out, int maxPkt);
}
