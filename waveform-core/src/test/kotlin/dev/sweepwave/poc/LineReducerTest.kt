package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.SyntheticArtifacts
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.store.SnapshotBuffer
import dev.sweepwave.poc.store.TraceStore
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin

private typealias V = Pair<Float, Float>

class LineReducerTest {

    /** Split a segment array into chains: a new chain starts when the start does not equal (==) the previous end. */
    private fun chainsOf(a: FloatArray, count: Int): List<List<V>> {
        val result = ArrayList<List<V>>()
        var cur = ArrayList<V>()
        var endX = 0f; var endY = 0f
        var have = false
        var i = 0
        while (i < count) {
            val x0 = a[i]; val y0 = a[i + 1]; val x1 = a[i + 2]; val y1 = a[i + 3]
            if (have && endX == x0 && endY == y0) {
                cur.add(x1 to y1)
            } else {
                if (cur.isNotEmpty()) result.add(cur)
                cur = ArrayList(); cur.add(x0 to y0); cur.add(x1 to y1)
            }
            endX = x1; endY = y1; have = true
            i += 4
        }
        if (cur.isNotEmpty()) result.add(cur)
        return result
    }

    /** Independent oracle: a) chain ends bit-identical, b) kept vertices are originals in order, c) 0.251 px bound. */
    private fun check(original: FloatArray, n: Int, reduced: FloatArray, m: Int) {
        val before = chainsOf(original, n)
        val after = chainsOf(reduced, m)
        assertEquals("chain count", before.size, after.size)
        for (c in before.indices) {
            val oc = before[c]; val rc = after[c]
            // a) first and last vertex bit-identical
            val o0 = oc.first(); val o1 = oc.last()
            val r0 = rc.first(); val r1 = rc.last()
            assertEquals("chain $c start x", o0.first.toRawBits(), r0.first.toRawBits())
            assertEquals("chain $c start y", o0.second.toRawBits(), r0.second.toRawBits())
            assertEquals("chain $c end x", o1.first.toRawBits(), r1.first.toRawBits())
            assertEquals("chain $c end y", o1.second.toRawBits(), r1.second.toRawBits())
            // b) every reduced vertex is an original vertex of this chain, in order
            var j = 0
            for (rv in rc) {
                while (j < oc.size && oc[j] != rv) j++
                assertTrue("chain $c vertex $rv not in order", j < oc.size)
                j++
            }
            // c) every original vertex within 0.251 of the reduced chain at its x
            for (v in oc) {
                val atX = rc.filter { it.first == v.first }
                if (atX.isNotEmpty()) {
                    val nearest = atX.minOf { abs((it.second - v.second).toDouble()) }
                    assertTrue("chain $c vertex $v offset $nearest", nearest <= 0.251)
                } else {
                    var best = Double.MAX_VALUE
                    var found = false
                    for (k in 0 until rc.size - 1) {
                        val (x0, y0) = rc[k]; val (x1, y1) = rc[k + 1]
                        if (x0 != x1 && v.first >= minOf(x0, x1) && v.first <= maxOf(x0, x1)) {
                            val t = (v.first - x0).toDouble() / (x1 - x0).toDouble()
                            val y = y0.toDouble() + t * (y1 - y0).toDouble()
                            best = minOf(best, abs(y - v.second.toDouble()))
                            found = true
                        }
                    }
                    assertTrue("chain $c vertex $v not covered", found)
                    assertTrue("chain $c vertex $v offset $best", best <= 0.251)
                }
            }
        }
    }

    private fun reduce(original: FloatArray): Pair<FloatArray, Int> {
        val a = original.copyOf()
        val m = LineReducer.reduceInPlace(a, a.size)
        return a to m
    }

