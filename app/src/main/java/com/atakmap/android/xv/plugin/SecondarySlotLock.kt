package com.atakmap.android.xv.plugin

import com.atakmap.android.xv.radio.RadioBridgeConfig

/**
 * On the phone wired to a radio, voice slot 2 is dedicated to the radio
 * channel while the bridge is enabled: the operator can hear and talk to
 * the radio net locally, and nothing else can move slot 2 out from under
 * the bridge. The channel 2 the operator had before is never overwritten
 * while locked, so it comes back on its own when the bridge is switched off.
 * Pure so the rules are unit-testable.
 */
object SecondarySlotLock {
    const val LOCKED_MESSAGE = "Channel 2 is locked to the radio channel while the radio bridge is on"

    /** The channel slot 2 is locked to, or null when the bridge is off or has no channel yet. */
    fun lockedChannel(cfg: RadioBridgeConfig): String? =
        cfg.takeIf { it.enabled }?.radioChannel?.trim()?.takeIf { it.isNotEmpty() }

    /** Effective channel 2: the lock wins over whatever the operator had stored. */
    fun effective(
        stored: String?,
        locked: String?,
    ): String? = locked ?: stored

    /** Whether channel 2 may be changed by the operator, a swap or a server event. */
    fun mayChange(locked: String?): Boolean = locked == null

    /** Why a swap is refused, or null when it is allowed. */
    fun swapRefusal(locked: String?): String? = if (locked != null) LOCKED_MESSAGE else null

    /** Whether a lock change needs slot 2 re-pointed on the live session. */
    fun needsRetarget(
        before: String?,
        after: String?,
    ): Boolean = !before.equals(after, ignoreCase = true)
}
