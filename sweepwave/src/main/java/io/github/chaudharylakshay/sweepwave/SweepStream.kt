package io.github.chaudharylakshay.sweepwave

import android.graphics.Color
import android.util.Log
import kotlinx.coroutines.*
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * FIFO-scrolling waveform data source — adapted from a FIFO-scrolling reference design.
 *
 * Architecture:
 *   - feed(value): thread-safe enqueue via ConcurrentLinkedQueue (called from BLE thread)
 *   - pump(): called by ticker (Dispatchers.Default coroutine)
 *       → dequeues with 750ms delay → applies processor → appends to FIFO legacy chart series
 *
 * Rendering mode: FIFO scrolling with real-system-time timestamps.
 * Y-axis is set once via attach() and not touched per frame.
 */
open class SweepStream {

    companion object {
        /**
         * Shared sweep origin (calibrated wall-clock ms) across ALL waveform instances.
         * Set once by the first sample of whichever stream renders first. X positions are
         * computed as (calibratedTs - sweepOriginMs) % windowMs so every sweep starts at
         * x≈0 (the left edge / reference line — bug 1) and ECG/RESP/PPG share one timeline
         * instead of each landing at an arbitrary wall-clock phase (bug 2). 0.0 = unset.
         * Persists across per-stream resets so a single stream's alarm/gap reset does not
         * desync the others; only a full teardown re-anchors it.
         */
        @Volatile @JvmStatic var sweepOriginMs: Double = 0.0

        /**
         * Left-edge inset (dp) for the sweep origin so the waveform starts at the ECG reference
         * line rather than the plot's left border. Matches a 12dp
         * marginStart + 3dp width in the host layout; applied to all streams to keep their
         * starts aligned.
         */
        const val START_GUTTER_DP = 15f

        /**
         * Map a calibrated wall-clock timestamp to an X position within the sweep window,
         * anchored to the shared [sweepOriginMs] (set lazily by the first call). Pure logic,
         * extracted so the sweep-start (bug 1) and shared-timeline (bug 2) behavior is unit
         * testable without any chart-library or Android types. Returns a value in [0, windowMs).
         */
        @JvmStatic
        fun phaseX(calibratedTs: Double, windowMs: Double): Double {
            if (windowMs <= 0.0) return 0.0
            var origin = sweepOriginMs
            if (origin <= 0.0) {
                origin = calibratedTs
                sweepOriginMs = origin
            }
            val rel = calibratedTs - origin
            return if (rel < 0.0) {
                ((calibratedTs % windowMs) + windowMs) % windowMs
            } else {
                rel % windowMs
            }
        }

        /**
         * How many points to evict from the FRONT (oldest) of the retained series so the kept set
         * spans no more than [maxSpanMs] of SENSOR time (relative to [newestTs]).
         *
         * This is the fix for the sweep-overlap bug: x positions are sweep-MODDED time
         * (calibratedTs % windowMs) but eviction used to be a fixed FIFO COUNT. After a BLE gap
         * shorter than one window (so [feed]'s full reset never fires), the new sweep head
         * jumps forward while the count-based FIFO still holds the pre-gap tail — the retained set
         * then spans MORE than one window of time, so two points land a full window apart and
         * share an x: the previous trace lingers AHEAD of the head ("two lines at the same spot"),
         * clearing only once the stale points eventually churn out. Capping the retained sensor-time
         * span below one window makes a shared-x impossible by construction and self-heals after a
         * gap. Pure/ordered-oldest-first so it's unit-testable like [phaseX].
         */
        @JvmStatic
        fun evictCount(orderedOldestFirst: Iterable<Double>, newestTs: Double, maxSpanMs: Double): Int {
            var drop = 0
            for (ts in orderedOldestFirst) {
                if (newestTs - ts > maxSpanMs) drop++ else break
            }
            return drop
        }

        /**
         * Sensor-time gap (ms) above which the trace pen-lifts (NaN) instead of bridging.
         * At/below it, consecutive real samples are connected by the renderer's own straight
         * line (free linear interpolation) so a far sensor's dropped BLE packets read as a
         * continuous trace, not a disconnected/stuttery one. Floor = 3x sample period (a
         * jitter guard for very slow streams); [bridgeCeilingMs] is the clinical ceiling.
         * Genuine multi-second dropouts stay above the ceiling and still break the trace.
         * Pure/testable like [phaseX]/[evictCount].
         */
        @JvmStatic
        fun penLiftThresholdMs(samplingRate: Int, bridgeCeilingMs: Double): Double =
            maxOf((if (samplingRate > 0) 1000.0 / samplingRate else 40.0) * 3.0, bridgeCeilingMs)

        // Paced-drain (leaky-bucket) tuning. The drain releases at most a per-tick budget of
        // samples = rate * elapsed * DRAIN_CATCHUP, so a late/bursty BLE delivery meters out across
        // ticks (smooth sweep advance) instead of dumping in one tick (freeze-then-jump). CATCHUP>1
        // so a backlog still clears faster than real time; > ~1.3 also guards against starving at
        // low frame rates. DRAIN_MAX_TICK_MS caps the elapsed used for the budget so one late tick
        // can't grant a burst-sized budget and dump. TUNING KNOBS.
        const val DRAIN_CATCHUP = 2.0
        const val DRAIN_MAX_TICK_MS = 50L

        // ---- Adaptive shared display delay (the sweep head must NEVER
        // stop — flat line over any gap, real data resumes when it arrives). One EXTRA delay,
        // shared by every stream (ECG/RESP/PPG heads stay aligned by construction), slewed
        // toward the observed arrival lateness so that under sustained BLE lag ("about to go
        // out of range", measured med 1.5-5s) the display edge moves back far enough for the
        // REAL waveform to keep drawing, instead of the fill racing ahead and stale-dropping
        // everything (perpetual synthetic flat). Slew-limited so the edge never moves backward:
        // rise 0.5 ms/ms = sweep briefly at half speed while adapting, never stopped; decay
        // 0.05 ms/ms = 5% catch-up, imperceptible. Extra is capped: lag beyond the cap draws
        // as flat fill until it clears. KNOBS.
        const val EXTRA_DELAY_CAP_MS = 4000.0
        const val EXTRA_RISE_SLEW = 0.5
        const val EXTRA_DECAY_SLEW = 0.05
        const val LATENESS_MARGIN_MS = 300.0
        private const val LAT_BUCKET_MS = 5000L

        @Volatile
        var sharedExtraDelayMs = 0.0
            private set
        private var latBucketCur = 0.0
        private var latBucketPrev = 0.0
        private var latBucketStart = 0L
        private var lastSlewWallMs = 0L
        private val delayLock = Any()

        /** Ingest-side: record one arrival's lateness (now − calTs) into the rolling 5s max. */
        @JvmStatic
        fun recordLateness(latenessMs: Double, nowMs: Long) = synchronized(delayLock) {
            if (nowMs - latBucketStart >= LAT_BUCKET_MS) {
                latBucketPrev = latBucketCur
                latBucketCur = 0.0
                latBucketStart = nowMs
            }
            if (latenessMs > latBucketCur) latBucketCur = latenessMs
        }

        /**
         * Ticker-side: slew [sharedExtraDelayMs] toward (rolling max lateness + margin − base),
         * clamped to [0, EXTRA_DELAY_CAP_MS]. Called by every stream's tick; the shared lock +
         * own elapsed clock make extra calls harmless.
         */
        @JvmStatic
        fun adaptSharedDelay(nowMs: Long, baseDelayMs: Long) = synchronized(delayLock) {
            val elapsed = (if (lastSlewWallMs > 0L) nowMs - lastSlewWallMs else 0L).coerceIn(0L, 1000L)
            lastSlewWallMs = nowMs
            if (elapsed == 0L) return
            val target = (maxOf(latBucketCur, latBucketPrev) + LATENESS_MARGIN_MS - baseDelayMs)
                .coerceIn(0.0, EXTRA_DELAY_CAP_MS)
            sharedExtraDelayMs = if (target > sharedExtraDelayMs) {
                minOf(target, sharedExtraDelayMs + EXTRA_RISE_SLEW * elapsed)
            } else {
                maxOf(target, sharedExtraDelayMs - EXTRA_DECAY_SLEW * elapsed)
            }
        }

        /**
         * Max samples to release this tick: catch-up-rate budget over the (capped) elapsed wall time.
         * Pure/testable. [elapsedMs] already capped by the caller to [DRAIN_MAX_TICK_MS].
         */
        @JvmStatic
        fun releaseBudget(samplingRate: Int, elapsedMs: Long): Int {
            val rate = if (samplingRate > 0) samplingRate else 64
            return maxOf(1, kotlin.math.ceil(rate * (elapsedMs / 1000.0) * DRAIN_CATCHUP).toInt())
        }

        /**
         * Per-sweep dynamic Y range (RESP/SpO2): yMax = max*(1+padFraction),
         * yMin = min - |max|*padFraction (default padFraction 0.1 = the classic 10% headroom).
         * Falls back to [[fbMin], [fbMax]] when the sweep had no usable signal (min >= max, or
         * pk-pk below [minSpan] — the noise gate). Returns Pair(loY, hiY). Pure/testable (no
         * the legacy chart lib types) so the wrap-rescale math is unit-testable like phaseX/evictCount.
         */
        @JvmStatic
        fun autoRange(
            min: Double, max: Double, fbMin: Double, fbMax: Double, minSpan: Double,
            fillFraction: Double = 1.0, padFraction: Double = 0.1
        ): Pair<Double, Double> {
            if (min >= max || (max - min) < minSpan) return Pair(fbMin, fbMax)
            val lo = min - kotlin.math.abs(max) * padFraction
            val hi = max * (1.0 + padFraction)
            if (fillFraction <= 0.0 || fillFraction >= 1.0) return Pair(lo, hi)
            val mid = (lo + hi) / 2.0
            val half = (hi - lo) / 2.0 / fillFraction
            return Pair(mid - half, mid + half)
        }
    }