    @Test fun randomChainsSatisfyTheOracle() {
        val r = java.util.Random(7)
        var totalIn = 0L; var totalOut = 0L
        repeat(300) {
            val segs = 1 + r.nextInt(2000)
            val rough = if (r.nextBoolean()) 4f else 0.1f // px per step, rough or nearly smooth
            val a = FloatArray(segs * 4)
            var x = r.nextFloat() * 5f
            var y = 20f + r.nextFloat() * 60f
            for (s in 0 until segs) {
                if (s > 0 && r.nextInt(50) == 0) {
                    // chain break: jump in x, back to 0 (seam), or same x with other y
                    if (r.nextInt(3) == 0) x = 0f
                    else if (r.nextInt(2) == 0) x += 1f + r.nextFloat() * 9f
                    y += if (r.nextInt(2) == 0) 3f else -3f
                }
                val step = (0.05 + r.nextFloat() * 2.95).toFloat()
                val oldY = y // segment runs from the old y to the new y
                y += (r.nextFloat() * 2f - 1f) * rough
                if (r.nextInt(20) == 0) y += r.nextFloat() * 60f - 30f // spike
                y = y.coerceIn(1f, 99f)
                val x1 = x + step
                a[s * 4] = x; a[s * 4 + 1] = oldY; a[s * 4 + 2] = x1; a[s * 4 + 3] = y
                x = x1
            }
            val (red, m) = reduce(a)
            check(a, a.size, red, m)
            assertTrue(m in 0..a.size)
            totalIn += a.size; totalOut += m
        }
        assertTrue("total output $totalOut not smaller than input $totalIn", totalOut < totalIn)
        assertTrue("total output $totalOut not below input/10", totalOut < totalIn * 9 / 10)
    }

    @Test fun singleSampleSpikesAreKeptExactly() {
        val n = 1000
        val ys = FloatArray(n + 1) { 50f }
        ys[400] = 10f
        ys[800] = 90f
        val a = FloatArray(n * 4)
        var x = 0f
        for (i in 0 until n) {
            val x1 = x + 0.2f
            a[i * 4] = x; a[i * 4 + 1] = ys[i]
            a[i * 4 + 2] = x1; a[i * 4 + 3] = ys[i + 1]
            x = x1
        }
        val (red, m) = reduce(a)
        check(a, a.size, red, m)
        // both spike vertices still present, bit-identical
        val spikeX1 = { k: Int -> var xx = 0f; repeat(k) { xx += 0.2f }; xx }
        fun hasVertex(xx: Float, yy: Float): Boolean {
            for (i in 0 until m step 4) {
                if (red[i + 2].toRawBits() == xx.toRawBits() && red[i + 3].toRawBits() == yy.toRawBits()) return true
                if (red[i].toRawBits() == xx.toRawBits() && red[i + 1].toRawBits() == yy.toRawBits()) return true
            }
            return false
        }
        assertTrue("down spike kept", hasVertex(spikeX1(400), 10f))
        assertTrue("up spike kept", hasVertex(spikeX1(800), 90f))
        assertTrue("segments ${m / 4} not below 40", m / 4 < 40)
    }

    @Test fun gentleSineReducesBelowQuarter() {
        val n = 1000
        val a = FloatArray((n - 1) * 4)
        var x = 0f
        for (i in 0 until n - 1) {
            val x1 = (i + 1) * 0.2f
            val y0 = (40f + sin(2.0 * Math.PI * i / n).toFloat())
            val y1 = (40f + sin(2.0 * Math.PI * (i + 1) / n).toFloat())
            a[i * 4] = x; a[i * 4 + 1] = y0; a[i * 4 + 2] = x1; a[i * 4 + 3] = y1
            x = x1
        }
        val (red, m) = reduce(a)
        check(a, a.size, red, m)
        assertTrue("output $m not below input/4", m * 4 < a.size)
    }

    @Test fun degenerateSegmentsAreNeverDropped() {
        // zero length, vertical and backward steps inside one chain
        val a = floatArrayOf(
            0f, 10f, 10f, 12f,
            10f, 12f, 10f, 12f,
            10f, 12f, 10f, 20f,
            10f, 20f, 4f, 14f,
            4f, 14f, 20f, 15f
        )
        val (red, m) = reduce(a)
        assertEquals(a.size, m)
        assertArrayEquals(a, red, 0f)
        check(a, a.size, red, m)
    }

    @Test fun emptyAndSingleSegment() {
        assertEquals(0, LineReducer.reduceInPlace(FloatArray(0), 0))
        val one = floatArrayOf(3f, 7f, 4.5f, 2f)
        val (red, m) = reduce(one)
        assertEquals(4, m)
        assertArrayEquals(one, red, 0f)
    }

    @Test fun twoChainsKeepBothEnds() {
        // two straight chains, 2 segments each; nothing may be dropped
        val a = floatArrayOf(
            0f, 10f, 1f, 10f,
            1f, 10f, 2f, 10f,
            5f, 20f, 6f, 20f,
            6f, 20f, 7f, 20f
        )
        val (red, m) = reduce(a)
        assertEquals(8, m)
        assertArrayEquals(floatArrayOf(0f, 10f, 2f, 10f, 5f, 20f, 7f, 20f), red.copyOf(m), 0f)
    }

