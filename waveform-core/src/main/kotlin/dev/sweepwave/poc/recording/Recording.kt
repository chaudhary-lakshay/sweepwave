package dev.sweepwave.poc.recording

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.SampleSource
import dev.sweepwave.poc.time.MAX_EPOCH_NS
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.zip.CRC32

private const val HEADER_LINE = "# sweepwave-recording 1"
private const val COLUMNS_LINE = "channel,sequence,time_ns,value,quality"

enum class RecordingError { NOT_A_RECORDING, UNSUPPORTED_VERSION, TRUNCATED, CORRUPT, MALFORMED, TOO_LARGE }

class RecordingException(val reason: RecordingError, message: String) : java.io.IOException(message)

/** `invalid` includes `saturated` and `warmup`, as in ChannelCounts. */
data class SlotCounts(val slots: Long, val valid: Long, val invalid: Long, val saturated: Long, val warmup: Long, val missing: Long)

/** Collects timestamped samples onto per-channel grids; a refused call changes nothing. */
class RecordingBuilder(channels: List<RegularChannel>, val note: String = "") {
    companion object {
        const val MAX_SLOTS = 1_000_000
        const val MAX_CHANNELS = 12
        const val MAX_NOTE = 200
    }

    val channels: List<RegularChannel> = java.util.Collections.unmodifiableList(ArrayList(channels))
    private val seq = LongArray(this.channels.size)
    private val values = Array(this.channels.size) { DoubleArray(0) }
    private val qualities = Array(this.channels.size) { ByteArray(0) }
    private var total = 0

    init {
        require(this.channels.size in 1..MAX_CHANNELS) { "Need 1..$MAX_CHANNELS channels" }
        require(this.channels.map { it.id }.distinct().size == this.channels.size) { "Channel ids must be distinct" }
        require(note.length <= MAX_NOTE) { "Note is longer than $MAX_NOTE" }
        require(this.channels.all { urlSafe(it.id) && (it.unit == null || urlSafe(it.unit)) }) { "Ids and units must survive URL encoding" }
        require(urlSafe(note)) { "Note must survive URL encoding" }
    }

    /** Slots so far, all channels, gaps included. */
    val slots: Int get() = total

    fun append(channelId: String, timeNs: Long, value: Double, quality: SampleQuality = SampleQuality.VALID) {
        val c = this.channels.indexOfFirst { it.id == channelId }
        if (c < 0) throw IllegalArgumentException("Unknown channel: $channelId")
        val tl = this.channels[c].timeline
        if (timeNs < tl.firstOffsetNs)
            throw IllegalArgumentException("Time $timeNs is before the first time of channel $channelId")
        if (timeNs > MAX_EPOCH_NS)
            throw IllegalArgumentException("Time $timeNs is over MAX_EPOCH_NS")
        // Fast path: the next slot of this channel.
        var k = seq[c]
        if (timeNs != Math.addExact(tl.firstOffsetNs, tl.rate.offsetAt(k))) {
            // Otherwise find the exact grid slot by binary search.
            val target = Math.subtractExact(timeNs, tl.firstOffsetNs)
            var lo = 0L
            var hi = MAX_SLOTS.toLong()
            var found = -1L
            while (lo <= hi) {
                val mid = lo + (hi - lo) / 2
                val off = tl.rate.offsetAt(mid)
                if (off == target) {
                    found = mid
                    break
                } else if (off < target) lo = mid + 1 else hi = mid - 1
            }
            if (found < 0)
                throw IllegalArgumentException("Time $timeNs is not on the grid of channel $channelId")
            k = found
        }
        if (k < seq[c])
            throw IllegalArgumentException("Time $timeNs of channel $channelId repeats or is older than the last slot")
        // The limit is checked before anything is filled; skipped slots become gaps.
        if (total + (k - seq[c]) + 1 > MAX_SLOTS)
            throw IllegalStateException("More than $MAX_SLOTS slots in all")
        for (i in seq[c] until k) put(c, Double.NaN, SampleQuality.MISSING)
        put(c, value, quality)
    }

