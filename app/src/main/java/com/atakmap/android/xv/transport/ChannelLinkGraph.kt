package com.atakmap.android.xv.transport

/**
 * Server-side channel links, as one Mumble session sees them.
 *
 * Murmur forwards speech across channel links, transitively (a talker in A
 * is heard in every channel reachable from A over links). XV runs one
 * session per slot, so when channel 1's and channel 2's channels are
 * linked, both sessions receive every frame. Callers use [shareAudio] to
 * treat that pair exactly like "both slots in one channel": one RX copy,
 * PTT2 out on channel 1.
 *
 * Fed from ChannelState / ChannelRemove. Murmur sends the full `links` list
 * on the initial sync and `links_add` / `links_remove` deltas afterwards; a
 * ChannelState with none of the three (rename, permission change) leaves
 * links untouched. Links are symmetric server-side, so both directions are
 * recorded. Thread-safe: fed from the session reader thread, read from the
 * TX/RX paths.
 */
class ChannelLinkGraph {
    private val adjacency = HashMap<Int, MutableSet<Int>>()

    @Synchronized
    fun apply(
        channelId: Int,
        links: List<Int>,
        linksAdd: List<Int>,
        linksRemove: List<Int>,
    ) {
        if (links.isNotEmpty()) {
            // Full list: replace this channel's links.
            adjacency[channelId]?.toList()?.forEach { unlink(channelId, it) }
            links.forEach { link(channelId, it) }
        }
        linksAdd.forEach { link(channelId, it) }
        linksRemove.forEach { unlink(channelId, it) }
    }

    @Synchronized
    fun remove(channelId: Int) {
        adjacency.remove(channelId)?.forEach { adjacency[it]?.remove(channelId) }
    }

    /** Drop everything — a fresh session re-sends the full link set. */
    @Synchronized
    fun clear() = adjacency.clear()

    /**
     * True when audio in [a] is heard in [b]: the same channel, or linked
     * directly or through other links. Negative ids (not joined) never
     * share.
     */
    @Synchronized
    fun shareAudio(
        a: Int,
        b: Int,
    ): Boolean =
        when {
            a < 0 || b < 0 -> false
            a == b -> true
            else -> reachable(a, b)
        }

    // Breadth-first walk over links. Caller holds the monitor.
    private fun reachable(
        a: Int,
        b: Int,
    ): Boolean {
        val seen = hashSetOf(a)
        val queue = ArrayDeque(listOf(a))
        var found = false
        while (!found && queue.isNotEmpty()) {
            for (n in adjacency[queue.removeFirst()].orEmpty()) {
                if (n == b) {
                    found = true
                } else if (seen.add(n)) {
                    queue.add(n)
                }
            }
        }
        return found
    }

    private fun link(
        a: Int,
        b: Int,
    ) {
        if (a == b) return
        adjacency.getOrPut(a) { HashSet() }.add(b)
        adjacency.getOrPut(b) { HashSet() }.add(a)
    }

    private fun unlink(
        a: Int,
        b: Int,
    ) {
        adjacency[a]?.remove(b)
        adjacency[b]?.remove(a)
    }
}