    @Test fun laterBlocksDoNotDependOnOlderBlocks() {
        val a = FloatArray(640 * 4)
        var y = 40f
        for (s in 0 until 640) {
            val x = s * 0.5f
            val x1 = (s + 1) * 0.5f
            val oldY = y // segment runs from the old y to the new y
            y = 40f + 20f * sin(x1 / 40.0).toFloat() // smooth: break points would drift without blocks
            a[s * 4] = x; a[s * 4 + 1] = oldY; a[s * 4 + 2] = x1; a[s * 4 + 3] = y
        }
        val (red1, m1) = reduce(a)
        assertTrue("output $m1 not smaller than input ${a.size}", m1 < a.size)
        // drop the first 10 px of segments and reduce again
        val rest = ArrayList<Float>()
        for (s in 0 until 640) {
            if (a[s * 4] < 10f) continue
            for (k in 0 until 4) rest.add(a[s * 4 + k])
        }
        val b = FloatArray(rest.size)
        for (i in rest.indices) b[i] = rest[i]
        val (red2, m2) = reduce(b)
        fun keptAtLeast(a: FloatArray, m: Int): List<Pair<Int, Int>> {
            val out = ArrayList<Pair<Int, Int>>()
            for (i in 0 until m step 4) {
                if (a[i] >= 32f) out.add(a[i].toRawBits() to a[i + 1].toRawBits())
                if (a[i + 2] >= 32f) out.add(a[i + 2].toRawBits() to a[i + 3].toRawBits())
            }
            return out
        }
        assertEquals(keptAtLeast(red1, m1), keptAtLeast(red2, m2))
        assertTrue(keptAtLeast(red1, m1).isNotEmpty())
    }

    // --- real planner scenes ---