    /** Rule I5 and the slot and time limits; fills the next slot of the channel. */
    internal fun put(channel: Int, value: Double, quality: SampleQuality) {
        if (total >= MAX_SLOTS) throw IllegalStateException("More than $MAX_SLOTS slots in all")
        val tl = this.channels[channel].timeline
        val k = seq[channel]
        if (Math.addExact(tl.firstOffsetNs, tl.rate.offsetAt(k)) > MAX_EPOCH_NS)
            throw IllegalStateException("Time of the next slot of ${this.channels[channel].id} is over MAX_EPOCH_NS")
        var v = value
        var q = quality
        if (q == SampleQuality.MISSING) v = Double.NaN else if (!v.isFinite() || Math.abs(v) > 1e12) q = SampleQuality.INVALID
        if (k.toInt() == values[channel].size) {
            val grow = if (values[channel].isEmpty()) 16 else values[channel].size * 2
            val nv = DoubleArray(grow)
            System.arraycopy(values[channel], 0, nv, 0, k.toInt())
            values[channel] = nv
            val nq = ByteArray(grow)
            System.arraycopy(qualities[channel], 0, nq, 0, k.toInt())
            qualities[channel] = nq
        }
        values[channel][k.toInt()] = v
        qualities[channel][k.toInt()] = q.ordinal.toByte()
        seq[channel] = k + 1
        total++
    }

    internal fun nextSequence(channel: Int): Long = seq[channel]

    /** A copy; the builder stays usable. */
    fun build(): Recording {
        for (i in this.channels.indices)
            if (seq[i] == 0L) throw IllegalStateException("Channel ${this.channels[i].id} has no slot")
        val outChannels = this.channels.mapIndexed { i, c ->
            RegularChannel(c.id, c.kind, c.unit, RegularTimeline(c.timeline.rate, c.timeline.firstOffsetNs, seq[i]))
        }
        val outValues = Array(this.channels.size) { i -> values[i].copyOf(seq[i].toInt()) }
        val outQualities = Array(this.channels.size) { i -> qualities[i].copyOf(seq[i].toInt()) }
        return Recording(java.util.Collections.unmodifiableList(outChannels), note, outValues, outQualities)
    }
}

