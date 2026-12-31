package dev.sweepwave.demo

import android.os.Debug
import dev.sweepwave.ecg.EcgCodec
import dev.sweepwave.ecg.EcgInference
import dev.sweepwave.poc.analysis.EcgDetector
import dev.sweepwave.poc.analysis.EcgWindow

/**
 * Benchmark-only adapter that runs [EcgCodec.infer] for every prepared window
 * on the analysis thread and turns the QRS frame runs into timeline times:
 * one sample of the 500 Hz output is 2 ms, so a run [first, last] maps to
 * `startNs + (first + last) * 1_000_000L`, the run centre. A failed inference
 * is remembered by reason name and rethrown as [IllegalStateException], so
 * EcgAnalysis counts a failure and the span stays unobserved; an empty list
 * is never returned for a failure.
 *
 * Wall and thread-CPU nanoseconds around the infer call are recorded for
 * every call, failed ones included. detect() runs on the analysis thread
 * while the UI thread reads the records, so the records are guarded by one
 * lock and only detached copies leave the class; the lock is never held
 * during infer.
 */
internal class EcgCodecDetector(private val codec: EcgCodec) : EcgDetector {

    private class Record(val wallNs: Long, val cpuNs: Long)

    private val lock = Any()
    private val records = ArrayList<Record>()
    private val failureCounts = LinkedHashMap<String, Int>()

    override fun detect(window: EcgWindow): List<Long> {
        val cpuStart = Debug.threadCpuTimeNanos()
        val wallStart = System.nanoTime()
        val result = codec.infer(window.copyValues())
        val wallNs = System.nanoTime() - wallStart
        val cpuNs = Debug.threadCpuTimeNanos() - cpuStart
        synchronized(lock) {
            records.add(Record(wallNs, cpuNs))
            if (result is EcgInference.Failed) {
                val name = result.reason.name
                failureCounts[name] = (failureCounts[name] ?: 0) + 1
            }
        }
        return when (result) {
            is EcgInference.Output -> {
                val runs = result.logits.qrsRuns()
                val times = ArrayList<Long>(runs.size)
                for (run in runs) {
                    times.add(window.startNs + (run.first + run.last) * 1_000_000L)
                }
                times
            }
            is EcgInference.Failed -> throw IllegalStateException(result.reason.name)
        }
    }

    /** Detached copy of the per-call wall nanoseconds around infer. */
    fun inferNs(): LongArray = synchronized(lock) {
        LongArray(records.size) { records[it].wallNs }
    }

    /** Detached copy of the per-call thread CPU nanoseconds around infer. */
    fun inferCpuNs(): LongArray = synchronized(lock) {
        LongArray(records.size) { records[it].cpuNs }
    }

    /** Detached copy of the failure reason name counts. */
    fun failureCounts(): Map<String, Int> = synchronized(lock) {
        LinkedHashMap(failureCounts)
    }
}