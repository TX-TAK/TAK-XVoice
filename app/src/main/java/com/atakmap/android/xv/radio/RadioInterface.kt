package com.atakmap.android.xv.radio

/** What a radio attachment can do beyond moving audio. */
enum class RadioCapability {
    /** Receives the radio's audio. */
    AUDIO_RX,

    /** Sends audio to the radio's transmitter. */
    AUDIO_TX,

    /** The phone can assert and release PTT directly (no keep-alive tone needed). */
    PTT_CONTROL,

    /** The phone can read the radio's settings (frequency, tone, power, channel). */
    READ_SETTINGS,

    /** The phone can change the radio's settings. */
    WRITE_SETTINGS,
}

/** A snapshot of a controllable radio's settings, mirrored to the operator and to TAK (CoT). */
data class RadioSettingsSnapshot(
    val frequencyMhz: Double? = null,
    val tone: ToneSpec = ToneSpec.None,
    val channelLabel: String? = null,
    val powerLabel: String? = null,
    val bandwidthLabel: String? = null,
    val squelchLevel: Int? = null,
)

/**
 * One way of attaching a radio to the bridge. The USB audio cable is the first
 * implementation (audio only, PTT by keep-alive tone). A control-capable
 * Bluetooth handheld is the intended second one: real PTT, readable and
 * writable settings, mirrored to ATAK. The bridge core depends only on this
 * interface.
 */
interface RadioInterface {
    val kind: RadioInterfaceKind
    val capabilities: Set<RadioCapability>

    /** Receives radio audio and link events on the interface's own thread. */
    interface Listener {
        /** 48 kHz mono 16-bit radio audio, [n] valid samples. */
        fun onRxAudio(pcm: ShortArray, n: Int)

        /** The link came up (true) or went away, for example the cable was unplugged (false). */
        fun onLinkChanged(up: Boolean, reason: String?)

        /** The radio's settings changed (only for interfaces with [RadioCapability.READ_SETTINGS]). */
        fun onSettings(snapshot: RadioSettingsSnapshot) {}
    }

    /** Open the link. Returns false if it could not be opened (permission, missing device). */
    fun open(listener: Listener): Boolean

    fun close()

    /**
     * Send 48 kHz mono 16-bit audio to the transmitter. With [RadioCapability.PTT_CONTROL]
     * the interface keys the radio around calls to [setKeyed]; for the cable, keying is the
     * keep-alive tone the caller mixes into the audio itself.
     */
    fun writeTxAudio(pcm: ShortArray, n: Int)

    /** Assert or release PTT. Interfaces without [RadioCapability.PTT_CONTROL] ignore this. */
    fun setKeyed(keyed: Boolean) {}

    /** Samples queued toward the transmitter, or -1 when the interface cannot say. Lets the keyer stay just ahead of the device. */
    fun txBufferedSamples(): Int = -1
}