    enum class StreamKind { ECG, Resp, PPG_IR, SPO2, RR, HR }

    var xyDataType = StreamKind.ECG
    lateinit var processor: SampleFilter

    // Display window
    var windowSeconds = 10.0       // visible window in seconds (clinical 10s sweep)
    var eraseBarSeconds = 0.104    // erase bar ≈ 1.04% of window (px-parity w/ prior 6.56s tuning)
    var overageBufferSeconds = 1.0 // extra buffer beyond visible window
    var samplingRate = 0           // set by configure(), used by attach() for FIFO cap
    // Sensor-time gap (ms) at/below which a missing-sample gap is BRIDGED — the renderer draws a
    // straight connector between the two real endpoints (linear interpolation) instead of
    // pen-lifting — so far-sensor packet loss looks continuous, not disconnected. Above it the
    // trace still breaks (NaN) so genuine multi-second dropouts stay visibly honest. 250ms is
    // below the shortest plausible RR interval (~300ms at 200bpm) so a bridge can never hide a
    // full beat / asystole. RESP overrides to 1000ms (one RESP packet alone is ~269ms).
    var gapBridgeCeilingMs = 250.0

    // Display delay / buffer depth / pre-roll length (the pre-roll baseline in feed spans exactly
    // this). Kept SHORT (500ms) for low latency: instead of a big buffer to ride out delivery
    // stalls, the ticker's starvation flat-fill holds a straight line at the last value when the
    // buffer runs dry, so the head never freezes (the "pause then sprint" stutter) and latency stays
    // low. MUST be identical across ECG/RESP/PPG — the sweep head sits at phaseX(now-displayDelayMs),
    // so a per-stream value would desync the heads (bedside-monitor lockstep). TUNING KNOB.
    var displayDelayMs = 500L
    // False until the pre-roll baseline has been injected for this (re)start. reset() re-arms it,
    // so every stop/start (detach, disconnect, sensor-gap) re-primes. See feed.
    private var primed = false
    // Last finite value drawn — held as the flat line during starvation. hasLastDrawn gates the
    // flat-fill until there is a real value to hold. Ticker-thread only.
    private var lastDrawnValue = 0.0
    private var hasLastDrawn = false
    // Render time of the last REAL (non-synthesized) sample. Diagnostics only since the fill
    // became unbounded (head never stops; the technical-alarm detach
    // path, not the fill, is what blanks a dead link). Ticker-thread only.
    private var lastRealRenderMs = 0.0

