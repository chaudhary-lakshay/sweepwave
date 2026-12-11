package dev.sweepwave.poc.time

fun interface MonotonicClock { fun nowNs(): Long }

/** Test clock with checked, nonnegative advances. */
class ManualClock(initialNs: Long = 0) : MonotonicClock {
    private var time = initialNs
    override fun nowNs(): Long = time
    fun advance(deltaNs: Long) {
        require(deltaNs >= 0)
        time = Math.addExact(time, deltaNs)
    }
}

/** Owner-confined replay position; elapsed time is separate from source timestamps. */
class ReplayClock(private val clock: MonotonicClock) {
    private var frozen = 0L
    private var anchor: Long? = null
    fun elapsedNs(): Long {
        val start = anchor ?: return frozen
        // Monotonic clock contract: the elapsed difference is representable.
        val delta = clock.nowNs() - start
        check(delta >= 0) { "Monotonic clock moved backwards" }
        return Math.addExact(frozen, delta)
    }
    fun resume() { if (anchor == null) anchor = clock.nowNs() }
    fun pause() { frozen = elapsedNs(); anchor = null }
    fun reset() { anchor = null; frozen = 0L }
}

/** Only a sealed cutoff advances this cursor. No tick-relative grid. */
class CutoffGrid(val endNs: Long, val stepNs: Long = 100_000_000L) {
    init { require(endNs >= 0 && endNs <= MAX_EPOCH_NS + NS_PER_SECOND); require(stepNs in 1..NS_PER_SECOND) }
    private var next: Long? = 0L
    var sealedNs: Long = -1
        private set
    fun peek(): Long? = next
    fun ready(targetNs: Long): Long? = next?.takeIf { it <= targetNs }
    fun seal(cutoffNs: Long) {
        require(next == cutoffNs) { "Must seal the next scheduled cutoff" }
        sealedNs = cutoffNs
        next = if (cutoffNs == endNs) null else minOf(endNs, Math.addExact(cutoffNs, stepNs))
    }
}
