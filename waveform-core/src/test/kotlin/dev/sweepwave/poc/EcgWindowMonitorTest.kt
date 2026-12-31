package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.*
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for the experimental ECG window monitor. Experimental engineering
 * only; nothing here is a clinical value or claim.
 */
class EcgWindowMonitorTest {

    private val generator = SyntheticSignal(17)

    // ---------- helpers ----------

    private fun channel(
        id: String = "ecg",
        kind: SignalKind = SignalKind.ECG,
        unit: String? = "mV",
        hz: Long = 360,
        count: Long,
        offsetNs: Long = 0,
        rate: SampleRate = SampleRate(hz),
    ) = RegularChannel(id, kind, unit, RegularTimeline(rate, offsetNs, count))

    /** A clean full-record snapshot of [ch], all samples VALID. */
    private fun fullSnapshot(ch: RegularChannel): TraceSnapshot {
        val n = ch.timeline.sampleCount.toInt()
        val values = DoubleArray(n) { generator.sample(ch, it.toLong()).value }
        val quals = ByteArray(n) { SampleQuality.VALID.ordinal.toByte() }
        return TraceSnapshot(ch, 0, values, quals)
    }

    private fun seamStatus(
        state: EngineState = EngineState.RUNNING,
        epoch: Long = 1L,
        watermarkNs: Long = -1L,
        committed: Long = 0L,
        channelId: String = "ecg",
    ) = EngineStatus(
        state, epoch, watermarkNs, watermarkNs, null, 0L, null,
        listOf(ChannelStatus(channelId,
            ChannelCounts(committed, 0, committed, 0, 0, 0, 0, 0, 0, 0, 0),
            Availability.AVAILABLE)),
        0L, 0L, null)

    /** Engine pair started on one channel list. */
    private fun started(channels: List<RegularChannel>, faults: List<Fault> = emptyList()): Pair<ManualClock, SessionEngine> {
        val clock = ManualClock()
        val engine = SessionEngine(ReplayPlan(channels), clock, 17, faults).also { it.start() }
        return clock to engine
    }

    /** Advances by [ns] in small steps so the engine never self-pauses on lag. */
    private fun advanceWhileRunning(clock: ManualClock, engine: SessionEngine, ns: Long, stepNs: Long = 100_000_000L) {
        var left = ns
        while (left > 0 && engine.status().state == EngineState.RUNNING) {
            val step = minOf(left, stepNs)
            left -= step
            clock.advance(step)
            ticks(engine)
        }
    }

    private fun ticks(engine: SessionEngine, max: Int = 100_000) {
        var calls = 0
        while (engine.tick(256)) check(++calls < max) { "Did not drain" }
    }

    /**
     * Runs the engine to ENDED in small clock steps, polling after each step.
     * With [answer] every Ready is answered right after the poll that returned
     * it with an empty submission, which must be Accepted.
     */
    private fun runToEnd(
        clock: ManualClock,
        engine: SessionEngine,
        monitor: EcgWindowMonitor,
        stepNs: Long = 100_000_000L,
        answer: Boolean = false,
    ): List<EcgMonitorEvent> {
        val events = mutableListOf<EcgMonitorEvent>()
        fun pollAndMaybeAnswer() {
            val fresh = monitor.poll()
            events += fresh
            if (answer)
                for (ev in fresh) if (ev is Ready)
                    assertTrue("Empty submit must be Accepted", monitor.submit(ev.ticket, emptyList()) is Accepted)
        }
        var calls = 0
        while (engine.status().state == EngineState.RUNNING) {
            check(++calls < 1_000_000) { "Did not drain" }
            clock.advance(stepNs)
            ticks(engine)
            pollAndMaybeAnswer()
        }
        assertEquals(EngineState.ENDED, engine.status().state)
        pollAndMaybeAnswer()
        return events
    }

