package io.github.chaudharylakshay.sweepwave

import org.junit.Assert.assertEquals
import org.junit.Test

class TraceBufferTest {

    @Test
    fun appendTrimParity() {
        val b = TraceBuffer(4)
        for (i in 0 until 10) b.append(i.toDouble(), i * 2.0)
        assertEquals(10, b.size)
        assertEquals(0.0, b.xAt(0), 0.0)
        b.removeRange(0, 3)
        assertEquals(7, b.size)
        assertEquals(3.0, b.xAt(0), 0.0)
        assertEquals(6.0, b.yAt(0), 0.0)
        for (i in 10 until 20) b.append(i.toDouble(), 0.0)
        assertEquals(17, b.size)
        assertEquals(19.0, b.xAt(16), 0.0)
        b.clear()
        assertEquals(0, b.size)
    }

    @Test
    fun snapshotCopiesOldestFirst() {
        val b = TraceBuffer(2)
        b.append(1.0, 10.0)
        b.append(2.0, 20.0)
        b.append(3.0, 30.0)
        b.removeRange(0, 1)
        val x = FloatArray(8)
        val y = FloatArray(8)
        val n = b.copyOut(x, y)
        assertEquals(2, n)
        assertEquals(2f, x[0], 0f)
        assertEquals(30f, y[1], 0f)
    }

    @Test
    fun trimMoreThanSizeClamps() {
        val b = TraceBuffer(4)
        b.append(1.0, 1.0)
        b.removeRange(0, 99)
        assertEquals(0, b.size)
    }
}
