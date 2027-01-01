package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgWindow
import dev.sweepwave.poc.analysis.EcgWindowPreparer
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.store.PrerecordedTrace
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Tests for [EcgDemoBench] in a temporary folder. The synthetic signal
 * is the repository's [SyntheticSignal]; a window is only asserted
 * ACCEPTED after a direct [EcgWindowPreparer.prepare] call found it
 * accepted, and the test fails (not skips) if none is.
 */
class EcgDemoBenchTest {
    @Rule @JvmField
    val tmp = TemporaryFolder()

    private val generator = SyntheticSignal(17)

    /** A 12 s SyntheticSignal record; returns the values written. */
    private fun syntheticRecord(dir: File, id: String, rateHz: Long, seconds: Int = 12): DoubleArray {
        val n = rateHz * seconds
        // A placeholder snapshot only to obtain the channel the generator reads.
        val placeholder = PrerecordedTrace.ecg(id, DoubleArray(n.toInt()), SampleRate(rateHz))
        val values = DoubleArray(n.toInt()) { i -> generator.sample(placeholder.channel, i.toLong()).value }
        EcgDemoBench.writeDoubles(File(dir, "$id.f64"), values)
        return values
    }

    private fun manifest(dir: File, vararg lines: String) {
        File(dir, "manifest.txt").writeText(lines.joinToString("\n") + "\n")
    }

    // --- prepare -------------------------------------------------------------

    @Test
    fun prepareSyntheticAt500And360AndNaN() {
        val inDir = tmp.newFolder("in")
        val outDir = tmp.newFolder("out")
        val values500 = syntheticRecord(inDir, "r500", 500)
        val values360 = syntheticRecord(inDir, "r360", 360)
        // A record with one NaN: NaN = no sample.
        val nanValues = syntheticRecord(inDir, "rn1", 500)
        nanValues[3000] = Double.NaN
        EcgDemoBench.writeDoubles(File(inDir, "rn1.f64"), nanValues)
        manifest(inDir, "r500 500 6000", "r360 360 4320", "rn1 500 6000")

        // The direct prepare call decides acceptance; fail, never skip.
        val direct = EcgWindowPreparer.prepare(
            PrerecordedTrace.ecg("r500", values500, SampleRate(500)), 0L)
        assertTrue("synthetic 500 Hz record must be accepted by a direct prepare call",
            direct is EcgWindow)
        val direct360 = EcgWindowPreparer.prepare(
            PrerecordedTrace.ecg("r360", values360, SampleRate(360)), 0L)
        assertTrue("synthetic 360 Hz record must be accepted by a direct prepare call",
            direct360 is EcgWindow)

        val (windows, accepted) = EcgDemoBench.prepare(inDir, outDir)
        // 12 s records fit exactly one 10 s window each (start 6 s would end at 16 s).
        assertEquals(3, windows)
        assertEquals(2, accepted)

        val csv = File(outDir, "windows.csv").readLines()
        assertEquals("id,index,start_ns,result", csv[0])
        assertEquals(
            listOf("r360,0,0,ACCEPTED", "r500,0,0,ACCEPTED", "rn1,0,0,MISSING_SAMPLE"),
            csv.drop(1).sorted())

        // ACCEPTED values are bit-equal to a direct prepare call (raw
        // bits, since assertArrayEquals on DoubleArray needs a delta).
        val written = EcgDemoBench.readDoubles(File(outDir, "r500.win.f64"), 5000 * 8)
        assertEquals((direct as EcgWindow).copyValues().map { it.toRawBits() },
            written.map { it.toRawBits() })
        val written360 = EcgDemoBench.readDoubles(File(outDir, "r360.win.f64"), 5000 * 8)
        assertEquals((direct360 as EcgWindow).copyValues().map { it.toRawBits() },
            written360.map { it.toRawBits() })
        // A NaN gives an empty ID.win.f64, written but empty.
        val nanWin = File(outDir, "rn1.win.f64")
        assertTrue(nanWin.isFile)
        assertEquals(0L, nanWin.length())
    }

    // --- regions -------------------------------------------------------------

