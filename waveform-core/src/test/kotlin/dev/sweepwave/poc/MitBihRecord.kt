package dev.sweepwave.poc

import java.io.File
import java.security.MessageDigest

/**
 * Minimal reader and fail-closed validator for public PhysioNet MIT-BIH Arrhythmia
 * Database v1.0.0 files obtained separately outside this checkout. Nothing here
 * downloads, embeds or bundles recordings. Only WFDB signal format 212 (12-bit,
 * three bytes per multiplexed pair) is supported for record verification;
 * format 16 (interleaved signed 16-bit) has a decoder only.
 */
object MitBih {

    const val FORMAT_212 = 212
    const val ADC_RESOLUTION = 11
    const val SIGNALS_PER_RECORD = 2

    /** WFDB format 212 marks unavailable samples with -2048; such records are rejected. */
    const val INVALID_SAMPLE = -2048

    /** WFDB format 16: interleaved signed 16-bit little-endian, two signals. */
    const val FORMAT_16 = 16

    /** WFDB format 16 marks unavailable samples with -32768; such windows are rejected. */
    const val INVALID_SAMPLE_16 = -32768

    /** A registered public record with verified expectations. Both hashes are required. */
    data class RecordSpec(
        val id: String,
        val lead: String,
        val sampleCount: Int,
        val sampleRateHz: Int,
        val format: Int,
        val gain: Int,
        val baseline: Int,
        val firstAdc: Int,
        val checksum: Int,
        val datSha256: String,
        val heaSha256: String,
    ) {
        init {
            require(id.isNotBlank())
            require(lead.isNotBlank())
            require(sampleCount > 0 && sampleRateHz > 0)
            require(format == FORMAT_212) { "Only WFDB format 212 is supported" }
            require(gain > 0 && baseline != 0)
            require(datSha256.matches(Regex("[0-9a-f]{64}")))
            require(heaSha256.matches(Regex("[0-9a-f]{64}")))
        }
    }

    /**
     * Catalog of registered public records. Only entries independently reviewed
     * against the published PhysioNet files (SHA256SUMS.txt, headers and decoded
     * first values/checksums) belong here. Unregistered ids fail closed.
     */
    val CATALOG: Map<String, RecordSpec> = mapOf(
        "100" to RecordSpec(
            id = "100", lead = "MLII", sampleCount = 650_000, sampleRateHz = 360,
            format = FORMAT_212, gain = 200, baseline = 1024, firstAdc = 995, checksum = -22131,
            datSha256 = "b2ea3c250e56e48f4b7b90697832b8ecd1afa1e0bb31f2dcfea4ed6e1075a639",
            heaSha256 = "60ebc904c7bf3e04d142638d3fd5c903e8dc9f10f1ea3264e07926aa089ee75e",
        ),
        "101" to RecordSpec(
            id = "101", lead = "MLII", sampleCount = 650_000, sampleRateHz = 360,
            format = FORMAT_212, gain = 200, baseline = 1024, firstAdc = 955, checksum = 29832,
            datSha256 = "698d1ea6f472d23ca50317c72c96cda2698badd8578220ed0380cdf241e39006",
            heaSha256 = "d5f02fbe8673fa05465442191b98ca0d28a1670e7ef0e83fb9ef8723113a311c",
        ),
        "103" to RecordSpec(
            id = "103", lead = "MLII", sampleCount = 650_000, sampleRateHz = 360,
            format = FORMAT_212, gain = 200, baseline = 1024, firstAdc = 949, checksum = 11457,
            datSha256 = "f7994f0bd196730779998b4bddf26cb47f396599fb370a08b5cb29a3ac4d555d",
            heaSha256 = "3da9706fc27cc5d627a31b04b74b908ac0b6e061843a87cbd57801e5ea0fed7b",
        ),
    )

    /**
     * One parsed .hea signal line in the real WFDB field order:
     * <file> <format> <gain> <adcResolution> <adcZero> <initialValue>
     * <checksum> <blockSize> <description...>. The rate is only on the record
     * line; these headers carry no per-signal frequency, no explicit baseline
     * (baseline equals adcZero) and no units token. Physical units are mV by
     * WFDB default. [lead] is the description with remaining tokens joined.
     */
    data class WfdbSignal(
        val file: String,
        val format: Int,
        val gain: Int,
        val adcResolution: Int,
        val adcZero: Int,
        val initialValue: Int,
        val checksum: Int,
        val blockSize: Int,
        val lead: String,
    )

