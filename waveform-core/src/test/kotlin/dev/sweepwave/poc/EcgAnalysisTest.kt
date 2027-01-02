package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.EcgAnalysis
import dev.sweepwave.poc.analysis.EcgAnalysisStats
import dev.sweepwave.poc.analysis.EcgEventBasis
import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.analysis.EcgWindow
import dev.sweepwave.poc.analysis.EcgWindowMonitor
import dev.sweepwave.poc.analysis.EcgWindowPreparer
import dev.sweepwave.poc.analysis.Ready
import dev.sweepwave.poc.analysis.RejectedEcgWindow
import dev.sweepwave.poc.analysis.StitchedEcgEvent
import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.SessionEngine
import dev.sweepwave.poc.geometry.Vertex
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.session.CloseOutcome
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.Outcome
import dev.sweepwave.poc.session.FrameMeta
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.source.Fault
import dev.sweepwave.poc.source.FaultKind
import dev.sweepwave.poc.time.ManualClock
import dev.sweepwave.poc.time.MonotonicClock
import dev.sweepwave.poc.time.NS_PER_SECOND
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

    /** due == accepted + refused + failed + rejected + queueFull + dropped. */
    private fun assertBalanced(stats: EcgAnalysisStats, what: String) {
        assertEquals("$what: due must equal the sum of the outcomes",
            stats.due, stats.accepted + stats.refused + stats.failed + stats.rejected +
            stats.queueFull + stats.dropped)
    }

    private fun start(s: ReplaySession) {
        assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
    }

    /** Milliseconds to nanoseconds, the one conversion for the tests below. */
    private fun t(ms: Long) = ms * 1_000_000L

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
            // failed 0, dropped 0. due 6 = 0+0+0+0+3+0 + 3 still queued or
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
            waitFor("due 6") { a.stats.due == 6L }
            val mid = a.stats
            assertEquals(6L, mid.due)
            assertEquals(3L, mid.queueFull)
            assertEquals(3L, mid.expired)
            assertEquals(0L, mid.accepted)
            assertEquals(0L, mid.refused)
            assertEquals(0L, mid.failed)
            assertEquals(0L, mid.dropped)
            // After the release the three unfinished tickets (0 queued+run,
            // 1 and 2 queued) are submitted too late and refused: refused 3,
            // and the invariant balances: 6 = 0 + 3 + 0 + 0 + 3 + 0.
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
            waitFor("due 2") { a.stats.due == 2L }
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
            // due 5 = accepted 3 + refused 1 + dropped 1; the old result
            // reached submit() (refused) but the dropped queued job never
            // passed the gate, so ready is 4.
            assertEquals(5L, a.stats.due)
            assertEquals(4L, a.stats.ready)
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
            // (due at 16 s) is queued: due 2.
            advance(s, clock, 17_000)
            assertTrue("Detector must be running", entered.await(8, TimeUnit.SECONDS))
            waitFor("due 2") { a.stats.due == 2L }
            // The detector is blocked; shutdown must still complete quickly
            // and with CLOSED, without waiting for the detector.
            val result = s.requestShutdown().await(3000)
            assertEquals(CloseOutcome.CLOSED, result.outcome)
            // The queued job of the shutdown is dropped. The running job
            // stays unanswered and its result is thrown away: dropped 1,
            // due 2, ready 0.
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

    // ---------- 12. D1: preparer and detector share the one analysis thread ----------

    @Test fun preparerAndDetectorRunOnTheAnalysisThreadNeverOnTheOwner() {
        val threads = CopyOnWriteArrayList<Thread>()
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                threads.add(Thread.currentThread())
                EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w ->
                threads.add(Thread.currentThread())
                listOf(w.startNs + 3 * NS_PER_SECOND)
            })
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            // 23 s record: windows 0, 1, 2 are due (starts 0 s, 6 s, 12 s).
            advance(s, clock, 24_000)
            waitFor("accepted 3") { a.stats.accepted == 3L }
            assertEquals(3L, a.stats.due)
            assertEquals(3L, a.stats.ready)
            assertEquals(3L, a.stats.accepted)
            assertTrue("prepareNsTotal must be positive", a.stats.prepareNsTotal > 0)
            assertTrue("Preparer and detector must have run", threads.isNotEmpty())
            for (t in threads) {
                assertEquals("sweepwave-ecg-analysis", t.name)
                assertNotEquals("sweepwave-owner", t.name)
            }
            assertEquals("One analysis thread for all calls", 1,
                threads.map { it.id }.toSet().size)
            assertBalanced(a.stats, "D1 threads")
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 13. D2: a blocked preparer does not stall the session ----------

    @Test fun blockedPreparerKeepsFramesMovingAndBalancesAfterRelease() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
                EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w -> listOf(w.startNs + 3 * NS_PER_SECOND) })
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            val token = s.attach(view())
            start(s)
            // Window 0 (due at watermark 10 s) blocks the one preparer call.
            advance(s, clock, 12_000)
            assertTrue("Preparer must be running", entered.await(8, TimeUnit.SECONDS))
            var firstWatermark = -1L
            waitFor("first frame") {
                val l = s.acquire(token) ?: return@waitFor false
                try { firstWatermark = l.meta(0).watermarkNs; true } finally { l.close() }
            }
            advance(s, clock, 14_000)
            var secondWatermark = -1L
            waitFor("later frame") {
                val l = s.acquire(token) ?: return@waitFor false
                try { secondWatermark = l.meta(0).watermarkNs; true } finally { l.close() }
            }
            assertTrue("Frames must keep moving", secondWatermark > firstWatermark)
            release.countDown()
            advance(s, clock, 24_000)
            waitFor("accepted 3") { a.stats.accepted == 3L }
            assertEquals(3L, a.stats.due)
            // All three windows are handed out and accepted: at the ~23 s
            // watermark no window is more than 12 s past its end.
            assertEquals(3L, a.stats.accepted)
            assertBalanced(a.stats, "blocked preparer")
        } finally {
            release.countDown()
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 14. D3: STOP and RESTART while the preparer is blocked ----------

    @Test fun stopWhilePreparerBlocksCancelsTheOldWindow() {
        blockedPreparerStopRestartCommon(Control.STOP)
    }

    @Test fun restartWhilePreparerBlocksCancelsTheOldWindow() {
        blockedPreparerStopRestartCommon(Control.RESTART)
    }

    private fun blockedPreparerStopRestartCommon(command: Control) {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val detectCalls = AtomicLong()
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
                EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w ->
                detectCalls.incrementAndGet()
                listOf(w.startNs + 3 * NS_PER_SECOND)
            })
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            // Window 0 (due at 10 s) blocks the preparer; window 1 (due at
            // 16 s) is queued.
            advance(s, clock, 17_000)
            assertTrue("Preparer must be running", entered.await(8, TimeUnit.SECONDS))
            waitFor("due 2") { a.stats.due == 2L }
            assertEquals("Detector must not run while blocked", 0L, detectCalls.get())
            assertEquals(Outcome.APPLIED, s.submit(command).await(3000))
            // The queued job of the old epoch is dropped, never prepared.
            waitFor("dropped 1") { a.stats.dropped == 1L }
            // RESTART has already started the new epoch; STOP needs a START.
            if (command == Control.STOP) start(s)
            release.countDown()
            // The blocked job of the old epoch finished its preparation in a
            // stale generation: cancelled after the gate, counted in dropped,
            // and the detector is never called for it.
            waitFor("dropped 2") { a.stats.dropped == 2L }
            // The new epoch behaves as in the existing stop/restart test.
            advance(s, clock, 41_000, anchorMs = 17_000)
            waitFor("accepted 3 in the new epoch") { a.stats.accepted == 3L }
            // due 5 = 2 old-epoch windows + 3 new-epoch ones; the balance is
            // 5 = accepted 3 + dropped 2.
            assertEquals(5L, a.stats.due)
            assertEquals(3L, a.stats.accepted)
            assertEquals(0L, a.stats.refused)
            // Only the three new-epoch windows ever reached the detector: the
            // old window's detector call would make it 4.
            assertEquals("Detector must never run for the old window", 3L, detectCalls.get())
            // ready 4 = the three accepted new-epoch windows plus the old
            // window, which had passed the gate before it was cancelled.
            assertEquals(4L, a.stats.ready)
            assertBalanced(a.stats, "blocked stop/restart")
        } finally {
            release.countDown()
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 15. D4: shutdown while the preparer is blocked ----------

    @Test fun shutdownWhilePreparerBlocksEndsTheThreadAndFreezesStats() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val detectCalls = AtomicLong()
        val analysisThread = arrayOfNulls<Thread>(1)
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                analysisThread[0] = Thread.currentThread()
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
                EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w ->
                detectCalls.incrementAndGet()
                listOf(w.startNs + 3 * NS_PER_SECOND)
            })
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            // Window 0 (due at 10 s) blocks the preparer.
            advance(s, clock, 12_000)
            assertTrue("Preparer must be running", entered.await(8, TimeUnit.SECONDS))
            // Shutdown completes with CLOSED without waiting for the blocked
            // preparation.
            val result = s.requestShutdown().await(3000)
            assertEquals(CloseOutcome.CLOSED, result.outcome)
            val frozen = a.stats
            release.countDown()
            val t = analysisThread[0]
            assertNotNull(t)
            t!!.join(5000)
            assertFalse("Analysis thread must end", t.isAlive)
            assertEquals("Detector must never run after shutdown", 0L, detectCalls.get())
            Thread.sleep(100)
            assertEquals(frozen, a.stats)
        } finally {
            release.countDown()
            s.requestShutdown().await(6000)
        }
    }

    // ---------- 16. D5: a gate-rejected claimed window ----------

    @Test fun rejectedWindowCountsRejectedAndNotReady() {
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                // Window 1 (start 6 s) is gate-rejected; the rest is prepared.
                if (start == 6_000_000_000L)
                    RejectedEcgWindow(start, EcgRejection.MISSING_SAMPLE, null)
                else
                    EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w -> listOf(w.startNs + 3 * NS_PER_SECOND) })
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("rejected 1 and accepted 2") {
                a.stats.rejected == 1L && a.stats.accepted == 2L
            }
            assertEquals(1L, a.stats.rejected)
            assertEquals(2L, a.stats.accepted)
            assertEquals(3L, a.stats.due)
            // The rejected window passed no gate: ready counts only the two
            // prepared windows.
            assertEquals(2L, a.stats.ready)
            assertBalanced(a.stats, "gate rejected")
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 17. D6: a throwing preparer fails one window only ----------

    @Test fun throwingPreparerFailsOneWindowAndKeepsTheAnalysis() {
        val calls = AtomicLong()
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                if (calls.incrementAndGet() == 1L) throw RuntimeException("boom")
                EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w -> listOf(w.startNs + 3 * NS_PER_SECOND) })
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("failed 1 and accepted 2") {
                a.stats.failed == 1L && a.stats.accepted == 2L
            }
            assertEquals(1L, a.stats.failed)
            assertEquals(2L, a.stats.ready)
            assertEquals(3L, a.stats.due)
            // A throw in the preparation is a failed window, not a disable.
            assertNull(a.stats.disabledReason)
            assertBalanced(a.stats, "throwing preparer")
            val state = s.status().state
            assertTrue("Session must survive", state == EngineState.RUNNING ||
                state == EngineState.ENDED)
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 18. D7: claimed windows are bit-equal to poll() windows ----------

    @Test fun claimedWindowsAreBitEqualToPollWindows() {
        // Same plan and same seed on both engines.
        val planP = plan()
        // A: a plain monitor on poll().
        val clockA = ManualClock()
        val engineA = SessionEngine(planP, clockA, 17)
        engineA.start()
        val monitorA = EcgWindowMonitor(engineA, "ecg")
        val pollWindows = mutableListOf<Pair<Long, EcgWindow>>()
        fun pollInto() {
            for (ev in monitorA.poll()) if (ev is Ready)
                pollWindows += ev.startNs to ev.window
        }
        var calls = 0
        while (engineA.status().state == EngineState.RUNNING) {
            check(++calls < 1_000_000) { "Did not drain" }
            clockA.advance(100_000_000L)
            while (engineA.tick(256)) check(++calls < 2_000_000)
            pollInto()
        }
        assertEquals(EngineState.ENDED, engineA.status().state)
        pollInto()
        // B: the same plan and seed through the claim-based analysis.
        val detected = CopyOnWriteArrayList<EcgWindow>()
        val a = EcgAnalysis("ecg", detector = { w -> detected += w; emptyList() })
        val clockB = ManualClock()
        val engineB = SessionEngine(planP, clockB, 17)
        a.bind(engineB)
        engineB.start()
        try {
            calls = 0
            while (engineB.status().state == EngineState.RUNNING) {
                check(++calls < 1_000_000) { "Did not drain" }
                clockB.advance(100_000_000L)
                while (engineB.tick(256)) check(++calls < 2_000_000)
                a.step(engineB)
                // Pace the replay with the worker: the whole replay runs in
                // milliseconds otherwise and windows could overflow the queue
                // of 2, making the test flaky.
                waitFor("detected catches up with due") {
                    detected.size.toLong() == a.stats.due
                }
            }
            while (engineB.tick(256)) check(++calls < 2_000_000)
            a.step(engineB)
            waitFor("detected catches up with due") {
                detected.size.toLong() == a.stats.due
            }
            waitFor("three windows detected") { detected.size == 3 }
            assertEquals("No window may overflow the queue", 0L, a.stats.queueFull)
            assertEquals(pollWindows.map { it.first }, detected.map { it.startNs })
            assertEquals(3, pollWindows.size)
            for (i in detected.indices) {
                val p = pollWindows[i].second
                val q = detected[i]
                assertEquals("firstSequence of window $i", p.firstSequence, q.firstSequence)
                assertEquals("endSequence of window $i", p.endSequence, q.endSequence)
                assertEquals("metrics of window $i", p.metrics, q.metrics)
                val pv = p.copyValues()
                val qv = q.copyValues()
                assertEquals(pv.size, qv.size)
                for (j in pv.indices)
                    assertEquals("value $j of window $i",
                        pv[j].toRawBits(), qv[j].toRawBits())
            }
        } finally {
            a.close()
        }
    }

    // ---------- 19. Stitching: a duplicate is merged and a lost beat recovered ----------

    @Test fun stitchingMergesDuplicateAndRecoversLostBeat() {
        // 23 s record: windows 0, 1, 2 with boundaries at 8 s and 14 s.
        // 7.990 / 8.010 s straddle the first boundary (duplicate), 14.010 /
        // 13.990 s the second one (lost beat).
        val a = EcgAnalysis("ecg") { w ->
            when (w.startNs) {
                0L -> listOf(t(7990))
                6_000_000_000L -> listOf(t(8010), t(14010))
                else -> listOf(t(13990))
            }
        }
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("accepted 3") { a.stats.accepted == 3L }
            assertEquals(2L, a.stats.stitchedEvents)
            assertEquals(1L, a.stats.stitchSuppressed)
            assertEquals(1L, a.stats.stitchRecovered)
            assertEquals(2L, a.stats.ownedDetections)
            assertEquals(
                listOf(
                    StitchedEcgEvent(t(7990), 0, 0, EcgEventBasis.AGREED, t(20)),
                    StitchedEcgEvent(t(14010), 1, 2, EcgEventBasis.AGREED, t(20)),
                ),
                events.map { it.second })
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 20. Stitching: a failure at the record end releases the held event ----------

    @Test fun failureAtTheRecordEndReleasesTheHeldEvent() {
        val a = EcgAnalysis("ecg") { w ->
            when (w.startNs) {
                6_000_000_000L -> listOf(t(13980))
                12_000_000_000L -> throw RuntimeException("boom")
                else -> emptyList()
            }
        }
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("failed 1 and stitched 1") {
                a.stats.failed == 1L && a.stats.stitchedEvents == 1L
            }
            // The held 13.980 s lies in the zone of the boundary at 14 s, whose
            // right neighbour (window 2) failed: the zone stays unobserved.
            assertEquals(
                listOf(
                    StitchedEcgEvent(
                        t(13980), 1, 1, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null),
                ),
                events.map { it.second })
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 21. Stitching: a gate-rejected window releases nothing in its span ----------

    @Test fun gateRejectedWindowReleasesNothingInItsSpan() {
        val a = EcgAnalysis("ecg",
            preparer = { snap, start ->
                // Window 1 (start 6 s) is gate-rejected, as in
                // rejectedWindowCountsRejectedAndNotReady.
                if (start == 6_000_000_000L)
                    RejectedEcgWindow(start, EcgRejection.MISSING_SAMPLE, null)
                else
                    EcgWindowPreparer.prepare(snap, start)
            },
            detector = { w ->
                when (w.startNs) {
                    0L -> listOf(t(7980), t(8020))
                    else -> listOf(t(13990), t(14020))
                }
            })
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("rejected 1 and accepted 2") {
                a.stats.rejected == 1L && a.stats.accepted == 2L
            }
            // 8.020 s and 13.990 s lie in the owned span of the unobserved
            // window 1: neither is released.
            assertEquals(
                listOf(
                    StitchedEcgEvent(
                        t(7980), 0, 0, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null),
                    StitchedEcgEvent(
                        t(14020), 2, 2, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null),
                ),
                events.map { it.second })
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 22. Stitching: late and queue-full windows release nothing ----------

    @Test fun lateAndQueueFullWindowsReleaseNothing() {
        val release = CountDownLatch(1)
        val a = EcgAnalysis("ecg") { w ->
            if (w.startNs == 0L) release.await(20, TimeUnit.SECONDS)
            listOf(w.startNs + t(3000), w.startNs + t(7990))
        }
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(40), clock, analysis = a)
        try {
            start(s)
            // 40 s record: windows 0..5. Window 0 blocks the worker; windows 1
            // and 2 fill the queue; window 3 (due when its full 10 s window is
            // committed, so at a watermark of 28 s, that is clock ~28.5 s:
            // the review said 28_000, which cannot reach that watermark) finds
            // the queue full. Window 0 expires. Nothing is released yet.
            advance(s, clock, 28_500)
            waitFor("queueFull 1 and expired 1") {
                a.stats.queueFull == 1L && a.stats.expired == 1L
            }
            assertTrue("Nothing may be released before the release",
                events.isEmpty())
            // Window 0's late result is refused and settles nothing (its index
            // was already settled as expired); windows 1 and 2 are accepted.
            release.countDown()
            waitFor("refused 1 and accepted 2") {
                a.stats.refused == 1L && a.stats.accepted == 2L
            }
            advance(s, clock, 41_000)
            waitFor("accepted 4") { a.stats.accepted == 4L }
            assertEquals(
                listOf(
                    StitchedEcgEvent(t(9000), 1, 1, EcgEventBasis.INTERIOR, null),
                    StitchedEcgEvent(t(13990), 1, 1, EcgEventBasis.NOT_AGREED, null),
                    StitchedEcgEvent(t(15000), 2, 2, EcgEventBasis.INTERIOR, null),
                    // In the zone of the boundary at 20 s, whose neighbour
                    // (window 3) was queue-full, hence unobserved.
                    StitchedEcgEvent(
                        t(19990), 2, 2, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null),
                    StitchedEcgEvent(t(27000), 4, 4, EcgEventBasis.INTERIOR, null),
                    StitchedEcgEvent(t(31990), 4, 4, EcgEventBasis.NOT_AGREED, null),
                    StitchedEcgEvent(t(33000), 5, 5, EcgEventBasis.INTERIOR, null),
                    // The last window has no right neighbour: window 6 does
                    // not exist.
                    StitchedEcgEvent(
                        t(37990), 5, 5, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null),
                ),
                events.map { it.second })
        } finally {
            release.countDown()
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 23. Stitching: an old-epoch result never reaches the new stitcher ----------

    @Test fun stopWhileDetectorBlocksReleasesNothingOfTheOldEpoch() {
        staleEpochStitchingCommon(Control.STOP, throwOldResult = false)
    }

    @Test fun restartWhileDetectorBlocksReleasesNothingOfTheOldEpoch() {
        staleEpochStitchingCommon(Control.RESTART, throwOldResult = false)
    }

    @Test fun stopWithThrowingOldDetectorReleasesNothingOfTheOldEpoch() {
        staleEpochStitchingCommon(Control.STOP, throwOldResult = true)
    }

    @Test fun restartWithThrowingOldDetectorReleasesNothingOfTheOldEpoch() {
        staleEpochStitchingCommon(Control.RESTART, throwOldResult = true)
    }

    private fun staleEpochStitchingCommon(command: Control, throwOldResult: Boolean) {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val blocked = AtomicBoolean(true)
        // The detector blocks only on its first call for start 6 s (window 1
        // of the old epoch); every other call returns normally.
        val a = EcgAnalysis("ecg") { w ->
            if (w.startNs == 6_000_000_000L && blocked.compareAndSet(true, false)) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
                if (throwOldResult) throw RuntimeException("old epoch")
            }
            listOf(w.startNs + t(3000), w.startNs + t(7990))
        }
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            // Window 0 is accepted: 3.000 s is released, 7.990 s is held for
            // the neighbour window 1, which blocks the worker.
            advance(s, clock, 17_000)
            waitFor("accepted 1") { a.stats.accepted == 1L }
            assertTrue("Blocked detector call must be entered",
                entered.await(8, TimeUnit.SECONDS))
            assertEquals(
                listOf(
                    StitchedEcgEvent(t(3000), 0, 0, EcgEventBasis.INTERIOR, null)),
                events.map { it.second })
            assertEquals(Outcome.APPLIED, s.submit(command).await(3000))
            // RESTART has already started the new epoch; STOP needs a START.
            if (command == Control.STOP) start(s)
            // The old result arrives first as refused (or failed) and must
            // release nothing: the list still has one entry.
            release.countDown()
            if (throwOldResult) waitFor("failed 1") { a.stats.failed == 1L }
            else waitFor("refused 1") { a.stats.refused == 1L }
            assertEquals("Only 3.000 may be released before the advance", 1, events.size)
            advance(s, clock, 41_000, anchorMs = 17_000)
            // accepted 4: window 0 of the old epoch plus windows 0..2 of the
            // new one.
            waitFor("accepted 4") { a.stats.accepted == 4L }
            val oldEpoch = events[0].first
            assertEquals("The old epoch must have exactly one entry",
                listOf(oldEpoch), events.filter { it.first == oldEpoch }.map { it.first })
            val newEntries = events.filter { it.first != oldEpoch }.map { it.second }
            assertEquals(
                listOf(
                    StitchedEcgEvent(t(3000), 0, 0, EcgEventBasis.INTERIOR, null),
                    StitchedEcgEvent(t(7990), 0, 0, EcgEventBasis.NOT_AGREED, null),
                    StitchedEcgEvent(t(9000), 1, 1, EcgEventBasis.INTERIOR, null),
                    StitchedEcgEvent(t(13990), 1, 1, EcgEventBasis.NOT_AGREED, null),
                    StitchedEcgEvent(t(15000), 2, 2, EcgEventBasis.INTERIOR, null),
                    StitchedEcgEvent(
                        t(19990), 2, 2, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null),
                ),
                newEntries)
            assertTrue("The new epoch must be larger than the old one",
                newEntries.isNotEmpty() && events.last().first > oldEpoch)
            assertBalanced(a.stats, "stale epoch stitching $command throw=$throwOldResult")
        } finally {
            release.countDown()
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 24. Stitching: close releases nothing pending ----------

    @Test fun closeReleasesNothingPending() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val blocked = AtomicBoolean(true)
        val detectorThread = arrayOfNulls<Thread>(1)
        // The same detector as in the stale-epoch tests, returning normally.
        val a = EcgAnalysis("ecg") { w ->
            detectorThread[0] = Thread.currentThread()
            if (w.startNs == 6_000_000_000L && blocked.compareAndSet(true, false)) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
            listOf(w.startNs + t(3000), w.startNs + t(7990))
        }
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 17_000)
            waitFor("accepted 1") { a.stats.accepted == 1L }
            assertTrue("Blocked detector call must be entered",
                entered.await(8, TimeUnit.SECONDS))
            // The held 7.990 s is discarded by the close and never released.
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(3000).outcome)
            val frozen = a.stats
            release.countDown()
            val th = detectorThread[0]
            assertNotNull(th)
            th!!.join(5000)
            assertFalse("Analysis thread must end", th.isAlive)
            Thread.sleep(100)
            assertEquals("Stats must not change after the close", frozen, a.stats)
            assertEquals(
                listOf(
                    StitchedEcgEvent(t(3000), 0, 0, EcgEventBasis.INTERIOR, null)),
                events.map { it.second })
        } finally {
            release.countDown()
            s.requestShutdown().await(6000)
        }
    }

    // ---------- 25. Stitching: an internal failure releases nothing pending ----------

    @Test fun internalFailureReleasesNothingPending() {
        // The "evil" list of internalFailureDisablesOnlyTheAnalysis: reading
        // it on the owner thread throws and disables the analysis.
        fun evil(): List<Long> = object : List<Long> by emptyList<Long>() {
            override fun iterator(): MutableIterator<Long> =
                throw UnsupportedOperationException("boom")
        }
        val a = EcgAnalysis("ecg") { w ->
            if (w.startNs == 6_000_000_000L) evil()
            else listOf(t(3000), t(7990))
        }
        val events = CopyOnWriteArrayList<Pair<Long, StitchedEcgEvent>>()
        a.stitchListener = { epoch, list -> list.forEach { events += epoch to it } }
        val clock = Clock()
        val s = ReplaySession(plan(), clock, analysis = a)
        try {
            start(s)
            advance(s, clock, 24_000)
            waitFor("disabled") { a.stats.disabledReason != null }
            // The held 7.990 s of window 0 is discarded by the internal
            // failure and never released.
            assertEquals(
                listOf(
                    StitchedEcgEvent(t(3000), 0, 0, EcgEventBasis.INTERIOR, null)),
                events.map { it.second })
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }

    // ---------- 26. R2: a live session, with and without a display filter ----------

    @Test fun r2LiveSessionGivesTheSameAnalysisWithAndWithoutAFilter() {
        // One DROP in chunk 3 (a 100 ms chunk of 36 or 37 samples): the
        // missing slot refuses window 0 (start 0 s) at the gate.
        val faults = listOf(Fault("ecg", 3, FaultKind.DROP))
        data class Run(
            val windows: List<List<Long>>,   // raw value bits of every window seen
            val outputs: List<List<Long>>,   // what the detector returned per window
            val refusals: List<String>,      // gate refusals, in order
            val accepted: Long,
            val rejected: Long,
            val owned: Long,
        )
        fun run(filtered: Boolean): Run {
            val windows = CopyOnWriteArrayList<List<Long>>()
            val outputs = CopyOnWriteArrayList<List<Long>>()
            val refusals = CopyOnWriteArrayList<String>()
            val a = EcgAnalysis("ecg",
                preparer = { snap, start ->
                    val r = EcgWindowPreparer.prepare(snap, start)
                    if (r is RejectedEcgWindow) refusals += "$start:${r.reason}"
                    r
                },
                detector = { w ->
                    val v = w.copyValues()
                    windows += v.map { it.toRawBits() }
                    // A fake model: one number over all samples of the window
                    // (their sum, as bits), mapped into the owned span so the
                    // detection stays inside the window.
                    val det = w.startNs + 3 * NS_PER_SECOND +
                        v.sum().toRawBits() % NS_PER_SECOND
                    outputs += listOf(det)
                    listOf(det)
                })
            val clock = Clock()
            val s = ReplaySession(plan(), clock, seed = 17, faults = faults, analysis = a)
            try {
                if (filtered) {
                    // 0.5 Hz high-pass on the ECG channel, before START.
                    val hp = listOf(FilterStage(Response.HIGH_PASS, 0.5))
                    assertEquals(Outcome.APPLIED,
                        s.setDisplayFilters(mapOf("ecg" to hp)).await(3000))
                }
                start(s)
                // 23 s record: windows 0, 1, 2 are due; window 0 carries the
                // dropped slot and is refused: accepted 2, refused 1.
                advance(s, clock, 24_000)
                waitFor("due 3, accepted 2, refused 1") {
                    a.stats.due == 3L && a.stats.accepted == 2L && a.stats.rejected == 1L
                }
                assertBalanced(a.stats, "R2 filtered=$filtered")
                return Run(windows.toList(), outputs.toList(), refusals.toList(),
                    a.stats.accepted, a.stats.rejected, a.stats.ownedDetections)
            } finally {
                assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
            }
        }
        val plain = run(false)
        val filtered = run(true)
        assertTrue("At least one window must be analysed in each run",
            plain.accepted >= 1 && filtered.accepted >= 1)
        assertTrue("The DROP fault must refuse a window", plain.refusals.isNotEmpty())
        assertEquals("The same refusals", plain.refusals, filtered.refusals)
        // The same windows, in the same order, with bit-identical samples.
        assertEquals("The same windows", plain.windows, filtered.windows)
        // The same analysis results, as the outputs of the detector.
        assertEquals("The same outputs", plain.outputs, filtered.outputs)
        assertEquals("The same accepted count", plain.accepted, filtered.accepted)
        assertEquals("The same rejected count", plain.rejected, filtered.rejected)
        assertEquals("The same owned detections", plain.owned, filtered.owned)
    }
}