    /** A prepared folder with one accepted 12 s record and hand-painted
     * classes. [tag] keeps the temporary names unique when a test calls
     * this several times: newFolder and newFile refuse a repeated name. */
    // (hand-painted class arrays are built by the tests below)
    private fun regionSetup(classes: IntArray, tag: String = ""): Triple<File, File, File> {
        val inDir = tmp.newFolder("rin$tag")
        val prepared = tmp.newFolder("prepared$tag")
        val clsDir = tmp.newFolder("classes$tag")
        // The trace only decides the record end here; zeros are fine.
        EcgDemoBench.writeDoubles(File(inDir, "rec.f64"), DoubleArray(6000))
        EcgDemoBench.writeDoubles(File(inDir, "rej.f64"), DoubleArray(6000))
        manifest(inDir, "rec 500 6000", "rej 500 6000")
        File(prepared, "windows.csv").writeText(
            "id,index,start_ns,result\nrec,0,0,ACCEPTED\nrej,0,0,MISSING_SAMPLE\n")
        File(clsDir, "rec.cls").writeBytes(ByteArray(5000) { classes[it].toByte() })
        return Triple(inDir, prepared, clsDir)
    }

    @Test
    fun regionsHandPaintedClasses() {
        // P run across the left edge, QRS fully inside, T run across the
        // right edge; the rejected record has no class file and no rows.
        val a = IntArray(5000)
        for (i in 0..1500) a[i] = 1
        for (i in 2000..2100) a[i] = 2
        for (i in 3995..4300) a[i] = 3
        val (inDir, prepared, clsDir) = regionSetup(a)
        val outFile = tmp.newFile("regions.csv")
        val (settled, regionCount) = EcgDemoBench.regions(inDir, prepared, clsDir, outFile)
        assertEquals(2, settled)
        assertEquals(3, regionCount)
        // Offsets are the LAST painted sample x 2 ms, inclusive: the P
        // run ends at 1500 and the QRS run at 2100.
        assertEquals(
            listOf(
                "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check",
                "rec,0,P,2000000000,3000000000,true,false,NOT_CROSS_CHECKED",
                "rec,0,QRS,4000000000,4200000000,false,false,NOT_CROSS_CHECKED",
                "rec,0,T,7990000000,7998000000,false,true,NOT_CROSS_CHECKED"),
            outFile.readLines())
    }

    @Test
    fun regionsMultiWindowRecord() {
        // A 24 s record: three windows at 0, 6 and 12 s; accepted,
        // rejected, accepted. ID.cls is 10000 bytes, one 5000-byte slice
        // per accepted window, with different classes in the two slices.
        val inDir = tmp.newFolder("mwin-in")
        EcgDemoBench.writeDoubles(File(inDir, "rec24.f64"), DoubleArray(12000))
        manifest(inDir, "rec24 500 12000")
        val prepared = tmp.newFolder("mwin-prepared")
        File(prepared, "windows.csv").writeText(
            "id,index,start_ns,result\n" +
                "rec24,0,0,ACCEPTED\n" +
                "rec24,1,6000000000,MISSING_SAMPLE\n" +
                "rec24,2,12000000000,ACCEPTED\n")
        val clsDir = tmp.newFolder("mwin-classes")
        val cls = ByteArray(10000)
        for (i in 2000..2050) cls[i] = 2               // window 0 slice: QRS
        for (i in 3000..3010) cls[5000 + i] = 3               // window 2 slice: T
        File(clsDir, "rec24.cls").writeBytes(cls)
        val outFile = tmp.newFile("mwin-regions.csv")
        val (settled, regionCount) = EcgDemoBench.regions(inDir, prepared, clsDir, outFile)
        assertEquals(3, settled)
        assertEquals(2, regionCount)
        // The exact region rows, each once, on the record timeline:
        // window 0 starts at 0, window 2 at 12 s (12 s + 3000 x 2 ms).
        assertEquals(
            listOf(
                "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check",
                "rec24,0,QRS,4000000000,4100000000,false,false,NOT_CROSS_CHECKED",
                "rec24,2,T,18000000000,18020000000,false,false,NOT_CROSS_CHECKED"),
            outFile.readLines())
    }

