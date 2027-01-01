package dev.sweepwave.poc.analysis

import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.SessionEngine
import dev.sweepwave.poc.store.TraceSnapshot
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Blocking detector: returns detection times in ns on the session timeline,
 * may throw. Called on the analysis thread only, never on the owner thread.
 */
fun interface EcgDetector {
    fun detect(window: EcgWindow): List<Long>
}

/**
 * Counters of one [EcgAnalysis]. Counters are totals over the whole session,
 * over all epochs. Invariant after every finished step, while nothing is
 * still queued or running:
 * `due == accepted + refused + failed + rejected + queueFull + dropped`, i.e.
 * due = accepted + refused + failed + rejected + queueFull + dropped + (still
 * queued or running). [ready] counts the windows that passed the gate once,
 * when their result is drained: success, detector failure and cancelled after
 * the gate all count; a failure inside the preparer does not. [expired] counts
 * monitor events and OVERLAPS [refused], [failed] and [queueFull], because an
 * unanswered ticket expires later; it also counts windows already late at
 * claim time, which are not in [due]. [ownedDetections] is an engineering
 * count: it is NOT a beat count (a beat at a window boundary can be counted
 * twice or lost) and must not be shown as one.
 */
data class EcgAnalysisStats(
    val ready: Long = 0,
    val rejected: Long = 0,
    val expired: Long = 0,
    val accepted: Long = 0,
    val refused: Long = 0,
    val failed: Long = 0,
    val queueFull: Long = 0,
    val dropped: Long = 0,
    val ownedDetections: Long = 0,
    val steps: Long = 0,
    val stepNsTotal: Long = 0,
    val stepNsMax: Long = 0,
    val windowSteps: Long = 0,
    val windowStepNsTotal: Long = 0,
    val disabledReason: String? = null,
    val due: Long = 0,
    val prepareNsTotal: Long = 0,
    val prepareNsMax: Long = 0,
    val windowStepNsMax: Long = 0,
    /**
     * Stitching counters, engineering counts over all epochs, not beat
     * counts: [stitchedEvents] counts the final released events of
     * EcgEventStitcher, and events still pending at a discard (STOP, ERROR,
     * a new epoch, close or an internal failure) are in none of the three.
     */
    val stitchedEvents: Long = 0,
    val stitchSuppressed: Long = 0,
    val stitchRecovered: Long = 0,
)

/**
 * Internal result of one finished worker job; no engine or monitor.
 * [prepareNs] is the worker's measured time of the preparer call, null when
 * the preparer threw (the call never finished) or never ran. [gatePassed] on a
 * [Cancelled] says whether the window had passed the gate before the job went
 * stale.
 */
private sealed interface JobResult {
    class Success(val ticket: EcgWindowTicket, val times: List<Long>, val prepareNs: Long) : JobResult
    class GateRejected(val ticket: EcgWindowTicket, val prepareNs: Long) : JobResult
    class Failure(val ticket: EcgWindowTicket, val prepareNs: Long?) : JobResult
    class Cancelled(val gatePassed: Boolean, val prepareNs: Long?) : JobResult
}

/**
 * Experimental engineering constant: the stitching match distance M = 40 ms,
 * chosen on the development records, see docs/ecg-event-stitching.md.
 */
internal const val ECG_STITCH_MATCH_NS: Long = 40_000_000L

/**
 * One queued unit of work: a claimed window and the generation it belongs to.
 * [snapshot] is taken out of the job before the preparer runs, so no path
 * keeps it while the preparation or the detector runs.
 */
private class Job(val ticket: EcgWindowTicket, private var snapshot: TraceSnapshot?, val generation: Long) {
    /** Removes and returns the snapshot; the job never holds it again. */
    fun takeSnapshot(): TraceSnapshot =
        checkNotNull(snapshot) { "Job snapshot already taken" }
            .also { snapshot = null }
}

