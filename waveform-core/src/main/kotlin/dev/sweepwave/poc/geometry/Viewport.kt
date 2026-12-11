package dev.sweepwave.poc.geometry

import dev.sweepwave.poc.time.MAX_EPOCH_NS
import dev.sweepwave.poc.time.NS_PER_SECOND
import kotlin.math.abs

enum class ViewMode { SWEEP, SCROLL }

data class Viewport(
    val mode: ViewMode,
    val width: Int,
    val height: Int,
    val durationNs: Long,
    val minValue: Double,
    val maxValue: Double,
    val eraseNs: Long = 0L,
    val originNs: Long = 0L,
    val invert: Boolean = false
) {
    init {
        require(width in 1..4096 && height in 1..4096)
        require(durationNs in 1..30 * NS_PER_SECOND)
        require(originNs in -MAX_EPOCH_NS..MAX_EPOCH_NS)
        require(minValue.isFinite() && maxValue.isFinite())
        require(abs(minValue) <= 1e12 && abs(maxValue) <= 1e12)
        require((maxValue - minValue).isFinite() && maxValue - minValue >= 1e-12)
        if (mode == ViewMode.SWEEP) {
            require(eraseNs in 1 until durationNs)
            require(eraseNs * width >= durationNs) { "Erase interval must cover at least one pixel" }
        } else require(eraseNs == 0L)
    }

    fun headPhase(watermarkNs: Long): Long {
        require(watermarkNs in 0..MAX_EPOCH_NS)
        return Math.floorMod(watermarkNs - originNs, durationNs)
    }

    fun lowerTime(watermarkNs: Long): Long =
        watermarkNs - durationNs + if (mode == ViewMode.SWEEP) eraseNs else 0

    /** Exact integer pixel-center oracle. Head overlay is not measured trace. */
    fun erasedColumn(x: Int, watermarkNs: Long): Boolean {
        require(x in 0 until width)
        if (mode != ViewMode.SWEEP || watermarkNs < 0) return false
        val w = width.toLong()
        val h = headPhase(watermarkNs)
        val r = Math.floorMod((2L * x + 1) * durationNs - 2 * w * h, 2 * w * durationNs)
        return r > 0 && r <= 2 * w * eraseNs
    }

    /**
     * Sorted half-open erased column ranges, packed into caller-owned array.
     * Returns the number of written integers (0, 2, or 4).
     * The unwrapped interval is strictly after the head and includes the erase end.
     * All intermediates fit Long under Viewport bounds (maximum < 5e14).
     */
    fun erasedRanges(watermarkNs:Long, out:IntArray):Int {
        require(out.size>=4)
        if(mode!=ViewMode.SWEEP || watermarkNs<0)return 0
        val t=durationNs
        val twiceWidth=2L*width
        val h=headPhase(watermarkNs)
        val start=Math.floorDiv(twiceWidth*h-t,2*t)+1
        val end=Math.floorDiv(twiceWidth*(h+eraseNs)-t,2*t)+1
        val count=(end-start).toInt()
        if(count==0)return 0
        val left=Math.floorMod(start,width.toLong()).toInt()
        val right=left+count
        if(right<=width){out[0]=left;out[1]=right;return 2}
        out[0]=0;out[1]=right-width;out[2]=left;out[3]=width
        return 4
    }

    /** Display only; source values are never modified. */
    internal fun displayValue(value: Double) = if (invert) -value else value
    internal fun y(value: Double) = height * (maxValue - value) / (maxValue - minValue)
}
