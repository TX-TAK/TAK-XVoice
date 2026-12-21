package com.atakmap.android.xv.radio.bt

/**
 * SBC (the Bluetooth A2DP sub-band codec) as the Benshi audio channel uses
 * it: 32 kHz mono. Android has no public SBC encoder or decoder, so the
 * implementation is native and still to be added (candidate: Google's
 * libsbc, licence to be checked against the Apache-2.0 rule in the radio
 * bridge design). This interface lets the bridge and its tests run without it.
 *
 * [encode] and [decode] are called from different threads (transmit and
 * receive), so an implementation keeps separate encoder and decoder state.
 */
interface SbcCodec {
    /** PCM samples one [encode] call consumes (blocks x subbands). */
    val frameSamples: Int

    /** Encodes exactly [frameSamples] 32 kHz mono samples into one SBC frame. */
    fun encode(pcm32k: ShortArray): ByteArray

    /**
     * Decodes as many whole SBC frames as [sbc] holds, appending 32 kHz mono
     * samples to [out]. Returns the number of samples appended, or -1 if the
     * data is not SBC.
     */
    fun decode(
        sbc: ByteArray,
        out: (ShortArray, Int) -> Unit,
    ): Int

    fun close() {}

    companion object {
        /**
         * Transmit parameters taken from the reference implementation's
         * working transmit example: 8 subbands, 16 blocks, bitpool 16, mono.
         * To be confirmed against the radio; receive decodes whatever the
         * frame header says.
         */
        const val SAMPLE_RATE = 32_000
        const val SUBBANDS = 8
        const val BLOCKS = 16
        const val BITPOOL = 16
        const val FRAME_SAMPLES = SUBBANDS * BLOCKS
    }
}
