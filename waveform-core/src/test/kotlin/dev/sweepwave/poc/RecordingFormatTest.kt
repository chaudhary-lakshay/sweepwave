package dev.sweepwave.poc

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.recording.Recording
import dev.sweepwave.poc.recording.RecordingBuilder
import dev.sweepwave.poc.recording.RecordingError
import dev.sweepwave.poc.recording.RecordingException
import dev.sweepwave.poc.recording.SlotCounts
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.CRC32

/**
 * T1, T5, T6, T7 of docs/recording.md against the frozen API; literals worked out by hand.
 * Times: 360 Hz from 0 -> 0, 2777777, 5555555; 125/2 Hz from 1000000 -> 1000000, 17000000, 33000000.
 */
class RecordingFormatTest {

    // The small file, every line except the crc line, by hand.
    private val smallLines = listOf(
        "# sweepwave-recording 1",
        "# note=",
        "# channel=0 id=ECG kind=ECG unit=mV rate=360/1 first_time_ns=0",
        "# channel=1 id=Pl+eth kind=PLETH rate=125/2 first_time_ns=1000000",
        "channel,sequence,time_ns,value,quality",
        "0,0,0,-0.0,VALID",
        "0,1,2777777,,MISSING",
        "0,2,5555555,2.0,SATURATED",
        "1,0,1000000,1.5,VALID",
        "1,1,17000000,0.1,VALID",
        "# end channel=0 slots=3 valid=1 invalid=1 saturated=1 warmup=0 missing=1",
        "# end channel=1 slots=2 valid=2 invalid=0 saturated=0 warmup=0 missing=0")

