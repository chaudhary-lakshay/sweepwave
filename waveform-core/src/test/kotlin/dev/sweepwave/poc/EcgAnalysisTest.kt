package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.EcgAnalysis
import dev.sweepwave.poc.analysis.EcgAnalysisStats
import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.geometry.Vertex
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.session.CloseOutcome
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.Outcome
import dev.sweepwave.poc.session.FrameMeta
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.time.MonotonicClock
import dev.sweepwave.poc.time.NS_PER_SECOND
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

/**
 * Integration tests for the experimental [EcgAnalysis] glue between
 * EcgWindowMonitor and ReplaySession. Experimental engineering only; no
 * clinical claim. Every session ends with requestShutdown().await(6000) in a
 * finally block; every latch is released in a finally block.
 */
class EcgAnalysisTest {

    // ---------- clock and session helpers ----------

    /** Manual thread-safe clock as in SessionTest. */
    private class Clock : MonotonicClock {
        val t = AtomicLong()
        override fun nowNs() = t.get()
        fun ms(n: Long) { t.addAndGet(n * 1_000_000) }
    }

    private val recordNs = 23 * NS_PER_SECOND
    private val endCutoffNs = recordNs + 500_000_000L

    private fun plan(seconds: Long = 23) = ReplayPlan(listOf(
        RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(360), 0, 360 * seconds))))

    private fun view() = mapOf("ecg" to Viewport(ViewMode.SWEEP, 400, 100,
        2 * NS_PER_SECOND, -2.0, 2.0, 100_000_000))

    /** Wait with a deadline and a condition; never a bare sleep as sync. */
    private fun waitFor(what: String, ms: Long = 8000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + ms * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("$what timed out")
            Thread.sleep(2)
        }
    }

    /**
     * Advance the clock to [targetMs] in steps of at most 500 ms, waiting
     * until session.status().frontierNs has reached the clock before the next
     * advance, otherwise the engine pauses itself on lag. ENDED and STOPPED
     * stop the wait early: the frontier cannot pass the end cutoff.
     * [anchorMs] is the clock value of the current engine epoch: the frontier
     * counts elapsed time since START or RESTART, not absolute clock time.
     * Every target and every step must be a multiple of 100 ms: the engine
     * frontier moves in ticks of 100 ms, so the frontier can never reach a
     * clock value between ticks.
     */
    private fun advance(s: ReplaySession, clock: Clock, targetMs: Long, anchorMs: Long = 0) {
        while (clock.t.get() < targetMs * 1_000_000) {
            val step = minOf(500_000_000L, targetMs * 1_000_000 - clock.t.get())
            clock.t.addAndGet(step)
            val deadline = System.nanoTime() + 8 * NS_PER_SECOND
            while (true) {
                val st = s.status()
                if (st.frontierNs >= clock.t.get() - anchorMs * 1_000_000 ||
                    st.state == EngineState.ENDED || st.state == EngineState.STOPPED) break
                if (System.nanoTime() > deadline) fail("Frontier did not catch up: $st")
                Thread.sleep(2)
            }
            // Small pacing so the analysis thread keeps up with fast submits;
            // this is pacing only, never the only synchronisation.
            Thread.sleep(3)
        }
    }

    /** ready == accepted + refused + failed + queueFull + dropped. */
    private fun assertBalanced(stats: EcgAnalysisStats, what: String) {
        assertEquals("$what: ready must equal the sum of the outcomes",
            stats.ready, stats.accepted + stats.refused + stats.failed +
            stats.queueFull + stats.dropped)
    }

    private fun start(s: ReplaySession) {
        assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
    }

    // ---------- 1. Happy path: threads, ready, accepted, ownedDetections ----------

    @Test fun happyPathRunsOnOneAnalysisThreadAndCountsOwnedDetections() {
        val a = EcgAnalysis("ecg") { w ->
            detectorThreads.add(Thread.currentThread())
            // Both times lie inside the full 10 s window; only startNs + 3 s
            // lies in the owned span [startNs + 2 s, startNs + 8 s).
            listOf(w.startNs + 3 * NS_PER_SECOND, w.startNs + 1 * NS_PER_SECOND)
        }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            val token = s.attach(view())
            start(s)
            // 23 s record: windows 0, 1, 2 are due (starts 0 s, 6 s, 12 s).
            advance(s, clock, 24_000)
            waitFor("accepted 3") { a.stats.accepted == 3L }
            assertEquals(3L, a.stats.ready)
            assertEquals(3L, a.stats.accepted)
            // One owned detection (startNs + 3 s) per window; startNs + 1 s is
            // outside the owned span and is not counted.
            assertEquals(3L, a.stats.ownedDetections)
            assertBalanced(a.stats, "happy path")
            assertTrue("Detector must have run", detectorThreads.isNotEmpty())
            for (t in detectorThreads) {
                assertEquals("sweepwave-ecg-analysis", t.name)
                assertNotEquals("sweepwave-owner", t.name)
            }
            assertEquals("One analysis thread for all calls", 1,
                detectorThreads.map { it.id }.toSet().size)
            s.acquire(token)!!.close()
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    private val detectorThreads = CopyOnWriteArrayList<Thread>()

    // ---------- 2. A blocking detector does not stall the session ----------

    @Test fun blockingDetectorKeepsSessionMovingAndQueueFills() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val a = EcgAnalysis("ecg") { w ->
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            listOf(w.startNs + 3 * NS_PER_SECOND)
        }
        val clock = Clock()
        val s = ReplaySession(plan(40), clock, analysis = a)
        try {
            val token = s.attach(view())
            start(s)
            // Expected counters before the release, for a 40 s record:
            // windows 0..5 come due at watermarks 10, 16, 22, 28, 34, 40 s.
            // Window 0 occupies the running job (blocked); windows 1 and 2
            // fill the queue of 2; windows 3, 4 and 5 find the queue full.
            // Tickets 0, 1 and 2 expire (end + 12 s before the watermark)
            // while their jobs are still queued or running: expired 3.
            // Nothing is submitted before the release: accepted 0, refused 0,
            // failed 0, dropped 0. ready 6 = 0+0+0+3+0 + 3 still queued or
            // running.
            advance(s, clock, 12_000)
            assertTrue("Detector must be running", entered.await(8, TimeUnit.SECONDS))
            // The session clock, status and frames keep moving while blocked.
            var firstWatermark = -1L
            waitFor("first frame") {
                val l = s.acquire(token) ?: return@waitFor false
                try { firstWatermark = l.meta(0).watermarkNs; true } finally { l.close() }
            }
            advance(s, clock, 30_000)
            var secondWatermark = -1L
            waitFor("later frame") {
                val l = s.acquire(token) ?: return@waitFor false
                try { secondWatermark = l.meta(0).watermarkNs; true } finally { l.close() }
            }
            assertTrue("Frames must keep moving", secondWatermark > firstWatermark)
            advance(s, clock, 41_000)
            waitFor("ready 6") { a.stats.ready == 6L }
            val mid = a.stats
            assertEquals(6L, mid.ready)
            assertEquals(3L, mid.queueFull)
            assertEquals(3L, mid.expired)
            assertEquals(0L, mid.accepted)
            assertEquals(0L, mid.refused)
            assertEquals(0L, mid.failed)
            assertEquals(0L, mid.dropped)
            // After the release the three unfinished tickets (0 queued+run,
            // 1 and 2 queued) are submitted too late and refused: refused 3,
            // and the invariant balances: 6 = 0 + 3 + 0 + 3 + 0.
            release.countDown()
            waitFor("refused 3") { a.stats.refused == 3L }
            assertBalanced(a.stats, "blocking detector")
            assertEquals(3L, a.stats.refused)
        } finally {
            release.countDown()
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 3. A throwing detector fails windows without killing anything ----------

    @Test fun throwingDetectorCountsFailedAndSessionSurvives() {
        val calls = AtomicLong()
        val a = EcgAnalysis("ecg") { w ->
            val n = calls.incrementAndGet()
            when {
                n == 1L -> throw RuntimeException("boom")
                n == 2L -> throw NoClassDefFoundError("gone")
                else -> listOf(w.startNs + 3 * NS_PER_SECOND)
            }
        }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            // Windows 0 and 1 fail; window 2 is accepted. Window 0 expires at
            // watermark > 22 s because its failure is never submitted.
            waitFor("failed 2 and accepted 1") {
                a.stats.failed == 2L && a.stats.accepted == 1L && a.stats.expired == 1L
            }
            assertEquals(2L, a.stats.failed)
            assertEquals(3L, a.stats.ready)
            assertBalanced(a.stats, "throwing detector")
            val state = s.status().state
            assertTrue("Session must survive", state == EngineState.RUNNING ||
                state == EngineState.ENDED)
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 4. A detection outside the window is refused ----------

    @Test fun outOfWindowDetectionIsRefused() {
        val calls = AtomicLong()
        val a = EcgAnalysis("ecg") { w ->
            val n = calls.incrementAndGet()
            // endNs itself lies outside the half-open window [startNs, endNs).
            if (n == 1L) listOf(w.startNs + 10 * NS_PER_SECOND)
            else emptyList()
        }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("refused 1 and accepted 2") {
                a.stats.refused == 1L && a.stats.accepted == 2L
            }
            assertEquals(1L, a.stats.refused)
            assertEquals(3L, a.stats.ready)
            assertBalanced(a.stats, "out of window")
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 5. STOP while a detector runs, then START ----------

    @Test fun stopWhileDetectorRunsRefusesOldResultAndDropsQueuedJobs() {
        stopRestartCommon(Control.STOP)
    }

    // ---------- 6. RESTART while a detector runs ----------

    @Test fun restartWhileDetectorRunsRefusesOldResultAndDropsQueuedJobs() {
        stopRestartCommon(Control.RESTART)
    }

    private fun stopRestartCommon(command: Control) {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val a = EcgAnalysis("ecg") { w ->
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            listOf(w.startNs + 3 * NS_PER_SECOND)
        }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            // Window 0 (due at watermark 10 s) blocks the one worker; window 1
            // (due at 16 s) is queued.
            advance(s, clock, 17_000)
            assertTrue("Detector must be running", entered.await(8, TimeUnit.SECONDS))
            waitFor("ready 2") { a.stats.ready == 2L }
            assertEquals(Outcome.APPLIED, s.submit(command).await(3000))
            // The queued job of the old epoch is dropped, never detected.
            waitFor("dropped 1") { a.stats.dropped == 1L }
            assertEquals(1L, a.stats.dropped)
            // RESTART has already started the new epoch; STOP needs a START.
            if (command == Control.STOP) start(s)
            // The old result now arrives in the new epoch: refused, not
            // accepted. A second epoch needs a full 23 s of its own clock;
            // the frontier restarted at the clock value of the new epoch.
            release.countDown()
            advance(s, clock, 41_000, anchorMs = 17_000)
            waitFor("accepted 3 in the new epoch") { a.stats.accepted == 3L }
            assertEquals(1L, a.stats.refused)
            assertEquals(3L, a.stats.accepted)
            assertEquals(5L, a.stats.ready)
            assertBalanced(a.stats, "stop/restart")
        } finally {
            release.countDown()
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 7. Shutdown does not wait for a running detector ----------

    @Test fun shutdownDoesNotWaitForTheDetector() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val detectorThread = arrayOfNulls<Thread>(1)
        val a = EcgAnalysis("ecg") { w ->
            detectorThread[0] = Thread.currentThread()
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            listOf(w.startNs + 3 * NS_PER_SECOND)
        }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            // At 17 s window 0 (due at 10 s) blocks the worker and window 1
            // (due at 16 s) is queued: ready 2.
            advance(s, clock, 17_000)
            assertTrue("Detector must be running", entered.await(8, TimeUnit.SECONDS))
            waitFor("ready 2") { a.stats.ready == 2L }
            // The detector is blocked; shutdown must still complete quickly
            // and with CLOSED, without waiting for the detector.
            val result = s.requestShutdown().await(3000)
            assertEquals(CloseOutcome.CLOSED, result.outcome)
            // The queued job of the shutdown is dropped. The running job stays
            // unanswered, so ready == dropped + 1 here.
            assertEquals(1L, a.stats.dropped)
            val frozen = a.stats
            // After the release the thread ends and throws the result away;
            // the stats never change again.
            release.countDown()
            val t = detectorThread[0]
            assertNotNull(t)
            t!!.join(5000)
            assertFalse("Analysis thread must end", t!!.isAlive)
            Thread.sleep(100)
            assertEquals(frozen, a.stats)
        } finally {
            release.countDown()
            s.requestShutdown().await(6000)
        }
    }

    // ---------- 8. An internal step failure disables only the analysis ----------

    @Test fun internalFailureDisablesOnlyTheAnalysis() {
        // A list whose iterator throws when the owner reads it inside
        // EcgWindowMonitor.submit: the failure happens on the owner thread
        // in step, not in the detector.
        fun evil(): List<Long> = object : List<Long> by emptyList<Long>() {
            override fun iterator(): MutableIterator<Long> =
                throw UnsupportedOperationException("boom")
        }
        val a = EcgAnalysis("ecg") { evil() }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            val token = s.attach(view())
            start(s)
            advance(s, clock, 13_000)
            waitFor("disabled") { a.stats.disabledReason != null }
            val reason = a.stats.disabledReason
            assertNotNull(reason)
            assertTrue("Reason names the throwables class: $reason",
                reason!!.startsWith("UnsupportedOperationException"))
            // The session is untouched: it keeps delivering frames and closes
            // with CLOSED.
            advance(s, clock, 17_000)
            waitFor("frame after disable") {
                val l = s.acquire(token) ?: return@waitFor false
                try { l.meta(0).size > 0 } finally { l.close() }
            }
            assertTrue(s.status().state == EngineState.RUNNING ||
                s.status().state == EngineState.ENDED)
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 9. Bind errors ----------

    @Test fun unknownChannelIdThrowsFromTheConstructor() {
        val a = EcgAnalysis("nope") { emptyList() }
        try {
            ReplaySession(plan(), Clock(), analysis = a)
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun sameAnalysisInTwoSessionsThrows() {
        val a = EcgAnalysis("ecg") { emptyList() }
        val s1 = ReplaySession(plan(), Clock(), analysis = a)
        try {
            try {
                ReplaySession(plan(), Clock(), analysis = a)
                fail("Expected IllegalStateException")
            } catch (_: IllegalStateException) {
            }
        } finally {
            assertEquals(CloseOutcome.CLOSED, s1.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 10. Analysis does not change the session output ----------

    @Test fun identicalOutputWithAndWithoutAnalysis() {
        fun run(withAnalysis: Boolean): Triple<List<FrameMeta>, List<List<Vertex>>, List<*>> {
            val a = if (withAnalysis) EcgAnalysis("ecg") { emptyList() } else null
            val clock = Clock()
            val p = plan()
            // At the end of the record the watermark stops at the LAST SAMPLE
            // TIME, not at the record end: computed from the plan's own
            // timeline (sample index 360*23 - 1 at 360 Hz), never read from
            // the session under test.
            val lastSampleNs = p.channels[0].timeline.timeAt(p.channels[0].timeline.sampleCount - 1)
            val s = ReplaySession(p, clock, seed = 17, analysis = a)
            val metas = mutableListOf<FrameMeta>()
            val verts = mutableListOf<List<Vertex>>()
            try {
                val token = s.attach(view())
                start(s)
                for (targetMs in listOf(5000L, 10000L, 15000L, 20000L, 24000L)) {
                    advance(s, clock, targetMs)
                    // Deterministic engine state: the frontier is the clock,
                    // capped at the end cutoff; the watermark trails 500 ms
                    // and is capped at the last sample time.
                    val frontier = minOf(targetMs * 1_000_000, endCutoffNs)
                    val wm = if (frontier < 500_000_000L) -1L
                    else minOf(lastSampleNs, frontier - 500_000_000L)
                    waitFor("frame at ${targetMs}ms") {
                        val l = s.acquire(token) ?: return@waitFor false
                        try {
                            if (l.meta(0).watermarkNs != wm) false
                            else {
                                metas += l.meta(0)
                                verts += (0 until l.meta(0).size).map { l.vertex(0, it) }
                                true
                            }
                        } finally { l.close() }
                    }
                }
                // Both runs are ENDED with identical engine counts.
                waitFor("ended") { s.status().state == EngineState.ENDED }
                return Triple(metas, verts, s.status().channels)
            } finally {
                assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
            }
        }
        val plain = run(false)
        val analysed = run(true)
        assertEquals("Channel counts must be equal", plain.third, analysed.third)
        assertEquals("Frame count must be equal", plain.first.size, analysed.first.size)
        for (i in plain.first.indices) {
            val p = plain.first[i]
            val q = analysed.first[i]
            // Meta apart from the identity fields.
            assertEquals(p.viewport, q.viewport)
            assertEquals(p.watermarkNs, q.watermarkNs)
            assertEquals(p.channelId, q.channelId)
            assertEquals(p.headX, q.headX)
            assertEquals(p.finalMissingX, q.finalMissingX)
            assertEquals(p.historyUnavailable, q.historyUnavailable)
            assertEquals(p.size, q.size)
            assertEquals("Vertices of frame $i", plain.second[i], analysed.second[i])
        }
    }

    // ---------- 11. The invariant is asserted by every finished run above ----------
}