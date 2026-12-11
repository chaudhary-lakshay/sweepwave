package dev.sweepwave.poc.time

const val NS_PER_SECOND = 1_000_000_000L
const val MAX_EPOCH_NS = 86_400L * NS_PER_SECOND
const val MAX_SAMPLES = 86_400_001L

private fun gcd(a: Long, b: Long): Long {
    var x = a
    var y = b
    while (y != 0L) { val r = x % y; x = y; y = r }
    return x
}

/** Exact positive rational Hz; normalize before applying representation bounds. */
class SampleRate(numerator: Long, denominator: Long = 1) {
    val numerator: Long
    val denominator: Long
    init {
        require(numerator > 0 && denominator > 0)
        val g = gcd(numerator, denominator)
        this.numerator = numerator / g
        this.denominator = denominator / g
        require(this.numerator <= 1_000_000 && this.denominator <= 1_000_000)
        require(this.numerator >= this.denominator && this.numerator <= 1000 * this.denominator)
    }
    private val periodNumerator = Math.multiplyExact(NS_PER_SECOND, this.denominator)
    private val quotient = periodNumerator / this.numerator
    private val remainder = periodNumerator % this.numerator

    fun offsetAt(index: Long): Long {
        require(index in 0..MAX_SAMPLES)
        return Math.addExact(
            Math.multiplyExact(index, quotient),
            Math.multiplyExact(index, remainder) / numerator
        )
    }

    fun ceilSamples(durationNs: Long): Long {
        require(durationNs in 0..MAX_EPOCH_NS)
        // Split whole seconds before multiplication; fraction denominator <= 1e15.
        val wholeScaled = Math.multiplyExact(durationNs / NS_PER_SECOND, numerator)
        val whole = wholeScaled / denominator
        val fraction = Math.addExact(
            Math.multiplyExact(wholeScaled % denominator, NS_PER_SECOND),
            Math.multiplyExact(durationNs % NS_PER_SECOND, numerator)
        )
        return Math.addExact(whole, fraction / periodNumerator + if (fraction % periodNumerator == 0L) 0L else 1L)
    }
}

class RegularTimeline(val rate: SampleRate, val firstOffsetNs: Long, val sampleCount: Long) {
    init {
        require(firstOffsetNs in 0..MAX_EPOCH_NS)
        require(sampleCount in 1..MAX_SAMPLES)
        require(Math.addExact(firstOffsetNs, rate.offsetAt(sampleCount - 1)) <= MAX_EPOCH_NS)
    }
    val lastTimeNs: Long get() = timeAt(sampleCount - 1)
    val coverageEndNs: Long get() = timeAt(sampleCount)
    /** N is legal only as exclusive coverage boundary, never a sample. */
    fun timeAt(index: Long): Long {
        require(index in 0..sampleCount)
        return Math.addExact(firstOffsetNs, rate.offsetAt(index))
    }
    /** Number of expected sample slots with timestamp <= watermark. */
    fun expectedThrough(watermarkNs: Long): Long {
        var lo = 0L
        var hi = sampleCount
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (timeAt(mid) <= watermarkNs) lo = mid + 1 else hi = mid
        }
        return lo
    }
    internal fun cursor(firstIndex:Long):TimelineCursor=TimelineCursor(this,firstIndex)
    fun chunkSize(firstIndex: Long, maxCount: Int = 256, maxSpanNs: Long = 100_000_000L): Int {
        require(firstIndex in 0 until sampleCount)
        require(maxCount in 1..256 && maxSpanNs in 0..100_000_000L)
        val start = timeAt(firstIndex)
        val cap = minOf(maxCount.toLong(), sampleCount - firstIndex).toInt()
        var count = 1
        while (count < cap && timeAt(firstIndex + count) - start <= maxSpanNs) count++
        return count
    }
}

/** Exact forward-only cursor, owner-local; no sample arrays or accumulated floating-point error. */
internal class TimelineCursor(private val timeline:RegularTimeline,firstIndex:Long) {
    private val den=timeline.rate.numerator
    private val period=NS_PER_SECOND*timeline.rate.denominator
    private val step=period/den
    private val remainder=period%den
    var index=firstIndex
        private set
    var timeNs=timeline.timeAt(firstIndex)
        private set
    private var residue=firstIndex*remainder%den
    fun advance(){
        check(index<timeline.sampleCount)
        timeNs+=step
        residue+=remainder
        if(residue>=den){residue-=den;timeNs++}
        index++
    }
}