    private val smallChannels = listOf(
        RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(360), 0, 3)),
        RegularChannel("Pl eth", SignalKind.PLETH, null, RegularTimeline(SampleRate(125, 2), 1_000_000, 2)))

    private fun smallFile(): ByteArray {
        val b = RecordingBuilder(smallChannels)
        b.append("ECG", 0L, -0.0)
        // The slot at 2777777 is skipped; it becomes MISSING (I3).
        b.append("ECG", 5_555_555L, 2.0, SampleQuality.SATURATED)
        b.append("Pl eth", 1_000_000L, 1.5)
        b.append("Pl eth", 17_000_000L, 0.1)
        val out = ByteArrayOutputStream()
        b.build().writeTo(out)
        return out.toByteArray()
    }

    // A file built from mutated lines with a right CRC, so one reason is tested alone.
    private fun fileWith(change: (List<String>) -> List<String>): ByteArray {
        val lines = change(smallLines)
        val body = lines.joinToString("\n", postfix = "\n")
        val crc = CRC32()
        crc.update(body.toByteArray(Charsets.US_ASCII))
        return (body + "# crc32=" + String.format("%08x", crc.value) + "\n").toByteArray(Charsets.US_ASCII)
    }

    private fun expectRead(input: InputStream, reason: RecordingError) {
        try {
            Recording.read(input)
            fail("read returned a result")
        } catch (e: RecordingException) {
            assertEquals(reason, e.reason)
        }
    }

    private fun oneSample(value: Double, quality: SampleQuality = SampleQuality.VALID, note: String = ""): Recording {
        val b = RecordingBuilder(
            listOf(RegularChannel("a", SignalKind.ECG, null, RegularTimeline(SampleRate(1), 0, 1))), note)
        b.append("a", 0L, value, quality)
        return b.build()
    }

    // ---- exact file text of the small recording and its crc line ----
    @Test fun smallFileHasExactTextAndRightCrc() {
        val bytes = smallFile()
        val text = String(bytes, Charsets.US_ASCII)
        val lines = text.split("\n").dropLast(1)
        // Compare without the crc line, then the crc line alone.
        assertEquals(smallLines, lines.dropLast(1))
        // The CRC covers every byte before its own line; computed here over the literal text.
        val crc = CRC32()
        crc.update(smallLines.joinToString("\n", postfix = "\n").toByteArray(Charsets.US_ASCII))
        assertEquals("# crc32=" + String.format("%08x", crc.value), lines.last())
        // And the hand-worked file reads back with the hand-worked counts.
        val back = Recording.read(ByteArrayInputStream(bytes))
        assertEquals("", back.note)
        assertEquals(SlotCounts(3, 1, 1, 1, 0, 1), back.counts("ECG"))
        assertEquals(SlotCounts(2, 2, 0, 0, 0, 0), back.counts("Pl eth"))
    }

    // ---- T1: round trip of the special values, bit for bit ----
    @Test fun t1RoundTripKeepsBitsQualitySequenceAndTime() {
        val given = listOf(
            0.0 to SampleQuality.VALID,
            -0.0 to SampleQuality.VALID,
            Double.MIN_VALUE to SampleQuality.VALID,
            -Double.MIN_VALUE to SampleQuality.VALID,
            java.lang.Double.MIN_NORMAL to SampleQuality.VALID,
            1e12 to SampleQuality.VALID,
            -1e12 to SampleQuality.VALID,
            1.0 / 3 to SampleQuality.VALID,
            0.5 to SampleQuality.VALID,
            0.5 to SampleQuality.VALID,
            0.5 to SampleQuality.VALID,
            0.5 to SampleQuality.VALID,
            0.5 to SampleQuality.VALID,
            Double.NaN to SampleQuality.VALID,
            Double.POSITIVE_INFINITY to SampleQuality.VALID,
            Double.NEGATIVE_INFINITY to SampleQuality.VALID,
            Double.NaN to SampleQuality.INVALID,
            Double.NaN to SampleQuality.SATURATED,
            Double.NaN to SampleQuality.WARMUP,
            Double.POSITIVE_INFINITY to SampleQuality.SATURATED,
            Double.NEGATIVE_INFINITY to SampleQuality.WARMUP,
            1.1e12 to SampleQuality.VALID,
            2.5 to SampleQuality.SATURATED,
            3.5 to SampleQuality.WARMUP)
        // Rate 100 Hz from 0; slot i has time i * 10000000 ns.
        val ch = RegularChannel("a", SignalKind.ECG, "mV", RegularTimeline(SampleRate(100), 0, 24))
        val b = RecordingBuilder(listOf(ch))
        given.forEachIndexed { i, e -> b.append("a", i * 10_000_000L, e.first, e.second) }
        val rec = b.build()
        val out = ByteArrayOutputStream()
        rec.writeTo(out)
        val back = Recording.read(ByteArrayInputStream(out.toByteArray()))
        assertTrue(rec.sameAs(back))
        for (i in given.indices) {
            val s = back.sample(back.channels[0], i.toLong())
            assertEquals(i.toLong(), s.sequence)
            assertEquals(i * 10_000_000L, s.timeNs)
            // I5: not finite or over 1e12 becomes INVALID whatever was given; the value stays.
            val q = when (i) {
                in 0 until 13 -> SampleQuality.VALID
                in 13 until 22 -> SampleQuality.INVALID
                22 -> SampleQuality.SATURATED
                else -> SampleQuality.WARMUP
            }
            assertEquals(q, s.quality)
            val x = s.value
            if (x.isNaN()) {
                assertTrue("Slot $i lost the NaN", given[i].first.isNaN())
                // The payload bits of a NaN are not kept (F1); NaN-ness is what must stay.
            } else {
                assertEquals(given[i].first.toRawBits(), x.toRawBits())
            }
        }
        val c = back.counts("a")
        assertEquals(24L, c.slots)
        assertEquals(13L, c.valid)
        // invalid counts the INVALID, the SATURATED and the WARMUP together (F2).
        assertEquals(11L, c.invalid)
        assertEquals(1L, c.saturated)
        assertEquals(1L, c.warmup)
        assertEquals(0L, c.missing)
    }

    @Test fun sameAsSeparatesSignedZeroNoteAndQuality() {
        assertFalse(oneSample(0.0).sameAs(oneSample(-0.0)))
        assertFalse(oneSample(1.5).sameAs(oneSample(1.5, note = "other")))
        assertFalse(oneSample(0.5, SampleQuality.VALID).sameAs(oneSample(0.5, SampleQuality.SATURATED)))
        assertTrue(oneSample(-0.0).sameAs(oneSample(-0.0)))
    }

    // ---- longest allowed texts round trip; a lone surrogate is refused ----
    @Test fun longestTextsRoundTripAndLoneSurrogateIsRefused() {
        val ka = 0x0915.toChar()
        val id = ka.toString().repeat(64)
        val unit = ka.toString().repeat(32)
        val note = ka.toString().repeat(200)
        val ch = RegularChannel(id, SignalKind.ECG, unit, RegularTimeline(SampleRate(1000), 0, 1))
        val b = RecordingBuilder(listOf(ch), note)
        b.append(id, 0L, 1.5)
        val rec = b.build()
        val out = ByteArrayOutputStream()
        rec.writeTo(out)
        val back = Recording.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals(id, back.channels[0].id)
        assertEquals(unit, back.channels[0].unit)
        assertEquals(note, back.note)
        assertTrue(rec.sameAs(back))
        // A lone surrogate has no UTF-8 form and must be refused somewhere in the path.
        val bad = 0xD800.toChar().toString()
        try {
            val bb = RecordingBuilder(
                listOf(RegularChannel("x" + bad, SignalKind.ECG, null, RegularTimeline(SampleRate(1), 0, 1))), "n" + bad)
            bb.append("x" + bad, 0L, 1.0)
            val bo = ByteArrayOutputStream()
            bb.build().writeTo(bo)
            fail("A lone surrogate was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ---- rate 1 Hz with a first time 86000 s after the epoch ----
    @Test fun lateFirstTimeAllowsUpToTheDayAndRefusesOneSecondMore() {
        val first = 86_000_000_000_000L
        val b = RecordingBuilder(
            listOf(RegularChannel("a", SignalKind.ECG, null, RegularTimeline(SampleRate(1), first, 2))))
        b.append("a", first, 0.5)
        // first + 400 s is exactly MAX_EPOCH_NS (86400 s) and is allowed.
        b.append("a", first + 400_000_000_000L, 0.6)
        // The 399 slots in between are MISSING (I3).
        assertEquals(401, b.slots)
        // One second more is over the limit and refused; nothing changes (I4).
        try {
            b.append("a", first + 401_000_000_000L, 0.7)
            fail("A time over MAX_EPOCH_NS was accepted")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(401, b.slots)
        val rec = b.build()
        val c = rec.counts("a")
        assertEquals(401L, c.slots)
        assertEquals(2L, c.valid)
        assertEquals(399L, c.missing)
    }

    // ---- T5: ingestion rules I1 to I6; every refusal changes nothing ----
    @Test fun t5UnknownIdIsRefusedAndChangesNothing() {
        val b = RecordingBuilder(smallChannels)
        b.append("ECG", 0L, 1.0)
        try {
            b.append("zz", 0L, 1.0)
            fail("Unknown channel accepted")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(1, b.slots)
        // The builder stays usable after the refusal (I4).
        b.append("ECG", 2_777_777L, 2.0)
        b.append("Pl eth", 1_000_000L, 3.0)
        assertEquals(3, b.slots)
        assertEquals(SlotCounts(2, 2, 0, 0, 0, 0), b.build().counts("ECG"))
    }

    @Test fun t5GridAndOrderRules() {
        val b = RecordingBuilder(smallChannels)
        // Off the grid by 1 ns.
        try {
            b.append("ECG", 1L, 1.0)
            fail("Off-grid time accepted")
        } catch (_: IllegalArgumentException) {
        }
        b.append("ECG", 0L, 1.0)
        // Repeated time.
        try {
            b.append("ECG", 0L, 1.0)
            fail("Repeated time accepted")
        } catch (_: IllegalArgumentException) {
        }
        b.append("ECG", 2_777_777L, 2.0)
        // Older time.
        try {
            b.append("ECG", 0L, 3.0)
            fail("Older time accepted")
        } catch (_: IllegalArgumentException) {
        }
        // Before the first time of channel "Pl eth".
        try {
            b.append("Pl eth", 999_999L, 1.0)
            fail("Time before the first time accepted")
        } catch (_: IllegalArgumentException) {
        }
        // Channels may mix in any order; a real gap: ECG next at 8333333, slot 2 is skipped.
        b.append("Pl eth", 1_000_000L, 1.0)
        b.append("ECG", 8_333_333L, 3.0)
        assertEquals(5, b.slots)
        val rec = b.build()
        // Skipped slots are MISSING with NaN and counted (I3).
        val c = rec.counts("ECG")
        assertEquals(4L, c.slots)
        assertEquals(1L, c.missing)
        assertEquals(3L, c.valid)
        val gap = rec.sample(rec.channels[0], 2)
        assertEquals(SampleQuality.MISSING, gap.quality)
        assertTrue(gap.value.isNaN())
        // Channels mixed in any order.
        val m = RecordingBuilder(smallChannels)
        m.append("Pl eth", 1_000_000L, 1.0)
        m.append("ECG", 0L, 2.0)
        m.append("Pl eth", 17_000_000L, 3.0)
        m.append("ECG", 2_777_777L, 4.0)
        assertEquals(4, m.slots)
        assertEquals(4L, m.build().counts("ECG").slots + m.build().counts("Pl eth").slots)
    }

    @Test fun t5SlotLimitAndEmptyChannelAndImmutableCopy() {
        // The slot limit: 1000 Hz, a time needing more than 1000000 slots.
        val big = RecordingBuilder(
            listOf(RegularChannel("c", SignalKind.ECG, null, RegularTimeline(SampleRate(1000), 0, 2))))
        big.append("c", 0L, 1.0)
        try {
            big.append("c", 1_000_000_000_000L, 1.0)
            fail("Slot limit not enforced")
        } catch (_: IllegalStateException) {
        }
        assertEquals(1, big.slots)
        assertEquals(1L, big.build().counts("c").slots)
        // A channel without a slot makes build() fail.
        val half = RecordingBuilder(smallChannels)
        half.append("ECG", 0L, 1.0)
        try {
            half.build()
            fail("build with an empty channel accepted")
        } catch (_: IllegalStateException) {
        }
        // Later appends do not change a built recording.
        val s = RecordingBuilder(smallChannels)
        s.append("ECG", 0L, 1.0)
        s.append("Pl eth", 1_000_000L, 2.0)
        val snap = s.build()
        s.append("ECG", 2_777_777L, 9.0)
        assertEquals(3, s.slots)
        assertEquals(1L, snap.counts("ECG").slots)
        assertEquals(1.0, snap.sample(snap.channels[0], 0).value, 0.0)
    }

    // ---- T6: every prefix and every single changed byte throws RecordingException ----
    @Test fun t6EveryTruncationThrows() {
        val bytes = smallFile()
        for (n in 0 until bytes.size) {
            try {
                Recording.read(ByteArrayInputStream(bytes.copyOf(n)))
                fail("A $n-byte prefix was accepted")
            } catch (_: RecordingException) {
            }
        }
    }

    @Test fun t6EveryChangedByteThrows() {
        val bytes = smallFile()
        for (i in bytes.indices) {
            val orig = bytes[i].toInt()
            // xor 1, space, '0', '9' and a line feed, when different from the original byte.
            for (rep in intArrayOf(orig xor 1, 0x20, '0'.code, '9'.code, 0x0a)) {
                if (rep == orig) continue
                val copy = bytes.copyOf()
                copy[i] = rep.toByte()
                try {
                    Recording.read(ByteArrayInputStream(copy))
                    fail("Byte $i replaced by $rep was accepted")
                } catch (_: RecordingException) {
                    // The reason may vary; only the exception type is fixed. Never another exception.
                }
            }
        }
    }

    // ---- T7: each reason of the table, tested alone ----
    @Test fun notARecording() {
        expectRead(ByteArrayInputStream(ByteArray(0)), RecordingError.NOT_A_RECORDING)
        // A PNG header, as raw bytes.
        expectRead(ByteArrayInputStream("\u0089PNG\r\n\u001a\nmore\n".toByteArray(Charsets.ISO_8859_1)),
            RecordingError.NOT_A_RECORDING)
        expectRead(ByteArrayInputStream("just text\n".toByteArray(Charsets.US_ASCII)),
            RecordingError.NOT_A_RECORDING)
    }

    @Test fun unsupportedVersion() {
        expectRead(ByteArrayInputStream(fileWith { listOf("# sweepwave-recording 2") + it.drop(1) }),
            RecordingError.UNSUPPORTED_VERSION)
    }

    @Test fun truncated() {
        // The end lines are missing.
        expectRead(ByteArrayInputStream(fileWith { it.subList(0, 10) }), RecordingError.TRUNCATED)
        expectRead(ByteArrayInputStream(fileWith { it.subList(0, 11) }), RecordingError.TRUNCATED)
        // The last line is cut.
        val bytes = smallFile()
        expectRead(ByteArrayInputStream(bytes.copyOf(bytes.size - 5)), RecordingError.TRUNCATED)
        // The file is cut in the middle of a row.
        expectRead(ByteArrayInputStream(bytes.copyOf(bytes.size / 2)), RecordingError.TRUNCATED)
    }

    @Test fun corrupt() {
        // A wrong count with a right CRC.
        expectRead(ByteArrayInputStream(fileWith { lines ->
            lines.mapIndexed { i, l -> if (i == 10) l.replace("slots=3", "slots=4") else l }
        }), RecordingError.CORRUPT)
        // A wrong CRC: the last hex digit of the crc line replaced.
        val bytes = smallFile()
        val bad = bytes.copyOf()
        bad[bad.size - 2] = if (bad[bad.size - 2] == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte()
        expectRead(ByteArrayInputStream(bad), RecordingError.CORRUPT)
    }

    @Test fun malformedManifest() {
        // Unknown key on a channel line.
        expectRead(ByteArrayInputStream(fileWith { listOf(it[0], it[1], it[2] + " colour=red") + it.drop(3) }),
            RecordingError.MALFORMED)
        // Channel lines swapped.
        expectRead(ByteArrayInputStream(fileWith { listOf(it[0], it[1], it[3], it[2]) + it.drop(4) }),
            RecordingError.MALFORMED)
        // Duplicate id.
        expectRead(ByteArrayInputStream(fileWith {
            listOf(it[0], it[1], it[2], "# channel=1 id=ECG kind=PLETH rate=125/2 first_time_ns=1000000") + it.drop(4)
        }), RecordingError.MALFORMED)
        // Rate 720/2 is not reduced; rate 0/1 is not positive.
        expectRead(ByteArrayInputStream(fileWith {
            listOf(it[0], it[1], it[2].replace("rate=360/1", "rate=720/2")) + it.drop(3)
        }), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(fileWith {
            listOf(it[0], it[1], it[2].replace("rate=360/1", "rate=0/1")) + it.drop(3)
        }), RecordingError.MALFORMED)
        // Leading zero.
        expectRead(ByteArrayInputStream(fileWith {
            listOf(it[0], it[1], it[2].replace("first_time_ns=0", "first_time_ns=00")) + it.drop(3)
        }), RecordingError.MALFORMED)
        // A carriage return in the first line: the first line is not this format.
        expectRead(ByteArrayInputStream(fileWith { listOf(it[0] + "\r") + it.drop(1) }),
            RecordingError.NOT_A_RECORDING)
        // A carriage return at the end of a row is a bad byte.
        expectRead(ByteArrayInputStream(fileWith {
            listOf(it[0], it[1], it[2], it[3], it[4], it[5] + "\r") + it.drop(6)
        }), RecordingError.MALFORMED)
    }

    @Test fun malformedRows() {
        // '+1' as a time.
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 5) "0,0,+0,-0.0,VALID" else l }
        }), RecordingError.MALFORMED)
        // A sequence hole: the row of sequence 1 is gone.
        expectRead(ByteArrayInputStream(fileWith { it.subList(0, 6) + it.subList(7, 12) }),
            RecordingError.MALFORMED)
        // Time off by one ns.
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 6) "0,1,2777778,,MISSING" else l }
        }), RecordingError.MALFORMED)
        // Rows of channel 1 before the rows of channel 0.
        expectRead(ByteArrayInputStream(fileWith {
            it.subList(0, 5) + listOf(it[8], it[9]) + listOf(it[5], it[6], it[7]) + it.subList(10, 12)
        }), RecordingError.MALFORMED)
        // Unknown quality.
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 5) "0,0,0,-0.0,GOOD" else l }
        }), RecordingError.MALFORMED)
        // A value with MISSING and no value without it.
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 6) "0,1,2777777,1.0,MISSING" else l }
        }), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 5) "0,0,0,,VALID" else l }
        }), RecordingError.MALFORMED)
    }

    @Test fun malformedValueText() {
        fun rowWith(value: String) = fileWith {
            it.mapIndexed { i, l -> if (i == 5) "0,0,0,$value,VALID" else l }
        }
        // NaN and a too large value are only allowed with INVALID.
        expectRead(ByteArrayInputStream(rowWith("NaN")), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 7) "0,2,5555555,NaN,SATURATED" else l }
        }), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(fileWith {
            it.mapIndexed { i, l -> if (i == 7) "0,2,5555555,1.1E12,VALID" else l }
        }), RecordingError.MALFORMED)
        // Numbers outside the hand-written decimal grammar.
        expectRead(ByteArrayInputStream(rowWith("0x1.0p3")), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(rowWith("1.0d")), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(rowWith("1e3")), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(rowWith(" 1.0")), RecordingError.MALFORMED)
        expectRead(ByteArrayInputStream(rowWith("1.0E999")), RecordingError.MALFORMED)
        // Data after the end.
        expectRead(ByteArrayInputStream(smallFile() + "junk\n".toByteArray(Charsets.US_ASCII)),
            RecordingError.MALFORMED)
    }

    @Test fun tooLargeLimits() {
        // 13 channels.
        val hdr = "# sweepwave-recording 1\n# note=\n" +
            (0 until 13).joinToString("") { "# channel=$it id=c$it kind=ECG rate=1/1 first_time_ns=0\n" }
        expectRead(ByteArrayInputStream(hdr.toByteArray(Charsets.US_ASCII)), RecordingError.TOO_LARGE)
        // A line of 3000 characters.
        val long = "# sweepwave-recording 1\n# note=" + "x".repeat(3000) + "\n"
        expectRead(ByteArrayInputStream(long.toByteArray(Charsets.US_ASCII)), RecordingError.TOO_LARGE)
    }

    @Test fun tooLargeEndlessRows() {
        // One channel at 1000 Hz, valid-looking rows for ever; reading must stop
        // after at most 1000001 rows. Hand count: 135 header bytes plus rows of
        // 16 to 32 bytes summing to 31777774, plus one 64 KiB read buffer.
        val s = EndlessRows()
        expectRead(s, RecordingError.TOO_LARGE)
        assertTrue("Stream gave ${s.bytes} bytes, the limit is near 31.9 MB", s.bytes <= 31_843_500L)
    }

    @Test fun tooLargeBytesStopBeforeTheSlotLimit() {
        // About 1,930 bytes a row: 64 MiB are full after some 35,000 rows.
        val s = EndlessRows("0." + "0".repeat(1_900) + "1")
        expectRead(s, RecordingError.TOO_LARGE)
        assertTrue("Stream gave ${s.bytes} bytes", s.bytes <= 64L * 1024 * 1024 + 64 * 1024)
    }

    @Test fun theLargestRecordingCanBeWrittenAndReadBack() {
        for (channels in listOf(1, 3, 12)) {
            val each = RecordingBuilder.MAX_SLOTS / channels
            val b = RecordingBuilder((0 until channels).map {
                RegularChannel("c$it", SignalKind.ECG, "mV", RegularTimeline(SampleRate(1000), 0, 1)) })
            // The longest decimal text and the longest quality name.
            for (c in 0 until channels) for (i in 0 until each)
                b.append("c$c", i * 1_000_000L, -1.2345678901234567E-300, SampleQuality.SATURATED)
            val rec = b.build()
            val f = java.io.File.createTempFile("largest", ".csv")
            try {
                f.outputStream().buffered().use { rec.writeTo(it) }
                assertTrue("File has ${f.length()} bytes", f.length() <= Recording.MAX_BYTES)
                val back = f.inputStream().use { Recording.read(it) }
                assertTrue(back.sameAs(rec))
                assertEquals(channels, back.plan().channels.size)
            } finally { f.delete() }
        }
    }

    @Test fun tooLargeEndlessGarbage() {
        // The header line and a line feed first, then 'x' without end.
        val header = "# sweepwave-recording 1\n".toByteArray(Charsets.US_ASCII)
        val s = object : InputStream() {
            var n = 0L
            var pos = 0
            override fun read(): Int {
                n++
                return if (pos < header.size) header[pos++].toInt() else 0x78
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                var k = 0
                while (k < len) { b[off + k] = read().toByte(); k++ }
                return len
            }
        }
        // 'x' where the note line must be must stop within less than 70000 bytes given.
        expectRead(s, RecordingError.TOO_LARGE)
        assertTrue("Stream gave ${s.n} bytes", s.n < 70_000L)
    }

    // ---- an IOException of the stream comes through as it is ----
    @Test fun streamIOExceptionComesThrough() {
        val marker = java.io.IOException("disk gone")
        val s = object : InputStream() {
            override fun read(): Int = throw marker
        }
        try {
            Recording.read(s)
            fail("Expected the stream error")
        } catch (e: java.io.IOException) {
            assertSame(marker, e)
        }
    }

    /** A never-ending stream of valid rows for one channel at 1000 Hz from 0, counting bytes given. */
    private class EndlessRows(private val value: String = "1.0") : InputStream() {
        var bytes = 0L
            private set
        private var lineNo = 0L
        private var line = "# sweepwave-recording 1\n".toByteArray()
        private var at = 0
        private fun advance() {
            at = 0
            lineNo++
            line = when (lineNo) {
                1L -> "# note=\n".toByteArray()
                2L -> "# channel=0 id=ECG kind=ECG unit=mV rate=1000/1 first_time_ns=0\n".toByteArray()
                3L -> "channel,sequence,time_ns,value,quality\n".toByteArray()
                // Channel 0 for every row, the sequence counting from 0.
                else -> { val n = lineNo - 4; "0,$n,${n * 1_000_000L},$value,VALID\n".toByteArray() }
            }
        }
        override fun read(): Int {
            if (at >= line.size) advance()
            val b = line[at++].toInt() and 0xff
            bytes++
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            var n = 0
            while (n < len) {
                val v = read()
                if (v < 0) return n
                b[off + n] = v.toByte()
                n++
            }
            return len
        }
    }
}