/** An immutable, complete set of recorded slots; a plain [SampleSource]. */
class Recording internal constructor(
    val channels: List<RegularChannel>,
    val note: String,
    private val values: Array<DoubleArray>,
    private val qualities: Array<ByteArray>
) : SampleSource {
    companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
        const val MAX_LINE = 2048

        fun read(input: InputStream): Recording = RecordingReader(ByteLineReader(input)).read()
    }

    fun counts(channelId: String): SlotCounts {
        val i = this.channels.indexOfFirst { it.id == channelId }
        if (i < 0) throw IllegalArgumentException("Unknown channel: $channelId")
        return countOf(i)
    }

    private fun countOf(i: Int): SlotCounts {
        var valid = 0L
        var saturated = 0L
        var warmup = 0L
        var missing = 0L
        for (q in qualities[i]) {
            when (q.toInt()) {
                SampleQuality.VALID.ordinal -> valid++
                SampleQuality.INVALID.ordinal -> {}
                SampleQuality.SATURATED.ordinal -> saturated++
                SampleQuality.WARMUP.ordinal -> warmup++
                SampleQuality.MISSING.ordinal -> missing++
            }
        }
        val invalid = qualities[i].size - valid - missing
        return SlotCounts(qualities[i].size.toLong(), valid, invalid, saturated, warmup, missing)
    }

    fun plan(): ReplayPlan = ReplayPlan(this.channels, this.channels.size > 3)

    override fun sample(channel: RegularChannel, sequence: Long): GeneratedSample {
        val i = this.channels.indexOfFirst { it.id == channel.id }
        if (i < 0) throw IllegalArgumentException("Unknown channel: ${channel.id}")
        require(sequence >= 0 && sequence < values[i].size) { "Sequence $sequence is out of range" }
        val s = sequence.toInt()
        return GeneratedSample(sequence, channel.timeline.timeAt(sequence), values[i][s], SampleQuality.entries[qualities[i][s].toInt()])
    }

    /** Note, ids, kinds, units, rates, first times, counts, qualities and value bits; NaN equals NaN. */
    fun sameAs(other: Recording): Boolean {
        if (note != other.note) return false
        if (channels.size != other.channels.size) return false
        for (i in channels.indices) {
            val a = channels[i]
            val b = other.channels[i]
            if (a.id != b.id || a.kind != b.kind || a.unit != b.unit) return false
            if (a.timeline.rate.numerator != b.timeline.rate.numerator) return false
            if (a.timeline.rate.denominator != b.timeline.rate.denominator) return false
            if (a.timeline.firstOffsetNs != b.timeline.firstOffsetNs) return false
            if (a.timeline.sampleCount != b.timeline.sampleCount) return false
            if (countOf(i) != other.countOf(i)) return false
            val va = values[i]
            val vb = other.values[i]
            val qa = qualities[i]
            val qb = other.qualities[i]
            for (s in va.indices) {
                if (qa[s] != qb[s]) return false
                val x = va[s]
                val y = vb[s]
                if (x.toRawBits() != y.toRawBits() && !(x.isNaN() && y.isNaN())) return false
            }
        }
        return true
    }

    /** ASCII, one line per row, '\n' endings, CRC over every byte before the crc line; never closes `out`. */
    fun writeTo(out: OutputStream) {
        val crc = CRC32()
        var written = 0L
        val buf = ByteArray(64 * 1024)
        var len = 0
        fun emit(line: String) {
            val bytes = line.toByteArray(Charsets.US_ASCII)
            if (written + bytes.size + 1 > MAX_BYTES)
                throw RecordingException(RecordingError.TOO_LARGE, "Recording is larger than $MAX_BYTES bytes")
            if (len + bytes.size + 1 > buf.size) {
                out.write(buf, 0, len)
                len = 0
            }
            for (b in bytes) {
                buf[len] = b
                len++
                crc.update(b.toInt())
            }
            buf[len] = 0x0a.toByte()
            len++
            crc.update(0x0a)
            written += bytes.size + 1
        }
        emit(HEADER_LINE)
        emit("# note=" + URLEncoder.encode(note, "UTF-8"))
        for ((i, c) in channels.withIndex()) {
            val t = c.timeline
            val unit = if (c.unit == null) "" else " unit=" + URLEncoder.encode(c.unit, "UTF-8")
            emit("# channel=$i id=" + URLEncoder.encode(c.id, "UTF-8") + " kind=" + c.kind + unit +
                " rate=${t.rate.numerator}/${t.rate.denominator} first_time_ns=" + t.firstOffsetNs)
        }
        emit(COLUMNS_LINE)
        // F0: all rows channel by channel, then one end line per channel, then the CRC.
        for ((i, c) in channels.withIndex()) {
            val tl = c.timeline
            for (s in values[i].indices) {
                val q = SampleQuality.entries[qualities[i][s].toInt()]
                val text = if (q == SampleQuality.MISSING) "" else values[i][s].toString()
                emit("$i,$s,${tl.timeAt(s.toLong())},$text,$q")
            }
        }
        for (i in channels.indices) emit(endLine(i, countOf(i)))
        emit(crcText(crc.value))
        if (len > 0) out.write(buf, 0, len)
        out.flush()
    }
}

// ---------------------------------------------------------------- reading

private fun malformed(text: String): Nothing = throw RecordingException(RecordingError.MALFORMED, text)

/** The exact text of the end line of channel `i`; used by the writer and by the reader. */
private fun endLine(i: Int, c: SlotCounts) =
    "# end channel=$i slots=${c.slots} valid=${c.valid} invalid=${c.invalid} saturated=${c.saturated} warmup=${c.warmup} missing=${c.missing}"

private fun crcText(v: Long) = "# crc32=" + v.toString(16).padStart(8, '0')

/** Strict integer: the text must equal the canonical form of its value. */
private fun strictLong(text: String, what: String): Long {
    val v = try {
        text.toLong()
    } catch (e: NumberFormatException) {
        malformed("$what is not an integer: $text")
    }
    if (v.toString() != text) malformed("$what is not canonical: $text")
    return v
}

/** URL-decodes; re-encoding the decoded text must give the same text. */
private fun decodeText(text: String, what: String): String {
    val d = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (e: IllegalArgumentException) {
        malformed("$what is not valid encoding: $text")
    }
    if (URLEncoder.encode(d, "UTF-8") != text) malformed("$what is not canonical encoding: $text")
    return d
}

