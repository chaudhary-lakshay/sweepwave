package dev.sweepwave.poc.geometry

/**
 * Display-only, error-bounded reduction of touching line segments.
 * Keeps the first and last vertex of each chain and the first vertex of each 32 px block.
 * Every dropped vertex stays within 0.25 px vertically of the written line.
 * Never joins separate chains. One pass, in place, no allocation.
 */
object LineReducer {
    const val TOLERANCE_PX = 0.25
    const val BLOCK_PX = 32

    /** lines holds count/4 segments x0,y0,x1,y1. Returns floats kept, written from index 0. */
    fun reduceInPlace(lines: FloatArray, count: Int): Int {
        var write = 0
        var i = 0
        var ax = 0f; var ay = 0f
        var ex = 0f; var ey = 0f
        var lo = Double.NEGATIVE_INFINITY
        var hi = Double.POSITIVE_INFINITY
        while (i < count) {
            val nx0 = lines[i]; val ny0 = lines[i + 1]
            val nx1 = lines[i + 2]; val ny1 = lines[i + 3]
            if (i > 0 && nx0 == ex && ny0 == ey) {
                // Chain continues. E may be dropped only when forward, inside the
                // same block as A, and the line A-N stays within the tolerance band.
                if (ex > ax && nx1 > ex &&
                    Math.floor(ex / BLOCK_PX.toDouble()) == Math.floor(ax / BLOCK_PX.toDouble())) {
                    lo = maxOf(lo, (ey - TOLERANCE_PX - ay) / (ex - ax).toDouble())
                    hi = minOf(hi, (ey + TOLERANCE_PX - ay) / (ex - ax).toDouble())
                    val slope = (ny1 - ay) / (nx1 - ax).toDouble()
                    if (slope >= lo && slope <= hi) {
                        ex = nx1; ey = ny1
                        i += 4
                        continue
                    }
                }
            }
            // Write the pending A-E; the next one starts here, touching or not.
            if (i > 0) {
                lines[write] = ax; lines[write + 1] = ay
                lines[write + 2] = ex; lines[write + 3] = ey
                write += 4
            }
            ax = nx0; ay = ny0
            ex = nx1; ey = ny1
            lo = Double.NEGATIVE_INFINITY
            hi = Double.POSITIVE_INFINITY
            i += 4
        }
        if (count > 0) {
            lines[write] = ax; lines[write + 1] = ay
            lines[write + 2] = ex; lines[write + 3] = ey
            write += 4
        }
        return write
    }
}
