package com.atakmap.android.xv.radio.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID

/**
 * [BtRadioLink] over an RFCOMM socket to a paired radio, found by its SDP
 * service UUID. Which UUID the UV-PRO's audio channel advertises is not
 * documented and has to be read off a real radio ([BluetoothDevice.getUuids]
 * after an SDP fetch), so it is a parameter rather than a constant here.
 *
 * Requires BLUETOOTH_CONNECT on Android 12+; the caller checks it.
 */
class AndroidRfcommLink(
    private val device: BluetoothDevice,
    private val serviceUuid: UUID,
) : BtRadioLink {
    @Volatile private var socket: BluetoothSocket? = null

    @SuppressLint("MissingPermission")
    override fun connect(): BtRadioLink.Streams {
        val s = device.createRfcommSocketToServiceRecord(serviceUuid)
        socket = s
        try {
            s.connect()
        } catch (e: IOException) {
            close()
            throw e
        }
        return BtRadioLink.Streams(s.inputStream, s.outputStream)
    }

    override fun close() {
        val s = socket ?: return
        socket = null
        try {
            s.close()
        } catch (_: IOException) {
        }
    }
}