/** Hand-written decimal grammar [-]digits.digits[E[-]digits], or exactly NaN, Infinity, -Infinity; no Regex. */
private fun parseValueText(text: String): Double {
    // The three special words are the only texts allowed to read as not finite.
    if (text == "NaN") return Double.NaN
    if (text == "Infinity") return Double.POSITIVE_INFINITY
    if (text == "-Infinity") return Double.NEGATIVE_INFINITY
    var i = 0
    if (text.isNotEmpty() && text[0] == '-') i++
    var digits = 0
    while (i < text.length && text[i] in '0'..'9') { i++; digits++ }
    if (digits == 0) malformed("value has no integer part: $text")
    if (i >= text.length || text[i] != '.') malformed("value has no decimal point: $text")
    i++
    digits = 0
    while (i < text.length && text[i] in '0'..'9') { i++; digits++ }
    if (digits == 0) malformed("value has no fraction: $text")
    if (i < text.length) {
        if (text[i] != 'E') malformed("value has a bad exponent mark: $text")
        i++
        if (i < text.length && text[i] == '-') i++
        digits = 0
        while (i < text.length && text[i] in '0'..'9') { i++; digits++ }
        if (digits == 0) malformed("value has no exponent digits: $text")
    }
    if (i != text.length) malformed("value has trailing text: $text")
    val v = try {
        java.lang.Double.valueOf(text)
    } catch (e: NumberFormatException) {
        malformed("value is not a number: $text")
    }
    if (v.isInfinite()) malformed("value text reads as infinite: $text")
    return v
}

/** True when URL encoding and decoding gives the same text back. */
private fun urlSafe(x: String): Boolean =
    URLDecoder.decode(URLEncoder.encode(x, "UTF-8"), "UTF-8") == x

private fun qualityText(text: String): SampleQuality =
    try {
        SampleQuality.valueOf(text)
    } catch (e: IllegalArgumentException) {
        malformed("unknown quality: $text")
    }

/** Own line reader: 64 KiB buffer, counts every byte, CRC over all bytes read; never closes the stream. */
private class ByteLineReader(private val input: InputStream) {
    private val buf = ByteArray(64 * 1024)
    private var pos = 0
    private var len = 0
    private var eof = false
    private var bytes = 0L
    private val crc = CRC32()

    fun crcValue(): Long = crc.value

    private fun fill(): Boolean {
        if (pos < len) return true
        if (eof) return false
        len = input.read(buf)
        pos = 0
        if (len <= 0) {
            eof = true
            return false
        }
        return true
    }

    private fun byte(): Int {
        if (!fill()) return -1
        if (bytes >= Recording.MAX_BYTES)
            throw RecordingException(RecordingError.TOO_LARGE, "Recording is larger than ${Recording.MAX_BYTES} bytes")
        val b = buf[pos++].toInt() and 0xff
        bytes++
        crc.update(b)
        return b
    }

    /** One line without the '\n'; throws at a cut end of stream. */
    private fun line(): ByteArray {
        val out = java.io.ByteArrayOutputStream(64)
        var b = byte()
        while (b != -1) {
            if (b == 0x0a) return out.toByteArray()
            if (b < 0x20 || b > 0x7e) malformed("byte outside 0x20..0x7e: $b")
            out.write(b)
            if (out.size() > Recording.MAX_LINE)
                throw RecordingException(RecordingError.TOO_LARGE, "Line is longer than ${Recording.MAX_LINE}")
            b = byte()
        }
        throw RecordingException(RecordingError.TRUNCATED, "End of stream inside a line")
    }

    private var pending: String? = null

    /** Reads the next line only when none is already peeked; the line stays pending. */
    fun peek(): String {
        if (pending == null) pending = String(line(), Charsets.US_ASCII)
        return pending!!
    }

    /** The pending line if any, else the next line. */
    fun text(): String {
        val t = pending ?: String(line(), Charsets.US_ASCII)
        pending = null
        return t
    }

