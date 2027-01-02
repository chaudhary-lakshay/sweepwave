package dev.sweepwave.poc.api

import dev.sweepwave.poc.time.*
import java.util.Collections

enum class SignalKind { ECG, PLETH, IMPEDANCE_RESP }
enum class SampleQuality { VALID, INVALID, SATURATED, WARMUP, MISSING }

data class RegularChannel(val id: String, val kind: SignalKind, val unit: String?, val timeline: RegularTimeline) {
    init { require(id.isNotBlank() && id.length <= 64); require(unit == null || unit.length <= 32) }
}

/** Fixed logical reservation, not measured JVM/graphics heap. */
object Reservation {
    const val FIXED_BYTES = 4096L * 64 + 256 * 9 + 32 * 512 + 65_536
    fun channelBytes(rate: SampleRate): Long {
        val c = Math.addExact(rate.ceilSamples(30 * NS_PER_SECOND), 2)
        val p = Math.addExact(rate.ceilSamples(600_000_000L), 2)
        val g = Math.addExact(Math.multiplyExact(4, c), 4)
        // Raw trace 9 * c, display trace 9 * c; 3 slots x 9 bytes per span entry
        // (capacity c + 1) for no-data span buffers and clip marks.
        return 9 * c + 17 * p + 9 * c + 9 * c + 3 * 9 * g + 27 * (c + 1) + 16_384
    }
}

class ReplayPlan(channels: List<RegularChannel>, val stressProfile: Boolean = false) {
    val channels: List<RegularChannel> = Collections.unmodifiableList(ArrayList(channels))
    val reservedBytes: Long
    val recordEndNs: Long
    val endCutoffNs: Long
    init {
        require(this.channels.size in 1..(if (stressProfile) 12 else 3))
        require(this.channels.map { it.id }.distinct().size == this.channels.size)
        reservedBytes = this.channels.fold(Reservation.FIXED_BYTES) { sum, c ->
            Math.addExact(sum, Reservation.channelBytes(c.timeline.rate))
        }
        require(reservedBytes <= (if (stressProfile) 64L else 32L) * 1024 * 1024)
        recordEndNs = this.channels.maxOf { it.timeline.lastTimeNs }
        endCutoffNs = Math.addExact(recordEndNs, 500_000_000L)
    }
}
