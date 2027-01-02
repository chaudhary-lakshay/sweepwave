package dev.sweepwave.poc

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.EngineStatus
import dev.sweepwave.poc.engine.SessionEngine
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.recording.Recording
import dev.sweepwave.poc.recording.RecordingBuilder
import dev.sweepwave.poc.recording.SessionRecorder
import dev.sweepwave.poc.recording.SlotCounts
import dev.sweepwave.poc.session.CloseOutcome
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.DrawLease
import dev.sweepwave.poc.session.Outcome
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.source.EventOracle
import dev.sweepwave.poc.source.Fault
import dev.sweepwave.poc.source.FaultKind
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.ReplayScenario
import dev.sweepwave.poc.source.SampleSource
import dev.sweepwave.poc.source.SyntheticArtifacts
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.time.ManualClock
import dev.sweepwave.poc.time.NS_PER_SECOND
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T2, T3, T4, T8 and T9 of docs/recording.md against the frozen API; literals worked out by hand.
 * Plans: ECG 360 Hz, pleth 125 Hz, resp 50 Hz over 8 s, and a 12-channel stress plan.
 * Times: 360 Hz steps 2777777 ns (36 steps = 100 ms); 125 Hz steps 8000000 ns; 50 Hz steps 20000000 ns.
 */
class SessionRecorderTest {
    private val ms = 1_000_000L
    private val note = "T2 session recording, research only"