    data class WfdbHeader(
        val name: String,
        val signalCount: Int,
        val sampleRateHz: Int,
        val sampleCount: Long,
        val signals: List<WfdbSignal>,
    )

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val WHITESPACE = Regex("\\s+")
    private val INTEGER = Regex("[-+]?\\d+")

    private fun intToken(token: String, what: String): Int {
        require(token.matches(INTEGER)) { "$what token '$token' is not a plain integer" }
        return token.toInt()
    }

    /**
     * Parse a real WFDB header: the record line, then the signal lines that follow.
     * Comment lines starting with # and blank lines are skipped, never printed.
     * Gain and format tokens must be plain integers; anything with a modifier
     * (for example 212/u or 200/g) is rejected instead of guessed. The declared
     * signal count must match the number of signal lines, and registered
     * records here carry exactly two signals.
     */
    fun parseHeader(text: String): WfdbHeader {
        val lines = text.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        require(lines.size >= 2) { "Header needs a file line and signal lines" }
        val file = lines[0].split(WHITESPACE)
        require(file.size >= 4) { "Malformed header file line" }
        val name = file[0]
        val signalCount = intToken(file[1], "signal count")
        val sampleRateHz = intToken(file[2], "sample rate")
        val sampleCount = file[3].toLong()
        val signals = lines.drop(1).map { line ->
            val t = line.split(WHITESPACE)
            require(t.size >= 9) { "Malformed signal line: $line" }
            WfdbSignal(
                file = t[0],
                format = intToken(t[1], "format"),
                gain = intToken(t[2], "gain"),
                adcResolution = intToken(t[3], "ADC resolution"),
                adcZero = intToken(t[4], "ADC zero"),
                initialValue = intToken(t[5], "initial value"),
                checksum = intToken(t[6], "header checksum"),
                blockSize = intToken(t[7], "block size"),
                lead = t.drop(8).joinToString(" "),
            )
        }
        require(signals.size == signalCount) {
            "Header declares $signalCount signals but carries ${signals.size} signal lines"
        }
        require(signals.size == SIGNALS_PER_RECORD) {
            "Registered records carry exactly $SIGNALS_PER_RECORD signals, found ${signals.size}"
        }
        return WfdbHeader(name, signalCount, sampleRateHz, sampleCount, signals)
    }

    /** Decode WFDB format 212 first-lead samples: three bytes per multiplexed 12-bit pair. */
    fun decodeFormat212(bytes: ByteArray, pairs: Int): IntArray {
        require(pairs > 0) { "Sample count must be positive" }
        require(bytes.size == pairs * 3) {
            "Expected ${pairs * 3} bytes for $pairs format-212 pairs, got ${bytes.size}"
        }
        return IntArray(pairs) { i ->
            val bits = (bytes[3 * i].toInt() and 255) or ((bytes[3 * i + 1].toInt() and 15) shl 8)
            if (bits >= 2048) bits - 4096 else bits
        }
    }

    /** Decode WFDB format 16 first-lead samples: two interleaved signed 16-bit little-endian signals. */
    fun decodeFormat16(bytes: ByteArray, pairs: Int): IntArray {
        require(pairs > 0) { "Sample count must be positive" }
        require(bytes.size == pairs * 4) {
            "Expected ${pairs * 4} bytes for $pairs format-16 pairs, got ${bytes.size}"
        }
        return IntArray(pairs) { i ->
            (((bytes[4 * i].toInt() and 255) or ((bytes[4 * i + 1].toInt() and 255) shl 8)).toShort().toInt())
        }
    }

    /** 16-bit wrapped sum of a decoded channel; matches the historical reference check. */
    fun wrappedChecksum(samples: IntArray): Int = samples.sumOf { it.toLong() }.toShort().toInt()

    data class Check(val name: String, val ok: Boolean, val detail: String)