/**
 * Bounded, opt-in detector pipeline for one ECG channel of one ReplaySession.
 * Experimental, not for diagnosis, no alarm: opt-in only, and a session
 * without one behaves exactly as before. [bind] once per instance, [step] on
 * the owner thread only, [close] on shutdown.
 *
 * The owner only copies the retained history of one channel: [step] claims due
 * windows from the monitor, which hands out one detached [TraceSnapshot] per
 * claim, and offers every due window to the worker's bounded queue (of 2) with
 * a non-blocking offer; a full queue counts queueFull. Gating (the window
 * preparation), resampling and the detector all run on the one daemon analysis
 * thread, never on the owner. [step] never throws: any Throwable permanently
 * disables the analysis (see [EcgAnalysisStats.disabledReason]) and shuts it
 * down like [close]. A throw inside the preparation is now only a failed
 * window, counted in [EcgAnalysisStats.failed]; it no longer disables the
 * analysis. The session is never affected.
 *
 * Every finished window result is settled once in an [EcgEventStitcher] on the
 * owner thread, which releases boundary-zone events per the frozen protocol in
 * docs/ecg-event-stitching.md; pending events are discarded on STOP, ERROR, a
 * new epoch, close and an internal failure, and nothing of an old epoch is
 * released afterwards.
 */