    // FIFO capacity
    var fifoCapacity = 0

    // Rendering backend (in-repo :waveform module, replaces the legacy chart lib)
    protected val dataSeries = TraceBuffer()
    var surface: SweepView? = null
    var strokeColor = Color.WHITE
    var yAxisMin = -1.0
    var yAxisMax = 1.0
    var useAutoRange = false

    // Per-sweep dynamic Y-rescale (hospital-monitor behavior): accumulate the drawn sweep's
    // min/max and, ONLY at the wrap, recompute the Y range for the NEXT sweep. Off by default
    // (ECG/static streams). Subclasses opt in (RESP, SpO2/PPG). dynamicFallback is the static
    // range used when a sweep has no usable signal; dynamicMinSpan is the noise gate (pk-pk below
    // it ⇒ flat/detached ⇒ keep the fallback, never auto-gain noise into a fake full-amplitude wave).
    var dynamicRescale = false
    var dynamicFallback = AmplitudeRange(-1.0, 1.0)
    var dynamicMinSpan = 0.0
    // Fraction of the Y window the drawn signal should occupy (1.0 = tight pk-pk fit; <1.0 pads
    // the range so the trace is shorter). PPG opts into <1.0 so the pleth doesn't fill the whole
    // window. dynamicFillFraction <= 0 or >= 1 means no extra padding.
    var dynamicFillFraction = 1.0
    // Headroom/padding fraction for the per-sweep formula (hi = max*(1+pad), lo = min - |max|*pad).
    // Default 0.1 (RESP/legacy). PPG doubles it so the pleth gets more air top and bottom.
    var dynamicPadFraction = 0.1
    private var sweepMin = Double.MAX_VALUE
    private var sweepMax = -Double.MAX_VALUE
    private var sweepCount = 0
    // True while the Y range is holding the fallback (flat) because the last sweep's decision gated
    // the signal as noise. At the wrap, a recovery sweep (wasGated) rescales even when a reattach
    // transient tripped sweepHadOutlier — the fallback range is not worth protecting — so the zoom
    // snaps to the returning pleth at the FIRST wrap. Y range is only ever written at the wrap
    // (per-sweep updates only). Ticker-thread only.
    private var wasGated = true
    // Samples whose |value| exceeds this are excluded from the rescale min/max (they are still
    // drawn) — a filter warm-up / DC-step transient spike would otherwise inflate the Y range and
    // shrink the real trace. Default = no limit (ECG/RESP unaffected). PPG opts in.
    var dynamicMaxSample = Double.MAX_VALUE
    // Set true when a sample exceeded dynamicMaxSample this sweep (a transient spike present). At the
    // wrap, such a sweep HOLDS the current range instead of rescaling off its polluted min/max, so a
    // connect/reconnect transient can't zoom the pleth out to a tiny trace. Ticker-thread only.
    private var sweepHadOutlier = false
    // Consecutive wraps spent in the outlier-HOLD branch. Escape hatch: a strong pleth brushing
    // dynamicMaxSample every sweep would otherwise hold (freeze) the range forever — after 2
    // consecutive holds, rescale off the (outlier-excluded) min/max anyway. Ticker-thread only.
    private var heldStreak = 0
    // Samples left to SKIP from the min/max accumulation after an over-ceiling outlier. The
    // filter's decay tail rides down through the sub-ceiling band (dynamicMaxSample -> pleth,
    // ~0.3-0.5s for the 0.5Hz HPF) and would otherwise inflate the recovery sweep's max ~1.6x —
    // the pleth then draws small for a sweep or two. ~0.5s of samples covers the tail. Counts
    // down across the wrap on purpose: a late-in-sweep reattach keeps settling into the next
    // sweep. Ticker-thread only.
    private var settleRemaining = 0

    // --- SWEEPWAVE_LAT instrumentation (drift/burst diagnosis step 1) — logs only, no behavior
    // change. Lateness sampled on the ingest thread; all other counters ticker-thread only.
    // ponytail: temporary diagnostics, remove after the drain-gate hypothesis is settled.
    private val latSamples = ArrayList<Double>(2048)
    private var gapNaNCount = 0
    private var maxTickMs = 0.0
    private var latReportAt = 0L
    private var lastWrapWallMs = 0L

