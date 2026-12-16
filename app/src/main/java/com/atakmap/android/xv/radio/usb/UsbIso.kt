package com.atakmap.android.xv.radio.usb

/**
 * JNI bindings to the isochronous USB audio engine (`usbaudio.c`). One handle
 * is one open duplex stream on an already-claimed device file descriptor.
 * Audio crossing this boundary is 48 kHz mono 16-bit.
 */
internal object UsbIso {
    private val loaded: Boolean =
        try {
            System.loadLibrary("xvusbaudio")
            true
        } catch (_: Throwable) {
            false
        }

    /** False on a device or host where the native library is unavailable (for example JVM unit tests). */
    fun available(): Boolean = loaded

    /** Handle (> 0) or a negative errno. Interfaces must already be on their streaming alt settings. */
    external fun nativeOpen(
        fd: Int,
        outEp: Int,
        outChannels: Int,
        outPktBytes: Int,
        inEp: Int,
        inMaxPkt: Int,
        inChannels: Int,
        inSubframe: Int,
    ): Long

    /** Queues mono samples for transmit without blocking; returns how many were accepted. */
    external fun nativeWrite(
        handle: Long,
        pcm: ShortArray,
        off: Int,
        n: Int,
    ): Int

    /** Waits up to [timeoutMs] for received samples: count, 0 on timeout, or -ENODEV when the link died. */
    external fun nativeRead(
        handle: Long,
        out: ShortArray,
        max: Int,
        timeoutMs: Int,
    ): Int

    external fun nativeTxBuffered(handle: Long): Int

    /** [outUrbs, inUrbs, urbErrors, packetErrors, rxOverflowSamples, txPadSamples, dead] */
    external fun nativeStats(
        handle: Long,
        out: LongArray,
    )

    /** False if the I/O thread did not exit; the file descriptor must then stay open. */
    external fun nativeClose(handle: Long): Boolean

    /** Bytes per 1 ms OUT packet at 48 kHz for [channels] 16-bit channels. */
    fun outPacketBytes(channels: Int): Int = 48 * channels * 2
}
