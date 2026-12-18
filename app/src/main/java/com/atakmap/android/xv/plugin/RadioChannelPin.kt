package com.atakmap.android.xv.plugin

import com.atakmap.android.xv.radio.RadioBridgeConfig

/**
 * While the radio bridge is on, its server channel is pinned to one of the
 * operator's two voice channels (PTT 1 or PTT 2). The pin follows the CHANNEL,
 * not the slot: swapping channels 1 and 2 carries the radio channel along, and
 * whichever slot holds it cannot be re-picked or turned off until the bridge is
 * switched off or pointed at a different channel. The other slot stays free.
 * The channel the radio displaced is remembered and comes back when the bridge
 * is switched off. Pure so the rules are unit-testable.
 */
object RadioChannelPin {
    const val LOCKED_MESSAGE = "This slot carries the radio channel. Change it in Settings → Radio, or switch the radio bridge off"

    /** Which slot a pinned channel was displaced from, and what it held ("" = off). */
    data class Displaced(val slot: Int, val name: String)

    data class Slots(val ch1: String, val ch2: String?)

    data class Placement(
        val slots: Slots,
        val displaced: Displaced?,
        /** Both slots stay filled and just exchange: use the live swap when connected. */
        val viaSwap: Boolean,
    )

    /** The pinned radio channel, or null when the bridge is off or has none yet. */
    fun pinned(cfg: RadioBridgeConfig): String? = cfg.takeIf { it.enabled }?.radioChannel?.trim()?.takeIf { it.isNotEmpty() }

    /** 1 or 2: the slot currently holding [radio], or 0. */
    fun slotOf(
        radio: String?,
        slots: Slots,
    ): Int =
        when {
            radio == null -> 0
            slots.ch2 != null && slots.ch2.equals(radio, ignoreCase = true) -> 2
            slots.ch1.equals(radio, ignoreCase = true) -> 1
            else -> 0
        }

    /** Whether the operator may re-pick (or clear) the channel in a slot that currently holds [current]. */
    fun mayChange(
        radio: String?,
        current: String?,
    ): Boolean = radio == null || !radio.equals(current?.trim(), ignoreCase = true)

    /** Put [radio] on the preferred slot (1 or 2), displacing as little as possible. */
    fun place(
        radio: String,
        preferred: Int,
        slots: Slots,
        displaced: Displaced?,
        lobby: String,
    ): Placement {
        val at = slotOf(radio, slots)
        val want = if (preferred == 1) 1 else 2
        return when {
            at == want -> Placement(slots, displaced, false)
            at == 0 && want == 2 -> Placement(Slots(slots.ch1, radio), displaced ?: Displaced(2, slots.ch2.orEmpty()), false)
            at == 0 -> Placement(Slots(radio, slots.ch2), displaced ?: Displaced(1, slots.ch1), false)
            // On the other slot: exchange when both are filled, else move it over.
            want == 1 -> Placement(Slots(radio, slots.ch1), displaced, true)
            slots.ch2 != null -> Placement(Slots(slots.ch2, radio), displaced, true)
            else -> {
                val back = displaced?.name?.takeIf { it.isNotBlank() && !it.equals(radio, true) } ?: lobby
                Placement(Slots(back, radio), displaced, false)
            }
        }
    }

    /** The bridge is off (or points elsewhere): give the radio's slot back what it displaced. */
    fun release(
        radio: String,
        slots: Slots,
        displaced: Displaced?,
    ): Slots {
        val back = displaced?.name.orEmpty()
        return when (slotOf(radio, slots)) {
            2 -> Slots(slots.ch1, back.takeIf { it.isNotBlank() && !it.equals(slots.ch1, true) })
            1 -> if (back.isNotBlank() && !back.equals(slots.ch2, true)) Slots(back, slots.ch2) else slots
            else -> slots
        }
    }
}
