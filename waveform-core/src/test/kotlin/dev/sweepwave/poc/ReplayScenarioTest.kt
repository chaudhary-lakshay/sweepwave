package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test

class ReplayScenarioTest {
    private val ms = 1_000_000L
    private fun channel(id: String, hz: Long, seconds: Long = 12, kind: SignalKind = SignalKind.ECG) =
        RegularChannel(id, kind, "mV", RegularTimeline(SampleRate(hz), 0, seconds * hz))

    @Test fun normalMatchesTheLabLiteral() {
        val plan = ReplayPlan(listOf(channel("ECG", 360, 120), channel("ecg", 360, 120)))
        assertEquals(
            listOf(Fault("ECG", 55, FaultKind.DROP), Fault("ECG", 56, FaultKind.DROP),
                Fault("ECG", 57, FaultKind.DROP), Fault("ECG", 58, FaultKind.DROP),
                Fault("ECG", 59, FaultKind.DROP), Fault("ECG", 60, FaultKind.DROP),
                Fault("ECG", 61, FaultKind.DROP)),
            ReplayScenario.NORMAL.faults(plan))
    }

    /**
     * Hand-worked ordinals of the first two GAPS events, windows [2.2, 2.8) s and [5.8, 6.4) s.
     * 360 Hz: a chunk is 37 samples (36 steps = 100 ms exactly), chunk n starts at sample 37n,
     * time = floor(37n * 1e9 / 360) ns. k = 0: 2.2 * 360 = 792 <= 37n < 1008 -> n = 22..27.
     * k = 1: 2088 <= 37n < 2304 -> n = 57..62 (crosses the 6 s seam).
     * 125 Hz: a chunk is 13 samples (96 ms), starts at 13n, each chunk spans 104 ms.
     * k = 0: 2200/104 = 21.15 .. 26.92 -> n = 22..26. k = 1: 55.77 .. 61.54 -> n = 56..61.
     * 50 Hz: a chunk is 6 samples (120 ms), starts at 6n. k = 0: 18.33 .. 23.33 -> n = 19..23.
     * k = 1: 48.33 .. 53.33 -> n = 49..53.
     */
    @Test fun gapsFirstTwoEvents() {
        // Faults are ordinal-ascending; the first 6+6 (360 Hz), 5+6 (125 Hz) and 5+5 (50 Hz)
        // faults cover events k = 0 and k = 1.
        val wantA = (22L..27L).toList() + (57L..62L).toList()
        assertEquals(wantA,
            ReplayScenario.GAPS.faults(ReplayPlan(listOf(channel("a", 360)))).map { it.chunkOrdinal }.take(wantA.size))
        val wantB = (22L..26L).toList() + (56L..61L).toList()
        assertEquals(wantB,
            ReplayScenario.GAPS.faults(ReplayPlan(listOf(channel("a", 125)))).map { it.chunkOrdinal }.take(wantB.size))
        val wantC = (19L..23L).toList() + (49L..53L).toList()
        assertEquals(wantC,
            ReplayScenario.GAPS.faults(ReplayPlan(listOf(channel("a", 50)))).map { it.chunkOrdinal }.take(wantC.size))
    }

    /** 360 Hz, 14 s. k = 2 window [9.4, 10.0): 3384 <= 37n < 3600 -> n = 92..97.
     * k = 3 window [13.0, 13.6): 4680 <= 37n < 4896 -> n = 127..132. */
    @Test fun mixedCyclesDropInvalidSaturatedWarmup() {
        val faults = ReplayScenario.MIXED.faults(ReplayPlan(listOf(channel("a", 360, 14))))
        fun kindRange(lower: Long, upper: Long) =
            (lower..upper).map { n -> faults.single { it.chunkOrdinal == n }.kind }
        assertEquals(List(6) { FaultKind.DROP }, kindRange(22L, 27L))
        assertEquals(List(6) { FaultKind.INVALID }, kindRange(57L, 62L))
        assertEquals(List(6) { FaultKind.SATURATED }, kindRange(92L, 97L))
        assertEquals(List(6) { FaultKind.WARMUP }, kindRange(127L, 132L))
    }

    @Test fun oracleAcceptsEveryScenarioAndTheLimitHolds() {
        val lab = ReplayPlan(listOf(
            RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(360), 0, 43201)),
            RegularChannel("pleth", SignalKind.PLETH, null, RegularTimeline(SampleRate(125), 0, 15001)),
            RegularChannel("resp", SignalKind.IMPEDANCE_RESP, null, RegularTimeline(SampleRate(50), 0, 30001))))
        val rates = listOf(50L, 100L, 150L, 200L, 250L, 300L, 400L, 500L, 600L, 700L, 800L, 1000L)
        val stress = ReplayPlan(rates.map {
            RegularChannel("stress$it", SignalKind.ECG, null, RegularTimeline(SampleRate(it), 0, 60 * it + 1))
        }, true)
        for (plan in listOf(lab, stress)) for (s in ReplayScenario.values()) {
            val faults = s.faults(plan)
            assertTrue("${s} exceeds the limit", faults.size <= EventOracle.MAX_FAULTS)
            assertNotNull(EventOracle(plan, faults))
        }
    }

    /** Accelerated logical-time replay; not Android wall-clock endurance. */
    @Test fun engineCountsMatchExpectedCounts() {
        val plan = ReplayPlan(listOf(
            channel("ECG", 360), channel("pleth", 125, kind = SignalKind.PLETH),
            channel("resp", 50, kind = SignalKind.IMPEDANCE_RESP)))
        for (s in ReplayScenario.values()) {
            val faults = s.faults(plan)
            val clock = ManualClock()
            val engine = SessionEngine(plan, clock, 17, faults, s.artifacts)
            engine.start()
            var steps = 0
            while (engine.status().state == EngineState.RUNNING) {
                check(++steps < 100_000)
                clock.advance(100 * ms)
                while (engine.tick(1024)) {}
            }
            assertEquals(EngineState.ENDED, engine.status().state)
            for (c in plan.channels) {
                val n = engine.status().channels.single { it.id == c.id }.counts
                val want = expectedCounts(c, faults)
                assertEquals("${s} ${c.id} valid", want.valid, n.valid)
                assertEquals("${s} ${c.id} invalid", want.invalid, n.invalid)
                assertEquals("${s} ${c.id} missing", want.missing, n.missing)
                assertEquals(0L, n.overflow)
                if (s == ReplayScenario.DELIVERY) assertTrue(n.late > 0) else assertEquals(0L, n.late)
            }
        }
    }
}