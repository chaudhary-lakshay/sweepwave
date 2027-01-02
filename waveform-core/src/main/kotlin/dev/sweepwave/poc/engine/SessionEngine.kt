package dev.sweepwave.poc.engine

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.signal.DisplayFilter
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.store.*
import dev.sweepwave.poc.time.*
import kotlin.math.abs

enum class EngineState { IDLE, RUNNING, PAUSED, ENDED, STOPPED, ERROR }
enum class PauseReason { USER, ENGINE_LAG }
enum class Availability { WAITING, BEFORE_START, AVAILABLE, UNAVAILABLE, STALE, ENDED, ENDED_WITH_MISSING }

data class ChannelCounts(
    val attempted: Long, val pending: Int, val valid: Long, val invalid: Long,
    val missing: Long, val duplicate: Long, val conflict: Long, val late: Long,
    val discarded: Long, val overflow: Long, val evicted: Long,
    // Parts of invalid, not additional committed slots.
    val saturated: Long = 0, val warmup: Long = 0
) {
    val committed: Long get() = valid + invalid + missing
    val accounted: Long get() = pending.toLong() + valid + invalid + duplicate + conflict + late + discarded + overflow
}

data class ChannelStatus(val id: String, val counts: ChannelCounts, val availability: Availability)
data class EngineStatus(
    val state: EngineState, val epoch: Long, val frontierNs: Long, val watermarkNs: Long,
    val activeCutoffNs: Long?, val lagNs: Long, val pauseReason: PauseReason?,
    val channels: List<ChannelStatus>, val excludedEvents: Long, val excludedSamples: Long,
    val error: String?
)

/**
 * Single-owner synchronous engine. Call tick from a serialized scheduler (POC-05).
 * One tick handles one bounded sample quantum and at most one atomic cutoff commit.
 * It is intentionally not thread safe; no UI or wall clock dependencies.
 */
