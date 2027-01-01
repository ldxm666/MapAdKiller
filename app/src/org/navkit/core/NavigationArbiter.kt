package org.navkit.core

/**
 * Module-process selection for a single notification slot. All calls are serialized by the
 * receiver. Retain the last sequence and closed session per map after discarding the card so
 * queued pre-cancel frames cannot bring it back. A later fix can extend life but never priority.
 */
internal class NavigationArbiter<T : Any> {
    class Entry<T>(
        val pkg: String,
        val sessionId: Long,
        val activatedAt: Long,
        val sequence: Long,
        val expiresAt: Long,
        val paused: Boolean,
        val value: T
    )

    private val cards = HashMap<String, Entry<T>>()
    private class Stamp(val id: Long, val activation: Long, val sequence: Long)
    private val stamps = HashMap<String, Stamp>()

    fun offer(entry: Entry<T>): Boolean {
        val pkg = entry.pkg
        if (NavigationSource.fromPackage(pkg) == null || entry.sessionId <= 0L ||
            entry.activatedAt < entry.sessionId || entry.sequence <= 0L) return false
        val old = stamps[pkg]
        if (old != null && (entry.sessionId < old.id ||
                (entry.sessionId == old.id && (entry.sequence <= old.sequence ||
                    entry.activatedAt < old.activation)))) return false
        stamps[pkg] = Stamp(entry.sessionId, entry.activatedAt, entry.sequence)
        cards[pkg] = entry
        return true
    }

    fun end(pkg: String, sessionId: Long, sequence: Long): Boolean {
        if (NavigationSource.fromPackage(pkg) == null || sessionId <= 0L || sequence <= 0L)
            return false
        val old = stamps[pkg]
        if (old != null && (sessionId < old.id ||
                (sessionId == old.id && sequence <= old.sequence))) return false
        stamps[pkg] = Stamp(sessionId, 0L, Long.MAX_VALUE)
        cards.remove(pkg)
        return true
    }

    /** Re-select an existing card without inventing new data or refreshing its original deadline. */
    fun resume(pkg: String, sessionId: Long, activation: Long, sequence: Long, nowMs: Long): Boolean {
        val old = cards[pkg] ?: return false
        if (old.sessionId != sessionId || old.expiresAt <= nowMs || old.activatedAt >= activation || old.paused)
            return false
        return offer(Entry(pkg, sessionId, activation, sequence, old.expiresAt, false, old.value))
    }

    fun winner(nowMs: Long): Entry<T>? {
        cards.values.removeAll { it.expiresAt <= nowMs }
        return cards.values.maxWithOrNull(compareBy<Entry<T>> { !it.paused }
            .thenBy { it.activatedAt }.thenBy { it.pkg })
    }

    fun nextExpiry(): Long? = cards.values.minOfOrNull { it.expiresAt }

    /** Temporary permission loss drops the display, while still rejecting out-of-order frames. */
    fun discard(pkg: String) { cards.remove(pkg) }

    fun clear() {
        cards.clear()
        stamps.clear()
    }
}
