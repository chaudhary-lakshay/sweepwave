package dev.sweepwave.poc

import dev.sweepwave.poc.geometry.PixelEnvelope
import org.junit.Assert.*
import org.junit.Test

class PixelEnvelopeTest {
    @Test fun retainsSharpPositiveAndNegativeExtrema(){
        val a=floatArrayOf(2.1f,5f,2.2f,1f, 2.2f,1f,2.3f,9f, 2.3f,9f,2.7f,4f)
        assertEquals(4,PixelEnvelope.reduceInPlace(a,a.size,10))
        assertEquals(1f,a[1],0f);assertEquals(9f,a[3],0f)
        assertTrue(a[0]>=2f && a[0]<3f)
    }
    @Test fun doesNotBridgeDisconnectedIntervalsInSameColumn(){
        val a=floatArrayOf(2.1f,1f,2.2f,2f, 2.5f,8f,2.6f,9f)
        val before=a.copyOf()
        assertEquals(a.size,PixelEnvelope.reduceInPlace(a,a.size,10));assertArrayEquals(before,a,0f)
    }
    @Test fun preservesCrossColumnEdgesAndSweepSeam(){
        val a=floatArrayOf(8.9f,2f,9.3f,3f, 9.3f,3f,10f,4f, 0f,4f,.3f,5f, .3f,5f,1.2f,6f)
        val before=a.copyOf()
        assertEquals(a.size,PixelEnvelope.reduceInPlace(a,a.size,10));assertArrayEquals(before,a,0f)
    }
    @Test fun flatRunRetainsExtent(){
        val a=floatArrayOf(1.1f,3f,1.2f,3f, 1.2f,3f,1.8f,3f)
        assertEquals(4,PixelEnvelope.reduceInPlace(a,a.size,10))
        assertArrayEquals(floatArrayOf(1.1f,3f,1.8f,3f),a.copyOf(4),0f)
    }
    @Test fun preservesIndependentClippedEdges(){
        val a=floatArrayOf(1.1f,0f,1.2f,3f, 1.3f,0f,1.4f,2f, 1.4f,2f,1.5f,0f)
        assertEquals(8,PixelEnvelope.reduceInPlace(a,a.size,10))
        assertArrayEquals(floatArrayOf(1.1f,0f,1.2f,3f),a.copyOf(4),0f)
        assertEquals(0f,a[5],0f);assertEquals(2f,a[7],0f)
    }
    @Test fun noChangeWhenSamplesAlreadySparse(){
        val a=floatArrayOf(0f,2f,2f,4f, 2f,4f,4f,1f)
        val before=a.copyOf()
        assertEquals(a.size,PixelEnvelope.reduceInPlace(a,a.size,10));assertArrayEquals(before,a,0f)
    }
    @Test fun inPlaceCompactionPreservesLaterEdges(){
        val a=floatArrayOf(1.1f,1f,1.2f,2f, 1.2f,2f,1.3f,3f, 1.3f,3f,2.1f,4f)
        assertEquals(8,PixelEnvelope.reduceInPlace(a,a.size,10))
        assertArrayEquals(floatArrayOf(1.3f,3f,2.1f,4f),a.copyOfRange(4,8),0f)
    }
    @Test fun emptyInput(){assertEquals(0,PixelEnvelope.reduceInPlace(FloatArray(0),0,10))}
}