    @Test
    fun mainRegionsWithFourPaths() {
        val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "main")
        val outFile = tmp.newFile("main-regions.csv")
        EcgDemoBench.main(arrayOf("regions", inDir.path, prepared.path, clsDir.path, outFile.path))
        // Empty hand-painted classes: the header and nothing else.
        assertEquals(
            listOf("id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check"),
            outFile.readLines())
    }

    // --- intervals -----------------------------------------------------------

    /** regionSetup plus a record with T, P, QRS, T in window 0; returns
     * the folders. The rows: PR 1_600_000_000, QRS 200_000_000, QT and
     * CENTRE SPAN_EDGE (the T is last; no second QRS). */
    private fun intervalSetup(tag: String): Triple<File, File, File> {
        val a = IntArray(5000)
        for (i in 1000..1050) a[i] = 3
        for (i in 1200..1300) a[i] = 1
        for (i in 2000..2100) a[i] = 2
        for (i in 3000..3100) a[i] = 3
        return regionSetup(a, tag)
    }

    @Test
    fun intervalsWithoutReferenceCsv() {
        val (inDir, prepared, clsDir) = intervalSetup("i0")
        val outFile = tmp.newFile("i0.csv")
        val (settled, rows) = EcgDemoBench.intervals(inDir, prepared, clsDir, outFile)
        assertEquals(2, settled)
        assertEquals(4, rows)
        assertEquals(
            "id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason\n" +
                "rec,0,4000000000,PR,1600000000,,,NO_REFERENCE\n" +
                "rec,0,4000000000,QRS,200000000,,,NO_REFERENCE\n" +
                "rec,0,4000000000,QT,,SPAN_EDGE,,NO_REFERENCE\n" +
                "rec,0,4000000000,CENTRE,,SPAN_EDGE,,NO_REFERENCE\n",
            outFile.readText())
    }

    @Test
    fun intervalsWithReferenceCsv() {
        val (inDir, prepared, clsDir) = intervalSetup("i1")
        // A full reference wave; its QRS 3.9e9..4.3e9 covers the model
        // QRS 4e9..4.2e9 one to one.
        File(inDir, "reference.csv").writeText(
            "id,wave,onset_ns,offset_ns\n" +
                "rec,T,1500000000,1700000000\n" +
                "rec,P,2300000000,2500000000\n" +
                "rec,QRS,3900000000,4300000000\n" +
                "rec,T,5900000000,6300000000\n" +
                "rec,P,6500000000,6700000000\n")
        val outFile = tmp.newFile("i1.csv")
        val (settled, rows) = EcgDemoBench.intervals(inDir, prepared, clsDir, outFile)
        assertEquals(2, settled)
        assertEquals(4, rows)
        // Reference PR 1_600_000_000, QRS 400_000_000, QT 2_400_000_000;
        // no second reference QRS, so its CENTRE is SPAN_EDGE.
        assertEquals(
            "id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason\n" +
                "rec,0,4000000000,PR,1600000000,,1600000000,\n" +
                "rec,0,4000000000,QRS,200000000,,400000000,\n" +
                "rec,0,4000000000,QT,,SPAN_EDGE,2400000000,\n" +
                "rec,0,4000000000,CENTRE,,SPAN_EDGE,,SPAN_EDGE\n",
            outFile.readText())
    }

    @Test
    fun mainIntervalsPrintsCounts() {
        val (inDir, prepared, clsDir) = intervalSetup("i2")
        val outFile = tmp.newFile("i2.csv")
        EcgDemoBench.main(arrayOf("intervals", inDir.path, prepared.path, clsDir.path, outFile.path))
        // The file is the same as without a reference.csv.
        assertEquals(5, outFile.readLines().size)
    }

    @Test
    fun referenceCsvRefusals() {
        fun setupWithReference(tag: String, text: String) {
            val (inDir, prepared, clsDir) = intervalSetup(tag)
            File(inDir, "reference.csv").writeText(text)
            expectRefusal { EcgDemoBench.intervals(inDir, prepared, clsDir, tmp.newFile("$tag-ref.csv")) }
        }
        // A wrong header.
        setupWithReference("rr1", "id,wave,start_ns,end_ns\n")
        // A malformed row.
        setupWithReference("rr2", "id,wave,onset_ns,offset_ns\nrec,QRS,100\n")
        // An unknown wave.
        setupWithReference("rr3", "id,wave,onset_ns,offset_ns\nrec,R,100,200\n")
        // Onset after offset.
        setupWithReference("rr4", "id,wave,onset_ns,offset_ns\nrec,QRS,200,100\n")
        // An id that is not in the manifest.
        setupWithReference("rr5", "id,wave,onset_ns,offset_ns\nghost,QRS,100,200\n")
        // A malformed number.
        setupWithReference("rr6", "id,wave,onset_ns,offset_ns\nrec,QRS,abc,200\n")
    }

    // --- refusals ------------------------------------------------------------

    private fun expectRefusal(block: () -> Unit) {
        assertThrows(Exception::class.java) { block() }
    }

    @Test
    fun prepareRefusals() {
        // Wrong file size.
        val d1 = tmp.newFolder("d1")
        EcgDemoBench.writeDoubles(File(d1, "x.f64"), DoubleArray(5999))
        manifest(d1, "x 500 6000")
        expectRefusal { EcgDemoBench.prepare(d1, tmp.newFolder("o1")) }

        // Duplicate and malformed IDs.
        val d2 = tmp.newFolder("d2")
        EcgDemoBench.writeDoubles(File(d2, "x.f64"), DoubleArray(100))
        manifest(d2, "x 500 100", "x 500 100")
        expectRefusal { EcgDemoBench.prepare(d2, tmp.newFolder("o2")) }
        manifest(d2, "bad-id 500 100")
        expectRefusal { EcgDemoBench.prepare(d2, tmp.newFolder("o2b")) }
        manifest(d2, "x 500 100 extra")
        expectRefusal { EcgDemoBench.prepare(d2, tmp.newFolder("o2c")) }
        manifest(d2, "x abc 100")
        expectRefusal { EcgDemoBench.prepare(d2, tmp.newFolder("o2d")) }
    }

    @Test
    fun regionsRefusals() {
        // Unknown result.
        run {
            val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "r1")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\nrec,0,0,BOGUS\nrej,0,0,MISSING_SAMPLE\n")
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("r-r1.csv")) }
        }
        // A class byte above 3.
        run {
            val bad = IntArray(5000); bad[10] = 4
            val (inDir, prepared, clsDir) = regionSetup(bad, "r2")
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("r-r2.csv")) }
        }
        // A wrong ID.cls file size.
        run {
            val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "r3")
            File(clsDir, "rec.cls").writeBytes(ByteArray(4999))
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("r-r3.csv")) }
        }
        // A row count that is not state.windowCount (a 12 s record has one window).
        run {
            val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "r4")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\nrec,0,0,ACCEPTED\nrec,1,6000000000,ACCEPTED\nrej,0,0,MISSING_SAMPLE\n")
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("r-r4.csv")) }
        }
        // A manifest record with no rows and a windowCount above 0.
        run {
            val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "r5")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\nrej,0,0,MISSING_SAMPLE\n")
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("r-r5.csv")) }
        }
        // A windows.csv id that is not in the manifest.
        run {
            val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "r6")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\nrec,0,0,ACCEPTED\nrej,0,0,MISSING_SAMPLE\nghost,0,0,MISSING_SAMPLE\n")
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("r-r6.csv")) }
        }
    }

    @Test
    fun multiWindowRefusals() {
        fun setup(tag: String): Triple<File, File, File> {
            val inDir = tmp.newFolder("mw-in$tag")
            EcgDemoBench.writeDoubles(File(inDir, "rec24.f64"), DoubleArray(12000))
            manifest(inDir, "rec24 500 12000")
            val prepared = tmp.newFolder("mw-prepared$tag")
            val clsDir = tmp.newFolder("mw-classes$tag")
            return Triple(inDir, prepared, clsDir)
        }
        // Wrong index order: index 1 before index 0.
        run {
            val (inDir, prepared, clsDir) = setup("a")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\n" +
                    "rec24,1,6000000000,ACCEPTED\n" +
                    "rec24,0,0,ACCEPTED\n" +
                    "rec24,2,12000000000,ACCEPTED\n")
            File(clsDir, "rec24.cls").writeBytes(ByteArray(15000))
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("mw-a.csv")) }
        }
        // Wrong start_ns for index 1.
        run {
            val (inDir, prepared, clsDir) = setup("b")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\n" +
                    "rec24,0,0,ACCEPTED\n" +
                    "rec24,1,5000000000,ACCEPTED\n" +
                    "rec24,2,12000000000,ACCEPTED\n")
            File(clsDir, "rec24.cls").writeBytes(ByteArray(15000))
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("mw-b.csv")) }
        }
        // ID.cls with only 5000 bytes for two accepted windows.
        run {
            val (inDir, prepared, clsDir) = setup("c")
            File(prepared, "windows.csv").writeText(
                "id,index,start_ns,result\n" +
                    "rec24,0,0,ACCEPTED\n" +
                    "rec24,1,6000000000,MISSING_SAMPLE\n" +
                    "rec24,2,12000000000,ACCEPTED\n")
            File(clsDir, "rec24.cls").writeBytes(ByteArray(5000))
            expectRefusal { EcgDemoBench.regions(inDir, prepared, clsDir, tmp.newFile("mw-c.csv")) }
        }
    }

    // --- beats ---------------------------------------------------------------

    /** regionSetup plus an ID.bcl with the same layout: 5000 bytes 0..5
     * per accepted window. */
    private fun beatsSetup(cls: IntArray, bcl: ByteArray, tag: String): Triple<File, File, File> {
        val (inDir, prepared, clsDir) = regionSetup(cls, tag)
        File(clsDir, "rec.bcl").writeBytes(bcl)
        return Triple(inDir, prepared, clsDir)
    }

    @Test
    fun beatsCommandWritesTheFile() {
        // P 1000..1050, QRS 1500..1600, T 2000..2100; VPC painted over
        // the whole QRS region. The rejected record has no region and no
        // row.
        val a = IntArray(5000)
        for (i in 1000..1050) a[i] = 1
        for (i in 1500..1600) a[i] = 2
        for (i in 2000..2100) a[i] = 3
        val b = ByteArray(5000)
        for (i in 1500..1600) b[i] = 2
        val (inDir, prepared, clsDir) = beatsSetup(a, b, "b0")
        val outFile = tmp.newFile("b0.csv")
        val (settled, rows) = EcgDemoBench.beats(inDir, prepared, clsDir, outFile)
        assertEquals(2, settled)
        assertEquals(1, rows)
        assertEquals(
            "id,window,qrs_onset_ns,class,reason\n" +
                "rec,0,3000000000,vpc,\n",
            outFile.readText())
    }

    @Test
    fun mainBeatsWritesTheFile() {
        val (inDir, prepared, clsDir) = beatsSetup(IntArray(5000), ByteArray(5000), "b1")
        val outFile = tmp.newFile("b1.csv")
        EcgDemoBench.main(arrayOf("beats", inDir.path, prepared.path, clsDir.path, outFile.path))
        // Empty hand-painted classes: no region at all, header only.
        assertEquals(
            listOf("id,window,qrs_onset_ns,class,reason"),
            outFile.readLines())
    }

    @Test
    fun beatsCutsTheFileAtAcceptedPositionsNotWindowIndexes() {
        // Windows accepted, REJECTED, accepted: ID.bcl holds only the two
        // accepted windows in index order, so window 2 reads the SECOND
        // slice. Cutting at window * 5000 instead would read past the end
        // of the file for window 2 and answer none.
        val inDir = tmp.newFolder("bk-in")
        EcgDemoBench.writeDoubles(File(inDir, "rec24.f64"), DoubleArray(12000))
        manifest(inDir, "rec24 500 12000")
        val prepared = tmp.newFolder("bk-prepared")
        File(prepared, "windows.csv").writeText(
            "id,index,start_ns,result\n" +
                "rec24,0,0,ACCEPTED\n" +
                "rec24,1,6000000000,MISSING_SAMPLE\n" +
                "rec24,2,12000000000,ACCEPTED\n")
        val clsDir = tmp.newFolder("bk-classes")
        // Both accepted windows: P 1000..1050, QRS 1500..1600, T
        // 2000..2100, so both QRS regions are eligible.
        val a = IntArray(5000)
        for (i in 1000..1050) a[i] = 1
        for (i in 1500..1600) a[i] = 2
        for (i in 2000..2100) a[i] = 3
        File(clsDir, "rec24.cls").writeBytes(ByteArray(10000) { a[it % 5000].toByte() })
        // VPC over the QRS of window 0 (first slice), sinus over the QRS
        // of window 2 (second slice), at its own samples 1500..1600.
        val b = ByteArray(10000)
        for (i in 1500..1600) {
            b[i] = 2
            b[5000 + i] = 1
        }
        File(clsDir, "rec24.bcl").writeBytes(b)
        val outFile = tmp.newFile("bk.csv")
        val (settled, rows) = EcgDemoBench.beats(inDir, prepared, clsDir, outFile)
        assertEquals(3, settled)
        assertEquals(2, rows)
        assertEquals(
            "id,window,qrs_onset_ns,class,reason\n" +
                "rec24,0,3000000000,vpc,\n" +
                "rec24,2,15000000000,sinus,\n",
            outFile.readText())
    }

    @Test
    fun beatsRefusals() {
        // A beat class byte above 5.
        run {
            val b = ByteArray(5000); b[10] = 6
            val (inDir, prepared, clsDir) = beatsSetup(IntArray(5000), b, "b2")
            expectRefusal { EcgDemoBench.beats(inDir, prepared, clsDir, tmp.newFile("b-r2.csv")) }
        }
        // A wrong ID.bcl file size.
        run {
            val (inDir, prepared, clsDir) = beatsSetup(IntArray(5000), ByteArray(5000), "b3")
            File(clsDir, "rec.bcl").writeBytes(ByteArray(4999))
            expectRefusal { EcgDemoBench.beats(inDir, prepared, clsDir, tmp.newFile("b-r3.csv")) }
        }
        // A missing ID.bcl for a record with an accepted window.
        run {
            val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "b4")
            expectRefusal { EcgDemoBench.beats(inDir, prepared, clsDir, tmp.newFile("b-r4.csv")) }
        }
    }

    // --- rates ---------------------------------------------------------------

    /** QRS samples c/2-1..c/2+1, T samples c/2+20..c/2+22 after EVERY
     * QRS, P samples c/2-22..c/2-20 before the FIRST QRS only; c is even
     * and sample numbers are relative to the window start. */
    private fun rhythm(vararg centres: Int): IntArray {
        val a = IntArray(5000)
        centres.forEachIndexed { i, c ->
            for (s in c / 2 - 1..c / 2 + 1) a[s] = 2
            for (s in c / 2 + 20..c / 2 + 22) a[s] = 3
            if (i == 0) for (s in c / 2 - 22..c / 2 - 20) a[s] = 1
        }
        return a
    }

    @Test
    fun ratesCommandWritesBothFiles() {
        // The rhythm at window time 2500..6500 ms in window 0 of the
        // accepted record: four 1 s intervals, covered 4 s, rate 60000
        // per minute; three pairs are fewer than ten, so the spread row
        // has no mean and the reason TOO_FEW_PAIRS.
        val a = rhythm(2500, 3500, 4500, 5500, 6500)
        val (inDir, prepared, clsDir) = regionSetup(a, "rates1")
        val outDir = tmp.newFolder("rates-out")
        val (settled, rows) = EcgDemoBench.rates(inDir, prepared, clsDir, outDir)
        assertEquals(2, settled)
        assertEquals(2, rows)
        assertEquals(
            "id,window,state,intervals,covered_ns,rate_mpm,reason\n" +
                "rec,0,ANALYSED,4,4000000000,60000,\n" +
                "rej,0,REJECTED,,,,NOT_ANALYSED\n",
            File(outDir, "rates.csv").readText())
        assertEquals(
            "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason\n" +
                "rec,4,3,,1000000000,1000000000,1000000000,TOO_FEW_PAIRS\n" +
                "rej,0,0,,,,,TOO_FEW_PAIRS\n",
            File(outDir, "spread.csv").readText())
    }

    @Test
    fun mainRatesWritesFiles() {
        val (inDir, prepared, clsDir) = regionSetup(IntArray(5000), "rates2")
        val outDir = tmp.newFolder("rates-out2")
        EcgDemoBench.main(arrayOf("rates", inDir.path, prepared.path, clsDir.path, outDir.path))
        // Empty hand-painted classes: the window is ANALYSED without any
        // interval, so intervals and covered_ns are 0 and the reason is
        // TOO_FEW.
        assertEquals(
            listOf(
                "id,window,state,intervals,covered_ns,rate_mpm,reason",
                "rec,0,ANALYSED,0,0,,TOO_FEW",
                "rej,0,REJECTED,,,,NOT_ANALYSED"),
            File(outDir, "rates.csv").readLines())
        assertEquals(
            listOf(
                "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason",
                "rec,0,0,,,,,TOO_FEW_PAIRS",
                "rej,0,0,,,,,TOO_FEW_PAIRS"),
            File(outDir, "spread.csv").readLines())
    }
}