    private fun ecgScene(artifacts: SyntheticArtifacts? = null): Pair<RegularChannel, dev.sweepwave.poc.store.TraceStore> {
        val channel = RegularChannel("ecg-real", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(1000), 0, 9000))
        val store = TraceStore(channel, 9100)
        val sig = SyntheticSignal(7, artifacts)
        for (i in 0 until 9000) {
            val s = sig.sample(channel, i.toLong())
            val q = when (i) {
                in 7000..7049 -> SampleQuality.MISSING // one DROP chunk
                5000 -> SampleQuality.MISSING // one single slot at 5.000 s
                in 3400..3419 -> SampleQuality.INVALID // one INVALID fault
                else -> s.quality
            }
            store.append(GeneratedSample(i.toLong(), channel.timeline.timeAt(i.toLong()), s.value, q))
        }
        return channel to store
    }

    private fun planReal(mode: ViewMode, wm: Long, artifacts: SyntheticArtifacts? = null): GeometryFrame {
        val (_, store) = ecgScene(artifacts)
        val vp = Viewport(mode, 1134, 75, 6 * NS_PER_SECOND, -0.6, 0.8,
            if (mode == ViewMode.SWEEP) 100_000_000L else 0L, 0L)
        val snap = store.visibleSnapshot(vp.lowerTime(wm), wm, SnapshotBuffer(9100))
        return FramePlanner.plan(snap, wm, vp)
    }

    private fun linesOf(frame: GeometryFrame): FloatArray {
        val lines = FloatArray(frame.size * 4)
        val points = FloatArray(frame.size * 2)
        val count = frame.copyPrimitivesPaired(lines, points).first
        return lines.copyOf(count)
    }

    private fun touchedColumns(a: FloatArray, m: Int, width: Int): BooleanArray {
        val touched = BooleanArray(width)
        for (i in 0 until m step 4) {
            val lo = minOf(a[i], a[i + 2]); val hi = maxOf(a[i], a[i + 2])
            if (lo == hi) continue
            var c = floor(lo.toDouble()).toInt()
            val last = ceil(hi.toDouble()).toInt()
            while (c < last) {
                if (c in 0 until width) touched[c] = true
                c++
            }
        }
        return touched
    }

    @Test fun realPlannerSweepAndScroll() {
        val variants = listOf(null, SyntheticArtifacts(0.5, 0.15, 50.0, 0.06))
        for (mode in listOf(ViewMode.SWEEP, ViewMode.SCROLL)) {
            for (artifacts in variants) {
                val frame = planReal(mode, 8_500_000_000L, artifacts)
                val lines = linesOf(frame)
                val original = lines.copyOf()
                val touchedBefore = touchedColumns(original, original.size, 1134)
                val (red, m) = reduce(lines)
                check(original, original.size, red, m)
                val touchedAfter = touchedColumns(red, m, 1134)
                assertArrayEquals("touched columns $mode", touchedBefore, touchedAfter)
                assertTrue("output $m not below input/2 ($mode)", 2 * m < original.size)
                // Single missing slot 5000 (5.000 s, neighbours 4.999 and 5.001 s).
                // x by hand: SWEEP 5.0/6.0*1134 = 945.0; SCROLL left edge 2.5 s, (5.0-2.5)/6.0*1134 = 472.5.
                val x = if (mode == ViewMode.SWEEP) 945.0f else 472.5f
                var endsLeft = false; var startsRight = false
                for (i in 0 until m step 4) {
                    val lo = minOf(red[i], red[i + 2]); val hi = maxOf(red[i], red[i + 2])
                    // No reduced segment covers the missing x in its interior.
                    assertFalse("segment over missing x $mode", lo < x && hi > x)
                    val dLeft = x - hi; val dRight = lo - x
                    if (dLeft > 0f && dLeft < 0.3f) endsLeft = true
                    if (dRight > 0f && dRight < 0.3f) startsRight = true
                }
                assertTrue("no segment ends within 0.3 px left of the missing x ($mode)", endsLeft)
                assertTrue("no segment starts within 0.3 px right of the missing x ($mode)", startsRight)
            }
        }
    }

    @Test fun sparseSignalKeepsEveryVertexAboveTolerance() {
        // 50 Hz over 6 s on 1134 px: x step 1134/300 = 3.78 px.
        val step = 3.78f
        val a = FloatArray(300 * 4)
        for (s in 0 until 300) {
            val x0 = s * step; val x1 = (s + 1) * step
            // y alternates 30 and 40: every vertex is far above the tolerance.
            val y0 = if (s % 2 == 0) 30f else 40f
            val y1 = if (s % 2 == 0) 40f else 30f
            a[s * 4] = x0; a[s * 4 + 1] = y0; a[s * 4 + 2] = x1; a[s * 4 + 3] = y1
        }
        val (red, m) = reduce(a)
        assertEquals(a.size, m)
        assertArrayEquals(a, red, 0f)
        // Second 300-segment line, same step, smooth sine of amplitude 20; oracle only.
        val n = 300
        val b = FloatArray(n * 4)
        for (i in 0 until n) {
            val x0 = i * step; val x1 = (i + 1) * step
            val y0 = 50f + 20f * sin(2.0 * Math.PI * i / n)
            val y1 = 50f + 20f * sin(2.0 * Math.PI * (i + 1) / n)
            b[i * 4] = x0; b[i * 4 + 1] = y0.toFloat(); b[i * 4 + 2] = x1; b[i * 4 + 3] = y1.toFloat()
        }
        val (redB, mB) = reduce(b)
        check(b, b.size, redB, mB)
    }

    @Test fun consecutiveSweepWatermarksKeepOldDataStable() {
        val (_, store) = ecgScene()
        val vp = Viewport(ViewMode.SWEEP, 1134, 75, 6 * NS_PER_SECOND, -0.6, 0.8, 100_000_000L, 0L)
        val wm1 = 8_500_000_000L
        val wm2 = wm1 + 100_000_000L
        val f1 = FramePlanner.plan(store.visibleSnapshot(vp.lowerTime(wm1), wm1, SnapshotBuffer(9100)), wm1, vp)
        val f2 = FramePlanner.plan(store.visibleSnapshot(vp.lowerTime(wm2), wm2, SnapshotBuffer(9100)), wm2, vp)
        val (r1, m1) = reduce(linesOf(f1))
        val (r2, m2) = reduce(linesOf(f2))
        // end of the new erase band at wm2
        val out = IntArray(4)
        val n = vp.erasedRanges(wm2, out)
        var bandEnd = 0f
        for (k in 0 until n step 2) bandEnd = maxOf(bandEnd, out[k + 1].toFloat())
        val limit = bandEnd + 32f
        fun beyond(a: FloatArray, m: Int): List<Pair<Int, Int>> {
            val res = ArrayList<Pair<Int, Int>>()
            for (i in 0 until m step 4) {
                if (a[i] > limit) res.add(a[i].toRawBits() to a[i + 1].toRawBits())
                if (a[i + 2] > limit) res.add(a[i + 2].toRawBits() to a[i + 3].toRawBits())
            }
            return res
        }
        val b1 = beyond(r1, m1); val b2 = beyond(r2, m2)
        assertTrue("no compared vertices", b1.isNotEmpty())
        assertEquals(b1, b2)
    }
}