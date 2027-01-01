package dev.sweepwave.poc.analysis

import dev.sweepwave.poc.time.NS_PER_SECOND
import kotlin.math.abs

/**
 * Experimental, research-only stitching of ECG event times across window
 * boundaries, following the frozen protocol in docs/ecg-event-stitching.md
 * and the reference `stitch()` in tools/ecg-ai/stitch_score.py, event by
 * event. Not a medical device, no clinical claim. Not connected to markers,
 * alarms or the renderer.
 *
 * Window k starts at `firstStartNs + k * WINDOW_STRIDE_NS`, owns
 * `[start + OWNED_FROM_NS, start + OWNED_TO_NS)` and the boundary between k
 * and k+1 is `B(k) = start(k) + OWNED_TO_NS`. Each index is settled once, in
 * any order, and processed strictly in index order; a settle call returns
 * every event released by it, ascending in time. Plain Kotlin: no thread, no
 * clock, no logging, integer nanoseconds only. Owner-confined like
 * [EcgWindowMonitor]. There is no deadline here; the caller settles every
 * index, also expired ones.
 */

enum class EcgEventBasis { INTERIOR, AGREED, NOT_AGREED, NEIGHBOUR_UNOBSERVED }

/**
 * One released event. [uncertaintyNs] is |a-b| of the two windows for
 * [EcgEventBasis.AGREED], null otherwise, meaning unknown. It is the
 * disagreement of the two windows, not the error against the true beat.
 */
data class StitchedEcgEvent(
    val timeNs: Long,
    val sourceIndex: Long,
    val ownerIndex: Long,
    val basis: EcgEventBasis,
    val uncertaintyNs: Long?,
)

