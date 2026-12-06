package com.atakmap.android.xv.transport

/**
 * Whether channel 2 is sharing channel 1's audio, and how. Drives the
 * "linked" marking on channel 2 (panel row, map PTT, channel list) and the
 * link toasts. In both sharing states PTT2 talks on channel 1 and channel
 * 2's copy of each talker is not played.
 */
enum class SlotSharing {
    /** Separate channels (or channel 2 off). */
    NONE,

    /** Both sessions in one channel (admin merge, or a saved collision). */
    SAME_CHANNEL,

    /** Different channels linked on the server. */
    LINKED,

    ;

    companion object {
        /**
         * Sharing for joined channel ids [primaryId] / [secondaryId]
         * (negative = not joined) and [savedCollision]: channel 2's saved
         * name is channel 1's channel, so it never gets a session.
         */
        fun of(
            primaryId: Int,
            secondaryId: Int,
            links: ChannelLinkGraph,
            savedCollision: Boolean = false,
        ): SlotSharing =
            when {
                primaryId >= 0 && primaryId == secondaryId -> SAME_CHANNEL
                links.shareAudio(primaryId, secondaryId) -> LINKED
                savedCollision -> SAME_CHANNEL
                else -> NONE
            }
    }
}
