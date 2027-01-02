package dev.sweepwave.poc

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.SessionEngine
import dev.sweepwave.poc.recording.Recording
import dev.sweepwave.poc.recording.RecordingBuilder
import dev.sweepwave.poc.session.CloseOutcome
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.time.ManualClock
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T11 of docs/recording.md: the quickstart code between the markers runs as a test. */
class QuickstartTest {

    @Test fun quickstartRecordSaveReadReplay() {
        // quickstart:start
        // Two channels: ECG 250 Hz in mV and PLETH 100 Hz without a unit.
        val ecg = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(250), 0, 501))
        val ppg = RegularChannel("PLETH", SignalKind.PLETH, null, RegularTimeline(SampleRate(100), 0, 201))
        val builder = RecordingBuilder(listOf(ecg, ppg))
        // Sine values by timeline time; channels may come in any order.
        for (i in 0 until 201) {
            val t = ppg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
            builder.append("PLETH", ppg.timeline.timeAt(i.toLong()), 0.5 + 0.5 * sin(2 * PI * t))
        }
        for (i in 0 until 501) {
            if (i in 125..249) continue // A skipped stretch of 0.5 s in the ECG.
            val t = ecg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
            val q = if (i in 300..349) SampleQuality.SATURATED else SampleQuality.VALID
            builder.append("ECG", ecg.timeline.timeAt(i.toLong()), sin(2 * PI * 1.5 * t), q)
        }
        // Save as text, read back, then replay the file with a high-pass display filter on the ECG.
        val recording = builder.build()
        val bytes = ByteArrayOutputStream()
        recording.writeTo(bytes)
        val replayed = Recording.read(ByteArrayInputStream(bytes.toByteArray()))
        val clock = ManualClock()
        val session = ReplaySession(replayed.plan(), clock, source = replayed)
        session.setDisplayFilters(mapOf("ECG" to listOf(FilterStage(Response.HIGH_PASS, 0.5)))).await(5000)
        session.submit(Control.START).await(5000)
        // quickstart:end

        // Drive the replay with a manual clock, 100 ms at a time, to the end.
        var guard = 0
        while (session.status().state == EngineState.RUNNING) {
            check(++guard < 3000) { "Did not finish" }
            val before = session.status().frontierNs
            clock.advance(100_000_000L)
            var waited = 0
            while (session.status().frontierNs == before && waited++ < 100) Thread.sleep(2)
        }
        assertEquals(EngineState.ENDED, session.status().state)
        assertEquals(CloseOutcome.CLOSED, session.requestShutdown().await(6000).outcome)
        // Hand count: ECG 501 slots = 326 valid + 50 saturated + 125 missing; PLETH 201 valid.
        val ecgCounts = session.status().channels.single { it.id == "ECG" }.counts
        assertEquals(326L, ecgCounts.valid)
        assertEquals(50L, ecgCounts.invalid)
        assertEquals(50L, ecgCounts.saturated)
        assertEquals(0L, ecgCounts.warmup)
        assertEquals(125L, ecgCounts.missing)
        val ppgCounts = session.status().channels.single { it.id == "PLETH" }.counts
        assertEquals(201L, ppgCounts.valid)
        assertEquals(0L, ppgCounts.missing)
        // The replay counts equal the counts of the recording.
        assertEquals(replayed.counts("ECG").valid, ecgCounts.valid)
        assertEquals(replayed.counts("ECG").missing, ecgCounts.missing)
        assertEquals(replayed.counts("PLETH").valid, ppgCounts.valid)

        // The raw values of a plain engine replay are still equal to the input.
        val clock2 = ManualClock()
        val engine = SessionEngine(replayed.plan(), clock2, 17, source = replayed)
        engine.start()
        guard = 0
        while (engine.status().state == EngineState.RUNNING) {
            check(++guard < 3000) { "Did not finish" }
            clock2.advance(100_000_000L)
            while (engine.tick()) {}
        }
        assertEquals(EngineState.ENDED, engine.status().state)
        val snap = engine.snapshot("ECG")
        assertEquals(501, snap.size)
        for (i in 0 until 501) {
            val t = ecg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
            if (i in 125..249) {
                assertEquals(SampleQuality.MISSING, snap.sampleAt(i).quality)
                assertTrue(snap.valueAt(i).isNaN())
            } else {
                val q = if (i in 300..349) SampleQuality.SATURATED else SampleQuality.VALID
                assertEquals(q, snap.sampleAt(i).quality)
                assertEquals(sin(2 * PI * 1.5 * t), snap.valueAt(i), 0.0)
            }
        }
        val ppgSnap = engine.snapshot("PLETH")
        assertEquals(201, ppgSnap.size)
        for (i in 0 until 201) {
            val t = ppg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
            assertEquals(0.5 + 0.5 * sin(2 * PI * t), ppgSnap.valueAt(i), 0.0)
        }
    }

    /** The README copies of the two marked blocks must not drift from the code. */
    @Test fun readmeBlocksMatchCode() {
        val root = File("..")
        val readme = File(root, "README.md").readText()
        val example = File(root, "demo-app/src/main/kotlin/dev/sweepwave/demo/ExampleActivity.kt").readText()
        val own = File("src/test/kotlin/dev/sweepwave/poc/QuickstartTest.kt").readText()
        assertBlock(readme, "// quickstart:start", "// quickstart:end", own)
        assertBlock(readme, "// example:start", "// example:end", example)
        // The example file of both documents is a valid recording.
        for (text in listOf(readme, File(root, "docs/recording.md").readText())) {
            val file = markedLines(text, "# sweepwave-recording 1", "# crc32=").joinToString("\n", postfix = "\n")
            assertEquals(1L, Recording.read(ByteArrayInputStream(file.toByteArray())).counts("ECG").missing)
        }
    }

    /** Compares the marked block of source against the one in the README, line by line. */
    private fun assertBlock(readme: String, start: String, end: String, source: String) {
        val expected = markedLines(source, start, end)
        val actual = markedLines(readme, start, end)
        assertEquals("Block size for $start", expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("Line $i of the block starting at $start", expected[i], actual[i])
        }
    }

    /** Lines between the markers, each trimmed, empty lines removed. */
    private fun markedLines(text: String, start: String, end: String): List<String> {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val from = lines.indexOfFirst { it.contains(start) }
        val to = lines.indexOfFirst { it.contains(end) }
        check(from >= 0 && to > from) { "Markers $start / $end not found" }
        return lines.subList(from, to + 1)
    }
}