    /**
     * Verify everything before a record is used: SHA-256 of both files against
     * the catalog, header record name, signal file names, lead, format, sample
     * rate, gain, baseline, ADC resolution and block size against the registered
     * spec, data length against the sample count, header initial values and
     * checksums plus the decoded first sample and wrapped checksum, and the
     * absence of the format-212 invalid-sample marker. Any failing check makes
     * the record unusable; callers must not measure it.
     */
    fun verify(spec: RecordSpec, dat: ByteArray, hea: ByteArray, header: WfdbHeader): List<Check> {
        val checks = mutableListOf<Check>()
        fun add(name: String, ok: Boolean, detail: String) = checks.add(Check(name, ok, detail))

        val datDigest = sha256Hex(dat)
        add("dat-sha256", datDigest == spec.datSha256, "observed $datDigest")
        val heaDigest = sha256Hex(hea)
        add("hea-sha256", heaDigest == spec.heaSha256, "observed $heaDigest")

        add("record-name", header.name == spec.id,
            "header name '${header.name}' vs requested '${spec.id}'")
        val expectedFile = spec.id + ".dat"
        add("signal-file", header.signals.all { it.file == expectedFile },
            "signal files ${header.signals.map { it.file }} vs '$expectedFile' for both signals")
        // Only the first signal is decoded; real records pair the registered lead
        // with a second-channel lead (V5, V1 or V2), so only channel one is checked.
        add("lead", header.signals[0].lead == spec.lead,
            "first signal lead '${header.signals[0].lead}' vs registered '${spec.lead}'")
        add("format", header.signals.all { it.format == spec.format },
            "formats ${header.signals.map { it.format }} vs registered ${spec.format}")
        add("adc-resolution", header.signals.all { it.adcResolution == ADC_RESOLUTION },
            "resolutions ${header.signals.map { it.adcResolution }} vs $ADC_RESOLUTION")
        add("block-size", header.signals.all { it.blockSize == 0 },
            "block sizes ${header.signals.map { it.blockSize }} vs 0")
        add("sample-rate", header.sampleRateHz == spec.sampleRateHz,
            "header rate ${header.sampleRateHz} vs registered ${spec.sampleRateHz}")
        add("gain", header.signals.all { it.gain == spec.gain },
            "gains ${header.signals.map { it.gain }} vs registered ${spec.gain}")
        add("baseline", header.signals.all { it.adcZero == spec.baseline },
            "ADC zero ${header.signals.map { it.adcZero }} vs registered ${spec.baseline}")

        val expectedBytes = spec.sampleCount.toLong() * 3
        if (dat.size.toLong() != expectedBytes) {
            add("length", false, "data has ${dat.size} bytes, expected $expectedBytes")
            // Without a matching length the remaining positional checks are meaningless.
            return checks
        }
        add("length", true, "$expectedBytes bytes matches ${spec.sampleCount} format-212 pairs")
        add("sample-count", header.sampleCount == spec.sampleCount.toLong(),
            "header declares ${header.sampleCount} samples")

        val adc = decodeFormat212(dat, spec.sampleCount)
        val invalidCount = adc.count { it == INVALID_SAMPLE }
        add("invalid-samples", invalidCount == 0,
            "$invalidCount samples equal the format-212 invalid marker $INVALID_SAMPLE")
        add("initial-value", adc[0] == spec.firstAdc && header.signals[0].initialValue == spec.firstAdc,
            "decoded ${adc[0]}, header ${header.signals[0].initialValue}, registered ${spec.firstAdc}")
        add("header-checksum", header.signals[0].checksum == spec.checksum,
            "header checksum ${header.signals[0].checksum} vs registered ${spec.checksum}")
        val checksum = wrappedChecksum(adc)
        add("checksum", checksum == spec.checksum,
            "observed $checksum vs registered ${spec.checksum}")
        return checks
    }

    /** Convert decoded ADC values to millivolts using the registered gain and baseline. */
    fun toMillivolts(adc: IntArray, spec: RecordSpec): DoubleArray =
        DoubleArray(adc.size) { (adc[it] - spec.baseline) / spec.gain.toDouble() }

    /** Load a record pair: the .dat file, the sibling .hea file and the raw header bytes. */
    fun load(datPath: String): LoadedRecord {
        val dat = File(datPath)
        require(dat.isFile) { "Missing data file $datPath" }
        val heaFile = File(dat.parentFile, dat.nameWithoutExtension + ".hea")
        require(heaFile.isFile) { "Missing header file ${heaFile.path}; obtain it outside the checkout" }
        val heaBytes = heaFile.readBytes()
        return LoadedRecord(dat.readBytes(), heaBytes, parseHeader(heaBytes.toString(Charsets.US_ASCII)))
    }

    data class LoadedRecord(val dat: ByteArray, val hea: ByteArray, val header: WfdbHeader)
}