    /**
     * Seam monitor over a full clean record with every due window Ready in one
     * poll. Use a record short enough that no window is older than
     * MAX_RESULT_AGE_NS at the final watermark; 22 s gives windows 0..2.
     */
    private fun seamMonitorWithAllReady(ch: RegularChannel): Pair<EcgWindowMonitor, List<Ready>> {
        val lastTime = ch.timeline.timeAt(ch.timeline.sampleCount - 1)
        val monitor = EcgWindowMonitor(
            ch, { seamStatus(watermarkNs = lastTime, committed = ch.timeline.sampleCount) },
            { fullSnapshot(ch) })
        val events = monitor.poll()
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it is Ready })
        return monitor to events.map { it as Ready }
    }

    /**
     * Drives one engine run with a monitor and compares every delivered window
     * bit-for-bit with EcgWindowPreparer on a full-record snapshot at the same
     * start, and the engine counts with a monitor-free second run.
     */
    private fun assertMonitorMatchesFullRecord(ch: RegularChannel, stepNs: Long = 100_000_000L) {
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        val events = runToEnd(clock, engine, monitor, stepNs, answer = true)
        val (clock2, engine2) = started(listOf(ch))
        var calls = 0
        while (engine2.status().state == EngineState.RUNNING) {
            check(++calls < 1_000_000)
            clock2.advance(stepNs)
            ticks(engine2)
        }
        assertEquals(EngineState.ENDED, engine2.status().state)
        assertEquals(engine.status().channels, engine2.status().channels)
        // The monitor leaves the raw samples alone: both histories are identical.
        val snap1 = engine.snapshot(ch.id)
        val snap2 = engine2.snapshot(ch.id)
        assertEquals(snap1.firstSequence, snap2.firstSequence)
        assertEquals(snap1.size, snap2.size)
        for (i in 0 until snap1.size) {
            val a = snap1.sampleAt(i)
            val b = snap2.sampleAt(i)
            assertEquals("sample i=$i", a.value.toBits(), b.value.toBits())
            assertEquals(a.quality, b.quality)
        }
        val full = fullSnapshot(ch)
        var expectedWindows = 0L
        var start = ch.timeline.firstOffsetNs
        while (start + WINDOW_NS <= ch.timeline.coverageEndNs) {
            expectedWindows++
            start += WINDOW_STRIDE_NS
        }
        assertEquals("window count for ${ch.id}", expectedWindows, events.size.toLong())
        var expectedIndex = 0L
        for (ev in events) {
            assertTrue("Expected Ready but got $ev", ev is Ready)
            val r = ev as Ready
            assertEquals(expectedIndex, r.index)
            assertEquals(ch.timeline.firstOffsetNs + expectedIndex * WINDOW_STRIDE_NS, r.startNs)
            assertEquals(r.startNs + OWNED_FROM_NS, r.owned.fromNs)
            assertEquals(r.startNs + OWNED_TO_NS, r.owned.toNs)
            val expected = EcgWindowPreparer.prepare(full, r.startNs)
            assertTrue("Window at ${r.startNs} should be accepted but got ${(expected as? RejectedEcgWindow)?.reason}",
                expected is EcgWindow)
            val w = expected as EcgWindow
            assertEquals(OUTPUT_SAMPLES, r.window.size)
            for (i in 0 until OUTPUT_SAMPLES)
                assertEquals("start=${r.startNs} i=$i", w.valueAt(i).toBits(), r.window.valueAt(i).toBits())
            expectedIndex++
        }
        // Owned spans contiguous: each to == next from.
        for (i in 0 until events.size - 1)
            assertEquals((events[i] as Ready).owned.toNs, (events[i + 1] as Ready).owned.fromNs)
        if (ch.timeline.firstOffsetNs == 0L && events.isNotEmpty())
            assertEquals(2 * NS_PER_SECOND, (events[0] as Ready).owned.fromNs)
    }

    // ---------- 1. Exactly 10 s and 3599 samples ----------

    @Test fun exactlyTenSecondsDeliversOneReadyAndNothingAfterEnded() {
        val ch = channel(count = 3600)
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        val events = runToEnd(clock, engine, monitor, 20_000_000L)
        assertEquals(1, events.size)
        val r = events[0] as Ready
        assertEquals(1L, r.epoch)
        assertEquals(0L, r.index)
        assertEquals(0L, r.startNs)
        assertEquals(2_000_000_000L, r.owned.fromNs)
        assertEquals(8_000_000_000L, r.owned.toNs)
        assertEquals(10_000_000_000L, r.ticket.endNs)
        assertTrue(EcgWindowPreparer.prepare(fullSnapshot(ch), 0L) is EcgWindow)
        assertEquals(EngineState.ENDED, engine.status().state)
        assertTrue("No more events after ENDED", monitor.poll().isEmpty())
        assertTrue(monitor.poll().isEmpty())
    }

    @Test fun oneSampleShortDeliversNothing() {
        val ch = channel(count = 3599)
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        val events = runToEnd(clock, engine, monitor, 20_000_000L)
        assertTrue(events.isEmpty())
        assertTrue(monitor.poll().isEmpty())
    }

    // ---------- 2. Due is the committed count, snapshot is lazy ----------

    @Test fun notDueOneSampleEarlyAndNoSnapshotUntilDue() {
        val ch = channel(count = 3600)
        val needed = ch.timeline.expectedThrough(WINDOW_NS - 1)
        assertEquals(3600L, needed)
        val lastTime = ch.timeline.timeAt(3599)
        var snapshots = 0
        fun monitorWith(committed: Long) = EcgWindowMonitor(
            ch, { seamStatus(watermarkNs = lastTime, committed = committed) },
            { snapshots++; fullSnapshot(ch) })
        val early = monitorWith(needed - 1)
        assertTrue(early.poll().isEmpty())
        assertTrue(early.poll().isEmpty())
        assertEquals(0, snapshots)
        val ready = monitorWith(needed)
        val events = ready.poll()
        assertEquals(1, events.size)
        assertTrue(events[0] is Ready)
        assertEquals(1, snapshots)
        assertTrue(ready.poll().isEmpty())
    }

    // ---------- 3. Ownership edges ----------

    @Test fun ownedSpanEdgesSplitTheWindowExactly() {
        val ch = channel(count = 360 * 22) // 22 s at 360 Hz, window 1 starts at 6 s
        val (monitor, ready) = seamMonitorWithAllReady(ch)
        assertEquals(3, ready.size) // windows 0, 1, 2
        val t1 = ready[1].ticket
        val start = t1.startNs
        assertEquals(6_000_000_000L, start)
        // Edge cases: start, 2s-1, 2s, 8s-1, 8s, 10s-1 -> only 2s and 8s-1 owned.
        val accepted = monitor.submit(t1, listOf(start,
            start + 2 * NS_PER_SECOND - 1, start + 2 * NS_PER_SECOND,
            start + 8 * NS_PER_SECOND - 1, start + 8 * NS_PER_SECOND,
            start + 10 * NS_PER_SECOND - 1))
        assertTrue(accepted is Accepted)
        accepted as Accepted
        assertEquals(listOf(start + 2 * NS_PER_SECOND, start + 8 * NS_PER_SECOND - 1),
            accepted.detectionTimesNs)
        assertEquals(4, accepted.outsideOwned)
        // DUPLICATE afterwards proves the first submit completed the ticket.
        assertEquals(Refused(EcgRefusal.DUPLICATE), monitor.submit(t1, emptyList()))
    }

    @Test fun timesOutsideTheWindowAreInvalidAndABadTimeAcceptsNothing() {
        val ch = channel(count = 360 * 22)
        val (monitor, ready) = seamMonitorWithAllReady(ch)
        val t1 = ready[1].ticket
        val start = t1.startNs
        assertEquals(Refused(EcgRefusal.INVALID_DETECTION),
            monitor.submit(t1, listOf(start + 10 * NS_PER_SECOND)))
        assertEquals(Refused(EcgRefusal.INVALID_DETECTION),
            monitor.submit(t1, listOf(start - 1)))
        // A mix of one bad and one good time accepts nothing.
        assertEquals(Refused(EcgRefusal.INVALID_DETECTION),
            monitor.submit(t1, listOf(start + 3 * NS_PER_SECOND, start + 10 * NS_PER_SECOND)))
        // The ticket stays OPEN, so a corrected submit is still possible.
        val ok = monitor.submit(t1, listOf(start + OWNED_FROM_NS))
        assertTrue(ok is Accepted)
        ok as Accepted
        assertEquals(listOf(start + OWNED_FROM_NS), ok.detectionTimesNs)
        assertEquals(0, ok.outsideOwned)
    }

    @Test fun unsortedInputComesOutSortedAndTheCallersListIsNotKept() {
        val ch = channel(count = 360 * 22)
        val (monitor, ready) = seamMonitorWithAllReady(ch)
        val t1 = ready[1].ticket
        val start = t1.startNs
        val input = mutableListOf(start + 5 * NS_PER_SECOND,
            start + 3 * NS_PER_SECOND, start + 7 * NS_PER_SECOND)
        val accepted = monitor.submit(t1, input) as Accepted
        assertEquals(listOf(start + 3 * NS_PER_SECOND, start + 5 * NS_PER_SECOND,
            start + 7 * NS_PER_SECOND), accepted.detectionTimesNs)
        // Mutating the caller's list cannot change the accepted result.
        input[0] = -1L
        assertEquals(listOf(start + 3 * NS_PER_SECOND, start + 5 * NS_PER_SECOND,
            start + 7 * NS_PER_SECOND), accepted.detectionTimesNs)
        // An empty list is valid: observed, nothing detected.
        val empty = monitor.submit(ready[2].ticket, emptyList()) as Accepted
        assertTrue(empty.detectionTimesNs.isEmpty())
        assertEquals(0, empty.outsideOwned)
    }

    // ---------- 4. Neighbours ----------

    @Test fun aBoundaryDetectionIsAcceptedOnceByTheOwningNeighbour() {
        val ch = channel(count = 360 * 22)
        val (monitor, ready) = seamMonitorWithAllReady(ch)
        val t0 = ready[0].ticket
        val t1 = ready[1].ticket
        val boundary = 8 * NS_PER_SECOND
        // 8 s lies inside window 0 but neighbour window 1 owns [8 s, 14 s).
        val r0 = monitor.submit(t0, listOf(boundary)) as Accepted
        assertTrue(r0.detectionTimesNs.isEmpty())
        assertEquals(1, r0.outsideOwned)
        val r1 = monitor.submit(t1, listOf(boundary)) as Accepted
        assertEquals(listOf(boundary), r1.detectionTimesNs)
        assertEquals(0, r1.outsideOwned)
    }

    // ---------- 5. 600 s replay at 360 Hz ----------

    @Test fun sixHundredSecondReplayMatchesTheFullRecordBitForBit() {
        val ch = channel(count = 216000) // 600 s at 360 Hz
        assertMonitorMatchesFullRecord(ch)
    }

    // ---------- 6. More rates and an offset grid ----------

    @Test fun fortySecondsAtAllSupportedRatesAndAnOffsetGrid() {
        assertMonitorMatchesFullRecord(channel(hz = 250, count = 250 * 40))
        assertMonitorMatchesFullRecord(channel(hz = 500, count = 500 * 40))
        assertMonitorMatchesFullRecord(channel(hz = 1000, count = 1000 * 40))
        val oddRate = SampleRate(360000, 1001)
        assertMonitorMatchesFullRecord(
            channel(count = oddRate.ceilSamples(40 * NS_PER_SECOND), rate = oddRate))
        assertMonitorMatchesFullRecord(channel(hz = 360, count = 360 * 40, offsetNs = 1_234_567))
    }

    // ---------- 7. A gap in the 4 s overlap ----------

    @Test fun aDroppedChunkRejectsBothNeighbourWindowsOnly() {
        val ch = channel(count = 360 * 40)
        // At 360 Hz a chunk is 37 samples; compute the ordinal, do not assume 100 ms.
        val sampleAt8s = ch.timeline.expectedThrough(8 * NS_PER_SECOND)
        var first = 0L
        var ordinal = 0L
        while (true) {
            val size = ch.timeline.chunkSize(first)
            if (sampleAt8s < first + size) break
            first += size
            ordinal++
        }
        val (clock, engine) = started(listOf(ch), listOf(Fault(ch.id, ordinal, FaultKind.DROP)))
        val monitor = EcgWindowMonitor(engine, ch.id)
        val events = runToEnd(clock, engine, monitor, answer = true)
        assertEquals(6, events.size) // windows 0..5 for a 40 s record
        val r0 = events[0] as Rejected
        assertEquals(0L, r0.index)
        assertEquals(EcgRejection.MISSING_SAMPLE, r0.reason)
        val r1 = events[1] as Rejected
        assertEquals(1L, r1.index)
        assertEquals(EcgRejection.MISSING_SAMPLE, r1.reason)
        // So [2 s, 14 s) is unobserved.
        assertEquals(2_000_000_000L, r0.owned.fromNs)
        assertEquals(14_000_000_000L, r1.owned.toNs)
        for (i in 2..5) {
            val readyEvent = events[i] as Ready
            assertEquals(i.toLong(), readyEvent.index)
        }
    }

    // ---------- 8. Eviction after 60 s without polling ----------

    @Test fun onePollAfterSixtySecondsGivesEvictedExpiredAndReadyInOrder() {
        val ch = channel(count = 360 * 60)
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        var calls = 0
        while (engine.status().state == EngineState.RUNNING) {
            check(++calls < 1_000_000)
            clock.advance(100_000_000L)
            ticks(engine)
        }
        assertEquals(EngineState.ENDED, engine.status().state)
        val events = monitor.poll()
        // History is 30 s behind the watermark at 60 s: windows 0..4 are
        // evicted from history, 5..6 are too old to hand out, 7..8 are fresh.
        assertEquals(9, events.size)
        events.forEachIndexed { i, ev -> assertEquals(i.toLong(), ev.index) }
        for (i in 0..4) {
            val r = events[i] as Rejected
            assertEquals(EcgRejection.HISTORY_EVICTED, r.reason)
        }
        for (i in 5..6) assertTrue("index $i should be Expired", events[i] is Expired)
        for (i in 7..8) assertTrue("index $i should be Ready", events[i] is Ready)
        assertTrue(monitor.poll().isEmpty())
    }

    // ---------- 9. Lateness through the seam ----------

    @Test fun latenessBoundaryOnSubmitAndPoll() {
        val ch = channel(count = 3600)
        var watermark = -1L
        fun seamMonitor() = EcgWindowMonitor(
            ch, { seamStatus(watermarkNs = watermark, committed = ch.timeline.sampleCount) },
            { fullSnapshot(ch) })
        // Monitor A gets its ticket at end + 12 s and submits there.
        val monitorA = seamMonitor()
        // Monitor B gets its ticket at the same watermark and never submits.
        val monitorB = seamMonitor()
        watermark = WINDOW_NS + MAX_RESULT_AGE_NS // end + 12 s exactly
        val ticketA = (monitorA.poll().single() as Ready).ticket
        val ticketB = (monitorB.poll().single() as Ready).ticket
        // Exactly 12 s of age is still Accepted.
        assertTrue(monitorA.submit(ticketA, listOf(OWNED_FROM_NS)) is Accepted)
        // One nanosecond more is TOO_LATE; the next poll emits exactly one Expired.
        watermark += 1
        // ticketA was already Accepted, and the state check comes before the age
        // check, so its resubmission is DUPLICATE, not TOO_LATE.
        assertEquals(Refused(EcgRefusal.DUPLICATE), monitorA.submit(ticketA, emptyList()))
        // ticketB is still open on monitor B and now too old.
        assertEquals(Refused(EcgRefusal.TOO_LATE), monitorB.submit(ticketB, emptyList()))
        val expired = monitorB.poll()
        assertEquals(1, expired.size)
        assertEquals(Expired(1L, 0L, 0L, OwnedSpan(2_000_000_000L, 8_000_000_000L)), expired[0])
        assertTrue(monitorB.poll().isEmpty())
        // A submit afterwards is still TOO_LATE, now on the expired ticket.
        assertEquals(Refused(EcgRefusal.TOO_LATE), monitorB.submit(ticketB, emptyList()))
        // Monitor C is polled for the first time at end + 12 s + 1: one Expired, no Ready.
        val monitorC = seamMonitor()
        val late = monitorC.poll()
        assertEquals(1, late.size)
        assertEquals(Expired(1L, 0L, 0L, OwnedSpan(2_000_000_000L, 8_000_000_000L)), late[0])
    }

    // ---------- Unanswered tickets expire exactly once each ----------

    @Test fun unansweredTicketsExpireExactlyOnceEach() {
        val ch = channel(count = 360 * 40) // 40 s at 360 Hz
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        val events = runToEnd(clock, engine, monitor, answer = false)
        // Windows 0..5 come out Ready, each index exactly once.
        val readyIndices = events.filterIsInstance<Ready>().map { it.index }
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L), readyIndices)
        // The watermark ends just under 40 s; window 2 ends at 22 s, window 3 at
        // 28 s, so exactly the indices 0, 1, 2 expire, each after its Ready.
        val seenReady = mutableSetOf<Long>()
        val expiredIndices = mutableListOf<Long>()
        for (ev in events) {
            if (ev is Ready) seenReady += ev.index
            if (ev is Expired) {
                assertTrue("Expired ${ev.index} before its Ready", ev.index in seenReady)
                expiredIndices += ev.index
            }
        }
        assertEquals(listOf(0L, 1L, 2L), expiredIndices)
        assertEquals(9, events.size) // 6 Ready + 3 Expired
    }

    // ---------- 10. Duplicate, unknown ticket, out-of-order submits ----------

    @Test fun duplicateUnknownTicketAndOutOfOrderSubmits() {
        val ch = channel(count = 360 * 16) // windows 0 and 1 both fit
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        val events = runToEnd(clock, engine, monitor)
        assertEquals(2, events.size)
        val t0 = (events[0] as Ready).ticket
        val t1 = (events[1] as Ready).ticket
        // Out-of-order: window 1 before window 0, both Accepted.
        val r1 = monitor.submit(t1, listOf(t1.startNs + OWNED_FROM_NS)) as Accepted
        assertEquals(1L, r1.index)
        val r0 = monitor.submit(t0, listOf(t0.startNs + OWNED_FROM_NS)) as Accepted
        assertEquals(0L, r0.index)
        // Duplicate after Accepted.
        assertEquals(Refused(EcgRefusal.DUPLICATE), monitor.submit(t0, emptyList()))
        // A ticket of a second monitor on the same engine is unknown here.
        val other = EcgWindowMonitor(engine, ch.id)
        assertEquals(Refused(EcgRefusal.UNKNOWN_TICKET), other.submit(t0, emptyList()))
    }

    // ---------- 11. pause and resume between poll and submit ----------

    @Test fun ticketStaysValidAcrossPauseAndResume() {
        val ch = channel(count = 360 * 16)
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        advanceWhileRunning(clock, engine, 12 * NS_PER_SECOND)
        val ready = monitor.poll().filterIsInstance<Ready>().single()
        engine.pause()
        val ok = monitor.submit(ready.ticket, listOf(ready.ticket.startNs + OWNED_FROM_NS))
        assertTrue("Ticket must stay valid while paused", ok is Accepted)
        engine.resume()
        runToEnd(clock, engine, monitor)
        // The completed ticket is a duplicate afterwards; nothing re-issues it.
        assertEquals(Refused(EcgRefusal.DUPLICATE), monitor.submit(ready.ticket, emptyList()))
        // A second run on a fresh engine: poll, pause, resume, then submit is Accepted.
        val (clock2, engine2) = started(listOf(ch))
        val monitor2 = EcgWindowMonitor(engine2, ch.id)
        advanceWhileRunning(clock2, engine2, 12 * NS_PER_SECOND)
        val ready2 = monitor2.poll().filterIsInstance<Ready>().single()
        engine2.pause()
        engine2.resume()
        assertTrue("Ticket must stay valid across pause and resume",
            monitor2.submit(ready2.ticket, emptyList()) is Accepted)
    }

    // ---------- 12. stop and start ----------

    @Test fun stopThenStartResetsTheGridAndRefusesOldTickets() {
        val ch = channel(count = 360 * 16)
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        advanceWhileRunning(clock, engine, 12 * NS_PER_SECOND)
        val old = monitor.poll().filterIsInstance<Ready>().single().ticket
        engine.stop()
        // stop() does not throw on poll and drops everything.
        assertTrue(monitor.poll().isEmpty())
        assertEquals(Refused(EcgRefusal.STALE_EPOCH), monitor.submit(old, emptyList()))
        engine.start()
        assertEquals(2L, engine.status().epoch)
        // The old ticket is stale even before the next poll notices the epoch.
        assertEquals(Refused(EcgRefusal.STALE_EPOCH), monitor.submit(old, emptyList()))
        val events = runToEnd(clock, engine, monitor)
        val fresh = events.filterIsInstance<Ready>()
        assertTrue(fresh.isNotEmpty())
        val first = fresh.first().ticket
        // Same index and start as the old ticket, but a different ticket.
        assertEquals(old.index, first.index)
        assertEquals(old.startNs, first.startNs)
        assertNotEquals(old, first)
        assertEquals(Refused(EcgRefusal.STALE_EPOCH), monitor.submit(old, emptyList()))
        assertTrue(monitor.submit(first, listOf(first.startNs + OWNED_FROM_NS)) is Accepted)
    }

    // ---------- 13. restart between two polls ----------

    @Test fun restartBetweenPollsResetsWithoutIntermediatePoll() {
        val ch = channel(count = 360 * 16)
        val (clock, engine) = started(listOf(ch))
        val monitor = EcgWindowMonitor(engine, ch.id)
        advanceWhileRunning(clock, engine, 12 * NS_PER_SECOND)
        val old = monitor.poll().filterIsInstance<Ready>().single().ticket
        engine.restart() // no poll, no submit while stopped
        assertTrue(monitor.poll().isEmpty())
        assertEquals(Refused(EcgRefusal.STALE_EPOCH), monitor.submit(old, emptyList()))
        val events = runToEnd(clock, engine, monitor)
        val fresh = events.filterIsInstance<Ready>()
        assertTrue(fresh.isNotEmpty())
        val first = fresh.first().ticket
        assertEquals(0L, first.index)
        assertEquals(old.startNs, first.startNs)
        assertNotEquals(old, first)
        assertEquals(Refused(EcgRefusal.STALE_EPOCH), monitor.submit(old, emptyList()))
        assertTrue(monitor.submit(first, listOf(first.startNs + OWNED_FROM_NS)) is Accepted)
    }

    // ---------- 14. ERROR through the seam ----------

    @Test fun errorStateRefusesEverythingWithoutSnapshot() {
        val ch = channel(count = 3600)
        var snapshots = 0
        val monitor = EcgWindowMonitor(
            ch, { seamStatus(state = EngineState.ERROR, watermarkNs = WINDOW_NS, committed = 3600) },
            { snapshots++; fullSnapshot(ch) })
        val ticket = EcgWindowTicket(monitor, 1L, 0L, 0L)
        assertEquals(Refused(EcgRefusal.STALE_EPOCH), monitor.submit(ticket, emptyList()))
        assertTrue(monitor.poll().isEmpty())
        assertEquals(0, snapshots)
    }

    // ---------- 15. Unsupported signal and rate ----------

    @Test fun plethAndSlowRateRejectEveryDueWindow() {
        val pleth = channel(id = "pleth", kind = SignalKind.PLETH, unit = null, count = 360 * 12)
        val (clockP, engineP) = started(listOf(pleth))
        val monitorP = EcgWindowMonitor(engineP, "pleth")
        val eventsP = runToEnd(clockP, engineP, monitorP)
        assertTrue(eventsP.isNotEmpty())
        for (ev in eventsP)
            assertEquals(Rejected(ev.epoch, ev.index, ev.startNs, ev.owned,
                EcgRejection.UNSUPPORTED_SIGNAL, null), ev)
        val slow = channel(id = "ecg", hz = 125, count = 125 * 12)
        val (clockS, engineS) = started(listOf(slow))
        val monitorS = EcgWindowMonitor(engineS, "ecg")
        val eventsS = runToEnd(clockS, engineS, monitorS)
        assertTrue(eventsS.isNotEmpty())
        for (ev in eventsS)
            assertEquals(Rejected(ev.epoch, ev.index, ev.startNs, ev.owned,
                EcgRejection.UNSUPPORTED_RATE, null), ev)
    }

    // ---------- 16. Unknown channel id ----------

    @Test fun unknownChannelIdThrows() {
        val ch = channel(count = 360)
        val (_, engine) = started(listOf(ch))
        try {
            EcgWindowMonitor(engine, "nope")
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}