class EcgAnalysis internal constructor(
    val channelId: String,
    private val preparer: (TraceSnapshot, Long) -> EcgWindowResult,
    private val detector: EcgDetector,
) {

    constructor(channelId: String, detector: EcgDetector) :
        this(channelId, EcgWindowPreparer::prepare, detector)

    /** Immutable snapshot, published at the end of every step. */
    @Volatile
    var stats: EcgAnalysisStats = EcgAnalysisStats()
        private set

    /**
     * Tests only: set before the session starts, called on the owner thread
     * with the epoch and the non-empty list of events released by one settle.
     */
    internal var stitchListener: ((Long, List<StitchedEcgEvent>) -> Unit)? = null

    private val bound = AtomicBoolean(false)
    private var monitor: EcgWindowMonitor? = null
    private var lastEpoch: Long? = null

    /** Owner-confined stitcher of the current epoch; null outside a live epoch. */
    private var stitcher: EcgEventStitcher? = null
    private var stitchFirstOffsetNs: Long = 0
    private var stitchWindowCount: Long = 0

    private var readyTotal = 0L
    private var rejectedTotal = 0L
    private var expiredTotal = 0L
    private var acceptedTotal = 0L
    private var refusedTotal = 0L
    private var failedTotal = 0L
    private var queueFullTotal = 0L
    private var droppedTotal = 0L
    private var ownedDetectionsTotal = 0L
    private var stepsTotal = 0L
    private var stepNsTotal = 0L
    private var stepNsMax = 0L
    private var windowStepsTotal = 0L
    private var windowStepNsTotal = 0L
    private var dueTotal = 0L
    private var prepareNsTotal = 0L
    private var prepareNsMax = 0L
    private var windowStepNsMax = 0L
    private var stitchedEventsTotal = 0L
    private var stitchSuppressedTotal = 0L
    private var stitchRecoveredTotal = 0L

    private val jobs = ArrayBlockingQueue<Job>(2)
    private val results = ConcurrentLinkedQueue<JobResult>()

    @Volatile private var closed = false
    @Volatile private var worker: Thread? = null
    private var disabled: String? = null

    /**
     * Written by the owner only. Every job carries the value current at its
     * creation; a job whose generation no longer matches was invalidated by a
     * STOP, ERROR, a new epoch or a shutdown and must not reach the detector.
     */
    @Volatile
    private var generation = 0L

    /**
     * Creates the monitor for [engine]. An unknown channel id throws
     * [IllegalArgumentException]; a second bind, to any session, throws
     * [IllegalStateException]. A bind that failed because of the channel id
     * may be tried again.
     */
    internal fun bind(engine: SessionEngine) {
        check(bound.compareAndSet(false, true)) { "EcgAnalysis is already bound" }
        monitor = try {
            EcgWindowMonitor(engine, channelId)
        } catch (t: Throwable) {
            bound.set(false)
            throw t
        }
        // The stitcher grid: same starts as EcgWindowMonitor.dueStart, the
        // count of k >= 0 whose full window fits inside the recorded coverage.
        val timeline = engine.plan.channels.first { it.id == channelId }.timeline
        stitchFirstOffsetNs = timeline.firstOffsetNs
        val room = timeline.coverageEndNs - timeline.firstOffsetNs - WINDOW_NS
        stitchWindowCount = if (room < 0) 0 else room / WINDOW_STRIDE_NS + 1
    }

    /**
     * Owner thread only, once per owner tick. Never throws, not even an
     * Error: any Throwable disables the analysis and shuts it down like
     * [close]. After close or disable it returns immediately. The owner only
     * claims and drains here; preparation and detection run on the analysis
     * thread.
     */
    internal fun step(engine: SessionEngine) {
        if (closed || disabled != null) return
        val t0 = System.nanoTime()
        try {
            val m = monitor ?: return
            val status = engine.status()
            // 1. STOP, ERROR or a new epoch: invalidate every queued and
            //    running job of the old epoch by bumping the generation, then
            //    drop the queued ones; their spans end up unobserved.
            if (status.state == EngineState.STOPPED || status.state == EngineState.ERROR ||
                status.epoch != lastEpoch) {
                generation++
                drainQueueToDropped()
                lastEpoch = status.epoch
                // One stitcher per epoch: discard the old one, and create a
                // fresh one only in a live state.
                stitcher = null
                if (status.state != EngineState.STOPPED && status.state != EngineState.ERROR) {
                    stitcher = EcgEventStitcher(
                        stitchFirstOffsetNs, stitchWindowCount, ECG_STITCH_MATCH_NS)
                }
            }
            // 2. Finished worker results, drained by the owner only. A
            //    failure is NOT submitted: the span stays unobserved, which is
            //    not "no detections".
            while (true) {
                val r = results.poll() ?: break
                when (r) {
                    is JobResult.Success -> {
                        readyTotal++
                        countPrepareNs(r.prepareNs)
                        val submitted = m.submit(r.ticket, r.times)
                        if (submitted is Accepted) {
                            acceptedTotal++
                            ownedDetectionsTotal += submitted.detectionTimesNs.size
                            settle(submitted.epoch, submitted.index,
                                submitted.detectionTimesNs + submitted.outsideTimesNs)
                        } else {
                            refusedTotal++
                            settle(r.ticket.epoch, r.ticket.index, null)
                        }
                    }
                    is JobResult.GateRejected -> {
                        countPrepareNs(r.prepareNs)
                        if (m.reject(r.ticket) == null) rejectedTotal++ else refusedTotal++
                        settle(r.ticket.epoch, r.ticket.index, null)
                    }
                    is JobResult.Failure -> {
                        r.prepareNs?.let { countPrepareNs(it); readyTotal++ }
                        failedTotal++
                        settle(r.ticket.epoch, r.ticket.index, null)
                    }
                    is JobResult.Cancelled -> {
                        r.prepareNs?.let { countPrepareNs(it) }
                        if (r.gatePassed) readyTotal++
                        droppedTotal++
                    }
                }
            }
            // 3. Claim due windows. Each Due is offered to the job queue
            //    without blocking, a full queue counts queueFull. The owner
            //    keeps no snapshot beyond the queued job itself.
            val claim = m.claim()
            for (ev in claim.expired) {
                expiredTotal++
                settle(ev.epoch, ev.index, null)
            }
            if (claim.due.isNotEmpty()) {
                dueTotal += claim.due.size
                ensureWorker()
                for (d in claim.due) {
                    if (!jobs.offer(Job(d.ticket, d.snapshot, generation))) {
                        queueFullTotal++
                        settle(d.ticket.epoch, d.ticket.index, null)
                    }
                }
            }
            // 4. Timing of the whole step.
            stepsTotal++
            val elapsed = System.nanoTime() - t0
            stepNsTotal += elapsed
            if (elapsed > stepNsMax) stepNsMax = elapsed
            if (claim.due.isNotEmpty()) {
                windowStepsTotal++
                windowStepNsTotal += elapsed
                if (elapsed > windowStepNsMax) windowStepNsMax = elapsed
            }
            publish()
        } catch (t: Throwable) {
            disabled = (t.javaClass.simpleName + ": " + (t.message ?: "")).take(160)
            closeInternal()
        }
    }

    /**
     * Settles one window index in the stitcher; [times] null means the window
     * is unobserved. Returns at once when there is no stitcher or when
     * [epoch] is not the last seen epoch: that is what keeps the result of an
     * old epoch away from the new stitcher. The stitcher itself ignores a
     * second outcome of the same index, so nothing is tracked here.
     */
    private fun settle(epoch: Long, index: Long, times: List<Long>?) {
        val st = stitcher ?: return
        if (epoch != lastEpoch) return
        val releasedBefore = st.released
        val suppressedBefore = st.suppressed
        val recoveredBefore = st.recovered
        val released = if (times != null)
            st.settleObserved(index, times) else st.settleUnobserved(index)
        stitchedEventsTotal += st.released - releasedBefore
        stitchSuppressedTotal += st.suppressed - suppressedBefore
        stitchRecoveredTotal += st.recovered - recoveredBefore
        if (released.isNotEmpty()) stitchListener?.invoke(epoch, released)
    }

    /** Owner-confined accounting of one finished preparer call. */
    private fun countPrepareNs(ns: Long) {
        prepareNsTotal += ns
        if (ns > prepareNsMax) prepareNsMax = ns
    }

    /**
     * Idempotent, never throws, never blocks, never joins the analysis
     * thread. Queued jobs are removed (counted in dropped when called on the
     * owner thread, which it is) and the generation is bumped so a running job
     * ends up cancelled; the thread is told to end. A preparation or detector
     * call already running is left to finish and its result is thrown away.
     */
    internal fun close() {
        if (closed) return
        closeInternal()
    }

    private fun closeInternal() {
        closed = true
        generation++
        drainQueueToDropped()
        // An internal failure takes this path too: nothing is released of
        // what is still pending.
        stitcher = null
        worker?.interrupt()
        // Publish once so dropped jobs of a shutdown are visible in stats.
        publish()
    }

    private fun drainQueueToDropped() {
        while (jobs.poll() != null) droppedTotal++
    }

    private fun publish() {
        stats = EcgAnalysisStats(
            ready = readyTotal, rejected = rejectedTotal, expired = expiredTotal,
            accepted = acceptedTotal, refused = refusedTotal, failed = failedTotal,
            queueFull = queueFullTotal, dropped = droppedTotal,
            ownedDetections = ownedDetectionsTotal,
            steps = stepsTotal, stepNsTotal = stepNsTotal, stepNsMax = stepNsMax,
            windowSteps = windowStepsTotal, windowStepNsTotal = windowStepNsTotal,
            disabledReason = disabled,
            due = dueTotal, prepareNsTotal = prepareNsTotal, prepareNsMax = prepareNsMax,
            windowStepNsMax = windowStepNsMax,
            stitchedEvents = stitchedEventsTotal, stitchSuppressed = stitchSuppressedTotal,
            stitchRecovered = stitchRecoveredTotal,
        )
    }

    /** Creates the one analysis thread on the first Due; never more than one. */
    private fun ensureWorker() {
        if (worker == null) {
            val t = Thread({ runWorker() }, "sweepwave-ecg-analysis")
            t.isDaemon = true
            t.priority = Thread.MIN_PRIORITY
            worker = t
            t.start()
        }
    }

    private fun runWorker() {
        while (!closed) {
            val job = try {
                jobs.take()
            } catch (_: InterruptedException) {
                // An interrupt while a job ran must not be lost:
                // check the flag before every take().
                if (closed) return
                continue
            }
            if (closed) return
            val result = try {
                val ticket = job.ticket
                val gen = job.generation
                if (gen != generation) {
                    // Stale before any preparation: cancelled, never prepared.
                    JobResult.Cancelled(false, null)
                } else {
                    // The snapshot is taken out of the job before the
                    // preparer runs, so no path keeps it while the detector
                    // runs (about a second).
                    val t0 = System.nanoTime()
                    val prepared = preparer(job.takeSnapshot(), ticket.startNs)
                    val prepareNs = System.nanoTime() - t0
                    when (prepared) {
                        is RejectedEcgWindow -> JobResult.GateRejected(ticket, prepareNs)
                        is EcgWindow -> {
                            if (closed || gen != generation) {
                                JobResult.Cancelled(true, prepareNs)
                            } else try {
                                // No generation check after detect: an old
                                // result must still reach submit() on the
                                // owner and be counted as refused.
                                JobResult.Success(ticket, detector.detect(prepared), prepareNs)
                            } catch (t: Throwable) {
                                if (closed) return
                                JobResult.Failure(ticket, prepareNs)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (closed) return
                JobResult.Failure(job.ticket, null)
            }
            results.add(result)
        }
    }
}