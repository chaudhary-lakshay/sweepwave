package io.github.chaudharylakshay.sweepwave.signal

import java.util.Arrays

internal class IirFilter(val b: DoubleArray, val a: DoubleArray) {
    private val xHistory = DoubleArray(b.size)
    private val yHistory = DoubleArray((a.size - 1).coerceAtLeast(1))

    fun step(input: Double): Double {
        // Shift xHistory right, prepend new sample
        xHistory.copyInto(xHistory, destinationOffset = 1, startIndex = 0, endIndex = xHistory.size - 1)
        xHistory[0] = input

        // Compute b sum: b[n]*x[n] + b[n-1]*x[n-1] + ...
        var bSum = 0.0
        for (i in b.indices) {
            bSum += b[i] * xHistory[i]
        }

        // Compute a sum: a[1]*y[n-1] + a[2]*y[n-2] + ...
        var aSum = 0.0
        for (i in 1 until a.size) {
            aSum += a[i] * yHistory[i - 1]
        }

        val output = (bSum - aSum) / a[0]

        // Shift yHistory right, prepend output
        yHistory.copyInto(yHistory, destinationOffset = 1, startIndex = 0, endIndex = yHistory.size - 1)
        yHistory[0] = output

        return output
    }

    fun reset() {
        Arrays.fill(xHistory, 0.0)
        Arrays.fill(yHistory, 0.0)
    }
}
