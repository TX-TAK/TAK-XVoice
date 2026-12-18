package com.atakmap.android.xv.radio.usb

/**
 * Finds the audio-streaming endpoints and PCM format of a UAC1 device from
 * its raw configuration descriptors. Pure, so it is unit-tested against
 * descriptor bytes without hardware.
 */
object UsbAudioDescriptors {
    private const val TYPE_INTERFACE = 0x04
    private const val TYPE_ENDPOINT = 0x05
    private const val TYPE_CS_INTERFACE = 0x24
    private const val SUBTYPE_FORMAT_TYPE = 0x02
    private const val SUBCLASS_STREAMING = 0x02

    /** One streaming direction at its active (non-zero) alternate setting. */
    data class Stream(
        val interfaceNumber: Int,
        val alternate: Int,
        val endpoint: Int,
        val maxPacket: Int,
        val channels: Int,
        val subframeBytes: Int,
        val bits: Int,
        val rates: List<Int>,
        /** True when [rates] holds a continuous range (min, max) instead of a list. */
        val continuousRates: Boolean,
    ) {
        fun supportsRate(hz: Int): Boolean =
            if (continuousRates && rates.size >= 2) hz in rates[0]..rates[1] else hz in rates

        val isPcm16: Boolean get() = subframeBytes == 2 && bits == 16
    }

    data class Streams(
        val out: Stream?,
        val inp: Stream?,
    )

    fun parse(raw: ByteArray): Streams {
        var out: Stream? = null
        var inp: Stream? = null
        var ifNum = -1
        var alt = 0
        var sub = 0
        var pendingChannels = 0
        var pendingSub = 0
        var pendingBits = 0
        var pendingRates: List<Int> = emptyList()
        var pendingContinuous = false
        var pos = 0

        fun u8(i: Int) = raw[i].toInt() and 0xff

        while (pos + 2 <= raw.size) {
            val len = u8(pos)
            val type = u8(pos + 1)
            if (len < 2 || pos + len > raw.size) break
            val streaming = sub == SUBCLASS_STREAMING && alt > 0
            when {
                type == TYPE_INTERFACE && len >= 9 -> {
                    ifNum = u8(pos + 2)
                    alt = u8(pos + 3)
                    sub = u8(pos + 6)
                    pendingChannels = 0
                    pendingSub = 0
                    pendingBits = 0
                    pendingRates = emptyList()
                    pendingContinuous = false
                }
                type == TYPE_CS_INTERFACE && streaming && len >= 8 && u8(pos + 2) == SUBTYPE_FORMAT_TYPE -> {
                    pendingChannels = u8(pos + 4)
                    pendingSub = u8(pos + 5)
                    pendingBits = u8(pos + 6)
                    val nf = u8(pos + 7)
                    pendingContinuous = nf == 0
                    val count = if (nf == 0) 2 else nf
                    val rates = ArrayList<Int>()
                    for (k in 0 until count) {
                        val o = pos + 8 + 3 * k
                        if (o + 2 >= pos + len) break
                        rates += u8(o) or (u8(o + 1) shl 8) or (u8(o + 2) shl 16)
                    }
                    pendingRates = rates
                }
                type == TYPE_ENDPOINT && streaming && len >= 7 && pendingChannels > 0 -> {
                    val addr = u8(pos + 2)
                    val s =
                        Stream(
                            interfaceNumber = ifNum,
                            alternate = alt,
                            endpoint = addr,
                            maxPacket = u8(pos + 4) or (u8(pos + 5) shl 8),
                            channels = pendingChannels,
                            subframeBytes = pendingSub,
                            bits = pendingBits,
                            rates = pendingRates,
                            continuousRates = pendingContinuous,
                        )
                    if (addr and 0x80 != 0) {
                        if (inp == null) inp = s
                    } else {
                        if (out == null) out = s
                    }
                }
            }
            pos += len
        }
        return Streams(out, inp)
    }
}