    // Thread-safe producer queue — both timestamp and value stored as Double.
    // Double precision on values avoids Float rounding errors that leak through
    // the IIR filters (HPF/LPF), preventing DC rejection in noise scenarios.
    // Entries are (arrivalWallMs, calibratedTs, value). Drain gate AND ticker gate key on
    // RENDER ts (calibratedTs + tsCorrectionMs) — per-sample spacing meters BLE bursts out at
    // the sampling rate, and every stream's head lands on the same wall position. Safe vs the
    // old unbounded sensor-clock-drift failure (measured −66..−210 ms/hour, 2026-07-12 run)
    // because ClockAligner slews the offset ≤2 ms/s. arrivalWallMs is kept for the
    // SWEEPWAVE_LAT lateness stats.
    private val dataQueue = ConcurrentLinkedQueue<Triple<Double, Double, Double>>()

    // Raw (un-modded) sensor timestamp for every point appended to the series — including the
    // synthetic NaN break points — kept in append order (oldest first). Sole authority for
    // eviction: time-based front trim (see evictCount) replaces the count-based FIFO so the
    // retained sweep span can never exceed one window (the gap-overlap fix).
    //
    // INVARIANT: rawTimestamps.size == dataSeries point count. It is mutated 1:1 with every
    // series append/removeRange. pump() runs on the ticker (Dispatchers.Default) while
    // reset() is called from BLE/sensor-callback and UI threads (detach edge, disconnect, gap),
    // so this plain ArrayDeque is NOT self-synchronized like the legacy chart series — both the
    // append+trim batch and reset() must mutate the deque and the series together under
    // [seriesLock], or the size/count invariant desyncs and removeRange evicts wrong indices.
    private val rawTimestamps = ArrayDeque<Double>()

    // Guards the rawTimestamps<->dataSeries invariant across threads (ticker pump vs
    // reset() callers). Held only for the brief mutation batch — never across a redraw/IO.
    private val seriesLock = Any()

    // Time tracking
    private var lastDequeuedMs = 0.0
    private var lastEnqueuedMs = 0.0
    private var lastModdedMs = 0.0
    // Wall-clock of the last drain tick — measures elapsed for the paced-drain budget. Ticker only.
    private var lastDrainWallMs = 0L
    // Monotonic render clock. Calibrated ts can step BACKWARD (calibrator re-anchor / out-of-order);
    // every backstep is added to tsCorrectionMs so renderTs = calTs + tsCorrectionMs never decreases.
    // Display x AND eviction key on renderTs, so a re-anchor neither draws a 2nd overlapping trace
    // nor forces an early false-wrap that drops the sweep tail — and the trace is never cleared. The
    // drain GATE still keys on raw calTs (real arrival timing). Ticker-thread only.
    private var lastRawCalTs = 0.0
    private var tsCorrectionMs = 0.0
    // Sweep period == the visible x-window. MUST equal the x-axis visibleRange width
    // (windowSeconds*1000); if the modulo period exceeds it, samples past the right edge are
    // appended then clipped by the viewport — ~overage seconds of every cycle drawn off-screen
    // and evicted unseen (intermittent missing ECG/PQRS at the wrap). overageBufferSeconds is
    // NOT part of the period — it was a FIFO-scroll headroom from the MPAndroidChart port and is
    // now vestigial in this sweep-wrap model.
    private val windowMs get() = windowSeconds * 1000.0

    // Ticker
    private var tickerJob: Job? = null
    private val tickerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    open fun configure(xyDataType: StreamKind) {
        this.xyDataType = xyDataType
        when (xyDataType) {
            StreamKind.ECG -> {
                processor = SampleFilter.None
                windowSeconds = 10.0
                eraseBarSeconds = 0.104
                overageBufferSeconds = 1.0
            }
            StreamKind.Resp -> {
                processor = RespFilter(26.0)
                // Bedside-monitor behavior: RESP sweeps in lockstep with ECG/PPG — same
                // window (and same shared sweepOriginMs) so all three sweep heads start and
                // wrap together. Previously 26.24 s, which made RESP sweep ~4× slower and
                // never align with the other waveforms.
                windowSeconds = 10.0
                eraseBarSeconds = 0.104
                overageBufferSeconds = 1.0
            }
            StreamKind.PPG_IR -> {
                processor = PlethFilter(64.0) // reference PPG sampling rate
                windowSeconds = 10.0
                eraseBarSeconds = 0.104
                overageBufferSeconds = 1.0
            }
            else -> {
                processor = SampleFilter.None
            }
        }
    }

    open fun setSampleRate(freq: Int) {
        // Override in subclass if needed
    }

    /**
     * Wire this data source to its render view. Called once at chart init.
     * The view handles the 15dp start gutter and all pixel mapping internally.
     */
    open fun attach(surface: SweepView, color: Int, yMin: Float = -1f, yMax: Float = 1f) {
        this.surface = surface
        this.strokeColor = color
        this.yAxisMin = yMin.toDouble()
        this.yAxisMax = yMax.toDouble()

        // Fresh series + timestamps together, so the rawTimestamps<->series-count invariant
        // starts empty/aligned.
        synchronized(seriesLock) {
            dataSeries.clear()
            rawTimestamps.clear()
        }

        surface.windowMs = windowSeconds * 1000.0
        surface.strokeColor = color
        surface.setRange(AmplitudeRange(yMin.toDouble(), yMax.toDouble()))
        surface.clearTrace()

        if (samplingRate > 0) {
            refreshCapacity(samplingRate)
        }
    }

