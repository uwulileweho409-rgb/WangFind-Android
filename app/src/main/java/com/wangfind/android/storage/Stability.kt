package com.wangfind.android.storage

import com.wangfind.android.model.Entry

/**
 * A download with no explicit completion event must survive two independent observations.
 * A true result requests a later check. Temporary names and MediaStore's pending or
 * trashed rows are held back by FileFacts.entry regardless of this result.
 * Used from the single scan writer. A process restart costs one extra confirmation.
 */
class Stability(
    private val waitMillis: Long = 1350,
    private val capacity: Int = 8192,
    private val wallClock: () -> Long = System::currentTimeMillis
) {
    private data class Snapshot(val bytes: Long, val modified: Long, val key: String, val since: Long)
    private data class Anchor(val elapsed: Long, val wall: Long)

    private var anchor: Anchor? = null
    private var spilled = false
    private val observations = object : LinkedHashMap<String, Snapshot>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean {
            if (size <= capacity) return false
            spilled = true
            return true
        }
    }

    fun waitFor(
        path: String,
        attrs: Facts,
        previous: Entry?,
        explicitPending: Boolean,
        baseline: Boolean,
        closed: Boolean,
        now: Long
    ): Boolean {
        if (attrs.directory || explicitPending || baseline || closed) {
            observations.remove(path)
            return false
        }
        val matching = previous?.takeIf {
            it.path == path && !it.dir && it.modified == attrs.modified &&
                it.size == attrs.bytes && it.identity == attrs.identity
        }
        if (matching != null && !matching.pending) {
            observations.remove(path)
            return false
        }
        val old = observations[path]
        if (old == null) {
            // Repeated scans in the same order can evict *every* pending snapshot before
            // reaching it again. Use the last committed observation only after overflow.
            if (stableAfterEviction(now, matching?.confirmed ?: 0L)) return false
        }
        if (old == null || old.bytes != attrs.bytes || old.modified != attrs.modified ||
            old.key != attrs.identity || now < old.since) {
            observations[path] = Snapshot(attrs.bytes, attrs.modified, attrs.identity, now)
            return true
        }
        if (now - old.since < waitMillis) return true
        observations.remove(path)
        return false
    }

    /** Use the original monotonic observation even if another event causes an early scan. */
    internal fun nextCheck(path: String, now: Long): Long = (observations[path]?.since ?: now) + waitMillis

    private fun stableAfterEviction(now: Long, confirmed: Long): Boolean {
        val origin = anchor
        val wall = wallClock()
        if (origin == null || now < origin.elapsed || wall < origin.wall ||
            kotlin.math.abs((now - origin.elapsed) - (wall - origin.wall)) > CLOCK_SKEW) {
            // Never infer stability across a process restart or a wall-clock adjustment.
            anchor = Anchor(now, wall)
            return false
        }
        if (!spilled || confirmed <= 0 || confirmed < origin.wall - CLOCK_SKEW || confirmed > wall) {
            return false
        }
        // The wall clock dates the SQLite row. Bound the proof by monotonic time too.
        val sinceOrigin = minOf(now - origin.elapsed, wall - origin.wall)
        return sinceOrigin - (confirmed - origin.wall).coerceAtLeast(0L) >= waitMillis
    }

    private companion object {
        // Scanner samples the two clocks separately, once per chunk.
        const val CLOCK_SKEW = 50L
    }
}

data class Facts(val directory: Boolean, val bytes: Long, val modified: Long, val identity: String)
