package dev.sweepwave.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.sweepwave.poc.session.DrawLease

/** Diagnostic only: compare actual static grid + waveform/mask composite with per-line grid. */
class GridRasterProbe {
    private val cache=StaticGrid()
    private val bg=Color.rgb(16,25,36)
    private val fg=Color.rgb(92,228,171)
    private fun reference(c:Canvas,w:Int,h:Int) {
        val p=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.rgb(39,53,67);strokeWidth=1f}
        for(j in 0..4){val y=h*j/4f;c.drawLine(0f,y,w.toFloat(),y,p)}
        for(j in 0..6){val x=w*j/6f;c.drawLine(x,0f,x,h.toFloat(),p)}
    }
    fun compare(lease:DrawLease,style:TraceStyle):Int {
        val m=lease.meta(0)
        val w=m.viewport.width;val h=m.viewport.height
        val a=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        try{
            a.eraseColor(bg);b.eraseColor(bg)
            val ac=Canvas(a);val bc=Canvas(b)
            reference(bc,w,h);cache.draw(ac,w,h,bg,true)
            val aa=IntArray(w*h);val bb=IntArray(w*h)
            a.getPixels(aa,0,w,0,0,w,h);b.getPixels(bb,0,w,0,0,w,h)
            check(aa.contentEquals(bb)){"grid alone differs: "+aa.indices.count{aa[it]!=bb[it]}}
            val painter=WaveformPainter(m.size+4,style)
            painter.draw(ac,lease,0,Paint(),fg,bg)
            painter.draw(bc,lease,0,Paint(),fg,bg)
            a.getPixels(aa,0,w,0,0,w,h);b.getPixels(bb,0,w,0,0,w,h)
            check(aa.contentEquals(bb)){"grid composite differs: "+aa.indices.count{aa[it]!=bb[it]}}
            return w*h
        }finally{a.recycle();b.recycle()}
    }
    fun clear(){cache.clear()}
}
