package dev.sweepwave.ecg

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The real library. Skipped unless the test task got -PecgHostLib=<path to the host dll>,
 * which build.gradle forwards as the system property ecg.host.lib.
 */
class NativeEcgCodecTest {
    private val libPath: String? = System.getProperty("ecg.host.lib")

    /**
     * Synthetic beat train: a slow sine plus Gaussian pulses at known R positions, one beat
     * per second. Deterministic, no random source.
     */
    private fun beatTrain(rPositions: IntArray): DoubleArray {
        val x = DoubleArray(EcgModel.SAMPLES)
        for (i in x.indices) {
            x[i] = 0.2 * Math.sin(2.0 * Math.PI * i / 500.0)
        }
        for (r in rPositions) {
            for (j in x.indices) {
                val d = (j - r).toDouble()
                x[j] += 2.0 * Math.exp(-0.5 * d * d / 16.0)
            }
        }
        return x
    }

    /** The full logits of [l] as one flat array, for bit-exact comparisons. */
    private fun snapshot(l: EcgLogits): FloatArray {
        val out = FloatArray(
            EcgModel.SAMPLES * (EcgModel.FRAME_CLASSES + EcgModel.BEAT_CLASSES + EcgModel.RHYTHM_CLASSES),
        )
        var k = 0
        for (i in 0 until EcgModel.SAMPLES) {
            for (c in 0 until EcgModel.FRAME_CLASSES) {
                out[k++] = l.frame(i, c)
            }
            for (c in 0 until EcgModel.BEAT_CLASSES) {
                out[k++] = l.beat(i, c)
            }
            for (c in 0 until EcgModel.RHYTHM_CLASSES) {
                out[k++] = l.rhythm(i, c)
            }
        }
        return out
    }

    private fun assumeHostLib() {
        assumeTrue("no -PecgHostLib=<path to sweepwave_ecg.dll>; skipping the real library", libPath != null)
    }

    /** JUnit 4 has no float[] assertArrayEquals without a delta; compare raw bits instead. */
    private fun FloatArray.rawBits(): IntArray = IntArray(size) { i -> this[i].toRawBits() }

    private fun assertBitsEqual(expected: FloatArray, actual: FloatArray) {
        assertArrayEquals(expected.rawBits(), actual.rawBits())
    }

    private fun openReady(): EcgOpen.Ready {
        assumeHostLib()
        val open = EcgCodec.open { System.load(libPath!!) }
        assertTrue("open() gave ${open::class.simpleName}, expected Ready", open is EcgOpen.Ready)
        return open as EcgOpen.Ready
    }

    @Test
    fun openIsReady() {
        openReady()
    }

    @Test
    fun openTwiceWorks() {
        openReady()
        openReady()
    }

    @Test
    fun outputShapesAndSyntheticBeatTrain() {
        val codec = openReady().codec
        // R positions: one per second between 2 s and 8 s, sample indices 1000..4000.
        val rPositions = (1000..4000 step 500).toList().toIntArray()
        val result = codec.infer(beatTrain(rPositions))
        assertTrue("infer gave ${result::class.simpleName}, expected Output", result is EcgInference.Output)
        val logits = (result as EcgInference.Output).logits
        // Shapes: the accessors cover the full grid, including both ends.
        for (i in intArrayOf(0, 499, 2500, EcgModel.SAMPLES - 1)) {
            for (c in 0 until EcgModel.FRAME_CLASSES) {
                assertTrue(logits.frame(i, c).isFinite())
            }
            for (c in 0 until EcgModel.BEAT_CLASSES) {
                assertTrue(logits.beat(i, c).isFinite())
            }
            for (c in 0 until EcgModel.RHYTHM_CLASSES) {
                assertTrue(logits.rhythm(i, c).isFinite())
            }
        }
        // EXACTLY one QRS run within 50 ms (25 samples) of every R position between 2 s and 8 s.
        val runs = logits.qrsRuns()
        val tolerance = 25
        for (r in rPositions) {
            val covering = runs.count { run -> run.first - tolerance <= r && r <= run.last + tolerance }
            assertEquals(
                "expected exactly one QRS run within 50 ms of sample $r; runs=${runs.take(20)}",
                1,
                covering,
            )
        }
    }

    @Test
    fun twoCallsAreBitEqual() {
        val codec = openReady().codec
        val x = beatTrain(intArrayOf(1500, 2000, 2500, 3000))
        val first = codec.infer(x)
        val second = codec.infer(x)
        assertTrue(first is EcgInference.Output && second is EcgInference.Output)
        assertBitsEqual(snapshot((first as EcgInference.Output).logits), snapshot((second as EcgInference.Output).logits))
    }

