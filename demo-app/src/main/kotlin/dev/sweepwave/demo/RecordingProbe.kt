package dev.sweepwave.demo

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.recording.Recording
import dev.sweepwave.poc.recording.RecordingException
import dev.sweepwave.poc.recording.RecordingFiles
import dev.sweepwave.poc.recording.SessionRecorder
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.source.ReplayScenario
import dev.sweepwave.poc.time.MonotonicClock
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Benchmark-only end-to-end check: record in real time, save, load, replay with a new
 * recorder, export through the screen's own function, and damage two copies. Blocking;
 * the caller runs it on a thread. Returns a report ending in PASS or FAIL.
 */
object RecordingProbe {
    private fun bytes(r: Recording): ByteArray {
        val out = ByteArrayOutputStream()
        r.writeTo(out)
        return out.toByteArray()
    }

    fun run(context: Context): String {
        val failures = ArrayList<String>()
        fun check(ok: Boolean, why: String) { if (!ok) failures += why }
        val clock = MonotonicClock { SystemClock.elapsedRealtimeNanos() }
        val dir = File(context.filesDir, "rec_probe")
        dir.deleteRecursively()
        dir.mkdirs()
        val files = RecordingFiles(dir)
        var saveMs = -1L; var loadMs = -1L; var exportMs = -1L
        val out = File(context.cacheDir, "rec_probe.csv")
        val cut = File(context.cacheDir, "rec_probe_cut.csv")
        val bad = File(context.cacheDir, "rec_probe_bad.csv")
        var report = ""
        try {
            // 1. Twelve seconds of MIXED in real time, high-pass by channel kind, then stop.
            val plan = recordingPlan()
            val first = SessionRecorder(REC_NOTE)
            val s1 = ReplaySession(plan, clock, 17, ReplayScenario.MIXED.faults(plan),
                artifacts = ReplayScenario.MIXED.artifacts, recorder = first)
            s1.setDisplayFilters(highPassFilters(plan))
            s1.submit(Control.START)
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < 12_000) Thread.sleep(50)
            s1.submit(Control.STOP)
            val recording = first.recording()
            s1.requestShutdown().await(6000)

            // 2. Save and load; the read-back must equal the recording.
            var t = SystemClock.elapsedRealtime()
            val file = files.save("sweepwave-probe", recording)
            saveMs = SystemClock.elapsedRealtime() - t
            t = SystemClock.elapsedRealtime()
            val loaded = files.load(file)
            loadMs = SystemClock.elapsedRealtime() - t
            check(loaded.sameAs(recording), "the loaded recording differs")

            // 3. Replay the file with a new recorder; sameAs and byte equality.
            val again = SessionRecorder(loaded.note)
            val s2 = ReplaySession(loaded.plan(), clock, 17, source = loaded, recorder = again)
            s2.submit(Control.START)
            val wait = SystemClock.elapsedRealtime()
            while (s2.status().state != EngineState.ENDED && s2.status().state != EngineState.ERROR &&
                SystemClock.elapsedRealtime() - wait < 30_000) Thread.sleep(50)
            check(s2.status().state == EngineState.ENDED, "the replay did not end")
            val rerecorded = again.recording()
            s2.requestShutdown().await(6000)
            check(rerecorded.sameAs(loaded), "the replayed recording differs")
            check(file.readBytes().contentEquals(bytes(rerecorded)), "the replay file differs in bytes")

            // 4. Export through the same function the screen uses; bytes must be equal.
            out.delete()
            t = SystemClock.elapsedRealtime()
            exportTo(context, files, file, Uri.fromFile(out))
            exportMs = SystemClock.elapsedRealtime() - t
            check(file.readBytes().contentEquals(out.readBytes()), "the exported bytes differ")

            // 5. A cut copy and one changed byte must both give a RecordingException.
            val all = file.readBytes()
            cut.writeBytes(all.copyOf(all.size / 2))
            bad.writeBytes(all.copyOf().apply { this[all.size / 2] =
                if (this[all.size / 2] == '7'.code.toByte()) '8'.code.toByte() else '7'.code.toByte() })
            for (f in listOf(cut, bad)) {
                try {
                    Recording.read(f.inputStream())
                    failures += f.name + " read did not fail"
                } catch (_: RecordingException) {
                }
            }

            // 6. The report.
            val counts = recording.channels.joinToString("; ") { ch ->
                val c = recording.counts(ch.id)
                "${ch.id} slots=${c.slots} valid=${c.valid} invalid=${c.invalid} saturated=${c.saturated} " +
                    "warmup=${c.warmup} missing=${c.missing}"
            }
            report = buildString {
                appendLine(counts)
                appendLine("file=" + file.length() + " bytes")
                appendLine(file.readLines().last())
                appendLine("save=" + saveMs + " ms load=" + loadMs + " ms export=" + exportMs + " ms")
            }
        } catch (t: Throwable) {
            failures += t.javaClass.simpleName + ": " + (t.message ?: "no message")
        } finally {
            // Delete the probe's own files, before and after the run alike.
            dir.deleteRecursively()
            out.delete(); cut.delete(); bad.delete()
        }
        return report + if (failures.isEmpty()) "PASS" else "FAIL " + failures.joinToString("; ")
    }
}