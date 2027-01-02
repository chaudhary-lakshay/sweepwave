package dev.sweepwave.poc

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.recording.Recording
import dev.sweepwave.poc.recording.RecordingBuilder
import dev.sweepwave.poc.recording.RecordingException
import dev.sweepwave.poc.recording.RecordingFiles
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * RecordingFiles against the D1 rules; literals worked out by hand.
 * One ECG channel at 10 Hz (steps of 100 ms): slot 0 = 0.0, slot 1 skipped
 * (MISSING), slot 2 at 200 ms = 2.5. Three slots: 2 valid, 1 missing.
 */
class RecordingFilesTest {
    private var dir: File? = null

    private fun temp(): RecordingFiles {
        val d = Files.createTempDirectory("recfiles").toFile()
        dir = d
        return RecordingFiles(d)
    }

    private fun recording(): Recording {
        val ch = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(10), 0, 3))
        val b = RecordingBuilder(listOf(ch), "test note")
        b.append("ECG", 0L, 0.0)
        // Slot 1 (100 ms) is skipped; the builder makes it MISSING (I3).
        b.append("ECG", 200_000_000L, 2.5)
        return b.build()
    }

    @After fun remove() {
        dir?.deleteRecursively()
    }

    @Test fun saveAndLoadRoundTrips() {
        val files = temp()
        val rec = recording()
        val file = files.save("sweepwave-20250101-000000", rec)
        assertEquals("sweepwave-20250101-000000.csv", file.name)
        assertTrue(file.isFile)
        val back = files.load(file)
        assertTrue("The loaded recording differs", back.sameAs(rec))
        assertEquals(3L, back.counts("ECG").slots)
        assertEquals(2L, back.counts("ECG").valid)
        assertEquals(1L, back.counts("ECG").missing)
    }

    @Test fun anExistingNameIsRefused() {
        val files = temp()
        files.save("a", recording())
        try {
            files.save("a", recording())
            fail("A second file with the same name was accepted")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("exists"))
        }
    }

    @Test fun badNamesAreRefused() {
        val files = temp()
        for (name in listOf("../x", "a/b", "")) {
            try {
                files.save(name, recording())
                fail("The name was accepted: $name")
            } catch (e: IOException) {
                assertTrue("A clear reason is missing for $name", e.message!!.isNotEmpty())
            }
        }
        // Nothing was created for the refused names.
        assertEquals(0, files.list().size)
    }

    @Test fun theEleventhFileIsRefused() {
        val files = temp()
        for (i in 0 until RecordingFiles.MAX_FILES) files.save("f$i", recording())
        assertEquals(RecordingFiles.MAX_FILES, files.list().size)
        try {
            files.save("f10", recording())
            fail("The 11th file was accepted")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("10"))
        }
    }

    @Test fun aLeftoverPartFileIsCleaned() {
        val files = temp()
        val part = File(dir!!, "leftover.part")
        part.writeText("# sweepwave-recording 1\n")
        val csv = File(dir, "keep.csv")
        csv.writeText("x")
        files.clean()
        assertFalse("The .part file survived", part.exists())
        assertTrue("clean() removed a real file", csv.exists())
        // list() creates nothing and shows only the csv.
        assertEquals(listOf("keep.csv"), files.list().map { it.name })
    }

    @Test fun aBrokenFileThrowsAndCopyToWritesNothing() {
        val files = temp()
        val file = files.save("broken", recording())
        // Cut the file in half: the end lines and the CRC are gone.
        val all = file.readBytes()
        file.writeBytes(all.copyOf(all.size / 2))
        try {
            files.load(file)
            fail("The broken file was read")
        } catch (e: RecordingException) {
        }
        val out = ByteArrayOutputStream()
        try {
            files.copyTo(file, out)
            fail("copyTo accepted the broken file")
        } catch (e: RecordingException) {
        }
        assertEquals("copyTo wrote bytes for a broken file", 0, out.size())
    }

    @Test fun noPartFileIsLeftAfterASuccessfulSave() {
        val files = temp()
        files.save("clean", recording())
        val parts = dir!!.listFiles { f -> f.name.endsWith(".part") }
        assertTrue("A .part file was left behind", parts == null || parts.isEmpty())
    }
}