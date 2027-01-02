package dev.sweepwave.poc.source

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.time.*

enum class FaultKind { DROP, DELAY, DUPLICATE, CONFLICT, INVALID, SATURATED, WARMUP }

/** One bounded script entry targets a normal chunk ordinal, not a raw timestamp. */
data class Fault(
    val channelId: String,
    val chunkOrdinal: Long,
    val kind: FaultKind,
    val delayNs: Long = 0,
    val sampleOffset: Int = 0,
    val sampleCount: Int = 1
) {
    init {
        require(channelId.isNotBlank() && channelId.length <= 64)
        require(chunkOrdinal in 0 until MAX_SAMPLES)
        require(delayNs in 0..MAX_EPOCH_NS)
        require(sampleOffset in 0..255)
        require(sampleCount in 1..256)
        if (kind == FaultKind.DROP) require(delayNs == 0L && sampleOffset == 0 && sampleCount == 1)
        if (kind == FaultKind.DELAY || kind == FaultKind.DUPLICATE) require(sampleOffset == 0 && sampleCount == 1)
    }
}

data class SourceEvent internal constructor(
    val channel: RegularChannel,
    val firstSequence: Long,
    val count: Int,
    val eventOrdinal: Long,
    val deliveryNs: Long,
    internal val mutation: FaultKind? = null,
    internal val mutationOffset: Int = 0,
    internal val mutationCount: Int = 1
) {
    val lastSequence: Long get() = firstSequence + count - 1
    fun sampleAt(offset: Int, source: SampleSource): GeneratedSample {
        require(offset in 0 until count)
        val original = source.sample(channel, firstSequence + offset)
        if (offset < mutationOffset || offset >= mutationOffset + mutationCount) return original
        // Faults never turn a MISSING original into another quality.
        if (original.quality == SampleQuality.MISSING &&
            (mutation == FaultKind.INVALID || mutation == FaultKind.SATURATED || mutation == FaultKind.WARMUP)
        ) return original
        return when (mutation) {
            FaultKind.CONFLICT -> original.copy(value = original.value + 0.125)
            FaultKind.INVALID -> original.copy(quality = SampleQuality.INVALID)
            FaultKind.SATURATED -> original.copy(quality = SampleQuality.SATURATED)
            FaultKind.WARMUP -> original.copy(quality = SampleQuality.WARMUP)
            else -> original
        }
    }
}

/** Single-owner pull source. Memory scales with channel and fault counts, not recording length. */
class EventOracle(val plan: ReplayPlan, faults: List<Fault> = emptyList()) {
    companion object {
        const val MAX_FAULTS = 4096
        private val ORDER = compareBy<SourceEvent>({ it.deliveryNs }, { it.channel.id }, { it.eventOrdinal })
    }

    private data class Key(val channelId: String, val ordinal: Long)
    private class Cursor(val channel: RegularChannel) {
        var sequence = 0L
        var ordinal = 0L
        var head: SourceEvent? = null
    }
    private val cursors = plan.channels.sortedBy { it.id }.map { Cursor(it) }
    private val replaced = HashSet<Key>()
    private val overrides: List<SourceEvent>
    private var overrideIndex = 0
    var excludedEventCount: Long = 0
        private set
    var excludedSampleCount: Long = 0
        private set

    init {
        require(faults.size <= MAX_FAULTS)
        val indexed = faults.withIndex().groupBy { it.value.channelId }
        require(indexed.keys.all { id -> cursors.any { it.channel.id == id } }) { "Unknown fault channel" }
        val events = ArrayList<SourceEvent>(faults.size)
        for (cursor in cursors) {
            val groups = indexed[cursor.channel.id].orEmpty().groupBy { it.value.chunkOrdinal }.toSortedMap()
            var first = 0L
            var ordinal = 0L
            for ((target, edits) in groups) {
                // Validate all referenced ordinals in one forward pass per channel.
                while (ordinal < target && first < cursor.channel.timeline.sampleCount) {
                    first += chunkSize(cursor.channel.timeline, first)
                    ordinal++
                }
                require(first < cursor.channel.timeline.sampleCount && ordinal == target) { "Unknown chunk ordinal" }
                val normal = normalEvent(cursor.channel, first, ordinal)
                val primary = edits.filter { it.value.kind != FaultKind.DUPLICATE && it.value.kind != FaultKind.CONFLICT }
                require(primary.size <= 1) { "Multiple primary overrides for one chunk" }
                for ((scriptIndex, fault) in edits) {
                    require(fault.sampleOffset + fault.sampleCount <= normal.count) { "Fault sample outside chunk" }
                    val extra = fault.kind == FaultKind.DUPLICATE || fault.kind == FaultKind.CONFLICT
                    if (!extra) replaced.add(Key(cursor.channel.id, target))
                    if (fault.kind == FaultKind.DROP) continue
                    val delivery = Math.addExact(normal.deliveryNs, fault.delayNs)
                    val event = normal.copy(
                        eventOrdinal = if (extra) MAX_SAMPLES + scriptIndex else normal.eventOrdinal,
                        deliveryNs = delivery,
                        mutation = fault.kind,
                        mutationOffset = fault.sampleOffset,
                        mutationCount = fault.sampleCount
                    )
                    if (delivery > plan.endCutoffNs) {
                        excludedEventCount++
                        excludedSampleCount += event.count
                    } else events.add(event)
                }
            }
        }
        overrides = events.sortedWith(ORDER)
        cursors.forEach { advanceHead(it) }
    }

    private fun normalEvent(channel: RegularChannel, sequence: Long, ordinal: Long): SourceEvent {
        val count = chunkSize(channel.timeline, sequence)
        return SourceEvent(channel, sequence, count, ordinal, channel.timeline.timeAt(sequence + count - 1))
    }

    // Binary search the greedy maximal chunk; same exact span rule as RegularTimeline.
    private fun chunkSize(t: RegularTimeline, first: Long): Int {
        val start = t.timeAt(first)
        var lo = 1
        var hi = minOf(256L, t.sampleCount - first).toInt()
        while (lo < hi) {
            val mid = lo + (hi - lo + 1) / 2
            if (t.timeAt(first + mid - 1) - start <= 100_000_000L) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun advanceHead(cursor: Cursor) {
        cursor.head = null
        while (cursor.sequence < cursor.channel.timeline.sampleCount) {
            val e = normalEvent(cursor.channel, cursor.sequence, cursor.ordinal)
            cursor.sequence += e.count
            cursor.ordinal++
            if (Key(cursor.channel.id, e.eventOrdinal) !in replaced) {
                cursor.head = e
                return
            }
        }
    }

    private fun normalWinner(): Cursor? = cursors.asSequence().filter { it.head != null }
        .minWithOrNull { a, b -> ORDER.compare(a.head!!, b.head!!) }

    /** Non-consuming; no actor tick or wall-clock dependency. */
    fun peek(): SourceEvent? {
        val normal = normalWinner()?.head
        val scripted = overrides.getOrNull(overrideIndex)
        return when {
            normal == null -> scripted
            scripted == null -> normal
            ORDER.compare(normal, scripted) <= 0 -> normal
            else -> scripted
        }
    }

    /** Returns one event iff due; an owner can retain it across processing quanta. */
    fun takeDue(cutoffNs: Long): SourceEvent? {
        val event = peek() ?: return null
        if (event.deliveryNs > cutoffNs) return null
        if (event === overrides.getOrNull(overrideIndex)) overrideIndex++
        else advanceHead(cursors.first { it.head === event })
        return event
    }
}
