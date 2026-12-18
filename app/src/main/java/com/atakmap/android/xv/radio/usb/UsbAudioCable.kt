package com.atakmap.android.xv.radio.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import com.atakmap.android.xv.radio.RadioCapability
import com.atakmap.android.xv.radio.RadioInterface
import com.atakmap.android.xv.radio.RadioInterfaceKind

/**
 * The USB audio cable as a [RadioInterface]: exclusive, in-process isochronous
 * streaming of just this one device. Android's own audio stack never sees it
 * (the kernel audio driver is detached for this device only), so the rest of
 * the phone's audio keeps working. Keying is the keep-alive tone the caller
 * mixes into the audio it writes; there is no host PTT line.
 *
 * Runs in whatever process owns it (the voice service), since USB permission is
 * per package. Only the exact vendor/product ID of the supported cable is
 * matched; anything else is left alone.
 */
class UsbAudioCable(
    private val context: Context,
    private val vendorId: Int = DEFAULT_VENDOR_ID,
    private val productId: Int = DEFAULT_PRODUCT_ID,
) : RadioInterface {
    override val kind = RadioInterfaceKind.USB_CABLE
    override val capabilities = setOf(RadioCapability.AUDIO_RX, RadioCapability.AUDIO_TX)

    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val lock = Any()

    @Volatile private var listener: RadioInterface.Listener? = null
    private var device: UsbDevice? = null
    private var conn: UsbDeviceConnection? = null
    private var claimed: List<UsbInterface> = emptyList()
    private var activeAlts: List<UsbInterface> = emptyList()

    @Volatile private var handle = 0L

    @Volatile private var rxThread: Thread? = null

    @Volatile private var receiverRegistered = false

    /** Result of the last [open] attempt, for the operator-facing status. */
    @Volatile var lastReason: String? = null
        private set

    private val events =
        object : BroadcastReceiver() {
            override fun onReceive(
                c: Context,
                i: Intent,
            ) {
                val dev = deviceExtra(i) ?: return
                if (dev.vendorId != vendorId || dev.productId != productId) return
                when (i.action) {
                    ACTION_PERMISSION ->
                        if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                            listener?.let { openLocked(it) }
                        } else {
                            fail("USB permission denied")
                        }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> listener?.let { openLocked(it) }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        teardown()
                        listener?.onLinkChanged(false, "Cable unplugged")
                    }
                }
            }
        }

    override fun open(listener: RadioInterface.Listener): Boolean {
        this.listener = listener
        registerReceiver()
        return openLocked(listener)
    }

    private fun openLocked(l: RadioInterface.Listener): Boolean {
        synchronized(lock) {
            if (listener == null) return false // closed while a USB broadcast was in flight
            if (handle != 0L) return true
            if (!UsbIso.available()) return fail("USB audio engine unavailable on this device")
            val dev =
                usb.deviceList.values.firstOrNull { it.vendorId == vendorId && it.productId == productId }
                    ?: return fail("Radio cable not connected")
            device = dev
            if (!usb.hasPermission(dev)) {
                requestPermission(dev)
                return fail("Waiting for USB permission")
            }
            val c = usb.openDevice(dev) ?: return fail("Could not open the cable")
            val streams = UsbAudioDescriptors.parse(c.rawDescriptors ?: ByteArray(0))
            val out = streams.out
            val inp = streams.inp
            if (out == null || inp == null || !out.isPcm16 || !inp.isPcm16 || !out.supportsRate(RATE) || !inp.supportsRate(RATE)) {
                c.close()
                return fail("Unsupported audio format on this cable")
            }
            val ifaces = interfacesFor(dev, out.interfaceNumber, out.alternate, inp.interfaceNumber, inp.alternate)
            if (ifaces == null) {
                c.close()
                return fail("Cable interfaces not found")
            }
            val (alt0, alts) = ifaces
            // force = true detaches the kernel audio driver from these interfaces only.
            if (alt0.any { !c.claimInterface(it, true) }) {
                c.close()
                return fail("Could not take exclusive control of the cable")
            }
            if (alts.any { !c.setInterface(it) }) {
                alt0.forEach { c.releaseInterface(it) }
                c.close()
                return fail("Could not start the audio streams")
            }
            setRate(c, out.endpoint)
            setRate(c, inp.endpoint)
            val h =
                UsbIso.nativeOpen(
                    c.fileDescriptor,
                    out.endpoint,
                    out.channels,
                    UsbIso.outPacketBytes(out.channels),
                    inp.endpoint,
                    inp.maxPacket,
                    inp.channels,
                    inp.subframeBytes,
                )
            if (h <= 0) {
                alt0.forEach { c.releaseInterface(it) }
                c.close()
                return fail("Audio engine failed to start (${-h})")
            }
            conn = c
            claimed = alt0
            activeAlts = alts
            handle = h
            lastReason = null
            startRx(h, l)
        }
        listener?.onLinkChanged(true, null)
        return true
    }

    private fun startRx(
        h: Long,
        l: RadioInterface.Listener,
    ) {
        val t =
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buf = ShortArray(RX_CHUNK)
                while (handle == h) {
                    val n = UsbIso.nativeRead(h, buf, buf.size, 100)
                    if (n < 0) {
                        if (handle == h) {
                            teardown()
                            l.onLinkChanged(false, "Cable disconnected")
                        }
                        return@Thread
                    }
                    if (n > 0) l.onRxAudio(buf, n)
                }
            }, "xv-radio-rx")
        rxThread = t
        t.start()
    }

    override fun writeTxAudio(
        pcm: ShortArray,
        n: Int,
    ) {
        val h = handle
        if (h == 0L || n <= 0) return
        var off = 0
        while (off < n) {
            val took = UsbIso.nativeWrite(h, pcm, off, n - off)
            if (took <= 0) break // ring full or link gone: the keyer's timing keeps this from stalling
            off += took
        }
    }

    override fun txBufferedSamples(): Int {
        val h = handle
        return if (h == 0L) -1 else UsbIso.nativeTxBuffered(h)
    }

    override fun close() {
        synchronized(lock) { listener = null }
        teardown()
        unregisterReceiver()
    }

    private fun teardown() {
        val h: Long
        val c: UsbDeviceConnection?
        val ifaces: List<UsbInterface>
        val alts: List<UsbInterface>
        synchronized(lock) {
            h = handle
            handle = 0L
            c = conn
            conn = null
            ifaces = claimed
            claimed = emptyList()
            alts = activeAlts
            activeAlts = emptyList()
        }
        val ioStopped = h == 0L || UsbIso.nativeClose(h)
        rxThread?.takeIf { it !== Thread.currentThread() }?.join(500)
        rxThread = null
        if (c != null) {
            // Back to the idle alt setting so the radio un-keys, then give the device back.
            alts.forEach { a -> ifaces.firstOrNull { it.id == a.id }?.let { c.setInterface(it) } }
            if (ioStopped) {
                ifaces.forEach { c.releaseInterface(it) }
                c.close()
            } else {
                // The I/O thread may still issue ioctls on this fd; closing it could hand the number to someone else.
                Log.e(TAG, "USB I/O thread still running; leaving the connection open")
            }
        }
    }

    private fun fail(reason: String): Boolean {
        lastReason = reason
        Log.i(TAG, reason)
        return false
    }

    private fun setRate(
        c: UsbDeviceConnection,
        endpoint: Int,
    ) {
        val d = byteArrayOf((RATE and 0xff).toByte(), ((RATE shr 8) and 0xff).toByte(), ((RATE shr 16) and 0xff).toByte())
        c.controlTransfer(0x22, 0x01, 0x0100, endpoint, d, 3, 1000)
    }

    private fun interfacesFor(
        dev: UsbDevice,
        outId: Int,
        outAlt: Int,
        inId: Int,
        inAlt: Int,
    ): Pair<List<UsbInterface>, List<UsbInterface>>? {
        fun find(
            id: Int,
            alt: Int,
        ) = (0 until dev.interfaceCount).map { dev.getInterface(it) }
            .firstOrNull { it.id == id && it.alternateSetting == alt && it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }
        val o0 = find(outId, 0)
        val i0 = find(inId, 0)
        val o1 = find(outId, outAlt)
        val i1 = find(inId, inAlt)
        if (o0 == null || i0 == null || o1 == null || i1 == null) return null
        return listOf(o0, i0) to listOf(o1, i1)
    }

    private fun requestPermission(dev: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags)
        usb.requestPermission(dev, pi)
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val f =
            IntentFilter().apply {
                addAction(ACTION_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(events, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(events, f)
        }
        receiverRegistered = true
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            context.unregisterReceiver(events)
        } catch (_: IllegalArgumentException) {
            // already gone
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceExtra(i: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    /** Counters from the engine for diagnostics; null when not streaming. */
    fun stats(): LongArray? {
        val h = handle
        if (h == 0L) return null
        return LongArray(7).also { UsbIso.nativeStats(h, it) }
    }

    companion object {
        /** BTECH APRS-K1 Pro cable ("AB13X USB Audio"). */
        const val DEFAULT_VENDOR_ID = 0x0020
        const val DEFAULT_PRODUCT_ID = 0x1610
        private const val RATE = 48_000
        private const val RX_CHUNK = 960
        private const val ACTION_PERMISSION = "com.atakmap.android.xv.radio.USB_PERMISSION"
        private const val TAG = "XvUsbAudioCable"
    }
}