    /**
     * Thread-safe data ingestion with a pre-calibrated per-sample timestamp.
     * Called from BLE/observer thread with sensor-provided timestamp calibrated to wall-clock.
     *
     * @param value The raw sample value (Double — preserves full precision for IIR filter accuracy)
     * @param calibratedTimestampMs Calibrated wall-clock timestamp in milliseconds (Double for sub-ms precision)
     */
    open fun feed(value: Double, calibratedTimestampMs: Double) {
        try {
            if (calibratedTimestampMs.isNaN() || calibratedTimestampMs.isInfinite()) {
                feed(value.toFloat())
                return
            }
            if (logSamplingRateEnabled) logMeasuredRate()
            val now = System.currentTimeMillis().toDouble()

            // Blank-reset keys on SENSOR time, not arrival time: a long radio stall whose data
            // still arrives (late but complete — continuous sensor ts) must draw as a connected
            // catch-up, not a wiped trace. Only a real hole in sensor time wider than one window
            // (data genuinely missing, on-screen trace stale) blanks the sweep.
            if (lastEnqueuedMs > 0.0) {
                val elapsed = calibratedTimestampMs - lastEnqueuedMs
                val maxWindowMs = windowSeconds * 1000.0
                if (elapsed > maxWindowMs) {
                    val msg = "${xyDataType.name} RESET sensor-gap elapsed=${elapsed.toLong()}ms"
                    Log.d("SWEEPWAVE_LAT", msg)
                    reset()
                }
            }

            // Pre-roll (start / restart / post-gap): the first real sample cannot draw until
            // displayDelayMs of wall time has passed (the drain gate), so the trace used to sit
            // blank and then stutter on a starved buffer. Inject a flat baseline spanning exactly
            // that window and let the normal drain meter it out: while the baseline draws, real
            // data piles up, so by the time real data starts the buffer holds a full displayDelayMs
            // — deep enough to ride out the BLE burst/stall spikes (SWEEPWAVE_LAT p95 1.5-3.2s) that
            // starved it (q=5). Baseline value = this first sample's own value, so real data
            // continues from it with no step and no per-stream config.
            // Safe to enqueue ahead of the real sample: reset() empties the queue, so nothing with
            // an earlier calTs is pending — the FIFO order stays monotonic in calibrated time.
            if (!primed) {
                primed = true
                val step = if (samplingRate > 0) 1000.0 / samplingRate else 40.0
                // Span the EFFECTIVE delay (base + shared adaptive extra) so a stream starting
                // while the delay is stretched still has its whole pre-draw window primed.
                var t = calibratedTimestampMs - displayDelayMs - sharedExtraDelayMs
                while (t < calibratedTimestampMs) {
                    dataQueue.add(Triple(now, t, value))
                    t += step
                }
            }

            dataQueue.add(Triple(now, calibratedTimestampMs, value))
            lastEnqueuedMs = calibratedTimestampMs
            recordLateness(now - calibratedTimestampMs, now.toLong())
            // Arrival lateness vs the calibrated timeline: ~0 at stream start; a slow slope over
            // hours = clock drift, spikes at distance = BLE burst delivery. Size-capped in case
            // the ticker (the consumer/reporter) ever stalls.
            synchronized(latSamples) { if (latSamples.size < 20000) latSamples.add(now - calibratedTimestampMs) }
        } catch (ex: Exception) {
            Log.e("SweepStream.feed", "Exception: ${ex.message}")
        }
    }

    /**
     * Thread-safe data ingestion — called from BLE/observer thread.
     * Falls back to wall-clock timestamp. Prefer feed(value, calibratedTimestampMs) when
     * per-sample timestamps are available.
     */
    open fun feed(value: Float) {
        feed(value.toDouble(), System.currentTimeMillis().toDouble())
    }

