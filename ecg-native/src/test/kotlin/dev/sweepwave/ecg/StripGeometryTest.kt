package dev.sweepwave.ecg

import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.time.NS_PER_SECOND
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class StripGeometryTest {
    private companion object {
        const val SEC = NS_PER_SECOND
        const val W = 1000
    }

    private fun sweep(originNs: Long = 0) =
        Viewport(ViewMode.SWEEP, W, 100, 10 * SEC, 0.0, 1.0, eraseNs = 300_000_000L, originNs = originNs)

    private fun scroll() = Viewport(ViewMode.SCROLL, W, 100, 10 * SEC, 0.0, 1.0)

    // --- xOf ---

    @Test
    fun xOfSweep() {
        val v = sweep()
        val wm = 8 * SEC
        assertEquals(800.0, StripGeometry.xOf(v, wm, 8 * SEC)!!, 1e-9)
        assertEquals(0.0, StripGeometry.xOf(v, wm, 0)!!, 1e-9)
        // lower = 8 - 10 + 0.3 = -1.7 s; lower itself and the future are hidden.
        assertNull(StripGeometry.xOf(v, wm, -1_700_000_000L))
        assertNull(StripGeometry.xOf(v, wm, 9 * SEC))
        // Non-zero origin: x follows (t - origin) mod duration.
        val o = sweep(originNs = SEC)
        assertEquals(500.0, StripGeometry.xOf(o, 9 * SEC, 6 * SEC)!!, 1e-9)
        assertEquals(0.0, StripGeometry.xOf(o, 11 * SEC, 11 * SEC)!!, 1e-9)
    }

    @Test
    fun xOfScroll() {
        val v = scroll()
        val wm = 8 * SEC
        // lower = -2 s.
        assertEquals(0.0, StripGeometry.xOf(v, wm, -2 * SEC)!!, 1e-9)
        assertEquals(200.0, StripGeometry.xOf(v, wm, 0)!!, 1e-9)
        assertNull(StripGeometry.xOf(v, wm, -2 * SEC - 1))
        assertNull(StripGeometry.xOf(v, wm, 9 * SEC))
    }

    // --- spans ---

    @Test
    fun spansScrollSingle() {
        val v = scroll()
        val spans = StripGeometry.spans(v, 8 * SEC, -2 * SEC, 8 * SEC)
        assertEquals(1, spans.size)
        assertEquals(PixelSpan(0.0, 1000.0, true, true), spans.single())
        // Left edge and playhead clip; ends then are not visible.
        val clipped = StripGeometry.spans(v, 8 * SEC, -3 * SEC, 9 * SEC).single()
        assertEquals(PixelSpan(0.0, 1000.0, false, false), clipped)
    }

    @Test
    fun spansSweepWrap() {
        val v = sweep()
        // No wrap: phase 0 to 8 s at watermark 8 s.
        val plain = StripGeometry.spans(v, 8 * SEC, 0, 8 * SEC)
        assertEquals(listOf(PixelSpan(0.0, 800.0, true, true)), plain)
        // Wrap at t = 0: first part ends at width, second starts at 0.
        val split = StripGeometry.spans(v, 8 * SEC, -1_500_000_000L, 8 * SEC)
        assertEquals(2, split.size)
        assertEquals(PixelSpan(850.0, 1000.0, true, false), split[0])
        assertEquals(PixelSpan(0.0, 800.0, false, true), split[1])
        // End after the playhead is cut.
        val cut = StripGeometry.spans(v, 8 * SEC, 7_500_000_000L, 9 * SEC)
        assertEquals(listOf(PixelSpan(750.0, 800.0, true, false)), cut)
        // Empty when fully future or fully before lower.
        assertEquals(emptyList<PixelSpan>(), StripGeometry.spans(v, 8 * SEC, 9 * SEC, 10 * SEC))
        assertEquals(emptyList<PixelSpan>(), StripGeometry.spans(v, 8 * SEC, -5 * SEC, -2 * SEC))
    }

    @Test
    fun spansZoom() {
        val region = WaveRegion(Wave.QRS, 0, 4 * SEC, 4_500_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        // 20 s duration: watermark 4.5 s, lower -15.2 s, no wrap.
        val wide = Viewport(ViewMode.SWEEP, W, 100, 20 * SEC, 0.0, 1.0, eraseNs = 300_000_000L)
        assertEquals(listOf(PixelSpan(200.0, 225.0, true, true)), StripGeometry.spans(wide, 4500_000_000L, region.onsetNs, region.offsetNs))
        // 5 s duration: watermark 4.5 s, lower -0.5 s.
        val mid = Viewport(ViewMode.SWEEP, W, 100, 5 * SEC, 0.0, 1.0, eraseNs = 300_000_000L)
        assertEquals(listOf(PixelSpan(800.0, 900.0, true, true)), StripGeometry.spans(mid, 4500_000_000L, region.onsetNs, region.offsetNs))
        // 2 s duration: watermark 4.5 s, lower 2.8 s, region at the very start.
        val narrow = Viewport(ViewMode.SWEEP, W, 100, 2 * SEC, 0.0, 1.0, eraseNs = 300_000_000L)
        assertEquals(listOf(PixelSpan(0.0, 250.0, true, true)), StripGeometry.spans(narrow, 4500_000_000L, region.onsetNs, region.offsetNs))
    }

    // --- timeAt ---

    @Test
    fun timeAtRoundTrip() {
        for (v in listOf(sweep(), scroll())) {
            val wm = 8 * SEC
            for (t in listOf(0L, 123_456_789L, 5 * SEC, wm)) {
                val x = StripGeometry.xOf(v, wm, t)
                assertNotNull("x of $t", x)
                val back = StripGeometry.timeAt(v, wm, x!!)
                assertNotNull("inverse of $t", back)
                // Within one pixel of record time (duration/width = 10 ms).
                assertTrue("|back - t| = ${back!! - t}", Math.abs(back - t) <= 10_000_000L)
            }
        }
    }

    @Test
    fun timeAtWithOrigin() {
        val v = sweep(originNs = 3_700_000_000L)
        val wm = 25 * SEC
        // Hand-computed: time 24.7 s has phase 1 s, so x = 100.0.
        assertEquals(100.0, StripGeometry.xOf(v, wm, 24_700_000_000L)!!, 1e-9)
        assertEquals(24_700_000_000L, StripGeometry.timeAt(v, wm, 100.0))
        // Time 18.7 s has phase 5 s, so x = 500.0.
        assertEquals(500.0, StripGeometry.xOf(v, wm, 18_700_000_000L)!!, 1e-9)
        assertEquals(18_700_000_000L, StripGeometry.timeAt(v, wm, 500.0))
        // Head at watermark 25 s has phase 1.3 s; the erased 300 ms covers
        // phases (1.3, 1.6] s, so x = 145.0 (phase 1.45 s) has no time.
        assertEquals(130.0, StripGeometry.xOf(v, wm, wm)!!, 1e-9)
        assertNull(StripGeometry.timeAt(v, wm, 145.0))
    }

    @Test
    fun timeAtRefusals() {
        val v = sweep()
        val wm = 8 * SEC
        // In the erased band (head at 8 s, erase 300 ms) the time does not exist.
        assertNull(StripGeometry.timeAt(v, wm, 815.0))
        assertNull(StripGeometry.timeAt(v, wm, -1.0))
        assertNull(StripGeometry.timeAt(v, wm, 1001.0))
        // Scroll: times before 0 are refused even though lower is negative.
        val s = scroll()
        assertNull(StripGeometry.timeAt(Viewport(ViewMode.SCROLL, W, 100, 10 * SEC, 0.0, 1.0), 1 * SEC, 800.0))
    }

    // --- regionAt ---

    @Test
    fun regionAt() {
        val v = sweep()
        val wm = 8 * SEC
        val inside = WaveRegion(Wave.QRS, 0, 7_500_000_000L, 8 * SEC, false, false, CrossCheck.NOT_CROSS_CHECKED)
        val other = WaveRegion(Wave.T, 0, 6_000_000_000L, 6_500_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        assertSame(inside, StripGeometry.regionAt(listOf(inside, other), v, wm, 775.0, 10.0))
        // Exactly on the span end.
        assertSame(inside, StripGeometry.regionAt(listOf(inside), v, wm, 800.0, 0.0))
        // In the slop, outside the slop.
        assertSame(inside, StripGeometry.regionAt(listOf(inside), v, wm, 810.0, 50.0))
        assertNull(StripGeometry.regionAt(listOf(inside), v, wm, 820.0, 10.0))
        // Tie: the earlier region wins. a ends at 7.9 s (x 790), b starts at
        // 7.92 s (x 792): x = 791 is one pixel from both.
        val a = WaveRegion(Wave.P, 0, 7_500_000_000L, 7_900_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        val b = WaveRegion(Wave.T, 0, 7_920_000_000L, 8 * SEC, false, false, CrossCheck.NOT_CROSS_CHECKED)
        assertSame(a, StripGeometry.regionAt(listOf(a, b), v, wm, 791.0, 1.0))
        // Erased or future regions are never returned.
        val future = WaveRegion(Wave.QRS, 0, 9 * SEC, 9_500_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        assertNull(StripGeometry.regionAt(listOf(future), v, wm, 500.0, 1000.0))
        // Partly erased: only the visible part counts.
        val partly = WaveRegion(Wave.QRS, 0, 7_900_000_000L, 8_500_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        assertSame(partly, StripGeometry.regionAt(listOf(partly), v, wm, 795.0, 5.0))
    }

    // --- Cross test against erasedColumns ---

    @Test
    fun spansNeverCoverErasedColumns() {
        val rnd = Random(7)
        val v = sweep(originNs = 3 * SEC)
        val wm = 8_300_000_000L
        val out = IntArray(4)
        val n = v.erasedRanges(wm, out)
        val erased = ArrayList<IntArray>()
        var i = 0
        while (i < n) {
            erased.add(intArrayOf(out[i], out[i + 1]))
            i += 2
        }
        for (k in 0 until 500) {
            val from = rnd.nextLong(15 * SEC)
            val to = from + rnd.nextLong(3 * SEC)
            for (s in StripGeometry.spans(v, wm, from, to)) {
                for (e in erased) {
                    val overlap = minOf(s.x1, e[1].toDouble()) - maxOf(s.x0, e[0].toDouble())
                    assertTrue("span $s over erased [${e[0]},${e[1]})", overlap <= 1.0)
                }
            }
        }
    }
}