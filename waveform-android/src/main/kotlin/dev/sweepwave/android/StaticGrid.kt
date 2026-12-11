package dev.sweepwave.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import android.os.Build
import android.view.View
import dev.sweepwave.poc.geometry.FrameIdentity
import dev.sweepwave.poc.session.DrawLease

/** One shared opaque grid per View; fixed dimensions/colors, no mutation after creation. */
internal class StaticGrid {
    private var bitmap:Bitmap?=null
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color=Color.rgb(39,53,67);strokeWidth=1f
    }
    private val bitmapPaint=Paint().apply{isFilterBitmap=false}
    private val lines=FloatArray(48)
    private var w=0
    private var h=0
    private var cachedBackground:Int?=null
    fun clear(){bitmap=null;w=0;h=0;cachedBackground=null}
    private fun prepare(width:Int,height:Int){
        if(w==width && h==height)return
        bitmap=null;w=width;h=height
        var i=0
        for(j in 0..4){val y=h*j/4f;lines[i++]=0f;lines[i++]=y;lines[i++]=w.toFloat();lines[i++]=y}
        for(j in 0..6){val x=w*j/6f;lines[i++]=x;lines[i++]=0f;lines[i++]=x;lines[i++]=h.toFloat()}
    }
    fun draw(canvas:Canvas,width:Int,height:Int,background:Int,cached:Boolean){
        prepare(width,height)
        if(cached && width.toLong()*height*4<=3L*1024*1024){
            if(cachedBackground!=background){bitmap=null;cachedBackground=background}
            val b=bitmap?:Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888).also {
                it.eraseColor(background)
                Canvas(it).drawLines(lines,paint)
                bitmap=it
            }
            canvas.drawBitmap(b,0f,0f,bitmapPaint)
        }else canvas.drawLines(lines,paint)
    }
}

/** Bounded benchmark-only timings. Commit callback means swapchain submission, not photon presentation. */
internal class DrawMetrics(private val name:String) {
    private val started=System.nanoTime()
    private val age=LongArray(512)
    private val done=LongArray(512)
    private val submitted=LongArray(512)
    private var n=0
    private var d=0
    private var c=0
    private var skipped=0L
    private var missedPublications=0L
    private var previous:FrameIdentity?=null
    private var previousSerial=0L
    private var reported=false
    private var lastReport=0
    private fun p95(a:LongArray,size:Int):Long {
        if(size==0)return -1
        val sorted=a.copyOf(size);sorted.sort()
        return sorted[((size*95+99)/100-1).coerceIn(0,size-1)]/1_000_000
    }
    fun draw(view:View,lease:DrawLease,draw:()->Unit){
        val before=System.nanoTime()
        val id=lease.meta(0).identity
        if(before-started<10_000_000_000L || reported || id==previous){
            draw();return
        }
        if(n>0 && n%100==0 && n!=lastReport){
            lastReport=n
            reported=n>=300
            synchronized(this){
                Log.i("SweepTiming","mode=$name unique=$n skippedGrid=$skipped skippedPublications=$missedPublications acquireP95ms=${p95(age,n)} drawDoneP95ms=${p95(done,d)} submitP95ms=${p95(submitted,c)} callbacks=$c")
            }
            if(reported){draw();return}
        }
        val old=previous
        if(old!=null && old.epoch==id.epoch && old.attachment==id.attachment && old.config==id.config){
            skipped+=((id.commit-old.commit)/100_000_000L-1).coerceAtLeast(0)
            missedPublications+=(lease.publicationSerial-previousSerial-1).coerceAtLeast(0)
        }
        previous=id;previousSerial=lease.publicationSerial
        val stamp=lease.publishedAtNs
        age[n++]=before-stamp
        if(Build.VERSION.SDK_INT>=29 && view.isHardwareAccelerated){
            view.viewTreeObserver.registerFrameCommitCallback {
                val delta=System.nanoTime()-stamp
                synchronized(this){if(c<submitted.size)submitted[c++]=delta}
            }
        }
        draw()
        done[d++]=System.nanoTime()-stamp
    }
}
