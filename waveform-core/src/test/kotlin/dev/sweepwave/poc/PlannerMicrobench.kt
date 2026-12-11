package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import kotlin.random.Random
import kotlin.math.sin

/** Local diagnostic, not JMH or Android performance acceptance. */
object PlannerMicrobench {
    @Volatile private var sink=0L
    private const val N=6000
    private const val SEC=1_000_000_000L
    private const val D=6*SEC
    private data class Case(val name:String,val unit:String,val operations:Long,val run:()->Long)
    private fun verify(){
        val r=Random(20261211)
        repeat(800){
            val den=r.nextLong(1,1001)
            val rate=SampleRate(r.nextLong(den,minOf(1000*den,1_000_000)+1),den)
            val count=rate.ceilSamples(80_000L*SEC)
            val first=r.nextLong(0,count-256)
            val offset=r.nextLong(0,2*SEC)
            val duration=r.nextLong(1,30*SEC+1)
            val origin=r.nextLong(-MAX_EPOCH_NS,MAX_EPOCH_NS)
            val c=RegularTimeline(rate,offset,count).cursor(first)
            var phase=Math.floorMod(c.timeNs-origin,duration)
            repeat(256){j->
                val t=offset+rate.offsetAt(first+j)
                check(c.timeNs==t){"timestamp mismatch"}
                check(phase==Math.floorMod(t-origin,duration)){"phase mismatch"}
                val before=c.timeNs;c.advance()
                val delta=c.timeNs-before
                phase+=delta
                if(phase>=duration)phase%=duration
            }
        }
        println("CHECK cursor/phase exact 204800 samples")
    }
    @JvmStatic fun main(args:Array<String>){
        verify()
        println("HOST java=${System.getProperty("java.version")} vm=${System.getProperty("java.vm.name")} processors=${Runtime.getRuntime().availableProcessors()}")
        val cases=mutableListOf<Case>()
        val rates=listOf("1000Hz" to SampleRate(1000),"360Hz" to SampleRate(360),"333.333Hz" to SampleRate(1000,3))
        for((label,rate) in rates){
            val first=100000L
            val tl=RegularTimeline(rate,123456789L,first+N+2)
            val loops=200
            cases+=Case("timestamp_ref_$label","ns/sample",N.toLong()*loops){
                var sum=0L
                repeat(loops){k->for(i in 0 until N)sum+=tl.timeAt(first+i+k%2)}
                sum
            }
            cases+=Case("timestamp_cursor_$label","ns/sample",N.toLong()*loops){
                var sum=0L
                repeat(loops){k->val c=tl.cursor(first+k%2);repeat(N){sum+=c.timeNs;c.advance()}}
                sum
            }
            val times=LongArray(N+2){tl.timeAt(first+it)}
            val origin=times[0]-D+500_000
            cases+=Case("projection_ref_$label","ns/sample",N.toLong()*loops){
                var sum=0L
                repeat(loops){k->for(i in 0 until N){
                    val phase=Math.floorMod(times[i+k%2]-origin,D)
                    sum+=(phase.toDouble()*1120/D).toFloat().toRawBits()
                }}
                sum
            }
            cases+=Case("projection_cursor_$label","ns/sample",N.toLong()*loops){
                var sum=0L
                repeat(loops){k->
                    val start=k%2
                    var phase=Math.floorMod(times[start]-origin,D)
                    for(i in start until start+N){
                        sum+=(phase.toDouble()*1120/D).toFloat().toRawBits()
                        phase+=times[i+1]-times[i]
                        if(phase>=D)phase-=D // these rates have intervals < D
                    }
                }
                sum
            }
            // Dense and gap/clipping-heavy complete planner workloads, preallocated buffers.
            val count=rate.ceilSamples(D).toInt()+1
            val startIndex=1000L
            val channel=RegularChannel("test",SignalKind.ECG,"mV",RegularTimeline(rate,0,startIndex+count))
            for(mixed in listOf(false,true)){
            val values=DoubleArray(count){sin(it*0.031)*(if(mixed)2.0 else 0.7)+0.1}
            val flags=ByteArray(count){(if(mixed && it%37 in 0..5)SampleQuality.MISSING else SampleQuality.VALID).ordinal.toByte()}
            val s=TraceSnapshot(channel,startIndex,values,flags)
            val mark=channel.timeline.lastTimeNs
            val v=Viewport(ViewMode.SWEEP,1120,100,D,-1.0,1.0,300_000_000,mark-3*SEC)
            val writer=VertexBuffer(count*4+4)
            val id=FrameIdentity(0,0,0,0,0)
            val frames=48
            for(variant in listOf("ref","cursor")){
                cases+=Case("planner_${variant}_${if(mixed)"mixed" else "dense"}_$label","ns/frame",frames.toLong()){
                    var sum=0L
                    repeat(frames){i->
                        val w=mark-(i%4)*100_000_000L
                        val f=if(variant=="cursor")FramePlanner.planCursorInto(s,w,v,id,writer) else FramePlanner.planInto(s,w,v,id,writer)
                        // Observe every written coordinate via actual arrays; outside no optimization.
                        // Include the checksum cost equally in both timings.
                        for(j in 0 until f.size)sum+=writer.x[j].toRawBits().toLong()+writer.y[j].toRawBits()+writer.op[j]
                        sum+=f.size
                    }
                    sum
                }
            }
        }
        }
        // Verify equal checksums for each reference/candidate pair before timing.
        for(i in cases.indices step 2){
            val a=cases[i];val b=cases[i+1]
            val x=a.run();val y=b.run()
            check(x==y){"checksum mismatch ${a.name} vs ${b.name}: $x / $y"}
            println("CHECK ${a.name}=${b.name} checksum=$x")
        }
        val rng=Random(1707)
        val results=cases.associate{it.name to mutableListOf<Double>()}
        repeat(4){for(c in cases.shuffled(rng))sink=c.run()}
        repeat(7){round->
            for(c in cases.shuffled(rng)){
                val start=System.nanoTime()
                val value=c.run()
                val elapsed=System.nanoTime()-start
                sink=value
                val ns=elapsed.toDouble()/c.operations
                results.getValue(c.name).add(ns)
                println("SAMPLE round=$round case=${c.name} ns=$ns")
            }
        }
        for(c in cases){
            val samples=results.getValue(c.name).sorted()
            println("RESULT ${c.name} median=${samples[3]} min=${samples.first()} max=${samples.last()} unit=${c.unit}")
        }
        println("BENCH COMPLETE sink=$sink")
    }
}
