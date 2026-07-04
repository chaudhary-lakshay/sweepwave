package io.github.chaudharylakshay.sweepwave

/**
 * Append-ordered (x, y) point store for one sweep trace — replaces a retained chart-series model.
 * x is modded sweep time (non-monotonic); y = NaN means pen-lift.
 *
 * Threading: NOT self-synchronized. All mutators and [copyOut] must run under the caller's
 * own lock (the data source's seriesLock) — mirroring how legacy chart series was only ever mutated
 * inside render-batching.
 */
class TraceBuffer(initialCapacity: Int = 4096) {
    private var xs = DoubleArray(initialCapacity.coerceAtLeast(16))
    private var ys = DoubleArray(initialCapacity.coerceAtLeast(16))
    private var head = 0 // index of oldest point
    private var count = 0

    val size: Int get() = count

    fun append(x: Double, y: Double) {
        if (count == xs.size) grow()
        val i = (head + count) % xs.size
        xs[i] = x
        ys[i] = y
        count++
    }

    /** Remove [n] oldest points (time-based front eviction). Only front removal is supported. */
    fun removeRange(start: Int, n: Int) {
        require(start == 0) { "only front eviction supported" }
        val d = n.coerceIn(0, count)
        head = (head + d) % xs.size
        count -= d
    }

    fun clear() {
        head = 0
        count = 0
    }

    fun xAt(i: Int): Double = xs[(head + i) % xs.size]
    fun yAt(i: Int): Double = ys[(head + i) % xs.size]

    /** Copy up to min(size, capacity) points, oldest first, into parallel float arrays. Returns the count copied. */
    fun copyOut(outX: FloatArray, outY: FloatArray): Int {
        val n = minOf(count, outX.size, outY.size)
        for (i in 0 until n) {
            val j = (head + i) % xs.size
            outX[i] = xs[j].toFloat()
            outY[i] = ys[j].toFloat()
        }
        return n
    }

    private fun grow() {
        val nx = DoubleArray(xs.size * 2)
        val ny = DoubleArray(xs.size * 2)
        for (i in 0 until count) {
            nx[i] = xs[(head + i) % xs.size]
            ny[i] = ys[(head + i) % xs.size]
        }
        xs = nx
        ys = ny
        head = 0
    }
}