    /** Raw first line: no printable check yet, over-long means NOT_A_RECORDING. */
    fun firstLine(): ByteArray {
        val out = java.io.ByteArrayOutputStream(64)
        var b = byte()
        while (b != -1 && b != 0x0a) {
            out.write(b)
            if (out.size() > Recording.MAX_LINE)
                throw RecordingException(RecordingError.NOT_A_RECORDING, "First line is too long")
            b = byte()
        }
        if (out.size() == 0) throw RecordingException(RecordingError.NOT_A_RECORDING, "Empty stream")
        return out.toByteArray()
    }

    /** True when another byte follows the last line; for the data-after-crc check. */
    fun hasMore(): Boolean = byte() != -1
}

private class RecordingReader(private val r: ByteLineReader) {
    private val infos = ArrayList<RegularChannel>()
    private var note = ""

    fun read(): Recording {
        val first = r.firstLine()
        val header = String(first, Charsets.US_ASCII)
        if (header != HEADER_LINE) {
            // Non-printable bytes on the first line mean this is not a recording at all.
            for (b in first) if (b < 0x20 || b > 0x7e)
                throw RecordingException(RecordingError.NOT_A_RECORDING, "byte outside 0x20..0x7e: $b")
            if (header.startsWith("# sweepwave-recording "))
                throw RecordingException(RecordingError.UNSUPPORTED_VERSION, "Unsupported version: $header")
            throw RecordingException(RecordingError.NOT_A_RECORDING, "First line is not this format: $header")
        }
        readNote()
        readChannelLines()
        // No channel line or a bad one: the builder refuses it, that is MALFORMED.
        val builder = try {
            RecordingBuilder(infos, note)
        } catch (e: IllegalArgumentException) {
            malformed("Channels or note are not valid: ${e.message}")
        }
        val columns = r.text()
        if (columns != COLUMNS_LINE) malformed("Column line is wrong: $columns")
        readRows(builder)
        val rec = try {
            builder.build()
        } catch (e: IllegalArgumentException) {
            malformed("Rows do not build: ${e.message}")
        } catch (e: IllegalStateException) {
            malformed("Rows do not build: ${e.message}")
        }
        try {
            rec.plan()
        } catch (e: IllegalArgumentException) {
            malformed("Plan is not valid: ${e.message}")
        }
        readEndLines(rec)
        // The CRC value is taken before the crc line is consumed.
        val expected = r.crcValue()
        val crcLine = r.text()
        if (crcLine != crcText(expected)) {
            if (crcLine.startsWith("# crc32=") && crcLine.length == 16 &&
                crcLine.substring(8).all { it in '0'..'9' || it in 'a'..'f' })
                throw RecordingException(RecordingError.CORRUPT, "CRC does not fit")
            malformed("CRC line is wrong: $crcLine")
        }
        if (r.hasMore()) malformed("Data after the crc line")
        return rec
    }

    private fun readNote() {
        val line = r.text()
        if (!line.startsWith("# note=")) malformed("Note line is missing: $line")
        note = decodeText(line.substring(7), "note")
    }

    private fun readChannelLines() {
        while (true) {
            // Peek so the column line after the last channel line is not lost.
            val line = r.peek()
            if (!line.startsWith("# channel=")) return
            r.text()
            val parts = line.substring(2).split(' ')
            if (parts.size !in 5..6) malformed("Channel line has ${parts.size} parts: $line")
            if (parts[0] != "channel=" + infos.size) malformed("Channel lines are out of order: $line")
            if (!parts[1].startsWith("id=")) malformed("Bad key: ${parts[1]}")
            val id = decodeText(parts[1].substring(3), "id")
            if (!parts[2].startsWith("kind=")) malformed("Bad key: ${parts[2]}")
            val kind = try {
                SignalKind.valueOf(parts[2].substring(5))
            } catch (e: IllegalArgumentException) {
                malformed("Unknown kind: ${parts[2]}")
            }
            var unit: String? = null
            var rateText: String
            var firstText: String
            if (parts.size == 6) {
                if (!parts[3].startsWith("unit=")) malformed("Bad key: ${parts[3]}")
                unit = decodeText(parts[3].substring(5), "unit")
                rateText = parts[4]
                firstText = parts[5]
            } else {
                rateText = parts[3]
                firstText = parts[4]
            }
            if (!rateText.startsWith("rate=")) malformed("Bad key: $rateText")
            val rate = parseRate(rateText.substring(5))
            if (!firstText.startsWith("first_time_ns=")) malformed("Bad key: $firstText")
            val first = strictLong(firstText.substring(14), "first_time_ns")
            val tl = try {
                RegularTimeline(rate, first, 1)
            } catch (e: IllegalArgumentException) {
                malformed("Timeline is not valid: ${e.message}")
            }
            val ch = try {
                RegularChannel(id, kind, unit, tl)
            } catch (e: IllegalArgumentException) {
                malformed("Channel is not valid: ${e.message}")
            }
            infos.add(ch)
            // Checked here, so an endless list of channels stops at once.
            if (infos.size > RecordingBuilder.MAX_CHANNELS)
                throw RecordingException(RecordingError.TOO_LARGE, "More than ${RecordingBuilder.MAX_CHANNELS} channels")
        }
    }