    /**
     * Called by ticker every 16ms. Dequeues with [displayDelayMs] delay, applies processor, appends to FIFO series.
     *
     * Uses calibrated per-sample timestamps (Double) for X-axis positioning,
     * ensuring each sample has a unique X coordinate for smooth waveform rendering.
     */
    open fun pump(surface: SweepView, color: Int) {
        try {
            val ds = dataSeries
            val tickStartNs = System.nanoTime()
            adaptSharedDelay(System.currentTimeMillis(), displayDelayMs)
            val effDelayMs = displayDelayMs + sharedExtraDelayMs
            val thresholdMs = System.currentTimeMillis().toDouble() - effDelayMs
            val wMs = windowMs


            // Hold seriesLock for the whole append+trim batch so a concurrent reset() (BLE/UI
            // thread) cannot clear rawTimestamps/dataSeries mid-batch and desync the size<->count
            // invariant that removeRange(0, drop) depends on.
            // Paced (leaky-bucket) drain budget for this tick. Time-based so it survives tick
            // jitter; elapsed capped so one late tick can't dump a burst. See releaseBudget().
            val nowWall = System.currentTimeMillis()
            val cappedElapsedMs = (if (lastDrainWallMs > 0L) nowWall - lastDrainWallMs else 16L)
                .coerceIn(1L, DRAIN_MAX_TICK_MS)
            lastDrainWallMs = nowWall
            val tickDrainBudget = releaseBudget(samplingRate, cappedElapsedMs)
            var drainedThisTick = 0

            synchronized(seriesLock) {
            // Append one point (real or synthesized-flat) at its monotonic render time. Shared by
            // the real drain and the starvation flat-fill so both take the identical wrap / rescale
            // / eviction path. processed=NaN draws a pen-lift.
            fun emit(renderTs: Double, processed: Double) {
                val displayMs = phaseX(renderTs, wMs)
                // Break the line ONLY at the sweep wrap (x=0 restart) — else the connector would
                // draw from the right edge back to the left. Forward-gap pen-lift is DISABLED: every
                // gap is bridged by the renderer's straight-line connector (and, on a dry buffer, by
                // the flat-fill below), per product requirement for a continuous trace.
                if (lastModdedMs > 0.0 && displayMs < lastModdedMs) {
                    if (dynamicRescale) rescaleAtWrap()
                    val wrapWall = System.currentTimeMillis()
                    if (lastWrapWallMs > 0L && wrapWall - lastWrapWallMs < 9000L) {
                        val msg = "${xyDataType.name} FALSE-WRAP interval=${wrapWall - lastWrapWallMs}ms"
                        Log.d("SWEEPWAVE_LAT", msg)
                    }
                    lastWrapWallMs = wrapWall
                    ds.append(0.0, Double.NaN)
                    rawTimestamps.addLast(renderTs)
                }

                ds.append(displayMs, processed)
                rawTimestamps.addLast(renderTs)
                onFilteredValue(processed)
                if (!processed.isNaN() && !processed.isInfinite()) {
                    lastDrawnValue = processed
                    hasLastDrawn = true
                }
                if (dynamicRescale && !processed.isNaN() && !processed.isInfinite()) {
                    sweepCount++
                    // Exclude warm-up / DC-step transient spikes (filter ring on stream start or on
                    // the object->patient reconnect) from the rescale min/max: a huge outlier sample
                    // would inflate the Y range ~10x and draw the real pleth tiny. Steady pleth
                    // samples stay below dynamicMaxSample; the transient spike is well above it.
                    if (kotlin.math.abs(processed) <= dynamicMaxSample) {
                        if (settleRemaining > 0) {
                            settleRemaining--
                        } else {
                            if (processed < sweepMin) sweepMin = processed
                            if (processed > sweepMax) sweepMax = processed
                        }
                    } else {
                        sweepHadOutlier = true
                        settleRemaining = (if (samplingRate > 0) samplingRate else 64) / 2
                    }
                }
                lastModdedMs = displayMs
                lastDequeuedMs = renderTs
            }

            while (true) {
                val entry = dataQueue.peek() ?: break
                // Meter releases: leave the rest of an eligible backlog for later ticks so a burst
                // draws as a steady sweep advance, not a single-tick jump.
                if (drainedThisTick >= tickDrainBudget) break
                // Gate in RENDER-ts space (calTs + tsCorrectionMs) — the same space the drawn
                // head (lastDequeuedMs) lives in. The head then sits at phaseX(now − delay) for
                // EVERY stream regardless of its accumulated correction, so heads stay aligned by
                // construction; accumulated correction shows up as extra per-stream latency
                // (bounded — reset() zeroes it on every gap/detach), never as a head offset.
                if (entry.second + tsCorrectionMs > thresholdMs) break
                dataQueue.poll()

                val calTs = entry.second

                // Monotonic render clock: a BACKWARD calTs (calibrator re-anchor / out-of-order
                // packet) is never a real wrap. Absorb the backstep into tsCorrectionMs so renderTs
                // never goes back — no 2nd overlapping trace, no early false-wrap, nothing cleared.
                if (lastRawCalTs > 0.0 && calTs < lastRawCalTs) {
                    tsCorrectionMs += (lastRawCalTs - calTs)
                }
                lastRawCalTs = calTs
                val renderTs = calTs + tsCorrectionMs

                // Stale-drop: this sample's time slot was already drawn (flat-filled) while the
                // buffer was dry, so drawing it now would land BEHIND the head = the ghost trace.
                // Drop it from the DISPLAY (the SNS/server save path is independent, so nothing
                // stored/sent is lost). Does NOT count against the drain budget — skipping a stale
                // backlog must stay cheap. Once late data catches up to the head it draws normally.
                if (lastDequeuedMs > 0.0 && renderTs <= lastDequeuedMs) continue

                drainedThisTick++

                val rawValue = entry.third
                val processed = if (rawValue.isNaN() || rawValue.isInfinite()) {
                    Double.NaN
                } else {
                    try { processor.process(rawValue) }
                    catch (e: Exception) { Double.NaN }
                }
                emit(renderTs, processed)
                lastRealRenderMs = renderTs
            }

            // Starvation flat-fill: when nothing real drew this tick, bridge the head forward
            // with a straight line at the last drawn value — UNBOUNDED (product requirement:
            // the sweep head must never stop; flat over any gap, real data resumes at the head
            // when it arrives). Paced at 1x real time per tick (synthBudget) — never a one-tick
            // leap to the display edge, and the loop bound keeps the head ≥1.5 steps BEHIND the
            // edge so an arriving sample whose renderTs the edge just crossed still draws ahead
            // of the head (fill never outruns data that beats effDelayMs). Sustained lag beyond
            // effDelayMs draws flat only until the adaptive delay slews over the lag. A truly
            // dead link keeps a moving flat trace by design — the technical-alarm detach path
            // (setDetached -> reset) is what blanks the chart, not the fill.
            if (drainedThisTick == 0 && hasLastDrawn && lastDequeuedMs > 0.0) {
                val step = if (samplingRate > 0) 1000.0 / samplingRate else 40.0
                val target = nowWall.toDouble() - effDelayMs
                val synthBudget = kotlin.math.ceil(
                    (if (samplingRate > 0) samplingRate else 64) * (cappedElapsedMs / 1000.0)
                ).toInt().coerceAtLeast(1)
                var synth = 0
                while (target - lastDequeuedMs > step * 1.5 && synth < synthBudget) {
                    emit(lastDequeuedMs + step, lastDrawnValue)
                    synth++
                }
            }

            // Time-based front eviction (replaces the count-based FIFO). Cap the retained span at
            // (window - eraseBar) of sensor time so the previous sweep's tail can never linger a
            // full window ahead of the head (the overlap bug) and the erase-bar gap stays exactly
            // eraseBarSeconds wide regardless of rate jitter / gaps. A defensive size cap bounds
            // memory if sensor timestamps ever stop advancing.
            val newestTs = rawTimestamps.peekLast()
            if (newestTs != null) {
                val maxSpanMs = (windowSeconds - eraseBarSeconds) * 1000.0
                val safetyCap = ((if (samplingRate > 0) samplingRate else 64) * windowSeconds * 2).toInt() + 2
                val drop = maxOf(
                    evictCount(rawTimestamps, newestTs, maxSpanMs),
                    (rawTimestamps.size - safetyCap).coerceAtLeast(0)
                )
                if (drop > 0) {
                    ds.removeRange(0, drop)
                    repeat(drop) { rawTimestamps.pollFirst() }
                }
            }
            } // synchronized(seriesLock)
            surface.renderTrace(ds, seriesLock)
            maybeReportLat((System.nanoTime() - tickStartNs) / 1e6)
        } catch (ex: Exception) {
            Log.e("SweepStream.pump", "Exception: ${ex.message}")
        }
    }

