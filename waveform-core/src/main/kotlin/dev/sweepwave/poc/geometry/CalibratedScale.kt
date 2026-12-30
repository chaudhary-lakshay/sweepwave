package dev.sweepwave.poc.geometry

/**
 * Pure pixel math for the opt-in calibrated view of synthetic waveforms.
 * No Android dependencies; every unit test here is a numeric identity.
 *
 * Inputs: a time scale in mm/s, an amplitude scale in mm/mV, and separate
 * horizontal and vertical pixels per mm. The pixels-per-mm values are meant
 * to come from device-reported DPI (dpi / 25.4). Those are reported values,
 * not measurements: this math never verifies a physical size on glass.
 */
class CalibratedScale(
    val timeMmPerSec: Double,
    val amplitudeMmPerMv: Double,
    val pixelsPerMmX: Double,
    val pixelsPerMmY: Double
) {
    init {
        for (value in arrayOf(timeMmPerSec, amplitudeMmPerMv, pixelsPerMmX, pixelsPerMmY)) {
            require(value.isFinite() && value > 0.0) {
                "Calibrated scale inputs must be finite and positive"
            }
        }
    }

    /** Horizontal pixels per second of signal time. */
    val pixelsPerSecond: Double get() = timeMmPerSec * pixelsPerMmX

    /** Vertical pixels per millivolt. Independent of the horizontal chain. */
    val pixelsPerMv: Double get() = amplitudeMmPerMv * pixelsPerMmY

    /** Pixel x for a time in seconds, counted from the left edge. */
    fun xForTime(seconds: Double): Double {
        require(seconds.isFinite()) { "Time must be finite" }
        return seconds * pixelsPerSecond
    }

    /**
     * Pixel y for a value in mV within a plot of the given height in pixels.
     * 0 mV sits at the vertical center and a higher voltage is a smaller y.
     */
    fun yForValue(mv: Double, plotHeight: Double): Double {
        require(mv.isFinite() && plotHeight.isFinite() && plotHeight > 0.0) {
            "Value and plot height must be finite; plot height must be positive"
        }
        return plotHeight / 2.0 - mv * pixelsPerMv
    }

    /** Total seconds visible across a plot of the given width in pixels. */
    fun visibleSeconds(plotWidth: Double): Double {
        require(plotWidth.isFinite() && plotWidth > 0.0) { "Plot width must be finite and positive" }
        return plotWidth / pixelsPerSecond
    }

    /** Total mV visible across a plot of the given height in pixels (symmetric around 0). */
    fun visibleMv(plotHeight: Double): Double {
        require(plotHeight.isFinite() && plotHeight > 0.0) { "Plot height must be finite and positive" }
        return plotHeight / pixelsPerMv
    }
}