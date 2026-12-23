package dev.sweepwave.poc

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.*

/** Local, opt-in comparison for PhysioNet MIT-BIH 1.0.0 record 100 only. */
object ReferenceBench {
    @JvmStatic fun main(args: Array<String>) {
        val bytes = File(requireNotNull(System.getenv("SW_RECORD")) { "Set SW_RECORD to 100.dat" }).readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(digest == "b2ea3c250e56e48f4b7b90697832b8ecd1afa1e0bb31f2dcfea4ed6e1075a639")
        val rate = SampleRate(360)
        // First channel of each WFDB 212 pair. Verify header initial value and checksum.
        val adc = IntArray(650000) { i ->
            val bits = (bytes[3*i].toInt() and 255) or ((bytes[3*i+1].toInt() and 15) shl 8)
            if (bits >= 2048) bits - 4096 else bits
        }
        check(adc.first() == 995 && adc.sum().toShort().toInt() == -22131 && -2048 !in adc)
        val reference = adc.mapIndexed { i, value ->
            GeneratedSample(i.toLong(), rate.offsetAt(i.toLong()), (value - 1024)/200.0, SampleQuality.VALID)
        }
        for (hz in listOf(50, 60)) {
            val noisy = reference.map {
                val t = it.sequence / 360.0
                it.copy(value = it.value + 0.15*sin(PI*t) + 0.06*sin(2*PI*hz*t))
            }
            for (mask in 0..7) {
                val stages = buildList {
                    if (mask and 1 != 0) add(FilterStage(Response.HIGH_PASS, 0.5))
                    if (mask and 2 != 0) add(FilterStage(Response.NOTCH, hz.toDouble()))
                    if (mask and 4 != 0) add(FilterStage(Response.LOW_PASS, 40.0))
                }
                val result = checkNotNull(measureFilter(rate, stages, reference, noisy))
                check(result.count == adc.size)
                val filter = DisplayFilter(rate, stages)
                val bias = noisy.indices.sumOf { filter.process(noisy[it]).value - reference[it].value } / noisy.size
                val centered = sqrt(max(0.0, result.total * result.total - bias * bias))
                println("REF %d %d %.6f %.6f %.6f %.6f %.6f".format(Locale.US, hz, mask,
                    result.total, result.distortion, result.residual, bias, centered))
            }
        }
    }
}
