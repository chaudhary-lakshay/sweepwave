package io.github.chaudharylakshay.sweepwave

import org.junit.Assert.assertEquals
import org.junit.Test

class SweepViewMappingTest {

    @Test
    fun xMappingGutterAndEdges() {
        assertEquals(30f, SweepView.mapX(0.0, 10000.0, 1030f, 30f), 0.001f)
        assertEquals(1030f, SweepView.mapX(10000.0, 10000.0, 1030f, 30f), 0.001f)
        assertEquals(530f, SweepView.mapX(5000.0, 10000.0, 1030f, 30f), 0.001f)
    }

    @Test
    fun yMappingTopBottomCenter() {
        assertEquals(0f, SweepView.mapY(1.25, -1.25, 1.25, 100f), 0.001f)
        assertEquals(100f, SweepView.mapY(-1.25, -1.25, 1.25, 100f), 0.001f)
        assertEquals(50f, SweepView.mapY(0.0, -1.25, 1.25, 100f), 0.001f)
    }

    @Test
    fun degenerateInputsAreSafe() {
        assertEquals(30f, SweepView.mapX(5.0, 0.0, 1030f, 30f), 0.001f)
        assertEquals(50f, SweepView.mapY(0.5, 1.0, 1.0, 100f), 0.001f)
    }
}