    /**
     * Every ~5s per stream: arrival lateness (arrivalWallMs − calibratedTs) median/p95, producer
     * queue depth, gap pen-lift count, max tick duration. Lateness median rising over hours
     * confirms drift eroding the 750ms drain gate; p95 spikes at distance confirm burst delivery;
     * tickMax rules render cost in or out. Ticker thread only (except latSamples, shared with
     * feed under its own lock).
     */
    private fun maybeReportLat(tickMs: Double) {
        if (tickMs > maxTickMs) maxTickMs = tickMs
        val now = System.currentTimeMillis()
        if (latReportAt == 0L) { latReportAt = now; return }
        if (now - latReportAt < 5000L) return
        latReportAt = now
        val snap: DoubleArray
        synchronized(latSamples) {
            snap = latSamples.toDoubleArray()
            latSamples.clear()
        }
        if (snap.isEmpty()) return
        snap.sort()
        val med = snap[snap.size / 2]
        val p95 = snap[((snap.size - 1) * 95) / 100]
        val msg = "${xyDataType.name} lat med=${"%.0f".format(med)}ms p95=${"%.0f".format(p95)}ms " +
            "n=${snap.size} q=${dataQueue.size} gapNaN=$gapNaNCount tickMax=${"%.2f".format(maxTickMs)}ms " +
            "extraDelay=${"%.0f".format(sharedExtraDelayMs)}ms"
        Log.d("SWEEPWAVE_LAT", msg)
        gapNaNCount = 0
        maxTickMs = 0.0
    }

    /**
     * At the sweep wrap, set the Y range for the NEXT sweep from the sweep just drawn, then reset
     * the accumulators. Called from pump (ticker thread) inside seriesLock + render-batching.
     * A half-empty sweep (BLE gap or a false wrap from out-of-order samples) holds the current range
     * rather than rescaling off a partial trace — needs >= half a sweep of samples to rescale.
     */
    private fun rescaleAtWrap() {
        val minSamples = maxOf(1, ((if (samplingRate > 0) samplingRate else 64) * windowSeconds * 0.3).toInt())
        val pkpk = if (sweepCount > 0) sweepMax - sweepMin else 0.0
        val gated = sweepMin >= sweepMax || pkpk < dynamicMinSpan
        if (sweepHadOutlier && !wasGated && heldStreak < 2) {
            // Transient sweep while at a clean pleth zoom: hold the current range so the spike's
            // sub-ceiling decay tail can't widen it and shrink the trace. NOT held while gated —
            // the flat fallback isn't worth protecting; falling through to the rescale below is
            // what snaps the recovery zoom at the FIRST wrap after noise (outliers are excluded
            // from min/max, so the range reflects the returning pleth). Held at most twice in a
            // row so a real pleth brushing dynamicMaxSample can't freeze the range forever.
            heldStreak++
            Log.d("SWEEPWAVE_DIAG", "${xyDataType.name} sweep HELD (transient outlier, streak=$heldStreak) n=$sweepCount pkpk=$pkpk gate=$dynamicMinSpan")
        } else if (sweepCount >= minSamples) {
            heldStreak = 0
            val (lo, hi) = autoRange(
                sweepMin, sweepMax, dynamicFallback.min, dynamicFallback.max, dynamicMinSpan,
                dynamicFillFraction, dynamicPadFraction
            )
            surface?.setRange(AmplitudeRange(lo, hi))
            // SWEEPWAVE_DIAG: per-sweep noise-gate + zoom decision. gated=true => held fallback (flat);
            // gated=false => auto-gained (zoomed into the sweep). Compare pkpk vs gate across
            // on-patient vs pointed-at-object to pick dynamicMinSpan. Fires once per sweep (~10s).
            val msg = "${xyDataType.name} sweep: n=$sweepCount filtMin=$sweepMin filtMax=$sweepMax " +
                "pkpk=$pkpk gate=$dynamicMinSpan gated=$gated -> range=[$lo, $hi]"
            Log.d("SWEEPWAVE_DIAG", msg)
            wasGated = gated
        } else {
            Log.d("SWEEPWAVE_DIAG", "${xyDataType.name} sweep SKIPPED (n=$sweepCount < $minSamples) pkpk=$pkpk gate=$dynamicMinSpan gated=$gated")
        }
        sweepMin = Double.MAX_VALUE
        sweepMax = -Double.MAX_VALUE
        sweepCount = 0
        sweepHadOutlier = false
    }