    private fun parseRate(text: String): SampleRate {
        val slash = text.indexOf('/')
        if (slash <= 0 || slash == text.length - 1) malformed("Bad rate: $text")
        val num = strictLong(text.substring(0, slash), "rate numerator")
        val den = strictLong(text.substring(slash + 1), "rate denominator")
        val rate = try {
            SampleRate(num, den)
        } catch (e: IllegalArgumentException) {
            malformed("Rate is not valid: $text")
        }
        if (rate.numerator.toString() + "/" + rate.denominator != text) malformed("Rate is not reduced: $text")
        return rate
    }

    private fun readRows(builder: RecordingBuilder) {
        var rowChannel = 0
        var expectedSeq = 0L
        var totalRows = 0L
        while (true) {
            // Peek so the first end line is not lost.
            if (r.peek().startsWith("#")) return
            val line = r.text()
            val parts = line.split(',')
            if (parts.size != 5) malformed("Row has ${parts.size} parts: $line")
            val c = strictLong(parts[0], "row channel")
            if (c != rowChannel.toLong()) {
                if (c != (rowChannel + 1).toLong() || c >= infos.size)
                    malformed("Rows are not in channel order: $line")
                rowChannel = c.toInt()
                expectedSeq = 0L
            }
            val seq = strictLong(parts[1], "sequence")
            if (seq != expectedSeq) malformed("Sequence has a hole or repeats: $line")
            val time = strictLong(parts[2], "time_ns")
            val tl = infos[rowChannel].timeline
            val grid = try {
                Math.addExact(tl.firstOffsetNs, tl.rate.offsetAt(seq))
            } catch (e: ArithmeticException) {
                malformed("Time is beyond the grid limit: $line")
            }
            if (time != grid) malformed("Time is not on the grid: $line")
            val quality = qualityText(parts[4])
            val value: Double
            if (quality == SampleQuality.MISSING) {
                if (parts[3].isNotEmpty()) malformed("Value with MISSING: $line")
                value = Double.NaN
            } else {
                if (parts[3].isEmpty()) malformed("Row without value: $line")
                value = parseValueText(parts[3])
                if ((!value.isFinite() || Math.abs(value) > 1e12) && quality != SampleQuality.INVALID)
                    malformed("Value is not finite or too large without INVALID: $line")
            }
            // The slot limit is checked before put; the builder's refusals are MALFORMED.
            if (totalRows >= RecordingBuilder.MAX_SLOTS)
                throw RecordingException(RecordingError.TOO_LARGE, "More than ${RecordingBuilder.MAX_SLOTS} slots")
            try {
                builder.put(rowChannel, value, quality)
            } catch (e: IllegalArgumentException) {
                malformed("Row is not accepted: ${e.message}")
            } catch (e: IllegalStateException) {
                malformed("Row is not accepted: ${e.message}")
            }
            expectedSeq++
            totalRows++
        }
    }

    private fun readEndLines(rec: Recording) {
        for (i in rec.channels.indices) {
            val want = endLine(i, rec.counts(rec.channels[i].id))
            val line = r.text()
            if (line == want) continue
            if (line.startsWith("# end channel="))
                throw RecordingException(RecordingError.CORRUPT, "End line does not fit the counts: $line")
            // End of stream throws TRUNCATED in the line reader.
            if (line.startsWith("# crc32="))
                throw RecordingException(RecordingError.TRUNCATED, "End lines are missing")
            malformed("End line is wrong: $line")
        }
    }
}