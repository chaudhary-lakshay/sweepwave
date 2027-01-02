package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.time.*
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    @Test fun rational360MatchesExactOracle() {
        val rate = SampleRate(360)
        val n = BigInteger.valueOf(NS_PER_SECOND)
        for (i in listOf(0L, 1L, 2L, 359L, 360L, 1234567L, 31_104_000L)) {
            val exact = BigInteger.valueOf(i).multiply(n).divide(BigInteger.valueOf(360)).longValueExact()
            assertEquals(exact, rate.offsetAt(i))
        }
        assertEquals(NS_PER_SECOND, rate.offsetAt(360))
    }
    @Test fun fractionalRateAndReduction() {
        val rate = SampleRate(60_000, 1001)
        for (i in listOf(0L, 1L, 1001L, 5_000_000L)) {
            val exact = BigInteger.valueOf(i).multiply(BigInteger.valueOf(NS_PER_SECOND))
                .multiply(BigInteger.valueOf(1001)).divide(BigInteger.valueOf(60_000)).longValueExact()
            assertEquals(exact, rate.offsetAt(i))
        }
        assertEquals(360L, SampleRate(720, 2).numerator)
        assertEquals(1L, SampleRate(720, 2).denominator)
    }
    @Test fun capacityCeilMatchesOracle() {
        for (r in listOf(SampleRate(1), SampleRate(360), SampleRate(60_000, 1001), SampleRate(1000))) {
            for (d in listOf(0L, 1L, 600_000_000L, 30 * NS_PER_SECOND, MAX_EPOCH_NS)) {
                val top = BigInteger.valueOf(d).multiply(BigInteger.valueOf(r.numerator))
                val bottom = BigInteger.valueOf(NS_PER_SECOND).multiply(BigInteger.valueOf(r.denominator))
                val expected = top.add(bottom).subtract(BigInteger.ONE).divide(bottom).longValueExact()
                assertEquals(expected, r.ceilSamples(d))
            }
        }
    }
    @Test fun offsetsAndInclusiveFinalSlot() {
        val a = RegularTimeline(SampleRate(2), 0, 5)
        val b = RegularTimeline(SampleRate(1), NS_PER_SECOND, 4)
        assertEquals(0L, b.expectedThrough(NS_PER_SECOND - 1))
        assertEquals(1L, b.expectedThrough(NS_PER_SECOND))
        assertEquals(4L, b.expectedThrough(b.lastTimeNs))
        assertEquals(5 * NS_PER_SECOND, b.coverageEndNs)
        val p = ReplayPlan(listOf(RegularChannel("a", SignalKind.ECG, "mV", a),
            RegularChannel("b", SignalKind.PLETH, null, b)))
        assertEquals(4 * NS_PER_SECOND, p.recordEndNs)
        assertEquals(4_500_000_000L, p.endCutoffNs)
    }
    @Test fun exactChunkPartition() {
        val t = RegularTimeline(SampleRate(360), 0, 1000)
        var i = 0L
        while (i < t.sampleCount) {
            val n = t.chunkSize(i)
            assertTrue(n in 1..256)
            assertTrue(t.timeAt(i+n-1)-t.timeAt(i) <= 100_000_000)
            if (i+n < t.sampleCount && n < 256)
                assertTrue(t.timeAt(i+n)-t.timeAt(i) > 100_000_000)
            i += n
        }
        assertEquals(1000L, i)
    }
    @Test fun gridPeekDoesNotAdvanceAndEndIsUnique() {
        val g = CutoffGrid(250, 100)
        assertEquals(0L, g.ready(0)!!)
        assertEquals(0L, g.peek()!!)
        g.seal(0)
        assertNull(g.ready(99))
        assertEquals(100L, g.peek()!!)
        g.seal(100); g.seal(200); g.seal(250)
        assertNull(g.peek())
        assertEquals(250L, g.sealedNs)
        val aligned = CutoffGrid(200, 100)
        aligned.seal(0); aligned.seal(100); aligned.seal(200)
        assertNull(aligned.peek())
    }
    @Test fun gridBoundaryExample() {
        val g = CutoffGrid(2_000, 100)
        val seals = mutableListOf<Long>()
        while (g.peek() != null) { val x = g.peek()!!; seals += x; g.seal(x) }
        val seal = seals.first { it - 500 >= 1020 }
        assertEquals(1600L, seal)
        assertTrue(1575 <= seal)
        assertTrue(1600 <= seal)
        assertFalse(1601 <= seal)
    }
    @Test fun pauseFreezesAndResumeReanchors() {
        val c = ManualClock()
        val p = ReplayClock(c)
        p.resume(); c.advance(123); p.pause(); c.advance(1000)
        assertEquals(123L, p.elapsedNs())
        p.resume(); c.advance(9); assertEquals(132L, p.elapsedNs())
        p.reset(); assertEquals(0L, p.elapsedNs())
    }
    @Test fun memoryBudgetMatchesReview() {
        val r = SampleRate(1000)
        // channelBytes: raw 9*30002 = 270018, pending 17*602 = 10234, display 9*30002 = 270018,
        // geometry 27*120012 = 3240324, spans 27*30003 = 810081, fixed 16384;
        // total 270018 + 10234 + 270018 + 270018 + 3240324 + 810081 + 16384 = 4887077
        assertEquals(4_887_077L, Reservation.channelBytes(r))
        fun plan(n: Int, stress: Boolean) = ReplayPlan((1..n).map {
            RegularChannel("ch$it", SignalKind.ECG, "mV", RegularTimeline(r, 0, 1000))
        }, stress)
        // 346368 + 3 * 4887077 = 15007599; 346368 + 12 * 4887077 = 58991292 < 64 MiB = 67108864
        assertEquals(15_007_599L, plan(3,false).reservedBytes)
        assertEquals(58_991_292L, plan(12,true).reservedBytes)
    }
    @Test fun planOwnsChannelList() {
        val input = mutableListOf(RegularChannel("x", SignalKind.ECG, null, RegularTimeline(SampleRate(1), 0, 1)))
        val plan = ReplayPlan(input)
        input.clear()
        assertEquals(1, plan.channels.size)
    }
    @Test fun rejectsInvalidBounds() {
        fun rejects(block: () -> Unit) { try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) {} }
        rejects { SampleRate(0) }
        rejects { SampleRate(1001) }
        rejects { SampleRate(1,2) }
        rejects { RegularTimeline(SampleRate(1), MAX_EPOCH_NS, 2) }
        rejects { RegularTimeline(SampleRate(1), 0, 0) }
        rejects { CutoffGrid(100, 0) }
        rejects { CutoffGrid(100, 20).seal(20) }
        rejects { ReplayPlan(emptyList()) }
    }

    @Test fun exactTimelineCursorAcrossRatesAndCoverageBoundary(){
        val rates=listOf(1L to 1L,1000L to 1L,360L to 1L,1000L to 3L,999983L to 1000L,1000000L to 999999L)
        for((num,den) in rates){
            val rate=dev.sweepwave.poc.time.SampleRate(num,den)
            val n=rate.ceilSamples(80_000_000_000_000L)
            val t=dev.sweepwave.poc.time.RegularTimeline(rate,12_345L,n)
            for(first in listOf(0L,1L,n/2,n-1024,n-1,n)){
                val c=t.cursor(first)
                for(i in first..minOf(n,first+1024)){
                    assertEquals(i,c.index)
                    assertEquals(t.timeAt(i),c.timeNs)
                    if(i<minOf(n,first+1024))c.advance()
                }
            }
        }
    }
    @Test fun cursorRejectsAdvanceBeyondCoverageWithoutMutation(){
        val t=RegularTimeline(SampleRate(1000,3),42,13)
        val c=t.cursor(t.sampleCount)
        val last=c.timeNs
        try{c.advance();fail("advance past N must fail")}catch(_:IllegalStateException){}
        assertEquals(t.sampleCount,c.index)
        assertEquals(last,c.timeNs)
        assertEquals(t.coverageEndNs,c.timeNs)
    }
}