    private fun plan8s(): ReplayPlan = ReplayPlan(listOf(
        RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(360), 0, 2881)),
        RegularChannel("pleth", SignalKind.PLETH, null, RegularTimeline(SampleRate(125), 0, 1001)),
        RegularChannel("resp", SignalKind.IMPEDANCE_RESP, null, RegularTimeline(SampleRate(50), 0, 401))))

    // 8 s at each rate plus the first slot; the 8th rate is the fractional 125/2 Hz.
    private val rates12 = listOf(
        SampleRate(1000), SampleRate(500), SampleRate(360), SampleRate(250),
        SampleRate(200), SampleRate(125), SampleRate(100), SampleRate(125, 2),
        SampleRate(50), SampleRate(25), SampleRate(10), SampleRate(1))

    private fun plan12(): ReplayPlan = ReplayPlan(rates12.mapIndexed { i, r ->
        RegularChannel("s$i", SignalKind.ECG, null,
            RegularTimeline(r, i * 100 * ms, 8 * r.numerator / r.denominator + 1))
    }, true)

    private class Run(val status: EngineStatus, val recorder: SessionRecorder, val recording: Recording)

    /** One whole plan on a real session with a manual clock; bounded waits, no fixed run of sleeps. */
    private fun record(
        plan: ReplayPlan,
        faults: List<Fault> = emptyList(),
        artifacts: SyntheticArtifacts? = null,
        source: SampleSource? = null,
        recorder: SessionRecorder = SessionRecorder(note),
        prepare: ((ReplaySession) -> Unit)? = null,
        during: ((ReplaySession) -> Unit)? = null
    ): Run {
        val clock = ManualClock()
        val s = ReplaySession(plan, clock, 17, faults, artifacts = artifacts, source = source, recorder = recorder)
        try {
            prepare?.invoke(s)
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            if (during != null) {
                val t = Thread({ during(s) }, "t2-during")
                t.isDaemon = true
                t.start()
            }
            drive(s, clock)
            return Run(s.status(), recorder, recorder.recording())
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    /** Advance by 100 ms at a time until ENDED, STOPPED or ERROR; wait for the frontier, never a fixed run. */
    private fun drive(s: ReplaySession, clock: ManualClock) {
        var guard = 0
        while (true) {
            val st = s.status()
            if (st.state == EngineState.ENDED || st.state == EngineState.ERROR ||
                st.state == EngineState.STOPPED) return
            check(++guard < 3000) { "Did not finish" }
            val before = st.frontierNs
            clock.advance(100 * ms)
            var waited = 0
            while (s.status().frontierNs == before && waited++ < 100) Thread.sleep(2)
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 10 * NS_PER_SECOND
        while (!condition()) {
            if (System.nanoTime() > end) fail("Condition timed out")
            Thread.sleep(2)
        }
    }

    private fun bytes(r: Recording): ByteArray {
        val out = ByteArrayOutputStream()
        r.writeTo(out)
        return out.toByteArray()
    }

    // ---- hand-worked reference: source samples plus the faults of the scenario ----

    private fun reference(channel: RegularChannel, faults: List<Fault>,
                          artifacts: SyntheticArtifacts?): List<GeneratedSample> {
        val gen = SyntheticSignal(17, artifacts)
        val out = ArrayList<GeneratedSample>()
        var first = 0L
        var ordinal = 0L
        while (first < channel.timeline.sampleCount) {
            val size = channel.timeline.chunkSize(first)
            val fault = faults.firstOrNull { it.channelId == channel.id && it.chunkOrdinal == ordinal }
            for (k in 0 until size) {
                var s = gen.sample(channel, first + k)
                if (fault != null) {
                    when (fault.kind) {
                        // DROP and a DELAY over 600 ms leave the chunk behind the watermark.
                        FaultKind.DROP -> s = s.copy(value = Double.NaN, quality = SampleQuality.MISSING)
                        FaultKind.DELAY -> if (fault.delayNs > 600_000_000L)
                            s = s.copy(value = Double.NaN, quality = SampleQuality.MISSING)
                        FaultKind.INVALID -> if (k < fault.sampleCount) s = s.copy(quality = SampleQuality.INVALID)
                        FaultKind.SATURATED -> if (k < fault.sampleCount) s = s.copy(quality = SampleQuality.SATURATED)
                        FaultKind.WARMUP -> if (k < fault.sampleCount) s = s.copy(quality = SampleQuality.WARMUP)
                        FaultKind.DUPLICATE, FaultKind.CONFLICT -> {}
                    }
                }
                out += s
            }
            first += size
            ordinal++
        }
        return out
    }

    /** True when every slot of [a] equals a slot of [b] at the same place; NaN equals NaN. */
    private fun isPrefixOf(a: Recording, b: Recording): Boolean {
        if (a.channels.size != b.channels.size) return false
        for (i in a.channels.indices) {
            val ca = a.channels[i]
            val cb = b.channels[i]
            if (ca.id != cb.id) return false
            val sa = a.counts(ca.id).slots
            val sb = b.counts(cb.id).slots
            if (sa > sb) return false
            for (s in 0 until sa) {
                val x = a.sample(ca, s.toLong())
                val y = b.sample(cb, s.toLong())
                if (x.sequence != y.sequence || x.timeNs != y.timeNs || x.quality != y.quality) return false
                if (x.value.toRawBits() != y.value.toRawBits() && !(x.value.isNaN() && y.value.isNaN())) return false
            }
        }
        return true
    }

    private fun assertReference(plan: ReplayPlan, run: Run, faults: List<Fault>, artifacts: SyntheticArtifacts?) {
        assertEquals(EngineState.ENDED, run.status.state)
        val rec = run.recording
        for (ch in plan.channels) {
            val want = reference(ch, faults, artifacts)
            assertEquals("${ch.id} slot count", ch.timeline.sampleCount, rec.counts(ch.id).slots)
            for (s in want.indices) {
                val x = want[s]
                val y = rec.sample(ch, s.toLong())
                assertEquals("${ch.id} seq $s", x.sequence, y.sequence)
                assertEquals("${ch.id} time $s", x.timeNs, y.timeNs)
                assertEquals("${ch.id} quality $s", x.quality, y.quality)
                if (x.value.toRawBits() != y.value.toRawBits())
                    assertTrue("${ch.id} value bits $s", x.value.isNaN() && y.value.isNaN())
            }
            // counts(id) equals the ChannelCounts of the final status.
            val n = run.status.channels.single { it.id == ch.id }.counts
            val c = rec.counts(ch.id)
            assertEquals("${ch.id} valid", n.valid, c.valid)
            assertEquals("${ch.id} invalid", n.invalid, c.invalid)
            assertEquals("${ch.id} saturated", n.saturated, c.saturated)
            assertEquals("${ch.id} warmup", n.warmup, c.warmup)
            assertEquals("${ch.id} missing", n.missing, c.missing)
        }
    }

    // ---- T2 ----

    @Test fun t2EveryScenarioMatchesItsOwnReference() {
        val plan = plan8s()
        for (scenario in ReplayScenario.values()) {
            val faults = scenario.faults(plan)
            val run = record(plan, faults, scenario.artifacts)
            assertReference(plan, run, faults, scenario.artifacts)
        }
    }

    @Test fun t2TwelveChannelsWithMixedRatesAndFirstTimes() {
        val plan = plan12()
        val scenario = ReplayScenario.MIXED
        val faults = scenario.faults(plan)
        val run = record(plan, faults, scenario.artifacts)
        assertReference(plan, run, faults, scenario.artifacts)
    }

    // ---- T3 ----

    @Test fun t3RecordWriteReadReplayRecordIsByteEqual() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val run = record(plan, scenario.faults(plan), scenario.artifacts)
        assertEquals(EngineState.ENDED, run.status.state)
        val first = run.recording
        val file1 = bytes(first)
        val back = Recording.read(ByteArrayInputStream(file1))
        assertTrue("Read-back differs", back.sameAs(first))
        // Replay the file and record it again with the same note.
        val again = record(back.plan(), source = back, recorder = SessionRecorder(back.note))
        assertEquals(EngineState.ENDED, again.status.state)
        val file2 = bytes(again.recording)
        assertArrayEquals("Second file differs byte for byte", file1, file2)
        for (ch in first.channels)
            assertEquals("${ch.id} counts", first.counts(ch.id), again.recording.counts(ch.id))
    }

    @Test fun t3AHandBuiltRecordingWithAllQualitiesRoundTrips() {
        val ch = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(100), 0, 11))
        val b = RecordingBuilder(listOf(ch), "hand built")
        b.append("ECG", 0L, 1.25)
        // Slots 1 and 2 (10 and 20 ms) are skipped: they become MISSING (I3).
        b.append("ECG", 30_000_000L, Double.NaN, SampleQuality.INVALID)
        b.append("ECG", 40_000_000L, 2.5, SampleQuality.SATURATED)
        b.append("ECG", 50_000_000L, 0.75, SampleQuality.WARMUP)
        val hand = b.build()
        // Hand count: 6 slots, 1 valid, 3 invalid (the NaN, the saturated and the warmup), 2 missing.
        assertEquals(SlotCounts(6, 1, 3, 1, 1, 2), hand.counts("ECG"))
        val file1 = bytes(hand)
        val back = Recording.read(ByteArrayInputStream(file1))
        assertTrue(back.sameAs(hand))
        val again = record(hand.plan(), source = hand, recorder = SessionRecorder("hand built"))
        assertEquals(EngineState.ENDED, again.status.state)
        val file2 = bytes(again.recording)
        assertArrayEquals("Re-recorded hand file differs", file1, file2)
        for (c in hand.channels)
            assertEquals(hand.counts(c.id), again.recording.counts(c.id))
    }

    // ---- T4 ----

    @Test fun t4TheSameFileWithFiltersViewPauseAndPlain() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val faults = scenario.faults(plan)
        val plain = record(plan, faults, scenario.artifacts)
        assertEquals(EngineState.ENDED, plain.status.state)
        val hp = listOf(FilterStage(Response.HIGH_PASS, 0.5))
        val lp = listOf(FilterStage(Response.LOW_PASS, 10.0))
        // A filter chosen before the start and changed in the middle.
        val filtered = record(plan, faults, scenario.artifacts,
            prepare = { s -> assertEquals(Outcome.APPLIED, s.setDisplayFilters(mapOf("ECG" to hp)).await(3000)) },
            during = { s ->
                waitFor { s.status().watermarkNs >= 2_000_000_000L }
                assertEquals(Outcome.APPLIED, s.setDisplayFilters(mapOf("ECG" to lp)).await(3000))
            })
        // An attached view that acquires and closes leases.
        val viewed = record(plan, faults, scenario.artifacts,
            during = { s ->
                val views = mapOf("ECG" to Viewport(ViewMode.SCROLL, 400, 100, 2 * NS_PER_SECOND, -2.0, 2.0))
                val token = s.attach(views)
                var lease: DrawLease? = null
                waitFor { lease = s.acquire(token); lease != null }
                Thread.sleep(50)
                lease!!.close()
                assertEquals(Outcome.APPLIED, s.detach(token).await(3000))
            })
        // Pause and resume in the middle.
        val paused = record(plan, faults, scenario.artifacts,
            during = { s ->
                waitFor { s.status().watermarkNs >= 2_000_000_000L }
                assertEquals(Outcome.APPLIED, s.submit(Control.PAUSE).await(3000))
                waitFor { s.status().state == EngineState.PAUSED }
                Thread.sleep(150)
                assertEquals(Outcome.APPLIED, s.submit(Control.RESUME).await(3000))
                waitFor { s.status().state == EngineState.RUNNING }
            })
        val plainFile = bytes(plain.recording)
        assertArrayEquals("Filtered file differs", plainFile, bytes(filtered.recording))
        assertArrayEquals("Viewed file differs", plainFile, bytes(viewed.recording))
        assertArrayEquals("Paused file differs", plainFile, bytes(paused.recording))
    }

    @Test fun t4DisplaySnapshotDiffersFromRawAndRawFromGivesUnfiltered() {
        val plan = plan8s()
        val clock = ManualClock()
        val engine = SessionEngine(plan, clock, 17)
        engine.start()
        engine.setDisplayFilters(mapOf("ECG" to listOf(FilterStage(Response.HIGH_PASS, 0.5))))
        var guard = 0
        while (engine.status().state == EngineState.RUNNING) {
            check(++guard < 3000) { "Did not finish" }
            clock.advance(100 * ms)
            while (engine.tick()) {}
        }
        assertEquals(EngineState.ENDED, engine.status().state)
        val raw = engine.snapshot("ECG")
        val disp = engine.displaySnapshot("ECG")
        assertTrue("Display trace is not filtered", disp.filtered)
        var differs = false
        for (i in 0 until raw.size)
            if (raw.valueAt(i).toRawBits() != disp.valueAt(i).toRawBits()) differs = true
        assertTrue("Display equals raw everywhere", differs)
        // rawFrom (internal) gives exactly the unfiltered values of the raw trace.
        val got = ArrayList<GeneratedSample>()
        engine.rawFrom("ECG", 0L) { got += it }
        assertEquals(raw.size.toLong(), got.size.toLong())
        for (i in got.indices) assertEquals("rawFrom slot $i", raw.sampleAt(i), got[i])
    }

    // ---- T8 ----

    @Test fun t8StopMidRunLeavesAUsablePrefix() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val faults = scenario.faults(plan)
        val full = record(plan, faults, scenario.artifacts)
        assertEquals(EngineState.ENDED, full.status.state)
        val stopped = record(plan, faults, scenario.artifacts,
            during = { s ->
                waitFor { s.status().watermarkNs >= 2_000_000_000L }
                assertEquals(Outcome.APPLIED, s.submit(Control.STOP).await(3000))
            })
        assertEquals(EngineState.STOPPED, stopped.status.state)
        assertEquals(SessionRecorder.State.STOPPED, stopped.recorder.state)
        val rec = stopped.recording
        assertTrue("Nothing was recorded", rec.counts("ECG").slots > 0)
        assertTrue("Not a prefix of the full recording", isPrefixOf(rec, full.recording))
        assertTrue("The stopped run is the whole run",
            rec.counts("ECG").slots < full.recording.counts("ECG").slots)
    }

    @Test fun t8RestartKeepsOnlyTheFirstRun() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val faults = scenario.faults(plan)
        val full = record(plan, faults, scenario.artifacts)
        assertEquals(EngineState.ENDED, full.status.state)
        val restarted = record(plan, faults, scenario.artifacts,
            during = { s ->
                waitFor { s.status().watermarkNs >= 2_000_000_000L }
                assertEquals(Outcome.APPLIED, s.submit(Control.RESTART).await(3000))
            })
        assertEquals(EngineState.ENDED, restarted.status.state)
        assertEquals(SessionRecorder.State.STOPPED, restarted.recorder.state)
        val rec = restarted.recording
        // Only the first run: a proper prefix of the full recording.
        assertTrue("Not a prefix of the full recording", isPrefixOf(rec, full.recording))
        assertTrue("The second run was recorded too",
            rec.counts("ECG").slots < full.recording.counts("ECG").slots)
    }

    @Test fun t8ShutdownMidRunStopsAndKeepsWhatWasRecorded() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val recorder = SessionRecorder(note)
        val clock = ManualClock()
        val s = ReplaySession(plan, clock, 17, scenario.faults(plan),
            artifacts = scenario.artifacts, recorder = recorder)
        try {
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            clock.advance(1_000 * ms)
            waitFor { s.status().watermarkNs >= 500_000_000L }
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
            assertEquals(SessionRecorder.State.STOPPED, recorder.state)
            assertTrue(recorder.recording().counts("ECG").slots > 0)
        } finally {
            s.requestShutdown().await(6000)
        }
    }

    @Test fun t8SlotLimitGivesFullAndTheSessionKeepsRunning() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val recorder = SessionRecorder("limit", 1000)
        val clock = ManualClock()
        val s = ReplaySession(plan, clock, 17, scenario.faults(plan),
            artifacts = scenario.artifacts, recorder = recorder)
        try {
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            var guard = 0
            while (recorder.state != SessionRecorder.State.FULL) {
                check(++guard < 3000) { "Never reached the slot limit" }
                clock.advance(100 * ms)
                Thread.sleep(2)
            }
            assertEquals(SessionRecorder.State.FULL, recorder.state)
            assertEquals(1000, recorder.slots)
            assertEquals(EngineState.RUNNING, s.status().state)
            // Every channel has a slot by then; the recording still builds.
            assertTrue(recorder.recording().counts("resp").slots > 0)
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    @Test fun t8RecordingBeforeAnySlotThrows() {
        val recorder = SessionRecorder(note)
        val clock = ManualClock()
        val s = ReplaySession(plan8s(), clock, 17, recorder = recorder)
        try {
            assertEquals(SessionRecorder.State.RECORDING, recorder.state)
            try {
                recorder.recording()
                fail("An empty recording was accepted")
            } catch (_: IllegalStateException) {
            }
        } finally {
            s.requestShutdown().await(6000)
        }
    }

    @Test fun t8RecorderBindsToOneSessionOnly() {
        val recorder = SessionRecorder(note)
        val clock = ManualClock()
        val s = ReplaySession(plan8s(), clock, 17, recorder = recorder)
        try {
            try {
                ReplaySession(plan8s(), clock, 17, recorder = recorder)
                fail("A second bind was accepted")
            } catch (_: IllegalStateException) {
            }
        } finally {
            s.requestShutdown().await(6000)
        }
    }

    @Test fun t8RecordingFromAnotherThreadIsAlwaysAPrefix() {
        val plan = plan8s()
        val scenario = ReplayScenario.MIXED
        val recorder = SessionRecorder(note)
        val clock = ManualClock()
        val s = ReplaySession(plan, clock, 17, scenario.faults(plan),
            artifacts = scenario.artifacts, recorder = recorder)
        try {
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            clock.advance(1_000 * ms)
            waitFor { s.status().watermarkNs >= 500_000_000L }
            val ok = AtomicBoolean(true)
            val poller = Thread {
                var prev: Recording? = null
                while (true) {
                    val r = recorder.recording()
                    val p = prev
                    if (p != null && !isPrefixOf(p, r)) ok.set(false)
                    prev = r
                    if (recorder.state != SessionRecorder.State.RECORDING) return@Thread
                }
            }
            poller.start()
            drive(s, clock)
            poller.join(10_000)
            assertTrue("A recording from another thread was not a prefix", ok.get())
        } finally {
            s.requestShutdown().await(6000)
        }
    }

    // ---- T9 ----

    private class ThrowingSource(val untilNs: Long, val inner: SampleSource = SyntheticSignal(17)) : SampleSource {
        override fun sample(channel: RegularChannel, sequence: Long): GeneratedSample {
            val s = inner.sample(channel, sequence)
            if (s.timeNs > untilNs) throw IllegalStateException("boom")
            return s
        }
    }

    private class WrongSequenceSource : SampleSource {
        override fun sample(channel: RegularChannel, sequence: Long): GeneratedSample {
            val s = SyntheticSignal(17).sample(channel, sequence)
            return if (sequence == 500L) s.copy(sequence = sequence + 1) else s
        }
    }

    private class WrongTimeSource : SampleSource {
        override fun sample(channel: RegularChannel, sequence: Long): GeneratedSample {
            val s = SyntheticSignal(17).sample(channel, sequence)
            return if (sequence == 500L) s.copy(timeNs = s.timeNs + 1) else s
        }
    }

    private fun assertFailed(source: SampleSource) {
        val recorder = SessionRecorder(note)
        val clock = ManualClock()
        val s = ReplaySession(plan8s(), clock, 17, source = source, recorder = recorder)
        try {
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            var guard = 0
            // The owner may clean up to STOPPED before a poll sees ERROR, so wait on the error.
            while (s.status().error == null && !s.isClosing) {
                check(++guard < 3000) { "The session never failed" }
                clock.advance(100 * ms)
                Thread.sleep(2)
            }
            assertNotNull(s.status().error)
            // status() state ERROR gives recorder state FAILED.
            assertEquals(SessionRecorder.State.FAILED, recorder.state)
            // recording() is still usable and holds what came before the failure.
            assertTrue(recorder.recording().counts("ECG").slots > 0)
            assertEquals(CloseOutcome.CLOSED_WITH_ERROR, s.requestShutdown().await(6000).outcome)
        } finally {
            s.requestShutdown().await(6000)
        }
    }

    @Test fun t9ASourceThatThrowsEndsTheSessionWithError() {
        assertFailed(ThrowingSource(2_000_000_000L))
    }

    @Test fun t9ASourceThatReturnsAnotherSequenceEndsTheSessionWithError() {
        assertFailed(WrongSequenceSource())
    }

    @Test fun t9ASourceThatReturnsAnotherTimeEndsTheSessionWithError() {
        assertFailed(WrongTimeSource())
    }

    @Test fun missingSourceSamplesGiveMissingCountsAndBalancedAccounting() {
        val plan = plan8s()
        // Slots 50..59 of ECG (138.9..166.7 ms) have no sample from the source.
        val source = SampleSource { ch, seq ->
            val s = SyntheticSignal(17).sample(ch, seq)
            if (ch.id == "ECG" && seq in 50..59) s.copy(quality = SampleQuality.MISSING) else s
        }
        val run = record(plan, source = source)
        assertEquals(EngineState.ENDED, run.status.state)
        val n = run.status.channels.single { it.id == "ECG" }.counts
        assertEquals(10L, n.missing)
        assertEquals(2871L, n.valid)
        assertEquals(n.attempted, n.accounted)
        val c = run.recording.counts("ECG")
        assertEquals(10L, c.missing)
        assertEquals(2871L, c.valid)
        assertEquals(2881L, c.slots)
    }

    @Test fun aFaultNeverTurnsAMissingSourceSampleIntoAnotherQuality() {
        val plan = ReplayPlan(listOf(RegularChannel("ECG", SignalKind.ECG, null, RegularTimeline(SampleRate(100), 0, 20))))
        val source = SampleSource { ch, seq -> GeneratedSample(seq, ch.timeline.timeAt(seq), Double.NaN, SampleQuality.MISSING) }
        for (kind in listOf(FaultKind.INVALID, FaultKind.SATURATED, FaultKind.WARMUP)) {
            val event = EventOracle(plan, listOf(Fault("ECG", 0, kind))).peek()!!
            assertEquals(SampleQuality.MISSING, event.sampleAt(0, source).quality)
        }
    }
}