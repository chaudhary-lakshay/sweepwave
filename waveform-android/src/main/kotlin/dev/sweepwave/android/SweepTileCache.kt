package dev.sweepwave.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect

/**
 * Experimental sweep cache. Tile content is compared exactly, never by hash alone.
 * A 3px gutter protects the interior from stroke/AA clipping at tile boundaries.
 * Only the interior of each tile is composited. Grid, erase and status overlays
 * remain outside this cache. No downsampling or modified source samples.
 */
internal class SweepTileCache(lineCapacity:Int, pointCapacity:Int) {
    companion object {
        private const val TILE_WIDTH=128
        private const val GUTTER=3
        private const val MAX_BYTES=3L*1024*1024
    }
    private class Tile(val start:Int,val end:Int,val bitmap:Bitmap) {
        val canvas=Canvas(bitmap)
        val source=Rect(GUTTER,0,GUTTER+end-start,bitmap.height)
        val target=Rect(start,0,end,bitmap.height)
        var initialized=false
    }
    private val oldLines=FloatArray(lineCapacity)
    private val oldPoints=FloatArray(pointCapacity)
    private val scratchLines=FloatArray(lineCapacity)
    private val scratchPoints=FloatArray(pointCapacity)
    private var oldLineCount=0
    private var oldPointCount=0
    private var width=0
    private var height=0
    private var tiles=emptyList<Tile>()
    private val rasterPaint=Paint()
    private val compositePaint=Paint().apply { isFilterBitmap=false; isAntiAlias=false }
    private var oldColor=0
    private var oldAa=false
    private var oldStroke=Float.NaN

    private fun configure(w:Int,h:Int):Boolean {
        val count=(w+TILE_WIDTH-1)/TILE_WIDTH
        if((w.toLong()+count*2*GUTTER)*h*4>MAX_BYTES) {
            tiles=emptyList();width=0;height=0;return false
        }
        if(width==w && height==h && tiles.isNotEmpty())return true
        tiles=List(count) { i ->
            val start=i*TILE_WIDTH
            val end=minOf(w,start+TILE_WIDTH)
            Tile(start,end,Bitmap.createBitmap(end-start+2*GUTTER,h,Bitmap.Config.ARGB_8888))
        }
        width=w;height=h;oldLineCount=0;oldPointCount=0
        return true
    }

    private fun nextLine(a:FloatArray, count:Int, index:Int, lo:Float,hi:Float):Int {
        var i=index
        while(i<count) {
            if(minOf(a[i],a[i+2])<=hi && maxOf(a[i],a[i+2])>=lo)return i
            i+=4
        }
        return count
    }
    private fun nextPoint(a:FloatArray,count:Int,index:Int,lo:Float,hi:Float):Int {
        var i=index
        while(i<count) {
            if(a[i]>=lo && a[i]<=hi)return i
            i+=2
        }
        return count
    }
    private fun same(a:FloatArray,n:Int,b:FloatArray,m:Int,lo:Float,hi:Float,step:Int):Boolean {
        var i=0;var j=0
        while(true) {
            i=if(step==4)nextLine(a,n,i,lo,hi) else nextPoint(a,n,i,lo,hi)
            j=if(step==4)nextLine(b,m,j,lo,hi) else nextPoint(b,m,j,lo,hi)
            if(i==n || j==m)return i==n && j==m
            for(k in 0 until step)if(a[i+k]!=b[j+k])return false
            i+=step;j+=step
        }
    }

    /** False means caller should use the uncached reference backend. */
    fun draw(canvas:Canvas,w:Int,h:Int,lines:FloatArray,lineCount:Int,
             points:FloatArray,pointCount:Int,color:Int,aa:Boolean,stroke:Float,
             changed:Boolean):Boolean {
        if(!configure(w,h))return false
        val styleChanged=oldColor!=color || oldAa!=aa || oldStroke!=stroke
        for(tile in tiles) {
            // Include any stroke whose coverage could reach the gutter.
            val lo=(tile.start-2*GUTTER).toFloat()
            val hi=(tile.end+2*GUTTER).toFloat()
            if(!tile.initialized || styleChanged || changed &&
                (!same(lines,lineCount,oldLines,oldLineCount,lo,hi,4) ||
                    !same(points,pointCount,oldPoints,oldPointCount,lo,hi,2))) {
                tile.bitmap.eraseColor(Color.TRANSPARENT)
                val c=tile.canvas
                val save=c.save()
                c.translate((GUTTER-tile.start).toFloat(),0f)
                rasterPaint.color=color;rasterPaint.isAntiAlias=aa
                rasterPaint.style=Paint.Style.FILL;rasterPaint.strokeWidth=stroke
                rasterPaint.strokeCap=Paint.Cap.BUTT
                var i=0;var n=0
                while(true) {
                    i=nextLine(lines,lineCount,i,lo,hi)
                    if(i==lineCount)break
                    for(k in 0..3)scratchLines[n++]=lines[i+k]
                    i+=4
                }
                if(n>0)c.drawLines(scratchLines,0,n,rasterPaint)
                i=0;n=0
                while(true) {
                    i=nextPoint(points,pointCount,i,lo,hi)
                    if(i==pointCount)break
                    for(k in 0..1)scratchPoints[n++]=points[i+k]
                    i+=2
                }
                rasterPaint.strokeWidth=3f;rasterPaint.strokeCap=Paint.Cap.ROUND
                if(n>0)c.drawPoints(scratchPoints,0,n,rasterPaint)
                c.restoreToCount(save)
                tile.initialized=true
            }
            canvas.drawBitmap(tile.bitmap,tile.source,tile.target,compositePaint)
        }
        if(changed || styleChanged) {
            lines.copyInto(oldLines,endIndex=lineCount)
            points.copyInto(oldPoints,endIndex=pointCount)
            oldLineCount=lineCount;oldPointCount=pointCount
            oldColor=color;oldAa=aa;oldStroke=stroke
        }
        return true
    }
}
