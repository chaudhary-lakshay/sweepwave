package dev.sweepwave.poc.store

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.NS_PER_SECOND

internal enum class Admission { ACCEPTED, DUPLICATE, CONFLICT, OVERFLOW }

/** Dense regular sequence slots; actor-owned, no access from a renderer. */
internal class PendingStore(capacity: Int) {
    private val tags = LongArray(capacity) { -1L }
    private val values = DoubleArray(capacity)
    private val qualities = ByteArray(capacity)
    var size = 0
        private set
    fun admit(sample: GeneratedSample): Admission {
        val slot = (sample.sequence % tags.size).toInt()
        val q = sample.quality.ordinal.toByte()
        if (tags[slot] == sample.sequence) {
            return if (values[slot].toBits() == sample.value.toBits() && qualities[slot] == q)
                Admission.DUPLICATE else Admission.CONFLICT
        }
        if (tags[slot] != -1L) return Admission.OVERFLOW
        tags[slot] = sample.sequence
        values[slot] = sample.value
        qualities[slot] = q
        size++
        return Admission.ACCEPTED
    }
    fun remove(sequence: Long, time: Long): GeneratedSample? {
        val i = (sequence % tags.size).toInt()
        if (tags[i] != sequence) return null
        val sample = GeneratedSample(sequence, time, values[i], SampleQuality.entries[qualities[i].toInt()])
        tags[i] = -1L
        size--
        return sample
    }
    fun discard(): Int {
        val count = size
        tags.fill(-1L)
        size = 0
        return count
    }
}

/** Detached bounded snapshot. Arrays are private; callers cannot mutate the trace. */
class TraceSnapshot internal constructor(
    val channel: RegularChannel,
    val firstSequence: Long,
    private val values: DoubleArray,
    private val qualities: ByteArray,
    val size: Int = values.size,
    internal val retainedFirstSequence: Long = firstSequence,
    val filtered: Boolean = false
) {
    internal fun timeAt(index: Int): Long = channel.timeline.timeAt(firstSequence + index)
    internal fun valueAt(index: Int): Double = values[index]
    internal fun qualityAt(index: Int): Int = qualities[index].toInt()
    fun sampleAt(index: Int): GeneratedSample {
        require(index in 0 until size)
        val sequence = firstSequence + index
        return GeneratedSample(sequence, channel.timeline.timeAt(sequence), values[index],
            SampleQuality.entries[qualities[index].toInt()])
    }
}

internal class TraceStore(private val channel: RegularChannel, capacity: Int,
                          private val filtered: Boolean = false) {
    private val values = DoubleArray(capacity)
    private val qualities = ByteArray(capacity)
    var first = 0L
        private set
    var next = 0L
        private set
    var evicted = 0L
        private set

    fun append(sample: GeneratedSample) {
        check(sample.sequence == next)
        if (next - first == values.size.toLong()) { first++; evicted++ }
        val i = (next % values.size).toInt()
        values[i] = sample.value
        qualities[i] = sample.quality.ordinal.toByte()
        next++
    }
    /** Retain at most one predecessor outside the requested history boundary. */
    fun evictBefore(watermark: Long) {
        val boundary = watermark - 30 * NS_PER_SECOND
        while (first + 1 < next && channel.timeline.timeAt(first + 1) < boundary) {
            first++; evicted++
        }
    }
    fun reset(at: Long = 0) { first = at; next = at; evicted = 0 }
    /** Raw slot for recording; only legal from first until next. */
    fun sampleAt(sequence: Long): GeneratedSample {
        check(sequence in first until next)
        val i = (sequence % values.size).toInt()
        return GeneratedSample(sequence, channel.timeline.timeAt(sequence), values[i],
            SampleQuality.entries[qualities[i].toInt()])
    }
    fun visibleSnapshot(lower: Long, upper: Long, buffer: SnapshotBuffer): TraceSnapshot {
        val timeline = channel.timeline
        val from = maxOf(first, (timeline.expectedThrough(lower - 1) - 1).coerceAtLeast(0)).coerceAtMost(next)
        val to = minOf(next, timeline.expectedThrough(upper))
        val n = (to - from).coerceAtLeast(0).toInt()
        check(n <= buffer.values.size)
        for (i in 0 until n) {
            val slot = ((from + i) % values.size).toInt()
            buffer.values[i] = values[slot]
            buffer.qualities[i] = qualities[slot]
        }
        return TraceSnapshot(channel,from,buffer.values,buffer.qualities,n,first,filtered)
    }
    fun snapshot(): TraceSnapshot {
        val n = (next - first).toInt()
        val copyValues = DoubleArray(n)
        val copyQualities = ByteArray(n)
        for (i in 0 until n) {
            val slot = ((first + i) % values.size).toInt()
            copyValues[i] = values[slot]
            copyQualities[i] = qualities[slot]
        }
        return TraceSnapshot(channel, first, copyValues, copyQualities, filtered = filtered)
    }
}

internal class SnapshotBuffer(capacity: Int) {
    val values = DoubleArray(capacity)
    val qualities = ByteArray(capacity)
}
