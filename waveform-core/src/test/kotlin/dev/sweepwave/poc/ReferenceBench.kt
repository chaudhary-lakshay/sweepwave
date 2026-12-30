package dev.sweepwave.poc

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import java.util.Locale
import kotlin.math.*

/**
 * Local, opt-in comparison for registered public PhysioNet MIT-BIH 1.0.0 records.
 * Recordings are never bundled; each record is loaded from an explicitly provided
 * path and must pass every [MitBih.verify] check before any measurement runs.
 *
 * Usage:
 *   SW_RECORD=.../100.dat                        single record (id from the file name)
 *   SW_RECORDS=100=.../100.dat,101=.../101.dat    multiple records
 *   --args "100=.../100.dat,101=.../101.dat"      same pairs via task --args
 */
object ReferenceBench {

    private data class BenchRow(
        val hz: Int, val mask: Int,
        val total: Double, val distortion: Double, val residual: Double, val centered: Double,
    )

    @JvmStatic fun main(args: Array<String>) {
        val raw = if (args.isNotEmpty()) args.joinToString(",") else
            System.getenv("SW_RECORDS")
                ?: System.getenv("SW_RECORD")?.let { path ->
                    val id = path.substringAfterLast('\\').substringAfterLast('/').substringBeforeLast('.')
                    require(id.isNotEmpty()) { "Cannot infer record id from SW_RECORD=$path" }
                    "$id=$path"
                }
                ?: error("Set SW_RECORD to one .dat path or SW_RECORDS to id=path pairs")
        val requests = parseRequests(raw.split(',').map { it.trim() }.filter { it.isNotEmpty() })
        var failed = 0
        val rows = mutableListOf<BenchRow>()
        for ((id, path) in requests) {
            val measured = runRecord(id, path)
            if (measured == null) failed++ else rows += measured
        }
        if (failed == 0 && requests.size >= 2) printAggregate(rows)
        if (failed > 0) error("$failed of ${requests.size} record(s) failed verification or measurement")
    }

    /** Parse `id=path` pairs; duplicate ids in one run are rejected. */
    internal fun parseRequests(items: List<String>): List<Pair<String, String>> {
        val requests = items.map { item ->
            val sep = item.indexOf('=')
            require(sep > 0) { "Request '$item' must be id=path.dat" }
            item.substring(0, sep) to item.substring(sep + 1)
        }
        val ids = requests.map { it.first }
        require(ids.toSet().size == ids.size) { "Duplicate record ids in one run: $ids" }
        return requests
    }

    /** Returns the measured rows for a fully accepted record, or null when rejected/failed. */
    private fun runRecord(id: String, datPath: String): List<BenchRow>? {
        val spec = MitBih.CATALOG[id]
        if (spec == null) {
            println("REF $id UNREGISTERED record $id is not in the catalog; obtain and review it first")
            return null
        }
        val loaded = try {
            MitBih.load(datPath)
        } catch (e: IllegalArgumentException) {
            println("REF $id UNUSABLE ${e.message}")
            return null
        }
        val checks = MitBih.verify(spec, loaded.dat, loaded.hea, loaded.header)
        for (check in checks) {
            println("CHECK $id ${check.name} ${if (check.ok) "PASS" else "FAIL"} ${check.detail}")
        }
        if (checks.any { !it.ok }) {
            println("REF $id REJECTED verification failed; no measurement runs")
            return null
        }
        val rows = measure(spec, loaded.dat)
        println("REF $id DONE ${spec.sampleCount} samples at ${spec.sampleRateHz} Hz, lead ${spec.lead}")
        return rows
    }

    private fun measure(spec: MitBih.RecordSpec, dat: ByteArray): List<BenchRow> {
        val rate = SampleRate(spec.sampleRateHz.toLong())
        val adc = MitBih.decodeFormat212(dat, spec.sampleCount)
        val reference = MitBih.toMillivolts(adc, spec).mapIndexed { i, value ->
            GeneratedSample(i.toLong(), rate.offsetAt(i.toLong()), value, SampleQuality.VALID)
        }
        val rows = mutableListOf<BenchRow>()
        for (hz in listOf(50, 60)) {
            val noisy = reference.map {
                val t = it.sequence / spec.sampleRateHz.toDouble()
                it.copy(value = it.value + 0.15 * sin(PI * t) + 0.06 * sin(2 * PI * hz * t))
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
                println("REF %s %d %d %.6f %.6f %.6f %.6f %.6f".format(Locale.US, spec.id, hz, mask,
                    result.total, result.distortion, result.residual, bias, centered))
                rows.add(BenchRow(hz, mask, result.total, result.distortion, result.residual, centered))
            }
        }
        return rows
    }

    /**
     * Aggregate across accepted records: per hz and mask, the unweighted mean
     * plus min and max of total, distortion, residual and centered. Only printed
     * when at least two records passed and none was rejected. These rows
     * describe these recordings only.
     */
    private fun printAggregate(rows: List<BenchRow>) {
        println("AGG NOTE unweighted mean/min/max across ${rows.size / 16} accepted records; describes these recordings only")
        val selectors: List<(BenchRow) -> Double> = listOf(
            { it.total }, { it.distortion }, { it.residual }, { it.centered },
        )
        for (hz in listOf(50, 60)) {
            for (mask in 0..7) {
                val sub = rows.filter { it.hz == hz && it.mask == mask }
                val stats = mutableListOf<Double>()
                for (select in selectors) {
                    val values = sub.map(select)
                    stats += values.average()
                    stats += values.min()
                    stats += values.max()
                }
                val args = (listOf(hz, mask) + stats).toTypedArray()
                println(("AGG %d %d " + "%.6f %.6f %.6f ".repeat(4)).format(Locale.US, *args))
            }
        }
    }
}