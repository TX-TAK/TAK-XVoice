package com.atakmap.android.xv.radio.bt

import java.io.ByteArrayOutputStream

/**
 * KISS framing (the KA9Q/K3MC TNC host protocol), as spoken by the
 * Bluetooth KISS TNC built into BTECH UV-PRO class radios once "KISS TNC" is
 * on in the radio's settings. Frames are `FEND <cmd> <escaped data> FEND`;
 * the command byte's high nibble is the TNC port and the low nibble the
 * command (0 = data frame, an AX.25 frame without flags or FCS).
 */
object KissFrames {
    const val FEND = 0xC0
    const val FESC = 0xDB
    const val TFEND = 0xDC
    const val TFESC = 0xDD
    const val CMD_DATA = 0x00

    class Frame(val port: Int, val command: Int, val data: ByteArray)

    fun encodeData(
        ax25: ByteArray,
        port: Int = 0,
    ): ByteArray = encode(Frame(port, CMD_DATA, ax25))

    fun encode(frame: Frame): ByteArray {
        require(frame.port in 0..15 && frame.command in 0..15)
        val out = ByteArrayOutputStream(frame.data.size + 4)
        out.write(FEND)
        out.write((frame.port shl 4) or frame.command)
        for (b in frame.data) {
            when (val v = b.toInt() and 0xFF) {
                FEND -> {
                    out.write(FESC)
                    out.write(TFEND)
                }
                FESC -> {
                    out.write(FESC)
                    out.write(TFESC)
                }
                else -> out.write(v)
            }
        }
        out.write(FEND)
        return out.toByteArray()
    }

    /** Incremental decoder for bytes read from the TNC. Empty frames (repeated FENDs) are skipped. */
    class Decoder(private val maxFrame: Int = 1024) {
        private val buf = ByteArrayOutputStream()
        private var escaped = false
        private var overflow = false

        fun feed(
            data: ByteArray,
            off: Int = 0,
            len: Int = data.size - off,
            emit: (Frame) -> Unit,
        ) {
            for (i in off until off + len) {
                val v = data[i].toInt() and 0xFF
                if (v == FEND) {
                    if (!overflow && buf.size() > 0) {
                        val raw = buf.toByteArray()
                        val cmd = raw[0].toInt() and 0xFF
                        emit(Frame(cmd shr 4, cmd and 0x0F, raw.copyOfRange(1, raw.size)))
                    }
                    buf.reset()
                    escaped = false
                    overflow = false
                    continue
                }
                if (overflow) continue
                if (escaped) {
                    buf.write(
                        when (v) {
                            TFEND -> FEND
                            TFESC -> FESC
                            else -> v // protocol violation: keep the byte, as most TNCs do
                        },
                    )
                    escaped = false
                } else if (v == FESC) {
                    escaped = true
                } else {
                    buf.write(v)
                }
                if (buf.size() > maxFrame + 1) overflow = true
            }
        }
    }
}