    /**
     * Configure the series after the sampling rate is known. Eviction is NOT the the legacy chart lib FIFO
     * cap anymore — it's the time-based front trim in [pump] (see [evictCount]); a fixed
     * count couldn't hold the erase-bar gap across rate jitter / BLE gaps and caused the sweep
     * overlap. We only keep [setAcceptsUnsortedData] (sweep x positions are modded time, so the
     * x sequence is non-monotonic) and record the nominal capacity for reference.
     */
    fun refreshCapacity(samplingRate: Int) {
        val rate = if (samplingRate > 0) samplingRate else 64
        fifoCapacity = ((rate * (windowSeconds - eraseBarSeconds)).toInt()) + 1
    }

    /** Hook for subclasses to track processed values (e.g., for Y-axis auto-ranging). */
    protected open fun onFilteredValue(value: Double) {}


    /**
     * True iff the queue head is past the [displayDelayMs] threshold, i.e. the next
     * [pump] tick will append at least one sample. Lets the ticker skip the
     * render-batching on idle/too-recent ticks so we don't fire a redraw of unchanged
     * data (matters most for the slow streams — PPG 64 Hz still leaves some of the 60 Hz ticks empty).
     * MUST gate on CALIBRATED ts (head.second) — same clock as the drain loop. Gating on arrival
     * time held a whole BLE packet back (all its samples share one arrival ts), then released it
     * as a single chunk past the calTs threshold = the RESP draw-pause-draw stutter at packet
     * cadence.
     */
    private fun hasPendingData(): Boolean {
        val head = dataQueue.peek() ?: return false
        return head.second + tsCorrectionMs <=
            System.currentTimeMillis().toDouble() - displayDelayMs - sharedExtraDelayMs
    }

    /**
     * True iff the starvation flat-fill in [pump] has work: the drawn head has fallen more
     * than 1.5 sample-steps behind the display edge. Mirrors the fill's own entry condition so
     * the ticker fires whenever the head must advance — the head never stops while a trace
     * exists (product requirement; see the fill comment).
     */
    private fun isUnderrun(): Boolean {
        if (!hasLastDrawn || lastDequeuedMs <= 0.0) return false
        val step = if (samplingRate > 0) 1000.0 / samplingRate else 40.0
        return System.currentTimeMillis().toDouble() - displayDelayMs - sharedExtraDelayMs -
            lastDequeuedMs > step * 1.5
    }

    fun start() {
        stop()
        tickerJob = tickerScope.launch {
            while (isActive) {
                try {
                    val s = surface ?: return@launch
                    // Batch the whole tick's series appends + subclass Y-axis range write into ONE
                    // the legacy chart lib redraw via render-batching (the documented pattern attach() already
                    // uses), instead of letting every off-thread mutation request its own redraw on
                    // the UI thread — the unbatched-invalidate flood that stuttered MPAndroidChart.
                    // It also takes the surface's update lock, removing the render-thread data race
                    // from mutating the series off the main thread. Guarded so an idle tick (nothing
                    // drainable) does no redraw at all rather than re-invalidating unchanged data.
                    if (hasPendingData() || isUnderrun()) {
                        pump(s, strokeColor)
                    }
                } catch (_: Exception) {}
                delay(16L)
            }
        }
    }

    fun stop() {
        tickerJob?.cancel()
        tickerJob = null
    }

    fun reset() {
        dataQueue.clear()
        // Clear the series and its parallel timestamp deque together under seriesLock so the
        // ticker's append+trim batch never observes a half-cleared state (size<->count desync).
        // The sweep accumulators are mutated under the same lock in pump, so clear them
        // here too — otherwise a detach/gap reset (BLE/UI thread) races the ticker's mid-sweep
        // accumulation and a rescale could read a torn min/max.
        synchronized(seriesLock) {
            dataSeries.clear()
            rawTimestamps.clear()
            sweepMin = Double.MAX_VALUE
            sweepMax = -Double.MAX_VALUE
            sweepCount = 0
            wasGated = true
            sweepHadOutlier = false
            heldStreak = 0
            settleRemaining = 0
        }
        surface?.clearTrace()
        lastDequeuedMs = 0.0
        lastEnqueuedMs = 0.0
        lastModdedMs = 0.0
        lastDrainWallMs = 0L
        lastRawCalTs = 0.0
        tsCorrectionMs = 0.0
        // Re-arm the pre-roll so the restart draws its baseline before real data resumes — makes
        // every stop/start recover smoothly instead of stuttering.
        primed = false
        // Drop the held flat value so the flat-fill can't hold a stale pre-reset value across a
        // detach/gap; it re-arms on the first real sample after the restart.
        hasLastDrawn = false
        lastDrawnValue = 0.0
        lastRealRenderMs = 0.0
    }

    private var wasDetached = false

    /**
     * Edge-detected technical-alarm handling (Task 7). On the attached→detached transition
     * (Lead Off / Poor Skin Contact / Charging / Sensor Error / Connection Lost) blank the
     * series ONCE so no stale, real-looking waveform lingers on screen during the alarm —
     * packets keep arriving with the flag set, so without this the frozen FIFO never evicts.
     * Callers stop feeding feed() while detached and resume on clear (a fresh sweep starts).
     */
    fun setDetached(detached: Boolean) {
        if (detached && !wasDetached) reset()
        wasDetached = detached
    }

    var logSamplingRateEnabled = false

    // Sampling rate logger (unchanged from original)
    var sampleStartTime: Long = 0
    var sampleCounter: Int = 0

    fun logMeasuredRate() {
        val currentTime = System.currentTimeMillis()
        if (sampleStartTime == 0L) {
            sampleStartTime = currentTime
            return
        }
        sampleCounter++
        if (currentTime - sampleStartTime >= 1000) {
            Log.d("ActualSamplingRate", "${xyDataType.name} Rate: $sampleCounter Hz")
            sampleCounter = 0
            sampleStartTime = currentTime
        }
    }
}
