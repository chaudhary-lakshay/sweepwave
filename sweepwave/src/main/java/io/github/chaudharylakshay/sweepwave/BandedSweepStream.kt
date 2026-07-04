package io.github.chaudharylakshay.sweepwave



/**
 * PPG/RESP waveform data source.
 *
 * PPG_IR: draw == send (ECG parity). Samples arrive already normalized by the upstream normalizer
 *         (HPF 0.5Hz + LPF 6Hz + invert + 2 s rolling auto-gain) into the server band [1856, 2368],
 *         so no chart-side filter. Window is the padded band; per-sweep dynamic Y-scaling
 *         (yMax=max*1.1, yMin=min-|max|*0.1) trims padding, and a minimum span (dynamicMinSpan)
 *         holds the full-band window so noise ripple draws near-flat and never too small.
 * Resp:   uses RespFilter (Butterworth BPF 0.1–0.8 Hz at 26 Hz).
 *         Auto-range Y-axis (reference behavior: null default range = auto).
 */
class BandedSweepStream : SweepStream() {

    companion object {
        /**
         * Headroom/padding fraction for the PPG window — double the classic 0.1 so the pleth gets
         * more air top and bottom. Used for BOTH the fallback window below and the per-sweep
         * dynamic rescale (dynamicPadFraction) so gated and live sweeps share one window — no pop.
         * TUNING KNOB.
         */
        /** Display band for pre-normalized pleth/resp samples (server-band default). */
        const val BAND_LOW = 1856.0
        const val BAND_HIGH = 2368.0

        private const val PPG_PAD_FRACTION = 0.2

        /**
         * Padded PPG window derived from the server band [BAND_LOW, BAND_HIGH]
         * by the dynamic formula (hi = max*(1+pad), lo = min - max*pad) ≈ [1382, 2842].
         */
        private val PPG_BAND_WINDOW = AmplitudeRange(
            BAND_LOW - BAND_HIGH * PPG_PAD_FRACTION,
            BAND_HIGH * (1.0 + PPG_PAD_FRACTION)
        )

        /**
         * Minimum per-sweep pk-pk (band units) required to zoom in; below it the window holds
         * [PPG_BAND_WINDOW] so the trace never draws too small or gains noise up. Post-normalization
         * a real pleth auto-gains to fill most of the 512-unit band (~500); noise is floored by
         * the upstream normalizer to a ~60-unit ripple around the band centre. 128 (25% of band)
         * separates them. TUNING KNOB.
         */
        private const val PPG_MIN_SPAN = 128.0

        /**
         * RESP artifact gate (field waveform-trace analysis): real breathing signal
         * lives below ~1e9; 1e9-2.1e9 is a quantized staircase artifact and ~±2.147e9 is the
         * INT32 saturation rail. Samples at/above this magnitude become NaN - drawn as a
         * pen-lift gap and excluded from the per-sweep rescale min/max, so artifacts can't
         * blow the Y range up and shrink the real trace. Magnitude heuristic until the sensor vendor
         * documents a flag-based invalid marker. TUNING KNOB.
         */
        const val RESP_ARTIFACT_LIMIT = 1e9
    }

    override fun configure(xyDataType: StreamKind) {
        super.configure(xyDataType)
        when (xyDataType) {
            StreamKind.PPG_IR -> {
                samplingRate = 64 // reference PPG sampling rate
                useAutoRange = false
                // Chart is fed SERVER-BAND values (pre-normalized, draw == send) —
                // already HPF/LPF-filtered and auto-gained into [1856, 2368] upstream. A chart-side
                // filter would re-process the banded signal and re-centre it at 0 — must be None.
                processor = SampleFilter.None
            }
            StreamKind.Resp -> {
                samplingRate = 26
                gapBridgeCeilingMs = 1000.0 // RESP packets are ~269ms; bridge longer gaps so RESP reads continuous
                useAutoRange = false
                // Draw == send (ECG/PPG parity): samples arrive already artifact-gated, bandpassed
                // (0.1-0.8 Hz) and per-sweep auto-gained into the server band [1856, 2368] upstream
                // upstream in the host ingest layer. Raw counts were "too spread out" (baseline wander) —
                // the wire bandpass removes the wander and the auto-gain refills the band, so the
                // on-screen RESP IS the uploaded waveform. A chart-side filter would re-process the
                // banded signal — must be None (same as PPG_IR).
                processor = SampleFilter.None
            }
            else -> {}
        }
    }

    override fun attach(surface: SweepView, color: Int, yMin: Float, yMax: Float) {
        super.attach(surface, color, yMin, yMax)
        // PPG_IR and RESP both draw the padded server band with per-sweep dynamic VIEWPORT rescale.
        // Data is fixed-mapped upstream (grooves preserved); the rescale only frames each sweep.
        when (xyDataType) {
            StreamKind.PPG_IR -> {
                // Draw == send (ECG parity): samples arrive already normalized into the server band
                // [1856, 2368]. The normalizer's 2 s rolling auto-gain does the amplitude work in
                // the DATA, so the window is effectively fixed and recovery from noise needs no
                // multi-sweep zoom — within ~2 s of signal return the data itself fills the band.
                // The per-sweep dynamic rescale (max*1.1 / min - max*0.1) survives only to trim
                // padding around a live sweep; window writes stay per-sweep (product requirement).
                surface.setRange(PPG_BAND_WINDOW)
                dynamicRescale = true
                dynamicFallback = PPG_BAND_WINDOW
                // Minimum sweep pk-pk before zooming in: a gated/noise sweep (normalizer floor pins
                // noise near the band centre) holds the full-band window so ripple draws near-flat,
                // and a real pleth is never drawn smaller than its share of the fixed band.
                dynamicMinSpan = PPG_MIN_SPAN
                dynamicPadFraction = PPG_PAD_FRACTION
            }
            StreamKind.Resp -> {
                // Per-sweep WINDOW rescale (PPG parity, non-negotiable) on FIXED-MAP data. The grooves
                // live in the DATA — respToBand preserves breath morphology + amplitude, it is NOT the
                // old per-sweep DATA auto-gain that flattened them. This rescale only moves the Y-axis
                // VIEWPORT to frame each sweep, so a breath is never clipped to a flat rail line and
                // never a sliver. Same server band [1856,2368] as PPG_IR → reuse its padded window +
                // noise gate. A flat/apnea sweep (pk-pk < gate) holds the padded band instead of
                // zooming noise up.
                surface.setRange(PPG_BAND_WINDOW)
                dynamicRescale = true
                dynamicFallback = PPG_BAND_WINDOW
                dynamicMinSpan = PPG_MIN_SPAN
            }
            else -> {}
        }
    }

    fun resetFilter() {}

    override fun setSampleRate(freq: Int) {
        samplingRate = freq
        refreshCapacity(freq)
    }
}
