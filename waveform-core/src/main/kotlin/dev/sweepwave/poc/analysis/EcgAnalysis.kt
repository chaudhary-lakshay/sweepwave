package dev.sweepwave.poc.analysis

import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.SessionEngine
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
 * `ready == accepted + refused + failed + queueFull + dropped`, i.e. ready =
 * accepted + refused + failed + queueFull + dropped + (still queued or
 * running). [expired] counts monitor events and OVERLAPS [refused], [failed]
 * and [queueFull], because an unanswered ticket expires later.
 * [ownedDetections] is an engineering count: it is NOT a beat count (a beat at
 * a window boundary can be counted twice or lost) and must not be shown as
 * one.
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
)

/** Internal result of one finished detector job; no engine or monitor. */
private sealed interface JobResult {
    class Success(val ticket: EcgWindowTicket, val times: List<Long>) : JobResult
    object Failure : JobResult
}

/**
 * Bounded, opt-in detector pipeline for one ECG channel of one ReplaySession.
 * Experimental, not for diagnosis, no alarm: opt-in only, and a session
 * without one behaves exactly as before. [bind] once per instance, [step] on
 * the owner thread only, [close] on shutdown. The window preparation
 * (resampling inside the monitor poll) runs on the owner thread; the detector
 * does not: it runs on one daemon analysis thread. [step] never throws: any
 * Throwable permanently disables the analysis (see
 * [EcgAnalysisStats.disabledReason]) and shuts it down like [close]; the
 * session is never affected.
 */
class EcgAnalysis(val channelId: String, private val detector: EcgDetector) {

    /** Immutable snapshot, published at the end of every step. */
    @Volatile
    var stats: EcgAnalysisStats = EcgAnalysisStats()
        private set

    private val bound = AtomicBoolean(false)
    private var monitor: EcgWindowMonitor? = null
    private var lastEpoch: Long? = null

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

    private val jobs = ArrayBlockingQueue<Ready>(2)
    private val results = ConcurrentLinkedQueue<JobResult>()

    @Volatile private var closed = false
    @Volatile private var worker: Thread? = null
    private var disabled: String? = null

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
    }

    /**
     * Owner thread only, once per owner tick. Never throws, not even an
     * Error: any Throwable disables the analysis and shuts it down like
     * [close]. After close or disable it returns immediately.
     */
    internal fun step(engine: SessionEngine) {
        if (closed || disabled != null) return
        val t0 = System.nanoTime()
        try {
            val m = monitor ?: return
            val status = engine.status()
            // 1. STOP, ERROR or a new epoch: drop queued jobs that have not
            //    started yet; their spans end up unobserved.
            if (status.state == EngineState.STOPPED || status.state == EngineState.ERROR ||
                status.epoch != lastEpoch) {
                drainQueueToDropped()
                lastEpoch = status.epoch
            }
            // 2. Finished detector results. A failure is NOT submitted: the
            //    span stays unobserved, which is not "no detections".
            while (true) {
                val r = results.poll() ?: break
                when (r) {
                    is JobResult.Success -> {
                        val submitted = m.submit(r.ticket, r.times)
                        if (submitted is Accepted) {
                            acceptedTotal++
                            ownedDetectionsTotal += submitted.detectionTimesNs.size
                        } else refusedTotal++
                    }
                    is JobResult.Failure -> failedTotal++
                }
            }
            // 3. Poll the monitor; Ready goes to the job queue without
            //    blocking, a full queue counts queueFull.
            var sawWindow = false
            for (ev in m.poll()) {
                when (ev) {
                    is Ready -> {
                        readyTotal++
                        sawWindow = true
                        ensureWorker()
                        if (!jobs.offer(ev)) queueFullTotal++
                    }
                    is Rejected -> {
                        rejectedTotal++
                        sawWindow = true
                    }
                    is Expired -> expiredTotal++
                }
            }
            // 4. Timing of the whole step.
            stepsTotal++
            val elapsed = System.nanoTime() - t0
            stepNsTotal += elapsed
            if (elapsed > stepNsMax) stepNsMax = elapsed
            if (sawWindow) {
                windowStepsTotal++
                windowStepNsTotal += elapsed
            }
            publish()
        } catch (t: Throwable) {
            disabled = (t.javaClass.simpleName + ": " + (t.message ?: "")).take(160)
            closeInternal()
        }
    }

    /**
     * Idempotent, never throws, never blocks, never joins the analysis
     * thread. Queued jobs are removed (counted in dropped when called on the
     * owner thread, which it is); the thread is told to end. A detector call
     * already running is left to finish and its result is thrown away.
     */
    internal fun close() {
        if (closed) return
        closeInternal()
    }

    private fun closeInternal() {
        closed = true
        drainQueueToDropped()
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
        )
    }

    /** Creates the one analysis thread on the first Ready; never more than one. */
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
                // An interrupt while the detector ran must not be lost:
                // check the flag before every take().
                if (closed) return
                continue
            }
            if (closed) return
            val result = try {
                JobResult.Success(job.ticket, detector.detect(job.window))
            } catch (t: Throwable) {
                if (closed) return
                JobResult.Failure
            }
            results.add(result)
        }
    }
}