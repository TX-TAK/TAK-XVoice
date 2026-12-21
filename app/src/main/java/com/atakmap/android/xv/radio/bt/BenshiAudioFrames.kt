package com.atakmap.android.xv.radio.bt

import java.io.ByteArrayOutputStream

/**
 * Framing of the audio channel that Benshi-family handhelds (BTECH UV-PRO and
 * relatives) expose over Bluetooth Classic RFCOMM. Each message is
 * `0x7E <escaped body> 0x7E`, where the body's first byte is the type and
 * `0x7D`/`0x7E` inside it are sent as `0x7D, byte xor 0x20`.
 *
 * Types: 0x00 carries SBC audio, 0x01 ends a transmission (the radio
 * un-keys), 0x02 is an acknowledgement. Reconstructed from the open-source
 * benlink project (Apache-2.0), not from vendor documentation; confirm on a
 * real radio before relying on it.
 */
sealed class BenshiAudioMessage {
    /** One or more SBC frames. Sending these keys the radio. */
    class Audio(val sbc: ByteArray) : BenshiAudioMessage()

    /** The transmission is over; the radio un-keys. */
    object End : BenshiAudioMessage()

    object Ack : BenshiAudioMessage()

    class Unknown(val type: Int, val body: ByteArray) : BenshiAudioMessage()
}

object BenshiAudioFrames {
    const val FLAG = 0x7E
    private const val ESC = 0x7D
    private const val XOR = 0x20
    const val TYPE_AUDIO = 0x00
    const val TYPE_END = 0x01
    const val TYPE_ACK = 0x02

    /** End and Ack carry eight zero bytes after the type, as the reference implementation sends them. */
    private const val CONTROL_PAD = 8

    fun encode(msg: BenshiAudioMessage): ByteArray {
        val body =
            when (msg) {
                is BenshiAudioMessage.Audio -> byteArrayOf(TYPE_AUDIO.toByte()) + msg.sbc
                BenshiAudioMessage.End -> ByteArray(1 + CONTROL_PAD).also { it[0] = TYPE_END.toByte() }
                BenshiAudioMessage.Ack -> ByteArray(1 + CONTROL_PAD).also { it[0] = TYPE_ACK.toByte() }
                is BenshiAudioMessage.Unknown -> byteArrayOf(msg.type.toByte()) + msg.body
            }
        val out = ByteArrayOutputStream(body.size + 8)
        out.write(FLAG)
        for (b in body) {
            val v = b.toInt() and 0xFF
            if (v == FLAG || v == ESC) {
                out.write(ESC)
                out.write(v xor XOR)
            } else {
                out.write(v)
            }
        }
        out.write(FLAG)
        return out.toByteArray()
    }

    /** Parses one unescaped body (type byte first). */
    fun parseBody(body: ByteArray): BenshiAudioMessage? {
        if (body.isEmpty()) return null
        val rest = body.copyOfRange(1, body.size)
        return when (body[0].toInt() and 0xFF) {
            TYPE_AUDIO -> BenshiAudioMessage.Audio(rest)
            TYPE_END -> BenshiAudioMessage.End
            TYPE_ACK -> BenshiAudioMessage.Ack
            else -> BenshiAudioMessage.Unknown(body[0].toInt() and 0xFF, rest)
        }
    }

    /**
     * Incremental decoder for the byte stream read from the socket. Bytes
     * before the first flag are discarded; back-to-back flags (an empty
     * frame) are skipped, so a stream that shares one flag between frames
     * also parses.
     */
    class Decoder(private val maxBody: Int = 4096) {
        private val buf = ByteArrayOutputStream()
        private var inFrame = false
        private var escaped = false

        /** Bytes thrown away because they were outside a frame or a frame overflowed. */
        var discarded = 0L
            private set

        fun feed(
            data: ByteArray,
            off: Int = 0,
            len: Int = data.size - off,
            emit: (BenshiAudioMessage) -> Unit,
        ) {
            for (i in off until off + len) {
                val v = data[i].toInt() and 0xFF
                if (v == FLAG) {
                    if (inFrame && buf.size() > 0) {
                        parseBody(buf.toByteArray())?.let(emit)
                    }
                    buf.reset()
                    inFrame = true
                    escaped = false
                    continue
                }
                if (!inFrame) {
                    discarded++
                    continue
                }
                if (escaped) {
                    buf.write(v xor XOR)
                    escaped = false
                } else if (v == ESC) {
                    escaped = true
                } else {
                    buf.write(v)
                }
                if (buf.size() > maxBody) {
                    discarded += buf.size()
                    buf.reset()
                    inFrame = false
                    escaped = false
                }
            }
        }
    }
}
