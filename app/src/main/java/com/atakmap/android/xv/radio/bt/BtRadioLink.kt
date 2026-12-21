package com.atakmap.android.xv.radio.bt

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * One byte-stream connection to the radio (an RFCOMM socket on a phone, a
 * pipe in tests). [connect] blocks until connected or throws.
 */
interface BtRadioLink {
    @Throws(IOException::class)
    fun connect(): Streams

    /** Closes the connection; unblocks a pending read. Safe to call more than once. */
    fun close()

    class Streams(val input: InputStream, val output: OutputStream)
}