class SessionEngine(
    val plan: ReplayPlan, private val clock: MonotonicClock, seed: Long,
    faults: List<Fault> = emptyList(), artifacts: SyntheticArtifacts? = null,
    source: SampleSource? = null
) {
    companion object {
        const val DELAY_NS = 500_000_000L
        const val STEP_NS = 100_000_000L
        const val MAX_LAG_NS = 2_000_000_000L
    }
    private class Channel(val meta: RegularChannel) {
        val pending = PendingStore((meta.timeline.rate.ceilSamples(DELAY_NS + STEP_NS) + 2).toInt())
        var trace = TraceStore(meta, (meta.timeline.rate.ceilSamples(30 * NS_PER_SECOND) + 2).toInt())
        // Display-only filter path; null until a filter is set, no cost without one.
        var filter: DisplayFilter? = null
        var display: TraceStore? = null
        var attempted=0L; var valid=0L; var invalid=0L; var missing=0L
        var duplicate=0L; var conflict=0L; var late=0L; var discarded=0L; var overflow=0L
        var saturated=0L; var warmup=0L
        var next=0L
        var lastValid: Long? = null
        var lastQuality: SampleQuality? = null
        fun reset() {
            pending.discard(); trace.reset(); display?.reset(); filter?.reset(); attempted=0; valid=0; invalid=0; missing=0
            duplicate=0; conflict=0; late=0; discarded=0; overflow=0; next=0
            saturated=0; warmup=0
            lastValid=null; lastQuality=null
        }
        fun counts() = ChannelCounts(attempted,pending.size,valid,invalid,missing,duplicate,conflict,late,discarded,overflow,trace.evicted,saturated,warmup)
    }

    private val script = faults.toList().also { require(it.size <= EventOracle.MAX_FAULTS) }
    private val generator: SampleSource = source ?: SyntheticSignal(seed, artifacts)
    private var events = EventOracle(plan, script)
    private var grid = CutoffGrid(plan.endCutoffNs, STEP_NS)
    private var channels = plan.channels.associate { it.id to Channel(it) }
    private var state = EngineState.IDLE
    private var epoch = 0L
    private var watermark = -1L
    private var active: Long? = null
    private var event: SourceEvent? = null
    private var eventOffset = 0
    private var frozenElapsed = 0L
    private var anchor: Long? = null
    private var pauseReason: PauseReason? = null
    private var error: String? = null

    private fun target(): Long {
        val a = anchor ?: return frozenElapsed
        val delta = clock.nowNs() - a
        check(delta >= 0) { "Monotonic clock moved backwards" }
        return minOf(plan.endCutoffNs, Math.addExact(frozenElapsed, delta))
    }

    fun start() {
        check(state == EngineState.IDLE || state == EngineState.STOPPED)
        if (state == EngineState.STOPPED) {
            events = EventOracle(plan, script)
            grid = CutoffGrid(plan.endCutoffNs, STEP_NS)
            channels.values.forEach { it.reset() }
        }
        epoch = Math.incrementExact(epoch)
        watermark = -1L; active = null; event = null; eventOffset = 0
        frozenElapsed = 0L; anchor = clock.nowNs()
        pauseReason = null; error = null; state = EngineState.RUNNING
    }

    fun pause() {
        check(state == EngineState.RUNNING)
        frozenElapsed = target(); anchor = null
        pauseReason = PauseReason.USER; state = EngineState.PAUSED
    }

    fun resume() {
        check(state == EngineState.PAUSED)
        anchor = clock.nowNs(); pauseReason = null; state = EngineState.RUNNING
    }

    fun stop() {
        if (state == EngineState.STOPPED) return
        for (c in channels.values) c.discarded += c.pending.discard()
        event = null; eventOffset = 0; active = null
        anchor = null; frozenElapsed = 0L; pauseReason = null
        // Preserve diagnostic totals until a new epoch, hide old trace.
        state = EngineState.STOPPED
    }

    fun restart() { stop(); start() }

    private fun fail(message: String) {
        error = message
        for (c in channels.values) c.discarded += c.pending.discard()
        active = null; event = null; eventOffset = 0; anchor = null
        state = EngineState.ERROR
    }

    /** true = work remains due at the currently sampled target; scheduler may yield/reinvoke. */
    fun tick(maxSamples: Int = 256): Boolean {
        require(maxSamples in 1..4096)
        if (state != EngineState.RUNNING) return false
        val elapsed = target()
        if (elapsed - grid.sealedNs > MAX_LAG_NS) {
            frozenElapsed = maxOf(0L, active ?: grid.sealedNs)
            anchor = null; pauseReason = PauseReason.ENGINE_LAG; state = EngineState.PAUSED
            return false
        }
        val cutoff = active ?: grid.ready(elapsed)?.also { active = it } ?: return false
        var remaining = maxSamples
        while (remaining > 0) {
            val e = event ?: events.takeDue(cutoff)?.also { event = it; eventOffset = 0 } ?: break
            val c = channels.getValue(e.channel.id)
            val asked = Math.addExact(e.firstSequence, eventOffset.toLong())
            val raw = try { e.sampleAt(eventOffset, generator) } catch (t: Exception) {
                fail("Source failed: $t")
                return false
            }
            if (raw.sequence != asked || raw.timeNs != e.channel.timeline.timeAt(asked)) {
                fail("Source returned another slot")
                return false
            }
            if (raw.quality == SampleQuality.MISSING) {
                // The source has no sample here: skip, not attempted (contract P2).
                eventOffset++; remaining--
                if (eventOffset == e.count) { event = null; eventOffset = 0 }
                continue
            }
            c.attempted++
            val sample = if (!raw.value.isFinite() || abs(raw.value) > 1e12)
                raw.copy(quality = SampleQuality.INVALID) else raw
            if (sample.timeNs <= watermark) c.late++
            else when (c.pending.admit(sample)) {
                Admission.ACCEPTED -> Unit
                Admission.DUPLICATE -> c.duplicate++
                Admission.CONFLICT -> c.conflict++
                Admission.OVERFLOW -> { c.overflow++; fail("Pending capacity invariant violated"); return false }
            }
            eventOffset++; remaining--
            if (eventOffset == e.count) { event = null; eventOffset = 0 }
        }
        if (event != null || (events.peek()?.deliveryNs ?: Long.MAX_VALUE) <= cutoff) return true
        // One owner turn: no partial snapshot or command interleaves with this commit.
        val nextWatermark = if (cutoff < DELAY_NS) -1L else minOf(plan.recordEndNs, cutoff - DELAY_NS)
        for (c in channels.values) {
            val t = c.meta.timeline
            val limit = t.expectedThrough(nextWatermark)
            while (c.next < limit) {
                val timestamp = t.timeAt(c.next)
                val s = c.pending.remove(c.next, timestamp)
                    ?: GeneratedSample(c.next, timestamp, Double.NaN, SampleQuality.MISSING)
                when (s.quality) {
                    SampleQuality.VALID -> { c.valid++; c.lastValid = timestamp }
                    SampleQuality.MISSING -> c.missing++
                    SampleQuality.SATURATED -> { c.invalid++; c.saturated++ }
                    SampleQuality.WARMUP -> { c.invalid++; c.warmup++ }
                    else -> c.invalid++
                }
                c.lastQuality = s.quality
                c.trace.append(s)
                val f = c.filter
                if (f != null) c.display!!.append(filteredSlot(s, f))
                c.next++
            }
            c.trace.evictBefore(nextWatermark)
            c.display?.evictBefore(nextWatermark)
            check(c.counts().accounted == c.attempted)
        }
        grid.seal(cutoff); watermark = nextWatermark; active = null
        if (cutoff == plan.endCutoffNs) {
            check(channels.values.all { it.next == it.meta.timeline.sampleCount && it.pending.size == 0 })
            frozenElapsed = cutoff; anchor = null; state = EngineState.ENDED
            return false
        }
        return grid.ready(elapsed) != null
    }

    // Rule 10: a slot that is not VALID keeps its quality with value NaN.
    private fun filteredSlot(s: GeneratedSample, f: DisplayFilter): GeneratedSample =
        if (s.quality == SampleQuality.VALID) f.process(s) else s.copy(value = Double.NaN)

    /** The full new display filter choice; legal in every state. An error changes nothing. */
    fun setDisplayFilters(filters: Map<String, List<FilterStage>>) {
        // Build everything first; an unknown channel or bad frequency throws before any change.
        val built = LinkedHashMap<String, DisplayFilter>()
        for ((id, stages) in filters) {
            val c = channels[id] ?: throw IllegalArgumentException("Unknown channel: $id")
            if (stages.isNotEmpty())
                built[id] = DisplayFilter(c.meta.timeline.rate, stages, markWarmup = true)
        }
        // Every channel gets the new choice; absent from the map means back to the raw trace.
        for (c in channels.values) {
            val f = built[c.meta.id]
            if (f == null) { c.filter = null; c.display = null; continue }
            // Rule 11: recompute from the kept raw history into a new store at trace.first.
            val cap = (c.meta.timeline.rate.ceilSamples(30 * NS_PER_SECOND) + 2).toInt()
            val store = TraceStore(c.meta, cap, filtered = true)
            store.reset(c.trace.first)
            val snap = c.trace.snapshot()
            for (i in 0 until snap.size)
                store.append(filteredSlot(snap.sampleAt(i), f))
            c.filter = f; c.display = store
        }
    }

    /** Raw slots from [from] until the committed head, one call per slot. */
    internal fun rawFrom(channelId: String, from: Long, sink: (GeneratedSample) -> Unit) {
        check(state != EngineState.STOPPED && state != EngineState.ERROR)
        val trace = channels.getValue(channelId).trace
        check(from >= trace.first) { "history lost" }
        for (s in from until trace.next) sink(trace.sampleAt(s))
    }

    internal fun visibleSnapshot(channelId: String, lower: Long, upper: Long, buffer: SnapshotBuffer): TraceSnapshot {
        check(state != EngineState.STOPPED && state != EngineState.ERROR)
        return channels.getValue(channelId).trace.visibleSnapshot(lower,upper,buffer)
    }

    internal fun visibleDisplaySnapshot(channelId: String, lower: Long, upper: Long, buffer: SnapshotBuffer): TraceSnapshot {
        check(state != EngineState.STOPPED && state != EngineState.ERROR)
        val c = channels.getValue(channelId)
        val d = c.display ?: return c.trace.visibleSnapshot(lower,upper,buffer)
        return d.visibleSnapshot(lower,upper,buffer)
    }

    fun snapshot(channelId: String): TraceSnapshot {
        check(state != EngineState.STOPPED && state != EngineState.ERROR) { "No display snapshot in terminal state" }
        return channels.getValue(channelId).trace.snapshot()
    }

    /** Display snapshot: the filtered trace when a filter is set, else the raw trace. */
    fun displaySnapshot(channelId: String): TraceSnapshot {
        check(state != EngineState.STOPPED && state != EngineState.ERROR) { "No display snapshot in terminal state" }
        val c = channels.getValue(channelId)
        return c.display?.snapshot() ?: c.trace.snapshot()
    }

    private fun availability(c: Channel): Availability {
        if (watermark < 0 || state == EngineState.IDLE || state == EngineState.STOPPED || state == EngineState.ERROR)
            return Availability.WAITING
        if (watermark < c.meta.timeline.firstOffsetNs) return Availability.BEFORE_START
        if (c.next == c.meta.timeline.sampleCount)
            return if (c.missing > 0) Availability.ENDED_WITH_MISSING else Availability.ENDED
        if (c.lastQuality == SampleQuality.VALID) return Availability.AVAILABLE
        val last = c.lastValid ?: return Availability.UNAVAILABLE
        val staleAfter = maxOf(250_000_000L, c.meta.timeline.rate.offsetAt(3))
        return if (watermark - last >= staleAfter) Availability.STALE else Availability.UNAVAILABLE
    }

    fun status(): EngineStatus {
        val elapsed = target()
        return EngineStatus(state, epoch, grid.sealedNs, watermark, active,
            maxOf(0L, elapsed-grid.sealedNs), pauseReason,
            channels.values.map { ChannelStatus(it.meta.id,it.counts(),availability(it)) },
            events.excludedEventCount, events.excludedSampleCount, error)
    }
}
