package dev.sweepwave.poc.source

import dev.sweepwave.poc.api.*

/** A DELAY beyond this leaves the chunk behind the 500 ms watermark. */
private const val LATE_DELAY_NS = 600_000_000L

/** Synthetic replay scenarios; synthetic signals only, no clinical meaning. */
enum class ReplayScenario(val label: String) {
    NORMAL("Normal"),
    GAPS("Gaps"),
    INVALID("Invalid"),
    SATURATED("Saturated"),
    MIXED("All states"),
    DELIVERY("Late data"),
    INTERFERENCE("Drift + 50 Hz");

    companion object {
        private const val EVENT_START_NS = 2_200_000_000L
        private const val EVENT_PERIOD_NS = 3_600_000_000L
        private const val EVENT_SPAN_NS = 600_000_000L
        private val MIXED_KINDS = listOf(
            FaultKind.DROP, FaultKind.INVALID, FaultKind.SATURATED, FaultKind.WARMUP
        )
    }

    /** Drift and mains artifacts; null selects the plain generator. */
    val artifacts: SyntheticArtifacts?
        get() = if (this == INTERFERENCE) SyntheticArtifacts(0.5, 0.15, 50.0, 0.06) else null

    /** Faults only for chunk ordinals that exist; at most EventOracle.MAX_FAULTS entries. */
    fun faults(plan: ReplayPlan): List<Fault> {
        if (this == INTERFERENCE) return emptyList()
        val out = ArrayList<Fault>()
        // Event times count from the plan's time zero: the earliest channel start.
        val zero = plan.channels.minOf { it.timeline.firstOffsetNs }
        for (channel in plan.channels) {
            var first = 0L
            var ordinal = 0L
            while (first < channel.timeline.sampleCount) {
                val size = channel.timeline.chunkSize(first)
                val fault = faultFor(channel.id, ordinal, size, channel.timeline.timeAt(first), zero)
                if (fault != null) out.add(fault)
                first += size
                ordinal++
            }
        }
        check(out.size <= EventOracle.MAX_FAULTS)
        return out
    }

    private fun faultFor(id: String, ordinal: Long, size: Int, time: Long, zero: Long): Fault? {
        // NORMAL names only today's Lab channel "ECG".
        if (this == NORMAL) return if (id == "ECG" && ordinal in 55..61L)
            Fault(id, ordinal, FaultKind.DROP) else null
        val k = eventIndex(time, zero) ?: return null
        return when (this) {
            GAPS -> Fault(id, ordinal, FaultKind.DROP)
            INVALID -> Fault(id, ordinal, FaultKind.INVALID, sampleCount = size)
            SATURATED -> Fault(id, ordinal, FaultKind.SATURATED, sampleCount = size)
            MIXED -> {
                val kind = MIXED_KINDS[(k % 4).toInt()]
                if (kind == FaultKind.DROP) Fault(id, ordinal, kind) else Fault(id, ordinal, kind, sampleCount = size)
            }
            DELIVERY -> if (k % 2 == 0L) Fault(id, ordinal, FaultKind.DELAY, 300_000_000L)
            else Fault(id, ordinal, FaultKind.DELAY, 900_000_000L)
            else -> null
        }
    }

    /** Event index k of a chunk first time, or null outside every [start, start + 0.6 s) window. */
    private fun eventIndex(time: Long, zero: Long): Long? {
        val rel = time - zero - EVENT_START_NS
        if (rel < 0 || rel % EVENT_PERIOD_NS >= EVENT_SPAN_NS) return null
        return rel / EVENT_PERIOD_NS
    }
}

data class ExpectedCounts(val valid: Long, val invalid: Long, val missing: Long)

/** Committed counts from the fault list alone; DROP and late DELAY lose their whole chunk. */
fun expectedCounts(channel: RegularChannel, faults: List<Fault>): ExpectedCounts {
    var valid = 0L
    var invalid = 0L
    var missing = 0L
    val byOrdinal = faults.filter { it.channelId == channel.id }.groupBy { it.chunkOrdinal }
    var first = 0L
    var ordinal = 0L
    while (first < channel.timeline.sampleCount) {
        val size = channel.timeline.chunkSize(first).toLong()
        var lost = 0L
        var marked = 0L
        for (fault in byOrdinal[ordinal].orEmpty()) when (fault.kind) {
            FaultKind.DROP -> lost = size
            FaultKind.DELAY -> if (fault.delayNs > LATE_DELAY_NS) lost = size
            FaultKind.INVALID, FaultKind.SATURATED, FaultKind.WARMUP -> marked += fault.sampleCount
            FaultKind.DUPLICATE, FaultKind.CONFLICT -> Unit
        }
        valid += size - lost - marked
        invalid += marked
        missing += lost
        first += size
        ordinal++
    }
    return ExpectedCounts(valid, invalid, missing)
}