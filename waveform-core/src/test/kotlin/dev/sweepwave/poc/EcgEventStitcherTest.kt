package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.EcgEventBasis
import dev.sweepwave.poc.analysis.EcgEventStitcher
import dev.sweepwave.poc.analysis.StitchedEcgEvent
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the experimental ECG event stitcher, per the frozen
 * protocol in docs/ecg-event-stitching.md. Every expected value is written
 * by hand. M is 100 ms and windows start at 0 unless stated, so window k
 * spans [6000k, 6000k+10000) ms, owns [6000k+2000, 6000k+8000) ms and the
 * boundary B(k) is 6000k+8000 ms. Experimental engineering only; no
 * clinical claim.
 */
class EcgEventStitcherTest {

    private val mNs = 100_000_000L // M = 100 ms

    private fun ms(x: Long) = x * 1_000_000L

    private fun stitcher(n: Long = 2, m: Long = mNs, first: Long = 0L) =
        EcgEventStitcher(first, n, m)

    private fun ev(timeMs: Long, source: Long, owner: Long, basis: EcgEventBasis, uncMs: Long?) =
        StitchedEcgEvent(ms(timeMs), source, owner, basis, uncMs?.let { ms(it) })

    // 1. duplicate: 7990 of k=0 and 8010 of k=1 pair at B=8000.

