package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test

class SourceTest {
    private fun channel(id: String = "ecg", kind: SignalKind = SignalKind.ECG,
                        rate: Long = 100, n: Long = 200, offset: Long = 0) =
        RegularChannel(id, kind, null, RegularTimeline(SampleRate(rate), offset, n))
    private fun all(source: EventOracle): List<SourceEvent> {
        val events = mutableListOf<SourceEvent>()
        while (true) events.add(source.takeDue(source.plan.endCutoffNs) ?: break)
        return events
    }

    @Test fun threeSyntheticKindsAreFiniteAndNonconstant() {
        val gen = SyntheticSignal(17)
        for (kind in SignalKind.values()) {
            val c = channel(kind.name, kind, 360, 1800)
            val samples = (0 until c.timeline.sampleCount).map { gen.sample(c, it) }
            assertTrue(samples.all { it.value.isFinite() && it.quality == SampleQuality.VALID })
            assertTrue(samples.maxOf { it.value } - samples.minOf { it.value } > 0.2)
        }
    }
    @Test fun generatorIsIndexedAndSeeded() {
        val c = channel()
        val g = SyntheticSignal(42)
        val a = g.sample(c, 10)
        g.sample(c, 99)
        assertEquals(a, g.sample(c, 10))
        assertEquals(a, SyntheticSignal(42).sample(c, 10))
        assertNotEquals(a.value, SyntheticSignal(43).sample(c, 10).value)
        assertEquals(c.timeline.timeAt(10), a.timeNs)
    }
    @Test fun normalEventsCoverEachExpectedSequenceOnce() {
        val c = channel(rate = 360, n = 1000)
        val events = all(EventOracle(ReplayPlan(listOf(c))))
        assertEquals((0L until 1000L).toList(), events.flatMap { (it.firstSequence..it.lastSequence).toList() })
        events.forEach {
            assertEquals(c.timeline.chunkSize(it.firstSequence), it.count)
            assertEquals(c.timeline.timeAt(it.lastSequence), it.deliveryNs)
        }
    }
    @Test fun peekAndCutoffAreNonConsumingUntilDue() {
        val s = EventOracle(ReplayPlan(listOf(channel())))
        val e = s.peek()!!
        assertSame(e, s.peek())
        assertNull(s.takeDue(e.deliveryNs-1))
        assertSame(e, s.takeDue(e.deliveryNs))
        assertNotSame(e, s.peek())
    }
    @Test fun simultaneousDeliveryUsesStableChannelOrdering() {
        val p = ReplayPlan(listOf(channel("z"), channel("a")))
        val s = EventOracle(p)
        val first = s.takeDue(Long.MAX_VALUE)!!
        val second = s.takeDue(Long.MAX_VALUE)!!
        assertEquals(first.deliveryNs, second.deliveryNs)
        assertEquals("a", first.channel.id)
        assertEquals("z", second.channel.id)
    }
    @Test fun dropAndDelayReplaceOriginal() {
        val c = channel()
        val p = ReplayPlan(listOf(c))
        val events = all(EventOracle(p, listOf(Fault("ecg",0,FaultKind.DROP), Fault("ecg",1,FaultKind.DELAY,500_000_000))))
        assertFalse(events.any { it.eventOrdinal == 0L })
        val delayed = events.single { it.eventOrdinal == 1L }
        assertEquals(c.timeline.timeAt(delayed.lastSequence)+500_000_000, delayed.deliveryNs)
        assertTrue(events.indexOf(delayed) > events.indexOfFirst { it.eventOrdinal == 2L })
    }
    @Test fun duplicateAndConflictPreserveSequenceIdentity() {
        val c = channel()
        val p = ReplayPlan(listOf(c))
        val events = all(EventOracle(p,listOf(Fault("ecg",0,FaultKind.DUPLICATE),Fault("ecg",0,FaultKind.CONFLICT,sampleOffset=1))))
        val group = events.filter { it.firstSequence == 0L }
        assertEquals(3,group.size)
        val gen = SyntheticSignal(3)
        assertEquals(group[0].sampleAt(1,gen),group[1].sampleAt(1,gen))
        val changed = group[2].sampleAt(1,gen)
        assertEquals(group[0].sampleAt(1,gen).sequence,changed.sequence)
        assertEquals(group[0].sampleAt(1,gen).timeNs,changed.timeNs)
        assertNotEquals(group[0].sampleAt(1,gen).value,changed.value)
        assertEquals(group[0].sampleAt(0,gen),group[2].sampleAt(0,gen))
    }
    @Test fun flaggedQualityOnlyChangesSelectedSample() {
        val p = ReplayPlan(listOf(channel()))
        val events = all(EventOracle(p,listOf(Fault("ecg",0,FaultKind.INVALID,sampleOffset=1),
            Fault("ecg",1,FaultKind.SATURATED),Fault("ecg",2,FaultKind.WARMUP))))
        val gen = SyntheticSignal(4)
        assertEquals(SampleQuality.VALID,events[0].sampleAt(0,gen).quality)
        assertEquals(SampleQuality.INVALID,events[0].sampleAt(1,gen).quality)
        assertEquals(SampleQuality.SATURATED,events[1].sampleAt(0,gen).quality)
        assertEquals(SampleQuality.WARMUP,events[2].sampleAt(0,gen).quality)
    }
    @Test fun deliveryOutsideReplayWindowIsExcludedAndCounted() {
        val p = ReplayPlan(listOf(channel(n=1)))
        val s = EventOracle(p,listOf(Fault("ecg",0,FaultKind.DELAY,NS_PER_SECOND)))
        assertNull(s.peek())
        assertEquals(1L,s.excludedEventCount)
        assertEquals(1L,s.excludedSampleCount)
    }
    @Test fun exactEndDeliveryIsIncluded() {
        val p = ReplayPlan(listOf(channel(n=1)))
        val s = EventOracle(p,listOf(Fault("ecg",0,FaultKind.DELAY,500_000_000)))
        assertNull(s.takeDue(p.endCutoffNs-1))
        assertNotNull(s.takeDue(p.endCutoffNs))
        assertNull(s.peek())
    }
    @Test fun irregularTickPartitionsYieldSameEventOrder() {
        val p = ReplayPlan(listOf(channel(),channel("ppg",SignalKind.PLETH,64,120,12_000_000)))
        val f = listOf(Fault("ecg",1,FaultKind.DELAY,300_000_000),Fault("ppg",2,FaultKind.DUPLICATE))
        val direct = all(EventOracle(p,f))
        val s = EventOracle(p,f)
        val observed = mutableListOf<SourceEvent>()
        val grid = CutoffGrid(p.endCutoffNs)
        while (grid.peek()!=null) {
            val g=grid.peek()!!
            while (true) observed.add(s.takeDue(g) ?: break)
            grid.seal(g)
        }
        assertEquals(direct,observed)
    }
    @Test fun invalidScriptsAreRejected() {
        val p = ReplayPlan(listOf(channel(n=1)))
        fun rejects(block: () -> Unit) { try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) {} }
        rejects { EventOracle(p,listOf(Fault("unknown",0,FaultKind.DROP))) }
        rejects { EventOracle(p,listOf(Fault("ecg",1,FaultKind.DROP))) }
        rejects { EventOracle(p,listOf(Fault("ecg",0,FaultKind.INVALID,sampleOffset=1))) }
        rejects { EventOracle(p,listOf(Fault("ecg",0,FaultKind.DROP),Fault("ecg",0,FaultKind.DELAY))) }
        rejects { EventOracle(p,List(4097){Fault("ecg",0,FaultKind.DUPLICATE)}) }
    }
    @Test fun longRecordDoesNotNeedMaterializedSamples() {
        val p=ReplayPlan(listOf(channel(rate=1000,n=86_400_001)))
        val s=EventOracle(p)
        assertEquals(101,s.peek()!!.count)
        assertEquals(0L,s.peek()!!.firstSequence)
        assertNotNull(s.takeDue(100_000_000))
        assertEquals(101L,s.peek()!!.firstSequence)
    }
}
