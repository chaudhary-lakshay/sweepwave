package dev.sweepwave.poc

import org.junit.Assert.*
import org.junit.Test

/**
 * Synthetic tests for the MIT-BIH format-212 reader and fail-closed validator.
 * All byte content is generated in-test from known integer values; no recording
 * data is read, bundled or required. The two-channel format-212 encoder lives
 * here so production code stays reader-only.
 */
class MitBihDecoderTest {

    private val ch1 = intArrayOf(5, 1, 2047, -1, -2047, 1023, 2046, -2, 512, -512, 0, 995)
    private val ch2 = intArrayOf(7, 1011, -2047, 0, 2047, -512, 300, -300, 1, -1, 1023, -1024)

    /** Encode two 12-bit channels as WFDB format-212 three-byte multiplexed pairs. */
    private fun encode212(a: IntArray, b: IntArray): ByteArray {
        require(a.size == b.size)
        val out = ByteArray(a.size * 3)
        a.forEachIndexed { i, v ->
            out[3 * i] = (v and 0xFF).toByte()
            out[3 * i + 1] = (((v ushr 8) and 0x0F) or (((b[i] ushr 8) and 0x0F) shl 4)).toByte()
            out[3 * i + 2] = (b[i] and 0xFF).toByte()
        }
        return out
    }

    private fun syntheticDat(): ByteArray = encode212(ch1, ch2)

    /** Real WFDB layout: comment line, record line, then the two signal lines. */
    private fun headerText(
        name: String = "999",
        file: String = "999.dat",
        count: Int = 2,
        format: String = "212",
        gain: String = "200",
        adcZero: String = "1024",
        first1: String = "5",
        lead1: String = "MLII",
        cs1: Int = MitBih.wrappedChecksum(ch1),
        cs2: Int = MitBih.wrappedChecksum(ch2),
        lead2: String = "V5",
    ): String = """
        # synthetic header for unit tests; comment lines are skipped
        $name $count 360 ${ch1.size}
        $file $format $gain 11 $adcZero $first1 $cs1 0 $lead1
        $file $format $gain 11 $adcZero ${ch2[0]} $cs2 0 $lead2
    """.trimIndent()

    private fun spec(
        datSha256: String = MitBih.sha256Hex(syntheticDat()),
        heaSha256: String = MitBih.sha256Hex(headerText().toByteArray()),
        checksum: Int = MitBih.wrappedChecksum(ch1),
    ) = MitBih.RecordSpec(
        id = "999", lead = "MLII", sampleCount = 12, sampleRateHz = 360,
        format = 212, gain = 200, baseline = 1024, firstAdc = 5,
        checksum = checksum, datSha256 = datSha256, heaSha256 = heaSha256,
    )

    @Test fun decodeRoundTripsSyntheticPacks() {
        assertArrayEquals(ch1, MitBih.decodeFormat212(syntheticDat(), ch1.size))
    }

    /** Build a byte array from Int literals; values above 127 need the explicit conversion. */
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun decodeHandlesTwosComplementEdges() {
        // Hand-computed literal: bytes E3 33 F3 pack ch1 = 0x3E3 = 995 and ch2 = 0x3F3 = 1011.
        assertEquals(995, MitBih.decodeFormat212(bytes(0xE3, 0x33, 0xF3), 1)[0])
        // Second-channel bits must not leak into channel one.
        assertEquals(995, MitBih.decodeFormat212(bytes(0xE3, 0x33, 0x00), 1)[0])
        assertEquals(995, MitBih.decodeFormat212(bytes(0xE3, 0x33, 0xFF), 1)[0])
        assertEquals(995, MitBih.decodeFormat212(bytes(0xE3, 0x03, 0x7F), 1)[0])
        assertEquals(995, MitBih.decodeFormat212(bytes(0xE3, 0xF3, 0x10), 1)[0])
        // Signed 12-bit extremes round-trip through the multiplexed pack.
        assertArrayEquals(intArrayOf(2047, -2048, -1),
            MitBih.decodeFormat212(encode212(intArrayOf(2047, -2048, -1), IntArray(3)), 3))
    }