    @Test
    fun fourThreadsGiveTheSameBits() {
        val codec = openReady().codec
        val x = beatTrain(intArrayOf(1250, 1750, 2250, 2750, 3250))
        val single = (codec.infer(x) as EcgInference.Output).logits
        val reference = snapshot(single)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 4).map {
            Thread {
                try {
                    repeat(5) {
                        val result = codec.infer(x)
                        assertBitsEqual(reference, snapshot((result as EcgInference.Output).logits))
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        if (!errors.isEmpty()) {
            throw AssertionError("threaded inference failed", errors[0])
        }
    }

    @Test
    fun directBridgeCallsValidateAndStayUsable() {
        assumeHostLib()
        System.load(libPath!!)
        val frame = FloatArray(EcgModel.SAMPLES * EcgModel.FRAME_CLASSES) { 7.0f }
        val beat = FloatArray(EcgModel.SAMPLES * EcgModel.BEAT_CLASSES) { 7.0f }
        val rhythm = FloatArray(EcgModel.SAMPLES * EcgModel.RHYTHM_CLASSES) { 7.0f }
        // Wrong input length: 1, and nothing is written to any of the three heads.
        assertEquals(1, NativeEcgBridge.nativeLogits(DoubleArray(4999), frame, beat, rhythm))
        assertBitsEqual(FloatArray(frame.size) { 7.0f }, frame)
        assertBitsEqual(FloatArray(beat.size) { 7.0f }, beat)
        assertBitsEqual(FloatArray(rhythm.size) { 7.0f }, rhythm)
        // Wrong output length: 6, and nothing is written.
        assertEquals(
            6,
            NativeEcgBridge.nativeLogits(
                DoubleArray(EcgModel.SAMPLES),
                frame,
                FloatArray(EcgModel.SAMPLES * EcgModel.BEAT_CLASSES - 1),
                rhythm,
            ),
        )
        assertBitsEqual(FloatArray(frame.size) { 7.0f }, frame)
        assertBitsEqual(FloatArray(beat.size) { 7.0f }, beat)
        assertBitsEqual(FloatArray(rhythm.size) { 7.0f }, rhythm)
        // NaN input: 2, and nothing is written.
        val withNan = DoubleArray(EcgModel.SAMPLES) { it.toDouble() }
        withNan[2500] = Double.NaN
        assertEquals(2, NativeEcgBridge.nativeLogits(withNan, frame, beat, rhythm))
        assertBitsEqual(FloatArray(frame.size) { 7.0f }, frame)
        assertBitsEqual(FloatArray(beat.size) { 7.0f }, beat)
        assertBitsEqual(FloatArray(rhythm.size) { 7.0f }, rhythm)
        // The next valid call still works and overwrites all three heads.
        assertEquals(
            0,
            NativeEcgBridge.nativeLogits(
                beatTrain(intArrayOf(2000, 2500, 3000)),
                frame,
                beat,
                rhythm,
            ),
        )
        assertTrue("frame was not overwritten", frame.any { it.toRawBits() != 7.0f.toRawBits() })
        assertTrue("beat was not overwritten", beat.any { it.toRawBits() != 7.0f.toRawBits() })
        assertTrue("rhythm was not overwritten", rhythm.any { it.toRawBits() != 7.0f.toRawBits() })
    }

    @Test
    fun realModelBytesThroughFakeBridgeDecideOpen() {
        assumeHostLib()
        System.load(libPath!!)
        val bytes = NativeEcgBridge.nativeModel()
        assertTrue("nativeModel() returned null", bytes != null)
        assertTrue("nativeModel() size ${bytes!!.size}, expected ${EcgModel.SIZE}", bytes.size == EcgModel.SIZE)
        // The unchanged bytes give Ready.
        val open = EcgCodec.open(ByteArrayBridge(bytes)) {}
        assertTrue("unchanged model bytes gave ${open::class.simpleName}, expected Ready", open is EcgOpen.Ready)
        // One flipped byte at the first, middle and last position gives MODEL_MISMATCH.
        for (pos in intArrayOf(0, bytes.size / 2, bytes.size - 1)) {
            val flipped = bytes.copyOf()
            flipped[pos] = (flipped[pos].toInt() xor 0x01).toByte()
            val bad = EcgCodec.open(ByteArrayBridge(flipped)) {}
            assertEquals(
                "byte $pos flipped gave ${bad::class.simpleName}, expected Unavailable",
                EcgUnavailable.MODEL_MISMATCH,
                (bad as EcgOpen.Unavailable).reason,
            )
        }
    }

    /** A bridge that only serves fixed model bytes; logits is never used by open(). */
    private class ByteArrayBridge(private val bytes: ByteArray?) : EcgBridge {
        override fun model(): ByteArray? = bytes

        override fun logits(x: DoubleArray, frame: FloatArray, beat: FloatArray, rhythm: FloatArray): Int =
            throw AssertionError("open() must not call logits()")
    }
}