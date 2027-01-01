package dev.sweepwave.poc.store

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate

/**
 * Builds a detached ECG [TraceSnapshot] from prerecorded values. NaN means "no
 * sample" and is stored as [SampleQuality.MISSING]; every other sample is
 * [SampleQuality.VALID]. Infinite values are refused. Nothing in the default
 * app calls this.
 */
object PrerecordedTrace {
    /**
     * Detached snapshot of [values] as channel [id] at [rate], first sample at
     * [firstOffsetNs]. The array is copied; later changes have no effect.
     */
    fun ecg(id: String, values: DoubleArray, rate: SampleRate, firstOffsetNs: Long = 0): TraceSnapshot {
        require(values.isNotEmpty()) { "no samples" }
        for (v in values) require(!v.isInfinite()) { "infinite sample value" }
        val copy = values.copyOf()
        val qualities = ByteArray(copy.size) {
            if (copy[it].isNaN()) SampleQuality.MISSING.ordinal.toByte() else SampleQuality.VALID.ordinal.toByte()
        }
        val channel = RegularChannel(id, SignalKind.ECG, "mV", RegularTimeline(rate, firstOffsetNs, copy.size.toLong()))
        return TraceSnapshot(channel, 0L, copy, qualities)
    }
}