    @Test
    fun duplicateReleasesLeftEventAndSuppressesRight() {
        val s = stitcher()
        // 7990 lies in [B-M, B) and is held until k=1 is settled.
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleObserved(0, listOf(ms(7990))))
        val out = s.settleObserved(1, listOf(ms(8010)))
        assertEquals(listOf(ev(7990, 0, 0, EcgEventBasis.AGREED, 20)), out)
        assertEquals(1L, s.suppressed)
        assertEquals(0L, s.recovered)
        assertEquals(0L, s.unpairedOutside)
        assertEquals(1L, s.released)
        assertEquals(0, s.heldEvents)
        assertEquals(0, s.pendingWindows)
    }

    // 2. lost: 8010 of k=0 and 7990 of k=1; a is recovered with owner 1.

    @Test
    fun lostBeatIsRecoveredOnce() {
        val s = stitcher()
        // 8010 lies beyond B(0) and is held for the pairing at B(0).
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleObserved(0, listOf(ms(8010))))
        val out = s.settleObserved(1, listOf(ms(7990)))
        assertEquals(listOf(ev(8010, 0, 1, EcgEventBasis.AGREED, 20)), out)
        assertEquals(1L, s.recovered)
        assertEquals(0L, s.suppressed)
        assertEquals(1L, s.unpairedOutside) // the b of the recovered pair
        assertEquals(1L, s.released)
    }

    // 3. same side left and same side right: the owner's time is used.

    @Test
    fun sameSideLeftReleasesOwnerLeft() {
        val s = stitcher()
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleObserved(0, listOf(ms(7900))))
        val out = s.settleObserved(1, listOf(ms(7950)))
        assertEquals(listOf(ev(7900, 0, 0, EcgEventBasis.AGREED, 50)), out)
        assertEquals(1L, s.unpairedOutside) // b of the same-side-left pair
    }

    @Test
    fun sameSideRightReleasesOwnerRight() {
        val s = stitcher()
        // The zone is half-open: [B-M, B+M) = [7900, 8100), so 8100 is not in it.
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleObserved(0, listOf(ms(8050))))
        val out = s.settleObserved(1, listOf(ms(8090)))
        assertEquals(listOf(ev(8090, 1, 1, EcgEventBasis.AGREED, 40)), out)
        assertEquals(1L, s.unpairedOutside) // a of the same-side-right pair
    }

    @Test
    fun zoneBoundaryIsHalfOpen() {
        val s = stitcher()
        // 8050 lies in the zone, 8100 lies outside it: paired but outside.
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleObserved(0, listOf(ms(8050))))
        val out = s.settleObserved(1, listOf(ms(8100)))
        assertEquals(listOf(ev(8100, 1, 1, EcgEventBasis.INTERIOR, null)), out)
        assertEquals(1L, s.unpairedOutside) // the a of the pair
    }

    // 4. distance exactly M pairs, M+1 ms does not.

    @Test
    fun distanceExactlyMPairs() {
        val s = stitcher()
        s.settleObserved(0, listOf(ms(7950)))
        val out = s.settleObserved(1, listOf(ms(8050)))
        assertEquals(listOf(ev(7950, 0, 0, EcgEventBasis.AGREED, 100)), out)
        assertEquals(1L, s.suppressed)
    }

    @Test
    fun distanceMPlusOneDoesNotPair() {
        val s = stitcher()
        s.settleObserved(0, listOf(ms(7949)))
        val out = s.settleObserved(1, listOf(ms(8050)))
        assertEquals(
            listOf(ev(7949, 0, 0, EcgEventBasis.NOT_AGREED, null),
                   ev(8050, 1, 1, EcgEventBasis.NOT_AGREED, null)),
            out,
        )
        assertEquals(0L, s.suppressed)
    }

    // 5. two close beats seen by both windows stay two events.

    @Test
    fun twoCloseBeatsSeenByBothWindowsStayTwoEvents() {
        val s = stitcher()
        s.settleObserved(0, listOf(ms(7970), ms(8030)))
        val out = s.settleObserved(1, listOf(ms(7970), ms(8030)))
        assertEquals(
            listOf(ev(7970, 0, 0, EcgEventBasis.AGREED, 0),
                   ev(8030, 1, 1, EcgEventBasis.AGREED, 0)),
            out,
        )
        assertEquals(0L, s.suppressed)
        assertEquals(2L, s.unpairedOutside)
    }

    // 6. two close beats of one window only, the other observed and empty.

    @Test
    fun twoCloseBeatsOfOneWindowOnly() {
        val s = stitcher()
        s.settleObserved(0, listOf(ms(7910), ms(7990)))
        val out = s.settleObserved(1, emptyList())
        assertEquals(
            listOf(ev(7910, 0, 0, EcgEventBasis.NOT_AGREED, null),
                   ev(7990, 0, 0, EcgEventBasis.NOT_AGREED, null)),
            out,
        )
        assertEquals(0L, s.suppressed)
        assertEquals(0L, s.recovered)
        assertEquals(0L, s.unpairedOutside)
    }

    // 7. ties: equal distances resolved by order in k, then order in k+1.

    @Test
    fun tieResolvedByOrderInK() {
        val s = stitcher()
        s.settleObserved(0, listOf(ms(7990), ms(8010)))
        val out = s.settleObserved(1, listOf(ms(8000)))
        // 7990 comes first in k, so it pairs with 8000 and 8000 is suppressed.
        assertEquals(listOf(ev(7990, 0, 0, EcgEventBasis.AGREED, 10)), out)
        assertEquals(1L, s.suppressed)
        assertEquals(1L, s.unpairedOutside) // the tail 8010
    }

    @Test
    fun tieResolvedByOrderInKPlusOne() {
        val s = stitcher()
        s.settleObserved(0, listOf(ms(7995)))
        val out = s.settleObserved(1, listOf(ms(7985), ms(8005)))
        // 7995 and 7985 both lie left of B = 8000, so (7995, 7985) is a
        // same-side-left pair, not a recovery; the owner releases the left
        // event 7995 and the b of the pair, 7985, stays unpaired outside.
        assertEquals(
            listOf(ev(7995, 0, 0, EcgEventBasis.AGREED, 10),
                   ev(8005, 1, 1, EcgEventBasis.NOT_AGREED, null)),
            out,
        )
        assertEquals(0L, s.recovered)
        assertEquals(0L, s.suppressed)
        assertEquals(1L, s.unpairedOutside) // the b of the pair
    }

    // 8. neighbour unobserved.

    @Test
    fun unobservedNeighbourReleasesHeldEventAsNeighbourUnobserved() {
        val s = stitcher()
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleUnobserved(1))
        val out = s.settleObserved(0, listOf(ms(7990), ms(8010)))
        assertEquals(listOf(ev(7990, 0, 0, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null)), out)
        // 8010 lies outside the owned span of k=0 and is never released.
        assertEquals(1L, s.unpairedOutside)
        for (e in out) assertTrue(e.timeNs < ms(8000) || e.timeNs >= ms(14000))
        assertEquals(0, s.heldEvents)
        assertEquals(0, s.pendingWindows)
    }

    // 9. first window left zone and last window right zone.

    @Test
    fun outerZonesHaveNoNeighbour() {
        val s = stitcher()
        // 2000 ms is B(-1) = start(0) + 2 s, the left zone of owner 0.
        val first = s.settleObserved(0, listOf(ms(2000)))
        assertEquals(listOf(ev(2000, 0, 0, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null)), first)
        // 13950 ms is B(1) - 50, the right zone of the last window.
        val last = s.settleObserved(1, listOf(ms(13950)))
        assertEquals(listOf(ev(13950, 1, 1, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null)), last)
        // The last window holds nothing.
        assertEquals(0, s.heldEvents)
    }

    // 10. hold: 7899 is released when 0 is settled, 7900 only when 1 is.

    @Test
    fun holdRangeBoundary() {
        val s = stitcher()
        val first = s.settleObserved(0, listOf(ms(7899), ms(7900)))
        assertEquals(listOf(ev(7899, 0, 0, EcgEventBasis.INTERIOR, null)), first)
        assertEquals(1, s.heldEvents)
        val second = s.settleObserved(1, emptyList())
        assertEquals(listOf(ev(7900, 0, 0, EcgEventBasis.NOT_AGREED, null)), second)
        assertEquals(0, s.heldEvents)
    }

    // 11. out of order: settle 2, 1, 0 gives the in-order result.

    @Test
    fun outOfOrderSettlingMatchesInOrder() {
        val windows = mapOf(0L to listOf(ms(3000), ms(7950)), 1L to listOf(ms(8050)),
                            2L to listOf(ms(16000)))
        val inOrder = EcgEventStitcher(0L, 3L, mNs)
        val expected = ArrayList<StitchedEcgEvent>()
        for (k in 0L..2L) expected += inOrder.settleObserved(k, windows.getValue(k))

        val outOfOrder = EcgEventStitcher(0L, 3L, mNs)
        val got = ArrayList<StitchedEcgEvent>()
        got += outOfOrder.settleObserved(2L, windows.getValue(2L))
        got += outOfOrder.settleObserved(1L, windows.getValue(1L))
        got += outOfOrder.settleObserved(0L, windows.getValue(0L))

        assertEquals(expected, got)
        assertEquals(0, outOfOrder.pendingWindows)
        assertEquals(0, outOfOrder.heldEvents)
        // Nothing was released before index 0 was settled.
        val early = EcgEventStitcher(0L, 3L, mNs)
        assertEquals(emptyList<StitchedEcgEvent>(), early.settleObserved(2L, windows.getValue(2L)))
        assertEquals(emptyList<StitchedEcgEvent>(), early.settleObserved(1L, windows.getValue(1L)))
        assertEquals(2, early.pendingWindows)
        // Ascending times in the returned list.
        for (i in 1 until got.size) assertTrue(got[i - 1].timeNs < got[i].timeNs)
    }

    // 12. a second settle of an index is ignored, in both directions.

    @Test
    fun secondSettleIsIgnored() {
        val s = stitcher()
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleUnobserved(0))
        // Observed after unobserved: ignored, nothing changes.
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleObserved(0, listOf(ms(3000))))
        val out = s.settleObserved(1, listOf(ms(8010)))
        assertEquals(listOf(ev(8010, 1, 1, EcgEventBasis.NEIGHBOUR_UNOBSERVED, null)), out)
        assertEquals(emptyList<StitchedEcgEvent>(), s.settleUnobserved(1))
        assertEquals(1L, s.released)

        val t = stitcher()
        assertEquals(listOf(ev(3000, 0, 0, EcgEventBasis.INTERIOR, null)),
            t.settleObserved(0, listOf(ms(3000))))
        // Unobserved after observed: ignored.
        assertEquals(emptyList<StitchedEcgEvent>(), t.settleUnobserved(0))
        assertEquals(emptyList<StitchedEcgEvent>(), t.settleObserved(0, listOf(ms(9999))))
        assertEquals(1L, t.released)
        assertEquals(emptyList<StitchedEcgEvent>(), t.settleObserved(1, emptyList()))
        assertEquals(1L, t.released) // nothing released twice
    }

    // 13. argument errors leave the state unchanged.

    @Test
    fun argumentErrorsLeaveStateUnchanged() {
        try {
            EcgEventStitcher(0L, -1L, mNs)
            throw AssertionError("negative windowCount must throw")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            EcgEventStitcher(0L, 2L, ms(1001)) // above OWNED_FROM_NS / 2
            throw AssertionError("matchNs above OWNED_FROM_NS / 2 must throw")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        val s = stitcher()
        try {
            s.settleObserved(2L, emptyList()) // outside 0 until 2
            throw AssertionError("index outside the grid must throw")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            s.settleObserved(0L, listOf(ms(10001))) // outside the window
            throw AssertionError("event time outside the window must throw")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals(0, s.pendingWindows)
        assertEquals(0L, s.released)
        // The same index can still be settled correctly afterwards.
        assertEquals(listOf(ev(3000, 0, 0, EcgEventBasis.INTERIOR, null)),
            s.settleObserved(0L, listOf(ms(3000))))
    }

    // 14. a nonzero firstStartNs shifts all times.

    @Test
    fun nonzeroFirstStartShiftsAllTimes() {
        val s = stitcher(first = ms(1000))
        // Window 0 is [1000, 11000), owns [3000, 9000), B(0) = 9000.
        val first = s.settleObserved(0, listOf(ms(4000), ms(8990)))
        assertEquals(listOf(ev(4000, 0, 0, EcgEventBasis.INTERIOR, null)), first)
        val second = s.settleObserved(1, listOf(ms(9010)))
        assertEquals(listOf(ev(8990, 0, 0, EcgEventBasis.AGREED, 20)), second)
        assertEquals(1L, s.suppressed)
    }

    // 15. paired but outside the zone: INTERIOR with null uncertainty.

    @Test
    fun pairedOutsideZoneIsInterior() {
        val s = stitcher()
        // 7890 and 7895 pair (d = 5) but lie outside [B-M, B+M) = [7900, 8100).
        val first = s.settleObserved(0, listOf(ms(7890)))
        assertEquals(listOf(ev(7890, 0, 0, EcgEventBasis.INTERIOR, null)), first)
        val second = s.settleObserved(1, listOf(ms(7895)))
        assertEquals(emptyList<StitchedEcgEvent>(), second)
        assertEquals(1L, s.unpairedOutside) // the b of the same-side-left pair
        assertNull(first.single().uncertaintyNs)
    }

    // 16. seeded random sessions: order independence and the S1 invariants.

    @Test
    fun seededRandomSessionsMatchInOrderAndHoldInvariants() {
        val rnd = Random(7)
        val n = 12L
        repeat(200) {
            val windows = ArrayList<List<Long>?>()
            repeat(n.toInt()) { k ->
                val observed = rnd.nextInt(5) != 0
                val start = k * 6000L
                val events = ArrayList<Long>()
                repeat(rnd.nextInt(6)) {
                    events += if (rnd.nextBoolean()) start + 2000 + rnd.nextInt(6001)
                    else start + 7850 + rnd.nextInt(301)
                }
                windows += if (observed) events else null
            }

            val inOrder = EcgEventStitcher(0L, n, mNs)
            val gotInOrder = ArrayList<StitchedEcgEvent>()
            for (k in 0L until n) {
                val w = windows[k.toInt()]
                gotInOrder += if (w == null) inOrder.settleUnobserved(k)
                else inOrder.settleObserved(k, w.map { ms(it) })
            }

            val order = (0 until n.toInt()).shuffled(rnd)
            val shuffled = EcgEventStitcher(0L, n, mNs)
            val gotShuffled = ArrayList<StitchedEcgEvent>()
            for (k in order) {
                val w = windows[k]
                gotShuffled += if (w == null) shuffled.settleUnobserved(k.toLong())
                else shuffled.settleObserved(k.toLong(), w.map { ms(it) })
            }

            assertEquals(gotInOrder, gotShuffled)
            for (i in 1 until gotInOrder.size) {
                assertTrue(gotInOrder[i - 1].timeNs <= gotInOrder[i].timeNs)
            }
            var owned = 0L
            for (k in 0 until n) {
                val w = windows[k.toInt()] ?: continue
                val start = k * 6000L
                owned += w.count { it >= start + 2000 && it < start + 8000 }
            }
            assertEquals(owned - inOrder.suppressed + inOrder.recovered, inOrder.released)
            for (k in 0 until n) {
                if (windows[k.toInt()] != null) continue
                val start = k * 6000L
                for (e in gotInOrder) {
                    assertTrue(e.timeNs < ms(start + 2000) || e.timeNs >= ms(start + 8000))
                }
            }
            assertEquals(0, inOrder.heldEvents)
            assertEquals(0, inOrder.pendingWindows)
            assertEquals(0, shuffled.heldEvents)
            assertEquals(0, shuffled.pendingWindows)
        }
    }

    // 17. the bench replay function on one hand-written session.

    @Test
    fun benchReplaySessionLines() {
        val windows = listOf(
            EcgStitchBench.Window(listOf(3000L, 7950L)),
            EcgStitchBench.Window(listOf(8050L, 13950L)),
            EcgStitchBench.Window(listOf(16000L)),
            EcgStitchBench.Window(listOf(22000L)), // k % 7 == 3: unobserved in late
            EcgStitchBench.Window(listOf(30000L)),
        )
        val lines = EcgStitchBench.replaySession("s1", windows, 100L)
        assertEquals(
            listOf(
                "E s1 prompt 3000 0 0 INTERIOR - 10000",
                "E s1 prompt 7950 0 0 AGREED 100 16000",
                "E s1 prompt 13950 1 1 NOT_AGREED - 22000",
                "E s1 prompt 16000 2 2 INTERIOR - 22000",
                "E s1 prompt 22000 3 3 INTERIOR - 28000",
                "E s1 prompt 30000 4 4 INTERIOR - 34000",
                "E s1 late 3000 0 0 INTERIOR - 10000",
                "E s1 late 7950 0 0 AGREED 100 19000",
                "E s1 late 13950 1 1 NOT_AGREED - 33000",
                "E s1 late 16000 2 2 INTERIOR - 33000",
                "E s1 late 30000 4 4 INTERIOR - 46000",
            ),
            lines,
        )
    }
}