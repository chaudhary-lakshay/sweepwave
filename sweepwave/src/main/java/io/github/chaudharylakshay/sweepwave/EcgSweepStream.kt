package io.github.chaudharylakshay.sweepwave

import java.util.ArrayDeque

/**
 * ECG waveform — uses EcgFilter (EcgCascade chain).
 *
 * Y-axis auto-range: bounded to last samplingRate*2 samples (~2 seconds), matching
 * a bounded rolling-window approach. A naive always-auto-range considers
 * all visible data which produces different scaling behavior.
 */
class EcgSweepStream : SweepStream() {

    companion object {
        // ECG noise gate — post-EcgCascade values are in mV (a normal QRS ≈ 1 mV). The signal is
        // "clean" only when the 2 s peak-to-peak sits inside this band:
        //   < MIN  → flat / no QRS (filter still warming up, lead settling, or no real signal)
        //   > MAX  → motion / EMG artifact (non-physiological swing)
        // Either side ⇒ noisy ⇒ show "Calibrating". Tunable; confirm thresholds on device.
        private const val NOISE_MIN_PKPK_MV = 0.15
        private const val NOISE_MAX_PKPK_MV = 5.0
        // Require this many consecutive evaluations in the new state before flipping the UI, so a
        // single odd window doesn't flicker the Calibrating text. ~ a few hundred ms at tick rate.
        private const val NOISE_DEBOUNCE_TICKS = 15
    }

    /** Notified (debounced) when the noise/"calibrating" state flips: true = noisy/warming. */
    var onNoiseStateChanged: ((Boolean) -> Unit)? = null

    private var fixedQueue: ArrayDeque<Double>? = null
    private var fixedQueueMaxSize = 512
    private var manualAutoRange = true
    private var currentYRange: AmplitudeRange? = null

    // Noise/Calibrating state. Start noisy=true so "Calibrating" shows during EcgCascade warmup
    // until the first clean window. lastPostedNoisy = null forces the first post.
    private var lastPostedNoisy: Boolean? = null
    private var pendingNoisy = true
    private var pendingCount = 0

    override fun configure(xyDataType: StreamKind) {
        super.configure(xyDataType)
        samplingRate = 256
        useAutoRange = false // we manage Y-axis ourselves
        fixedQueueMaxSize = samplingRate * 2
        fixedQueue = ArrayDeque(fixedQueueMaxSize)
        // Default fixed-gain (autoscale removed) — don't per-tick auto-range over the startup
        // ±0.7 (1x) range before the first zoom tap, which caused startup flicker.
        manualAutoRange = false
    }

    override fun attach(surface: SweepView, color: Int, yMin: Float, yMax: Float) {
        useAutoRange = false
        super.attach(surface, color, yMin, yMax)
    }

    override fun pump(surface: SweepView, color: Int) {
        super.pump(surface, color)
        if (manualAutoRange) refreshAutoRange()
        assessNoise()
    }

    /**
     * Detect ECG noise from the 2 s window peak-to-peak and toggle the "Calibrating" message:
     * noisy ⇒ show, clean ⇒ hide (posted via [onNoiseStateChanged];
     * whose UI handler additionally gates on ECG being attached + alarm-free).
     * Edge-posted with a small debounce so the text doesn't flicker. Runs in both Auto and
     * fixed-gain modes — noise is independent of the selected gain.
     */
    private fun assessNoise() {
        val q = fixedQueue ?: return
        // Need ~1 s of samples before judging; until then keep showing Calibrating (warmup).
        val noisy = if (q.size < samplingRate) {
            true
        } else {
            // Queue holds filtered mV (the chart draws calibrated mV now), so pk-pk is directly in mV.
            var min = Double.MAX_VALUE
            var max = -Double.MAX_VALUE
            for (v in q) {
                if (v < min) min = v
                if (v > max) max = v
            }
            val pkpk = max - min
            pkpk < NOISE_MIN_PKPK_MV || pkpk > NOISE_MAX_PKPK_MV
        }

        // Debounce: only flip after the new state holds for NOISE_DEBOUNCE_TICKS evaluations.
        if (noisy == pendingNoisy) {
            if (pendingCount < NOISE_DEBOUNCE_TICKS) pendingCount++
        } else {
            pendingNoisy = noisy
            pendingCount = 1
        }

        if (pendingCount >= NOISE_DEBOUNCE_TICKS && lastPostedNoisy != pendingNoisy) {
            lastPostedNoisy = pendingNoisy
            onNoiseStateChanged?.invoke(pendingNoisy)
        }
    }

    /** Track post-filter values for bounded auto-range (matches source FixedSizeQueue). */
    override fun onFilteredValue(value: Double) {
        if (value.isNaN() || value.isInfinite()) return
        val q = fixedQueue ?: return
        if (q.size >= fixedQueueMaxSize) q.pollFirst()
        q.addLast(value)
    }

    private fun refreshAutoRange() {
        val q = fixedQueue
        if (q == null || q.isEmpty()) return
        val s = surface ?: return
        var min = Double.MAX_VALUE
        var max = -Double.MAX_VALUE
        for (v in q) {
            if (v < min) min = v
            if (v > max) max = v
        }
        if (min >= max) return
        val margin = (max - min) * 0.1
        val newRange = AmplitudeRange(min - margin, max + margin)
        if (currentYRange == null ||
            kotlin.math.abs(currentYRange!!.min - newRange.min) > 0.001 ||
            kotlin.math.abs(currentYRange!!.max - newRange.max) > 0.001
        ) {
            currentYRange = newRange
            s.setRange(newRange)
        }
    }

    /** Apply mm/mV calibrated Y-axis range. null = bounded auto-range. */
    fun setGainRange(range: AmplitudeRange?) {
        val s = surface ?: return
        if (range != null) {
            manualAutoRange = false
            s.setRange(range)
        } else {
            manualAutoRange = true
        }
    }

    fun resetFilter() {
        // Processor is SampleFilter.None now; the ECG filter lives in the host ingest layer.
        fixedQueue?.clear()
        currentYRange = null
        // Re-arm Calibrating: cleared queue + warming filter ⇒ noisy until a fresh clean window.
        lastPostedNoisy = null
        pendingNoisy = true
        pendingCount = 0
    }
}