class EcgEventStitcher(
    private val firstStartNs: Long,
    private val windowCount: Long,
    private val matchNs: Long,
) {
    init {
        require(windowCount >= 0) { "windowCount must be >= 0" }
        require(matchNs in 0..(OWNED_FROM_NS / 2)) { "matchNs out of range" }
    }

    var suppressed: Long = 0
        private set
    var recovered: Long = 0
        private set
    var unpairedOutside: Long = 0
        private set
    var released: Long = 0
        private set

    /** Settled but not yet processed, waiting for a lower index. */
    val pendingWindows: Int get() = pending.size

    /** Events held for the right neighbour of the last processed window. */
    val heldEvents: Int get() = heldCount

    private val pending = HashMap<Long, LongArray?>()
    private var nextIndex = 0L
    private var lastEvents = LongArray(0)
    private var lastObserved = false
    private var prev1Observed = false
    private var prev2Observed = false
    private var heldCount = 0

    private fun startNs(k: Long) = firstStartNs + k * WINDOW_STRIDE_NS

    /** Settles an observed window with a sorted copy of its event times. */
    fun settleObserved(index: Long, eventTimesNs: List<Long>): List<StitchedEcgEvent> {
        require(index in 0 until windowCount) { "index $index outside 0 until $windowCount" }
        if (index < nextIndex || pending.containsKey(index)) return emptyList()
        val start = startNs(index)
        val sorted = eventTimesNs.sorted()
        for (t in sorted) {
            require(t >= start && t < start + WINDOW_NS) { "event time outside window $index" }
        }
        return settle(index, sorted.toLongArray())
    }

    /** Settles a window as unobserved: it releases nothing of its own. */
    fun settleUnobserved(index: Long): List<StitchedEcgEvent> {
        require(index in 0 until windowCount) { "index $index outside 0 until $windowCount" }
        if (index < nextIndex || pending.containsKey(index)) return emptyList()
        return settle(index, null)
    }

    private fun settle(index: Long, events: LongArray?): List<StitchedEcgEvent> {
        pending[index] = events
        val out = ArrayList<StitchedEcgEvent>()
        while (pending.containsKey(nextIndex)) {
            out += processIndex(nextIndex)
            nextIndex++
        }
        out.sortBy { it.timeNs }
        return out
    }

    private fun processIndex(i: Long): List<StitchedEcgEvent> {
        val events = pending.remove(i) // null means the window was unobserved
        val observed = events != null
        val out = ArrayList<StitchedEcgEvent>()
        prev2Observed = prev1Observed
        prev1Observed = lastObserved
        lastObserved = observed
        val boundary = if (i > 0) startNs(i - 1) + OWNED_TO_NS else Long.MIN_VALUE
        val candLo = boundary - 2 * NS_PER_SECOND
        val candHi = boundary + 2 * NS_PER_SECOND
        val ownedLo = startNs(i) + OWNED_FROM_NS
        val heldLo = startNs(i) + OWNED_TO_NS - matchNs
        val aPaired = HashSet<Int>()
        val bPaired = HashSet<Int>()

        if (events != null && i > 0 && prev1Observed) {
            val aIdx = ArrayList<Int>()
            val bIdx = ArrayList<Int>()
            for (j in lastEvents.indices) if (lastEvents[j] in candLo until candHi) aIdx += j
            for (j in events.indices) if (events[j] in candLo until candHi) bIdx += j
            val candidates = ArrayList<Triple<Long, Int, Int>>()
            for (ai in aIdx) {
                for (bi in bIdx) {
                    val d = abs(lastEvents[ai] - events[bi])
                    if (d <= matchNs) candidates += Triple(d, ai, bi)
                }
            }
            candidates.sortWith(compareBy({ it.first }, { it.second }, { it.third }))
            val usedA = HashSet<Int>()
            val usedB = HashSet<Int>()
            for ((d, ai, bi) in candidates) {
                if (ai in usedA || bi in usedB) continue
                usedA += ai
                usedB += bi
                aPaired += ai
                bPaired += bi
                val a = lastEvents[ai]
                val b = events[bi]
                // An a below the hold range was already released when its own
                // window was processed; its release never changes, so it is
                // not emitted again here.
                val aHeld = a >= boundary - matchNs
                when {
                    // Duplicate: a stays with its owner i-1, b is suppressed.
                    a < boundary && b >= boundary -> {
                        if (aHeld) out += release(a, i - 1, i - 1, boundary, d)
                        suppressed++
                    }
                    // Lost: a is released once with owner i, recovered; b is
                    // never released.
                    b < boundary && a >= boundary -> {
                        out += release(a, i - 1, i, boundary, d)
                        recovered++
                        unpairedOutside++
                    }
                    // Both on the left: a is released, b is not.
                    a < boundary -> {
                        if (aHeld) out += release(a, i - 1, i - 1, boundary, d)
                        unpairedOutside++
                    }
                    // Both on the right: b is released, a is not.
                    else -> {
                        out += release(b, i, i, boundary, d)
                        unpairedOutside++
                    }
                }
            }
        }

        // Events of the previous source that pairing did not resolve: the
        // held ones are released now, the unpaired tails never were.
        if (i > 0 && prev1Observed) {
            for (j in lastEvents.indices) {
                if (j in aPaired) continue
                val t = lastEvents[j]
                if (t >= boundary) unpairedOutside++
                else if (t >= boundary - matchNs) out += release(t, i - 1, i - 1, null, null)
            }
        }

        var held = 0
        if (events != null) {
            val end = startNs(i) + OWNED_TO_NS
            for ((j, t) in events.withIndex()) {
                if (j in bPaired) continue // resolved by the pairing above
                if (t < ownedLo) {
                    unpairedOutside++
                } else if (t >= end) {
                    // Tail beyond the owned span: only the next boundary can
                    // resolve it; the last window has no next boundary.
                    if (i == windowCount - 1) unpairedOutside++
                } else if (i < windowCount - 1 && t >= heldLo) {
                    held++ // held until i + 1 is processed
                } else {
                    out += release(t, i, i, null, null)
                }
            }
        }

        lastEvents = if (events != null) events else LongArray(0)
        heldCount = held
        released += out.size
        return out
    }

    private fun release(
        timeNs: Long,
        source: Long,
        owner: Long,
        pairBoundary: Long?,
        pairDist: Long?,
    ): StitchedEcgEvent {
        val (basis, unc) = basisOf(owner, timeNs, pairBoundary, pairDist)
        return StitchedEcgEvent(timeNs, source, owner, basis, unc)
    }

    private fun basisOf(
        owner: Long,
        t: Long,
        pairBoundary: Long?,
        pairDist: Long?,
    ): Pair<EcgEventBasis, Long?> {
        // The two boundaries of the owner's span are B(owner-1) (left) and
        // B(owner) (right); the window on the other side of a boundary is
        // owner-1 (left) or owner+1 (right), as basis_of in
        // tools/ecg-ai/stitch_score.py.
        for (slot in 0..1) {
            val b = startNs(owner - 1 + slot) + OWNED_TO_NS
            val other = if (slot == 0) owner - 1 else owner + 1
            if (t in (b - matchNs) until (b + matchNs)) {
                if (pairBoundary != null && pairBoundary == b) {
                    return EcgEventBasis.AGREED to pairDist
                }
                if (other !in 0 until windowCount) return EcgEventBasis.NEIGHBOUR_UNOBSERVED to null
                val obs = when (other) {
                    nextIndex -> lastObserved
                    nextIndex - 1 -> prev1Observed
                    nextIndex - 2 -> prev2Observed
                    else -> error("neighbour $other of a released event is not settled")
                }
                return if (obs) EcgEventBasis.NOT_AGREED to null
                else EcgEventBasis.NEIGHBOUR_UNOBSERVED to null
            }
        }
        return EcgEventBasis.INTERIOR to null
    }
}