    @Test fun decodeRejectsWrongLength() {
        try {
            MitBih.decodeFormat212(ByteArray(12 * 3 - 1), 12); fail("expected failure")
        } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("Expected 36")) }
        try {
            MitBih.decodeFormat212(ByteArray(3), 0); fail("expected failure")
        } catch (e: IllegalArgumentException) { /* pairs must be positive */ }
    }

    /** Encode two 16-bit channels as interleaved signed little-endian format-16 pairs. */
    private fun encode16(a: IntArray, b: IntArray): ByteArray {
        require(a.size == b.size)
        val out = ByteArray(a.size * 4)
        a.forEachIndexed { i, v ->
            out[4 * i] = (v and 0xFF).toByte()
            out[4 * i + 1] = ((v ushr 8) and 0xFF).toByte()
            out[4 * i + 2] = (b[i] and 0xFF).toByte()
            out[4 * i + 3] = ((b[i] ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test fun decodeFormat16ReadsInterleavedLittleEndian() {
        // Hand-computed literals: 0x002E = 46, 0x8000 = -32768, 0xFFFF = -1, 0x0000 = 0.
        val dat = bytes(
            0x2E, 0x00, 0x34, 0x12, 0x00, 0x80, 0x00, 0x00,
            0xFF, 0xFF, 0xFF, 0xFF, 0x00, 0x00, 0xCD, 0xCC) // last signal-1 value 0xCCCD = -13107, never returned
        // Only signal 0 is returned; the signal-1 bytes above must not leak into it.
        assertArrayEquals(intArrayOf(46, MitBih.INVALID_SAMPLE_16, -1, 0),
            MitBih.decodeFormat16(dat, 4))
        // 16-bit extremes round-trip; varying signal 1 never changes signal 0.
        assertArrayEquals(intArrayOf(32767, -32768),
            MitBih.decodeFormat16(encode16(intArrayOf(32767, -32768), intArrayOf(1, -2)), 2))
        assertArrayEquals(intArrayOf(32767, -32768),
            MitBih.decodeFormat16(encode16(intArrayOf(32767, -32768), intArrayOf(-2, 1)), 2))
    }

    @Test fun decodeFormat16RejectsWrongSizeAndZeroCount() {
        try {
            MitBih.decodeFormat16(ByteArray(4 * 3 - 1), 3); fail("expected failure")
        } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("Expected 12")) }
        try {
            MitBih.decodeFormat16(ByteArray(4), 0); fail("expected failure")
        } catch (e: IllegalArgumentException) { /* pairs must be positive */ }
    }

    @Test fun wrappedChecksumMatchesSixteenBitTruncation() {
        assertEquals(-22131, MitBih.wrappedChecksum(intArrayOf(43405)))
        assertEquals(5, MitBih.wrappedChecksum(intArrayOf(0x1_0005)))
        assertEquals(-1, MitBih.wrappedChecksum(intArrayOf(32767, -32768)))
        assertEquals(0, MitBih.wrappedChecksum(intArrayOf(32768, -32768)))
        assertEquals(MitBih.wrappedChecksum(ch1),
            MitBih.wrappedChecksum(ch1.map { it + 65536 }.toIntArray()))
    }

    @Test fun parsesStandardHeaderLines() {
        val header = MitBih.parseHeader(headerText())
        // The leading # comment line must be skipped, not parsed or printed.
        assertEquals("999", header.name)
        assertEquals(2, header.signalCount)
        assertEquals(360, header.sampleRateHz)
        assertEquals(12L, header.sampleCount)
        assertEquals(2, header.signals.size)
        val s0 = header.signals[0]
        assertEquals("999.dat", s0.file)
        assertEquals(212, s0.format)
        assertEquals(200, s0.gain)
        assertEquals(11, s0.adcResolution)
        assertEquals(1024, s0.adcZero)
        assertEquals(5, s0.initialValue)
        assertEquals(MitBih.wrappedChecksum(ch1), s0.checksum)
        assertEquals(0, s0.blockSize)
        assertEquals("MLII", s0.lead)
        assertEquals("V5", header.signals[1].lead)
    }

    @Test fun rejectsMalformedHeaders() {
        try { MitBih.parseHeader("# only a comment\n999 2 360 12"); fail("expected failure") }
        catch (e: IllegalArgumentException) { /* no signal lines */ }
        try { MitBih.parseHeader("999 2 360 12\n999.dat 212 200 11 1024"); fail("expected failure") }
        catch (e: IllegalArgumentException) { /* short signal line */ }
        try { MitBih.parseHeader(""); fail("expected failure") }
        catch (e: IllegalArgumentException) { /* empty */ }
        try { MitBih.parseHeader(headerText(format = "212/u")); fail("expected failure") }
        catch (e: IllegalArgumentException) { /* format with modifier is rejected */ }
        try { MitBih.parseHeader(headerText(gain = "200/g")); fail("expected failure") }
        catch (e: IllegalArgumentException) { /* gain with modifier is rejected */ }
        try { MitBih.parseHeader(headerText(count = 3)); fail("expected failure") }
        catch (e: IllegalArgumentException) { /* signal count mismatch */ }
    }

    @Test fun consistentSyntheticRecordVerifiesClean() {
        val checks = MitBih.verify(spec(), syntheticDat(), headerText().toByteArray(),
            MitBih.parseHeader(headerText()))
        assertTrue(checks.toString(), checks.all { it.ok })
        assertEquals(listOf("dat-sha256", "hea-sha256", "record-name", "signal-file", "lead",
            "format", "adc-resolution", "block-size", "sample-rate", "gain", "baseline",
            "length", "sample-count", "invalid-samples", "initial-value", "header-checksum",
            "checksum"), checks.map { it.name })
    }

    @Test fun wrongDatHashIsRejected() {
        val checks = MitBih.verify(spec(datSha256 = "0".repeat(64)), syntheticDat(),
            headerText().toByteArray(), MitBih.parseHeader(headerText()))
        assertFalse(checks.single { it.name == "dat-sha256" }.ok)
    }

    @Test fun wrongHeaHashIsRejected() {
        val checks = MitBih.verify(spec(heaSha256 = "0".repeat(64)), syntheticDat(),
            headerText().toByteArray(), MitBih.parseHeader(headerText()))
        assertFalse(checks.single { it.name == "hea-sha256" }.ok)
    }

    @Test fun wrongRecordNameIsRejected() {
        val header = MitBih.parseHeader(headerText(name = "888"))
        assertFalse(MitBih.verify(spec(), syntheticDat(),
            headerText(name = "888").toByteArray(), header).single { it.name == "record-name" }.ok)
    }

    @Test fun wrongSignalFileIsRejected() {
        val header = MitBih.parseHeader(headerText(file = "998.dat"))
        assertFalse(MitBih.verify(spec(), syntheticDat(),
            headerText(file = "998.dat").toByteArray(), header).single { it.name == "signal-file" }.ok)
    }

    @Test fun wrongHeaderChecksumIsRejected() {
        val tampered = headerText(cs1 = MitBih.wrappedChecksum(ch1) + 1)
        val checks = MitBih.verify(spec(), syntheticDat(), tampered.toByteArray(),
            MitBih.parseHeader(tampered))
        assertFalse(checks.single { it.name == "header-checksum" }.ok)
        assertTrue(checks.single { it.name == "checksum" }.ok)
    }

    @Test fun invalidSampleMarkerRejectsRecord() {
        val poisoned = ch1.copyOf().also { it[2] = -2048 }
        val dat = encode212(poisoned, ch2)
        val header = headerText(cs1 = MitBih.wrappedChecksum(poisoned))
        val checks = MitBih.verify(
            spec(datSha256 = MitBih.sha256Hex(dat),
                heaSha256 = MitBih.sha256Hex(header.toByteArray()),
                checksum = MitBih.wrappedChecksum(poisoned)),
            dat, header.toByteArray(), MitBih.parseHeader(header))
        assertEquals(listOf("invalid-samples"), checks.filter { !it.ok }.map { it.name })
    }

    @Test fun wrongLeadIsRejected() {
        val tampered = headerText(lead1 = "V1")
        assertFalse(MitBih.verify(spec(), syntheticDat(), tampered.toByteArray(),
            MitBih.parseHeader(tampered)).single { it.name == "lead" }.ok)
    }

    @Test fun firstLeadCheckedWhenSecondSignalIsV1() {
        // Real records pair MLII on channel one with V5, V1 or V2; only channel
        // one is decoded, so a V1 second lead must still verify clean.
        val header = headerText(lead2 = "V1")
        val checks = MitBih.verify(spec(heaSha256 = MitBih.sha256Hex(header.toByteArray())),
            syntheticDat(), header.toByteArray(), MitBih.parseHeader(header))
        assertTrue(checks.toString(), checks.all { it.ok })
    }

    @Test fun wrongGainBaselineOrFormatIsRejected() {
        val tampered = headerText(gain = "150", adcZero = "8192")
        val failed = MitBih.verify(spec(heaSha256 = MitBih.sha256Hex(tampered.toByteArray())),
            syntheticDat(), tampered.toByteArray(), MitBih.parseHeader(tampered))
            .filter { !it.ok }.map { it.name }
        assertEquals(listOf("gain", "baseline"), failed)
        val wrongFormat = headerText(format = "213")
        assertFalse(MitBih.verify(spec(), syntheticDat(), wrongFormat.toByteArray(),
            MitBih.parseHeader(wrongFormat)).single { it.name == "format" }.ok)
    }

    @Test fun wrongInitialValueOrDataChecksumIsRejected() {
        val wrongInitial = headerText(first1 = "6")
        assertFalse(MitBih.verify(spec(), syntheticDat(), wrongInitial.toByteArray(),
            MitBih.parseHeader(wrongInitial)).single { it.name == "initial-value" }.ok)
        val tampered = syntheticDat()
        tampered[0] = (tampered[0] + 1).toByte()
        val checks = MitBih.verify(spec(), tampered, headerText().toByteArray(),
            MitBih.parseHeader(headerText()))
        assertFalse(checks.single { it.name == "initial-value" }.ok)
        assertFalse(checks.single { it.name == "checksum" }.ok)
    }

    @Test fun lengthMismatchStopsBeforePositionalChecks() {
        val truncated = syntheticDat().copyOf(12 * 3 - 3)
        val checks = MitBih.verify(spec(), truncated, headerText().toByteArray(),
            MitBih.parseHeader(headerText()))
        assertFalse(checks.single { it.name == "length" }.ok)
        assertTrue(checks.none { it.name in listOf("invalid-samples", "initial-value", "checksum") })
    }

    @Test fun millivoltConversionUsesRegisteredGainAndBaseline() {
        val mv = MitBih.toMillivolts(intArrayOf(1024, 1224, 824), spec())
        assertEquals(0.0, mv[0], 0.0)
        assertEquals(1.0, mv[1], 1e-12)
        assertEquals(-1.0, mv[2], 1e-12)
    }

    @Test fun catalogOnlyHoldsReviewedEntries() {
        assertEquals(setOf("100", "101", "103"), MitBih.CATALOG.keys)
        for (spec in MitBih.CATALOG.values) {
            assertEquals(650_000, spec.sampleCount)
            assertEquals(360, spec.sampleRateHz)
            assertEquals(212, spec.format)
            assertEquals("MLII", spec.lead)
            assertEquals(200, spec.gain)
            assertEquals(1024, spec.baseline)
            assertTrue(spec.datSha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(spec.heaSha256.matches(Regex("[0-9a-f]{64}")))
        }
        assertEquals(995, MitBih.CATALOG.getValue("100").firstAdc)
        assertEquals(-22131, MitBih.CATALOG.getValue("100").checksum)
        assertEquals("b2ea3c250e56e48f4b7b90697832b8ecd1afa1e0bb31f2dcfea4ed6e1075a639",
            MitBih.CATALOG.getValue("100").datSha256)
        assertEquals(955, MitBih.CATALOG.getValue("101").firstAdc)
        assertEquals(29832, MitBih.CATALOG.getValue("101").checksum)
        assertEquals(949, MitBih.CATALOG.getValue("103").firstAdc)
        assertEquals(11457, MitBih.CATALOG.getValue("103").checksum)
    }

    @Test fun specRejectsUnsupportedFormatsAndBadHashes() {
        try {
            MitBih.RecordSpec("999", "MLII", 12, 360, 16, 200, 1024, 0, 0,
                "0".repeat(64), "0".repeat(64))
            fail("expected failure")
        } catch (e: IllegalArgumentException) { /* format 16 unsupported */ }
        try {
            spec(datSha256 = "XYZ"); fail("expected failure")
        } catch (e: IllegalArgumentException) { /* malformed hash */ }
        try {
            spec(heaSha256 = "XYZ"); fail("expected failure")
        } catch (e: IllegalArgumentException) { /* malformed hash */ }
    }

    @Test fun parseRequestsAcceptsPairsAndRejectsDuplicateIds() {
        val requests = ReferenceBench.parseRequests(
            listOf("100=C:\\r\\100.dat", "101=C:\\r\\101.dat"))
        assertEquals(listOf("100" to "C:\\r\\100.dat", "101" to "C:\\r\\101.dat"), requests)
        try {
            ReferenceBench.parseRequests(listOf("100=a.dat", "100=b.dat")); fail("expected failure")
        } catch (e: IllegalArgumentException) { /* duplicate ids in one run */ }
        try {
            ReferenceBench.parseRequests(listOf("bad-request")); fail("expected failure")
        } catch (e: IllegalArgumentException) { /* missing = separator */ }
    }
}