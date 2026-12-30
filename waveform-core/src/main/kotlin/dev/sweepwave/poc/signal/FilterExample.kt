package dev.sweepwave.poc.signal

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import kotlin.math.PI
import kotlin.math.sin

/**
 * The three fixed synthetic recordings of the filter comparison screen.
 * Deterministic (seed [SEED]), pure Kotlin, no Android. Missing samples stay
 * NaN with [SampleQuality.MISSING]; nothing is ever interpolated.
 * Synthetic educational data only; not a physiological or diagnostic model.
 */
enum class FilterProfile(
    val id: String,
    val kind: SignalKind,
    val unit: String,
    val rateHz: Long,
    val sampleCount: Int,
    val highPassHz: Double,
    val lowPassHz: Double,
    val mainsFrequencies: List<Int>,
    val gapRange: IntRange,
    val peakGapRange: IntRange,
    val peakCenters: List<Int>,
    val peakHalfWindow: Int
) {
    ECG("ECG", SignalKind.ECG, "mV", 360L, 1081, 0.5, 40.0, listOf(50, 60),
        504..575, 342..413, listOf(92, 380, 668, 956), 25),
    PLETH("Pleth", SignalKind.PLETH, "a.u.", 125L, 376, 0.5, 40.0, listOf(50, 60),
        175..199, 147..171, listOf(59, 159, 259, 359), 12),
    RESP("Resp", SignalKind.IMPEDANCE_RESP, "a.u.", 50L, 601, 0.05, 2.0, emptyList(),
        280..319, 220..259, listOf(42, 242, 442), 35);

    /** Fixed synthetic interference tone for profiles without a mains option. */
    val syntheticInterferenceHz: Int get() = if (mainsFrequencies.isEmpty()) 10 else 0

    val rate: SampleRate = SampleRate(rateHz)

    val durationSeconds: Double get() = (sampleCount - 1).toDouble() / rateHz

    val peakWindows: List<IntRange> get() = peakCenters.map { peakWindow(it) }

    val description: String get() = when (this) {
        ECG -> "Synthetic ECG with drift and mains noise"
        PLETH -> "Synthetic plethysmograph with drift and mains noise"
        RESP -> "Synthetic respiration with drift and synthetic $syntheticInterferenceHz Hz interference"
    }

    init {
        require(gapRange.all { it in 0 until sampleCount })
        require(peakGapRange.all { it in 0 until sampleCount })
        peakWindows.forEach { require(it.first >= 0 && it.last < sampleCount) }
    }

    fun peakWindow(center: Int): IntRange = (center - peakHalfWindow)..(center + peakHalfWindow)

    /** Gap wording such as "1.4 to 1.6", derived from sample indices at this rate. */
    fun gapText(onPeak: Boolean): String {
        val range = if (onPeak) peakGapRange else gapRange
        return "${range.first.toDouble() / rateHz} to ${(range.last + 1).toDouble() / rateHz}"
    }

    /**
     * One recording of [sampleCount] slots. gap: 0 none, 1 mid-trace gap,
     * 2 gap over a peak. mainsHz: 0.0 selects the clean generator output;
     * otherwise a positive tone frequency. Profiles with mains accept only
     * their listed frequencies; profiles without mains accept any positive
     * value and apply the fixed synthetic interference instead.
     */
    fun generate(gap: Int, mainsHz: Double): List<GeneratedSample> {
        require(gap in 0..2) { "gap must be 0, 1 or 2" }
        if (mainsHz != 0.0) {
            require(mainsHz > 0.0) { "mainsHz must be 0 or positive" }
            require(mainsFrequencies.isEmpty() || mainsHz in mainsFrequencies.map { it.toDouble() }) {
                "$id has no $mainsHz Hz interference option"
            }
        }
        val channel = RegularChannel(id, kind, unit, RegularTimeline(rate, 0, sampleCount.toLong()))
        val generator = SyntheticSignal(SEED)
        return (0 until sampleCount).map { i ->
            val sample = generator.sample(channel, i.toLong())
            val t = i.toDouble() / rateHz
            when {
                gap == 1 && i in gapRange ->
                    sample.copy(value = Double.NaN, quality = SampleQuality.MISSING)
                gap == 2 && i in peakGapRange ->
                    sample.copy(value = Double.NaN, quality = SampleQuality.MISSING)
                mainsHz == 0.0 -> sample
                else -> {
                    // Added left to right as value + drift + tone, matching the historical ECG formula exactly.
                    val drift = if (mainsFrequencies.isEmpty()) 0.15 * sin(2 * PI * 0.02 * t)
                        else 0.15 * sin(PI * t)
                    // Never mains at this rate: 50 Hz sampled at 50 Hz is zero everywhere and
                    // 60 Hz would alias to 10 Hz. This is synthetic interference, not mains hum.
                    val toneHz = if (mainsFrequencies.isEmpty()) syntheticInterferenceHz.toDouble() else mainsHz
                    val tone = 0.06 * sin(2 * PI * toneHz * t)
                    sample.copy(value = sample.value + drift + tone)
                }
            }
        }
    }

    /**
     * Usable filter mask bits: 1 = high-pass, 2 = notch, 4 = low-pass.
     * Bit 2 is dropped when the profile has no mains option at all, or when the
     * notch frequency is not a valid frequency at this sample rate, decided by
     * [isValidFrequency], not by the signal name.
     */
    fun usableMask(mainsHz: Double): Int {
        var mask = 1 or 2 or 4
        if (mainsFrequencies.isEmpty() || !isValidFrequency(rate, mainsHz)) mask = mask and 2.inv()
        return mask
    }

    /**
     * Filter stages for a mask bit combination (see [usableMask]). A mask that
     * asks for a notch this rate cannot represent is refused, not silently changed.
     */
    fun stages(mask: Int, mainsHz: Double): List<FilterStage> = buildList {
        if (mask and 1 != 0) add(FilterStage(Response.HIGH_PASS, highPassHz))
        if (mask and 2 != 0) {
            require(mainsFrequencies.isNotEmpty()) { "$id has no notch option" }
            require(isValidFrequency(rate, mainsHz)) {
                "Notch $mainsHz Hz is not possible at $rateHz samples per second: " +
                    "Frequency must be below Nyquist"
            }
            add(FilterStage(Response.NOTCH, mainsHz))
        }
        if (mask and 4 != 0) add(FilterStage(Response.LOW_PASS, lowPassHz))
    }

    companion object {
        /** Generator seed shared with the historical ECG example. */
        const val SEED = 17L
    }
}
