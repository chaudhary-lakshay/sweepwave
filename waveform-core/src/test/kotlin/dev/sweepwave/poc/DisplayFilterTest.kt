package dev.sweepwave.poc

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class DisplayFilterTest {
    private val rate=SampleRate(360)
    private fun slot(i: Int, value: Double) = GeneratedSample(i.toLong(),rate.offsetAt(i.toLong()),value,SampleQuality.VALID)
    private fun gain(stage: FilterStage, hz: Double): Double {
        val f=DisplayFilter(rate,listOf(stage))
        var energy=0.0
        for(i in 0 until 7200) {
            val y=f.process(slot(i,sin(2*PI*hz*i/360))).value
            if(i>=3600) energy+=y*y
        }
        return sqrt(energy/1800)
    }

    @Test fun butterworthCornerAndBands() {
        val lp=FilterStage(Response.LOW_PASS,40.0)
        val hp=FilterStage(Response.HIGH_PASS,1.0)
        assertEquals(sqrt(0.5),gain(lp,40.0),1e-6)
        assertEquals(sqrt(0.5),gain(hp,1.0),1e-6)
        assertTrue(gain(lp,5.0)>0.99 && gain(lp,100.0)<0.11)
        assertTrue(gain(hp,10.0)>0.99 && gain(hp,0.1)<0.02)
    }

    @Test fun notchRejectsSelectedTone() {
        for(hz in listOf(50.0,60.0)) {
            val stage=FilterStage(Response.NOTCH,hz)
            assertTrue(gain(stage,hz)<1e-7)
            assertTrue(gain(stage,10.0)>0.99)
        }
    }

    @Test fun gapAndInvalidRestartEveryStage() {
        val stages=listOf(FilterStage(Response.HIGH_PASS,0.5),FilterStage(Response.LOW_PASS,40.0))
        for(q in SampleQuality.entries.filter { it!=SampleQuality.VALID }) {
            val f=DisplayFilter(rate,stages)
            f.process(slot(0,15.0)); f.process(slot(1,-2.0))
            val gap=slot(2,Double.NaN).copy(quality=q)
            assertSame(gap,f.process(gap))
            val clean=DisplayFilter(rate,stages)
            for(i in 3..50) {
                val raw=slot(i,sin(i.toDouble()))
                assertEquals(clean.process(raw),f.process(raw))
            }
        }
    }

    @Test fun zeroIsDataAndRawIsImmutable() {
        val f=DisplayFilter(rate,listOf(FilterStage(Response.LOW_PASS,20.0)))
        val first=slot(0,3.0)
        assertSame(first,DisplayFilter(rate,emptyList()).process(first))
        f.process(first)
        val raw=slot(1,0.0)
        val out=f.process(raw)
        assertEquals(0.0,raw.value,0.0)
        assertTrue(out.value>0 && out.quality==SampleQuality.VALID)
        assertEquals(raw.timeNs,out.timeNs)
        assertEquals(raw.sequence,out.sequence)
        assertEquals(8.0,f.process(slot(4,8.0)).value,0.0)
        assertEquals(SampleQuality.INVALID,f.process(slot(5,Double.NaN)).quality)
        assertEquals(-3.0,f.process(slot(6,-3.0)).value,0.0)
        f.reset()
        assertEquals(2.0,f.process(slot(0,2.0)).value,0.0)
    }

    @Test fun rejectInvalidConfigurations() {
        for(hz in listOf(0.0,-2.0,180.0,181.0,Double.NaN)) {
            assertThrows(IllegalArgumentException::class.java) {
                DisplayFilter(rate,listOf(FilterStage(Response.LOW_PASS,hz)))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DisplayFilter(rate,listOf(FilterStage(Response.NOTCH,50.0,0.0)))
        }
    }
}