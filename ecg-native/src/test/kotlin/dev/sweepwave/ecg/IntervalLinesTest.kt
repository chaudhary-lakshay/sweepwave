package dev.sweepwave.ecg

import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.time.NS_PER_SECOND
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [intervalLines], [lineLevel] and [lineY], per
 * docs/ecg-interval-demo.md. Every expected value is a hand-written literal;
 * times are in ns, M = 1 ms.
 */
class IntervalLinesTest {
    private companion object {
        const val SEC = NS_PER_SECOND
        const val W = 1000
    }

    private fun paint(vararg runs: Pair<Int, IntRange>): IntArray {
        val a = IntArray(EcgModel.SAMPLES)
        for ((cls, range) in runs) for (i in range) a[i] = cls
        return a
    }

    /** Window 0: T 2..2.1, P 2.4..2.6, QRS 3..3.2, T 4..4.1, P 5..5.2,
     * QRS 6..6.2, T 7..7.2, P 7.4..7.5 s. Two beats, the last has no next QRS. */
    private val st = AnnotationState.start(1, 0, 10 * SEC)
        .settle(1, 0, WindowOutcome.Analysed(paint(
            3 to 1000..1050, 1 to 1200..1300, 2 to 1500..1600, 3 to 2000..2050,
            1 to 2500..2600, 2 to 3000..3100, 3 to 3500..3600, 1 to 3700..3750)), 10 * SEC)

    @Test
    fun linesOfTheFirstBeatAreTheRegionEnds() {
        // PR 2.4..3 s, QRS 3..3.2 s, QT 3..4.1 s, CENTRE the middles 3.1..6.1 s.
        assertEquals(
            listOf(
                IntervalLine(Interval.PR, 2_400_000_000L, 3_000_000_000L),
                IntervalLine(Interval.QRS, 3_000_000_000L, 3_200_000_000L),
                IntervalLine(Interval.QT, 3_000_000_000L, 4_100_000_000L),
                IntervalLine(Interval.CENTRE, 3_100_000_000L, 6_100_000_000L),
            ),
            intervalLines(st, BeatRef(1, 0, 3_000_000_000L))
        )
    }

    @Test
    fun linesSkipUnavailableValues() {
        // The second beat has no next QRS, so only three lines; the P at
        // 7.4 s keeps its T off the span edge, so QT is measured.
        assertEquals(
            listOf(
                IntervalLine(Interval.PR, 5_000_000_000L, 6_000_000_000L),
                IntervalLine(Interval.QRS, 6_000_000_000L, 6_200_000_000L),
                IntervalLine(Interval.QT, 6_000_000_000L, 7_200_000_000L),
            ),
            intervalLines(st, BeatRef(1, 0, 6_000_000_000L))
        )
    }

    @Test
    fun linesOfAStaleBeatAreNone() {
        assertEquals(emptyList<IntervalLine>(), intervalLines(st.restart(2), BeatRef(1, 0, 3_000_000_000L)))
    }

    // --- pixels of the line ends --------------------------------------------

    private fun sweep(originNs: Long = 0) =
        Viewport(ViewMode.SWEEP, W, 100, 10 * SEC, 0.0, 1.0, eraseNs = 300_000_000L, originNs = originNs)

    private fun scroll() = Viewport(ViewMode.SCROLL, W, 100, 10 * SEC, 0.0, 1.0)

    /** Both line ends at the pixels of the drawn span ends. */
    private fun endsAreAtTheSpanEnds(v: Viewport, wm: Long, line: IntervalLine) {
        val parts = StripGeometry.spans(v, wm, line.fromNs, line.toNs)
        assertTrue("line $line drawn", parts.isNotEmpty())
        assertEquals(StripGeometry.xOf(v, wm, line.fromNs)!!, parts.first().x0, 1e-9)
        assertEquals(StripGeometry.xOf(v, wm, line.toNs)!!, parts.last().x1, 1e-9)
    }

    @Test
    fun lineEndsInScroll() {
        val v = scroll()
        val wm = 8 * SEC
        for (line in intervalLines(st, BeatRef(1, 0, 3_000_000_000L))) {
            // No wrap in scroll: one part only.
            assertEquals(1, StripGeometry.spans(v, wm, line.fromNs, line.toNs).size)
            endsAreAtTheSpanEnds(v, wm, line)
        }
        // Hand-computed: lower = -2 s, so x of 2.4 s is (2.4 + 2) * 100 px/s
        // = 440 and x of 3 s is 500.
        assertEquals(440.0, StripGeometry.xOf(v, wm, 2_400_000_000L)!!, 1e-9)
        assertEquals(500.0, StripGeometry.xOf(v, wm, 3_000_000_000L)!!, 1e-9)
    }

    @Test
    fun lineEndsInSweep() {
        val v = sweep()
        val wm = 8 * SEC
        for (line in intervalLines(st, BeatRef(1, 0, 3_000_000_000L))) {
            endsAreAtTheSpanEnds(v, wm, line)
        }
        // Hand-computed: x of 3 s is 300, x of 6.1 s is 610.
        assertEquals(300.0, StripGeometry.xOf(v, wm, 3_000_000_000L)!!, 1e-9)
        assertEquals(610.0, StripGeometry.xOf(v, wm, 6_100_000_000L)!!, 1e-9)
    }

    @Test
    fun lineEndsWhenTheLineWrapsInSweep() {
        // Origin 3 s, watermark 18 s: the phase wraps at 13 s.
        val v = sweep(originNs = 3 * SEC)
        val wm = 18 * SEC
        val line = IntervalLine(Interval.CENTRE, 12_500_000_000L, 13_500_000_000L)
        val parts = StripGeometry.spans(v, wm, line.fromNs, line.toNs)
        // Two parts: the first ends at the width, the second starts at 0.
        assertEquals(2, parts.size)
        // x of 12.5 s is phase 9.5 s = 950; x of 13.5 s is phase 0.5 s = 50.
        assertEquals(950.0, StripGeometry.xOf(v, wm, 12_500_000_000L)!!, 1e-9)
        assertEquals(50.0, StripGeometry.xOf(v, wm, 13_500_000_000L)!!, 1e-9)
        endsAreAtTheSpanEnds(v, wm, line)
    }

    // --- line levels and y ----------------------------------------------------

    @Test
    fun lineLevels() {
        assertEquals(0, lineLevel(Interval.CENTRE))
        assertEquals(1, lineLevel(Interval.PR))
        assertEquals(1, lineLevel(Interval.QT))
        assertEquals(2, lineLevel(Interval.QRS))
        assertEquals(3, LINE_LEVELS)
    }

    @Test
    fun lineYIsInsideThePadding() {
        val padding = 24f
        var previous = -1f
        for (level in 0 until LINE_LEVELS) {
            val y = lineY(level, padding)
            // 24 / 4, 48 / 4 and 72 / 4: quarter steps of the padding.
            assertEquals(6f * (level + 1), y, 1e-6f)
            assertTrue("level $level at $y", y > 0f && y < padding)
            assertTrue("level $level below the previous", y > previous)
            previous = y
        }
        assertThrows(IllegalArgumentException::class.java) { lineY(-1, padding) }
        assertThrows(IllegalArgumentException::class.java) { lineY(LINE_LEVELS, padding) }
    }
}