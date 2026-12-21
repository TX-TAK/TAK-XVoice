package com.atakmap.android.xv.radio.bt

/** JNI bindings to `xvsbc.c` (Google's libsbc). */
internal object NativeSbc {
    private val loaded: Boolean =
        try {
            System.loadLibrary("xvsbc")
            true
        } catch (_: Throwable) {
            false
        }

    /** False where the native library is unavailable (for example plain JVM unit tests). */
    fun available(): Boolean = loaded

    /** Handle, or 0 if the parameters are not valid SBC. Mono only. */
    @JvmStatic external fun nativeOpen(
        rateHz: Int,
        subbands: Int,
        blocks: Int,
        bitpool: Int,
        snr: Boolean,
    ): Long

    @JvmStatic external fun nativeFrameBytes(handle: Long): Int

    /** Encodes blocks x subbands samples into [out]; returns the frame size or -1. */
    @JvmStatic external fun nativeEncode(
        handle: Long,
        pcm: ShortArray,
        out: ByteArray,
    ): Int

    /**
     * Decodes whole frames of data[off, off+len) into [out] until it is full; returns samples written, or -1
     * if the data is not SBC. consumed[0] receives the bytes used.
     */
    @JvmStatic external fun nativeDecode(
        handle: Long,
        data: ByteArray,
        off: Int,
        len: Int,
        out: ShortArray,
        consumed: IntArray,
    ): Int

    @JvmStatic external fun nativeClose(handle: Long)
}

/**
 * [SbcCodec] on Google's libsbc (Apache-2.0, vendored under
 * `src/main/cpp/third_party/libsbc`). Mono; encoder parameters default to
 * the ones in [SbcCodec.Companion]. [create] returns null when the native
 * library is missing or the parameters are not valid SBC.
 */
class NativeSbcCodec private constructor(
    private var handle: Long,
    override val frameSamples: Int,
) : SbcCodec {
    private val frameBuf = ByteArray(NativeSbc.nativeFrameBytes(handle).coerceAtLeast(1))
    private val decodeBuf = ShortArray(DECODE_SAMPLES)
    private val consumed = IntArray(1)

    override fun encode(pcm32k: ShortArray): ByteArray {
        val h = handle
        require(pcm32k.size >= frameSamples)
        val n = if (h == 0L) -1 else NativeSbc.nativeEncode(h, pcm32k, frameBuf)
        return if (n > 0) frameBuf.copyOf(n) else ByteArray(0)
    }

    override fun decode(
        sbc: ByteArray,
        out: (ShortArray, Int) -> Unit,
    ): Int {
        val h = handle
        if (h == 0L) return -1
        var off = 0
        var total = 0
        while (off < sbc.size) {
            val n = NativeSbc.nativeDecode(h, sbc, off, sbc.size - off, decodeBuf, consumed)
            if (n < 0) return if (total == 0) -1 else total
            if (n == 0 || consumed[0] <= 0) break // truncated frame: the rest is not decodable
            out(decodeBuf, n)
            total += n
            off += consumed[0]
        }
        return total
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) NativeSbc.nativeClose(h)
    }

    companion object {
        // Up to 16 frames of 128 samples per audio message.
        private const val DECODE_SAMPLES = 16 * 128

        fun create(
            rateHz: Int = SbcCodec.SAMPLE_RATE,
            subbands: Int = SbcCodec.SUBBANDS,
            blocks: Int = SbcCodec.BLOCKS,
            bitpool: Int = SbcCodec.BITPOOL,
        ): NativeSbcCodec? {
            if (!NativeSbc.available()) return null
            val h = NativeSbc.nativeOpen(rateHz, subbands, blocks, bitpool, false)
            return if (h == 0L) null else NativeSbcCodec(h, subbands * blocks)
        }
    }
}
