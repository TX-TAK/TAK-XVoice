package com.atakmap.android.xv.radio

/**
 * Transmit sequencing for an audio-triggered PTT cable.
 *
 * The cable keys the radio when it hears audio and releases about 0.3 s after
 * the audio stops, so plain speech chops in its pauses. The keyer therefore
 * holds a continuous keep-alive tone under the whole transmission:
 *
 * IDLE -> PREROLL (tone only, radio coming up) -> SPEAKING (speech on top)
 *      -> TAIL (tone continues briefly) -> RELEASING (tone off, radio still
 *         keyed for the cable's hold time) -> IDLE
 *
 * Pure and clock-free: callers pass the current time on every [step].
 */
class Keyer(
    private val preRollMs: Long = 400,
    private val tailMs: Long = 400,
    private val releaseMs: Long = 400,
    private val timeoutMs: Long = 60_000,
) {
    enum class State { IDLE, PREROLL, SPEAKING, TAIL, RELEASING }

    /** What to do for the next audio frame. */
    data class Output(
        val state: State,
        /** Mix the keep-alive tone into this frame. */
        val toneOn: Boolean,
        /** Speech frames may be sent to the radio now. */
        val speechOpen: Boolean,
        /** The radio is keyed or still releasing: ignore captured audio. */
        val rxDeaf: Boolean,
        /** The transmit time-out fired; speech is cut until the talker stops. */
        val timedOut: Boolean,
    )

    var state: State = State.IDLE
        private set

    private var since = 0L
    private var keyedAt = 0L
    private var timedOut = false

    /**
     * Advance the state machine.
     *
     * @param wantTx there is speech to send (a talker is active or frames are queued).
     * @param canKey the bridge is allowed to start a transmission now (squelch
     *   closed, service profile and server permit it). Only consulted when idle.
     * @param talking channel audio is still arriving, even if none is queued. A
     *   time-out stays latched until this goes false, so emptying the queue on a
     *   time-out does not look like the talker letting go.
     */
    fun step(nowMs: Long, wantTx: Boolean, canKey: Boolean, talking: Boolean = wantTx): Output {
        if (timedOut && !wantTx && !talking) timedOut = false
        when (state) {
            State.IDLE ->
                if (wantTx && canKey && !timedOut) {
                    state = State.PREROLL
                    keyedAt = nowMs
                    since = nowMs
                }
            State.PREROLL ->
                if (nowMs - since >= preRollMs) {
                    state = State.SPEAKING
                    since = nowMs
                }
            State.SPEAKING ->
                when {
                    nowMs - keyedAt >= timeoutMs -> {
                        timedOut = true
                        state = State.TAIL
                        since = nowMs
                    }
                    !wantTx -> {
                        state = State.TAIL
                        since = nowMs
                    }
                }
            State.TAIL ->
                when {
                    wantTx && nowMs - keyedAt >= timeoutMs -> {
                        timedOut = true
                        state = State.RELEASING
                        since = nowMs
                    }
                    wantTx && !timedOut && nowMs - keyedAt < timeoutMs -> {
                        state = State.SPEAKING
                        since = nowMs
                    }
                    nowMs - since >= tailMs -> {
                        state = State.RELEASING
                        since = nowMs
                    }
                }
            State.RELEASING ->
                if (nowMs - since >= releaseMs) state = State.IDLE
        }
        return Output(
            state = state,
            toneOn = state == State.PREROLL || state == State.SPEAKING || state == State.TAIL,
            speechOpen = state == State.SPEAKING,
            rxDeaf = state != State.IDLE,
            timedOut = timedOut,
        )
    }

    /** Drop everything immediately (bridge stopped, cable unplugged). */
    fun reset() {
        state = State.IDLE
        timedOut = false
    }
}
