package dev.sweepwave.ecg

import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.store.PrerecordedTrace
import dev.sweepwave.poc.time.NS_PER_SECOND
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DemoStripTest {
    private companion object {
        const val SEC = NS_PER_SECOND
    }

    private fun f64(vararg v: Double): ByteArray {
        val buf = ByteBuffer.allocate(v.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        buf.asDoubleBuffer().put(v)
        return buf.array()
    }

    private fun reader(files: Map<String, ByteArray>): (String) -> ByteArray =
        { name -> files[name] ?: throw IllegalArgumentException("no file $name") }

    // AAA: 360 Hz, 720 samples (2 s), NaN at 360..362; BBB: 500 Hz, 500 samples (1 s).
    private val aaaValues = DoubleArray(720) { if (it in 360..362) Double.NaN else 0.5 + 0.001 * it }
    private val good: Map<String, ByteArray> = mapOf(
        "manifest.txt" to "AAA 360 720\nBBB 500 500\n".toByteArray(),
        "AAA.f64" to f64(*aaaValues),
        "BBB.f64" to f64(*DoubleArray(500) { 1.0 }),
        "sources.txt" to "AAA|Source A|none|ODC-By 4.0\nBBB|Source B|none|ODC-By 4.0\n".toByteArray(),
        "reference.csv" to ("id,wave,onset_ns,offset_ns\n" +
            "AAA,QRS,560000000,570000000\nAAA,P,280000000,300000000\nBBB,T,100000000,120000000\n").toByteArray(),
    )

    // --- load ---

    @Test
    fun loadGood() {
        val strip = DemoStrips.load("AAA", reader(good))
        assertEquals("AAA", strip.id)
        assertEquals(DemoSource("AAA", "Source A", "none", "ODC-By 4.0"), strip.source)
        // 720 samples at 360 Hz end at exactly 2 s.
        assertEquals(2_000_000_000L, strip.endNs)
        assertEquals(1_000_000_000L, DemoStrips.load("BBB", reader(good)).endNs)
        // NaN at 360..362 is one MISSING band [1 s, time of sample 363).
        assertEquals(1, strip.missing.size)
        assertEquals(1_000_000_000L, strip.missing[0].fromNs)
        assertEquals(1_008_333_333L, strip.missing[0].toNs)
        // Rows of other ids are ignored; rows of this id are sorted by onset.
        assertEquals(
            listOf(ReferenceWave(Wave.P, 280_000_000L, 300_000_000L), ReferenceWave(Wave.QRS, 560_000_000L, 570_000_000L)),
            strip.reference
        )
    }

    private fun refuses(files: Map<String, ByteArray>, id: String = "AAA") {
        assertThrows(IllegalArgumentException::class.java) { DemoStrips.load(id, reader(files)) }
    }

    @Test
    fun loadRefusals() {
        refuses(good, "ZZZ")
        refuses(good + ("manifest.txt" to "AAA 360 720\nAAA 360 720\nBBB 500 500\n".toByteArray()))
        refuses(good + ("sources.txt" to "AAA|Source A|none|ODC-By 4.0\nAAA|X|y|z\nBBB|Source B|none|ODC\n".toByteArray()))
        refuses(good + ("manifest.txt" to "AAA 360\nBBB 500 500\n".toByteArray()))
        refuses(good + ("manifest.txt" to "AAA x 720\nBBB 500 500\n".toByteArray()))
        refuses(good + ("manifest.txt" to "AAA 0 720\nBBB 500 500\n".toByteArray()))
        refuses(good + ("manifest.txt" to "AAA 10001 720\nBBB 500 500\n".toByteArray()))
        refuses(good + ("manifest.txt" to "AAA 360 0\nBBB 500 500\n".toByteArray()))
        refuses(good + ("manifest.txt" to "AAA 360 10000001\nBBB 500 500\n".toByteArray()))
        refuses(good + ("sources.txt" to "AAA|Source A| |ODC-By 4.0\nBBB|Source B|none|ODC\n".toByteArray()))
        refuses(good + ("sources.txt" to "AAA|Source A|none|ODC-By 4.0\nBBB|Source B\n".toByteArray()))
        refuses(good + ("AAA.f64" to f64(*aaaValues.copyOf(719))))
        refuses(good + ("reference.csv" to "wrong,header\n".toByteArray()))
        refuses(good + ("reference.csv" to "id,wave,onset_ns,offset_ns\nAAA,P,280000000\n".toByteArray()))
        refuses(good + ("reference.csv" to "id,wave,onset_ns,offset_ns\nAAA,X,280000000,300000000\n".toByteArray()))
        refuses(good + ("reference.csv" to "id,wave,onset_ns,offset_ns\nAAA,P,300000000,280000000\n".toByteArray()))
        refuses(good + ("reference.csv" to "id,wave,onset_ns,offset_ns\nAAA,P,280000000,3000000000\n".toByteArray()))
        // The end of the record itself is outside.
        refuses(good + ("reference.csv" to "id,wave,onset_ns,offset_ns\nAAA,P,280000000,2000000000\n".toByteArray()))
        refuses(good + ("reference.csv" to "id,wave,onset_ns,offset_ns\nAAA,-5,280000000,300000000\n".toByteArray()))
    }

    // --- minMv / maxMv ---

    private fun strip(values: DoubleArray): DemoStrip =
        DemoStrip("x", PrerecordedTrace.ecg("x", values, SampleRate(360)), DemoSource("x", "s", "c", "l"), emptyList())

    @Test
    fun amplitudeRange() {
        val flat = strip(DoubleArray(10) { 1.0 })
        assertEquals(0.5, flat.minMv, 1e-12)
        assertEquals(1.5, flat.maxMv, 1e-12)
        val span = strip(DoubleArray(11) { it / 10.0 })
        assertEquals(-0.1, span.minMv, 1e-12)
        assertEquals(1.1, span.maxMv, 1e-12)
        // NaN is not VALID and is ignored.
        val gaps = strip(doubleArrayOf(0.0, Double.NaN, 2.0, Double.NaN))
        assertEquals(-0.2, gaps.minMv, 1e-12)
        assertEquals(2.2, gaps.maxMv, 1e-12)
        assertThrows(IllegalArgumentException::class.java) { strip(DoubleArray(5) { Double.NaN }) }
    }

    // --- dueWindows / isSettled ---

    @Test
    fun dueWindowsTest() {
        val state = AnnotationState.start(1, 0, 30 * SEC)
        assertEquals(4, state.windowCount)
        assertEquals(IntRange.EMPTY, dueWindows(state, 0, 10 * SEC - 1))
        assertEquals(IntRange(0, 0), dueWindows(state, 0, 10 * SEC))
        assertEquals(IntRange(0, 2), dueWindows(state, 0, 25 * SEC))
        // Already submitted windows are not repeated.
        assertEquals(IntRange(2, 2), dueWindows(state, 2, 22 * SEC))
        assertEquals(IntRange(2, 3), dueWindows(state, 2, 100 * SEC))
        // A record shorter than one window has no windows at all.
        assertEquals(IntRange.EMPTY, dueWindows(AnnotationState.start(1, 0, 9 * SEC), 0, 100 * SEC))
    }

    @Test
    fun isSettledTest() {
        var state = AnnotationState.start(1, 0, 30 * SEC)
        assertTrue(!isSettled(state))
        for (k in 0 until state.windowCount) {
            state = state.settle(1, k, WindowOutcome.Analysed(IntArray(5000)), state.windowStartNs(k) + 10 * SEC)
        }
        assertTrue(isSettled(state))
        // No windows: the single NOT COVERED span is not PENDING.
        assertTrue(isSettled(AnnotationState.start(1, 0, 9 * SEC)))
    }

    // --- traceLines ---

    @Test
    fun traceLinesGapAndPoint() {
        // 500 Hz: t = i * 2 ms. A gap of MISSING samples breaks the trace;
        // the lone sample 0 becomes a point.
        val snap = PrerecordedTrace.ecg("gap", doubleArrayOf(1.0, Double.NaN, Double.NaN, 2.0, 3.0), SampleRate(500))
        val v = Viewport(ViewMode.SCROLL, 200, 100, 10 * SEC, 0.0, 3.0)
        val tl = traceLines(snap, 10 * SEC, v)
        assertEquals(4, tl.lines.size)
        assertEquals(2, tl.points.size)
        // The only edge is sample 3 -> 4: x = t * 200 / 10 s, so 0.12 to 0.16.
        assertEquals(0.12f, tl.lines[0], 1e-3f)
        assertEquals(0.16f, tl.lines[2], 1e-3f)
        // The point is sample 0 at x = 0, y = 100 * (3 - 1) / 3.
        assertEquals(0.0f, tl.points[0], 1e-3f)
        assertEquals(66.66667f, tl.points[1], 1e-3f)
    }

    @Test
    fun traceLinesThirtySeconds() {
        // A ramp: value = time in seconds, so every vertex must lie on y = 100 - x / 2.
        val snap = PrerecordedTrace.ecg("ramp", DoubleArray(361 * 40) { it / 360.0 }, SampleRate(360))
        val v = Viewport(ViewMode.SCROLL, 200, 100, 30 * SEC, 0.0, 30.0)
        val l = traceLines(snap, 30 * SEC, v).lines
        assertEquals(0.0f, l[0], 1e-3f)
        assertEquals(200.0f, l[l.size - 2], 1e-3f)
        for (i in l.indices step 2) assertEquals(100.0 - l[i] / 2.0, l[i + 1].toDouble(), 1e-2)
        for (i in 4 until l.size step 4) assertEquals(l[i - 2], l[i], 1e-3f) // No hole at the middle.
        // Watermark before the middle: only the right half has data.
        val early = traceLines(snap, 10 * SEC, v).lines
        assertEquals(StripGeometry.xOf(v, 10 * SEC, 0L)!!, early[0].toDouble(), 1e-3)
        assertEquals(200.0f, early[early.size - 2], 1e-3f)
        // A sweep cycle of 30 s works too.
        val sweep = Viewport(ViewMode.SWEEP, 200, 100, 30 * SEC, 0.0, 30.0, eraseNs = SEC)
        assertEquals(l.size, SweepCycles(snap, sweep).cycle(0).lines.size)
    }

    // --- SweepCycles ---

    @Test
    fun sweepCyclesMatchSweepGeometry() {
        // 5 s at 360 Hz, cycle width D = 2 s, screen width 200.
        val snap = PrerecordedTrace.ecg("cyc", DoubleArray(1800) { 0.5 }, SampleRate(360))
        val sweep = Viewport(ViewMode.SWEEP, 200, 100, 2 * SEC, 0.0, 1.0, eraseNs = 10_000_000L)
        val cycles = SweepCycles(snap, sweep)
        val tl = cycles.cycle(1)
        // The same object comes back on the second call.
        assertSame(tl, cycles.cycle(1))
        assertThrows(IllegalArgumentException::class.java) { cycles.cycle(-1) }
        val timeline = snap.channel.timeline
        // Cycle 1 covers [2 s, 4 s); sample 720 sits exactly at 2 s.
        var last = 1799
        while (timeline.timeAt(last.toLong()) > 4 * SEC) last--
        assertTrue(last > 721)
        // Edge j connects sample 720+j to 721+j; only samples strictly inside
        // the cycle (2 s < t < 4 s) and visible in the sweep view are compared.
        var compared = 0
        for (j in 0 until last - 720) {
            for (pair in listOf(720 + j to tl.lines[4 * j], 721 + j to tl.lines[4 * j + 2])) {
                val t = timeline.timeAt(pair.first.toLong())
                if (t > 2 * SEC && t < 4 * SEC) {
                    val xo = StripGeometry.xOf(sweep, 4 * SEC, t)
                    if (xo != null) {
                        assertEquals(xo, pair.second.toDouble(), 1e-3)
                        compared++
                    }
                }
            }
        }
        assertTrue(compared > 0)
    }

    // --- lastSampleNs ---

    @Test
    fun lastSampleNsTest() {
        // 500 Hz, 10 samples: t = i * 2 ms, coverage end 20 ms.
        val snap = PrerecordedTrace.ecg("t", DoubleArray(10) { 0.5 }, SampleRate(500))
        assertNull(lastSampleNs(snap, -1))
        assertEquals(0L, lastSampleNs(snap, 0))
        assertEquals(4_000_000L, lastSampleNs(snap, 4_000_000L))
        assertEquals(4_000_000L, lastSampleNs(snap, 4_999_999L))
        assertEquals(18_000_000L, lastSampleNs(snap, 100 * SEC))
    }
}