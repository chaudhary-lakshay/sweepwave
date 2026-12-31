package dev.sweepwave.ecg

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake bridge: fixed model bytes, fixed status, optional mutation of the output arrays. */
private class FakeBridge(
    private val modelBytes: ByteArray? = ByteArray(EcgModel.SIZE) { 7 },
    private val modelError: UnsatisfiedLinkError? = null,
    private val status: Int = 0,
    private val mutateOutput: ((FloatArray, FloatArray, FloatArray) -> Unit)? = null,
) : EcgBridge {
    var calls = 0

    /** The exact array instance the caller's copy chain handed to the bridge. */
    var passedInput: DoubleArray? = null

    override fun model(): ByteArray? {
        if (modelError != null) {
            throw modelError
        }
        return modelBytes
    }

    override fun logits(x: DoubleArray, frame: FloatArray, beat: FloatArray, rhythm: FloatArray): Int {
        calls += 1
        passedInput = x
        if (mutateOutput != null) {
            mutateOutput(frame, beat, rhythm)
        }
        return status
    }
}

private fun logitsWithClasses(classes: IntArray): EcgLogits {
    val frame = FloatArray(EcgModel.SAMPLES * EcgModel.FRAME_CLASSES)
    for (i in classes.indices) {
        frame[i * EcgModel.FRAME_CLASSES + classes[i]] = 1.0f
    }
    return EcgLogits(
        frame,
        FloatArray(EcgModel.SAMPLES * EcgModel.BEAT_CLASSES),
        FloatArray(EcgModel.SAMPLES * EcgModel.RHYTHM_CLASSES),
    )
}

class EcgCodecTest {
    @Test
    fun everyStatusCodeMapsToItsReason() {
        val expected = mapOf(
            1 to EcgFailure.WRONG_LENGTH,
            2 to EcgFailure.NONFINITE_INPUT,
            3 to EcgFailure.MODEL_INVALID,
            4 to EcgFailure.INFERENCE_FAILED,
            5 to EcgFailure.PANIC,
            6 to EcgFailure.NATIVE_ERROR,
            7 to EcgFailure.NATIVE_ERROR,
            -1 to EcgFailure.NATIVE_ERROR,
            Int.MAX_VALUE to EcgFailure.NATIVE_ERROR,
        )
        for ((status, reason) in expected) {
            val codec = EcgCodec.forTests(FakeBridge(status = status))
            val result = codec.infer(DoubleArray(EcgModel.SAMPLES))
            assertTrue("status $status", result is EcgInference.Failed)
            assertEquals("status $status", reason, (result as EcgInference.Failed).reason)
        }
    }

    @Test
    fun zeroStatusReturnsOutput() {
        val codec = EcgCodec.forTests(FakeBridge())
        val result = codec.infer(DoubleArray(EcgModel.SAMPLES))
        assertTrue(result is EcgInference.Output)
    }

    @Test
    fun unavailableReasons() {
        var open = EcgCodec.open(FakeBridge()) { throw UnsatisfiedLinkError("no lib") }
        assertEquals(EcgUnavailable.LIBRARY_MISSING, (open as EcgOpen.Unavailable).reason)

        open = EcgCodec.open(FakeBridge()) { throw SecurityException("blocked") }
        assertEquals(EcgUnavailable.LIBRARY_MISSING, (open as EcgOpen.Unavailable).reason)

        open = EcgCodec.open(FakeBridge(modelBytes = null)) {}
        assertEquals(EcgUnavailable.NATIVE_ERROR, (open as EcgOpen.Unavailable).reason)

        open = EcgCodec.open(FakeBridge(modelError = UnsatisfiedLinkError("gone"))) {}
        assertEquals(EcgUnavailable.NATIVE_ERROR, (open as EcgOpen.Unavailable).reason)
    }

    @Test
    fun wrongModelSizeIsAMismatch() {
        val open = EcgCodec.open(FakeBridge(modelBytes = ByteArray(EcgModel.SIZE - 1))) {}
        assertEquals(EcgUnavailable.MODEL_MISMATCH, (open as EcgOpen.Unavailable).reason)
    }

    @Test
    fun sameSizeWrongBytesAreAMismatch() {
        // Same size, different SHA-256: not the pinned model bytes at all.
        val open = EcgCodec.open(FakeBridge(modelBytes = ByteArray(EcgModel.SIZE) { 7 })) {}
        assertEquals(EcgUnavailable.MODEL_MISMATCH, (open as EcgOpen.Unavailable).reason)
    }

    @Test
    fun badLengthAndNonfiniteNeverReachTheBridge() {
        val bridge = FakeBridge()
        val codec = EcgCodec.forTests(bridge)
        val wrongLength = listOf(DoubleArray(0), DoubleArray(4999), DoubleArray(5001))
        for (x in wrongLength) {
            val result = codec.infer(x)
            assertTrue(result is EcgInference.Failed)
            assertEquals(EcgFailure.WRONG_LENGTH, (result as EcgInference.Failed).reason)
        }
        val nanAt0 = DoubleArray(EcgModel.SAMPLES) { it.toDouble() }
        nanAt0[0] = Double.NaN
        val infAt2500 = DoubleArray(EcgModel.SAMPLES) { it.toDouble() }
        infAt2500[2500] = Double.POSITIVE_INFINITY
        val negInfAt4999 = DoubleArray(EcgModel.SAMPLES) { it.toDouble() }
        negInfAt4999[4999] = Double.NEGATIVE_INFINITY
        for (x in listOf(nanAt0, infAt2500, negInfAt4999)) {
            val result = codec.infer(x)
            assertTrue(result is EcgInference.Failed)
            assertEquals(EcgFailure.NONFINITE_INPUT, (result as EcgInference.Failed).reason)
        }
        assertEquals(0, bridge.calls)
    }

    @Test
    fun theCallersArrayIsNotModifiedAndTheBridgeGetsACopy() {
        val bridge = FakeBridge()
        val codec = EcgCodec.forTests(bridge)
        val x = DoubleArray(EcgModel.SAMPLES) { 1.0 }
        val result = codec.infer(x)
        assertTrue(result is EcgInference.Output)
        assertArrayEquals(DoubleArray(EcgModel.SAMPLES) { 1.0 }, x, 0.0)
        val passed = bridge.passedInput
        assertNotSame(x, passed)
        // Changing the caller's array after the call changes nothing the bridge saw.
        x[0] = 99.0
        assertEquals(1.0, passed!![0], 0.0)
    }

    @Test
    fun nonfiniteOutputIsNativeError() {
        val mutations = listOf<(FloatArray, FloatArray, FloatArray) -> Unit>(
            { frame, _, _ -> frame[0] = Float.NaN },
            { _, beat, _ -> beat[123] = Float.POSITIVE_INFINITY },
            { _, _, rhythm -> rhythm[rhythm.size - 1] = Float.NaN },
        )
        for (mutate in mutations) {
            val codec = EcgCodec.forTests(FakeBridge(mutateOutput = mutate))
            val result = codec.infer(DoubleArray(EcgModel.SAMPLES))
            assertTrue(result is EcgInference.Failed)
            assertEquals(EcgFailure.NATIVE_ERROR, (result as EcgInference.Failed).reason)
        }
    }

    @Test
    fun argmaxTiesGoToTheFirstIndex() {
        val tied = logitsWithClasses(IntArray(EcgModel.SAMPLES))
        // A row with two equal maxima: the first index must win.
        val frame = FloatArray(EcgModel.SAMPLES * EcgModel.FRAME_CLASSES)
        frame[0] = 2.0f
        frame[1] = 2.0f
        frame[EcgModel.FRAME_CLASSES + 1] = 3.0f
        frame[EcgModel.FRAME_CLASSES + 2] = 3.0f
        val logits = EcgLogits(
            frame,
            FloatArray(EcgModel.SAMPLES * EcgModel.BEAT_CLASSES),
            FloatArray(EcgModel.SAMPLES * EcgModel.RHYTHM_CLASSES),
        )
        assertEquals(0, logits.frameClass(0))
        assertEquals(1, logits.frameClass(1))
        assertEquals(0, tied.frameClass(0))
    }

    @Test
    fun qrsRunsFindsNoRuns() {
        val logits = logitsWithClasses(IntArray(EcgModel.SAMPLES))
        assertEquals(emptyList<SampleRun>(), logits.qrsRuns())
    }

    @Test
    fun qrsRunsFindsOneMiddleRun() {
        val classes = IntArray(EcgModel.SAMPLES)
        for (i in 100..149) {
            classes[i] = EcgModel.FRAME_QRS
        }
        assertEquals(listOf(SampleRun(100, 149)), logitsWithClasses(classes).qrsRuns())
    }

    @Test
    fun qrsRunsFindsSeveralRuns() {
        val classes = IntArray(EcgModel.SAMPLES)
        for (i in 10..20) {
            classes[i] = EcgModel.FRAME_QRS
        }
        for (i in 2500..2501) {
            classes[i] = EcgModel.FRAME_QRS
        }
        for (i in 4000..4100) {
            classes[i] = EcgModel.FRAME_QRS
        }
        assertEquals(
            listOf(SampleRun(10, 20), SampleRun(2500, 2501), SampleRun(4000, 4100)),
            logitsWithClasses(classes).qrsRuns(),
        )
    }

    @Test
    fun qrsRunsIncludeRunsTouchingEitherEnd() {
        val classes = IntArray(EcgModel.SAMPLES)
        for (i in 0..5) {
            classes[i] = EcgModel.FRAME_QRS
        }
        for (i in EcgModel.SAMPLES - 3 until EcgModel.SAMPLES) {
            classes[i] = EcgModel.FRAME_QRS
        }
        assertEquals(
            listOf(SampleRun(0, 5), SampleRun(EcgModel.SAMPLES - 3, EcgModel.SAMPLES - 1)),
            logitsWithClasses(classes).qrsRuns(),
        )
    }

    @Test
    fun qrsRunsIncludeTheWholeWindow() {
        val classes = IntArray(EcgModel.SAMPLES) { EcgModel.FRAME_QRS }
        assertEquals(listOf(SampleRun(0, EcgModel.SAMPLES - 1)), logitsWithClasses(classes).qrsRuns())
    }

    @Test
    fun accessorsAreRangeChecked() {
        val logits = logitsWithClasses(IntArray(EcgModel.SAMPLES))
        assertThrows(IllegalArgumentException::class.java) { logits.frame(-1, 0) }
        assertThrows(IllegalArgumentException::class.java) { logits.frame(EcgModel.SAMPLES, 0) }
        assertThrows(IllegalArgumentException::class.java) { logits.frame(0, -1) }
        assertThrows(IllegalArgumentException::class.java) { logits.frame(0, EcgModel.FRAME_CLASSES) }
        assertThrows(IllegalArgumentException::class.java) { logits.beat(-1, 0) }
        assertThrows(IllegalArgumentException::class.java) { logits.beat(EcgModel.SAMPLES, 0) }
        assertThrows(IllegalArgumentException::class.java) { logits.beat(0, EcgModel.BEAT_CLASSES) }
        assertThrows(IllegalArgumentException::class.java) { logits.rhythm(EcgModel.SAMPLES, 0) }
        assertThrows(IllegalArgumentException::class.java) { logits.rhythm(0, -1) }
        assertThrows(IllegalArgumentException::class.java) { logits.frameClass(-1) }
        assertThrows(IllegalArgumentException::class.java) { logits.frameClass(EcgModel.SAMPLES) }
    }

    @Test
    fun copiesAreDetached() {
        val logits = logitsWithClasses(IntArray(EcgModel.SAMPLES) { EcgModel.FRAME_QRS })
        val f = logits.copyFrame()
        val b = logits.copyBeat()
        val r = logits.copyRhythm()
        f[0] = 42.0f
        b[0] = 42.0f
        r[0] = 42.0f
        assertEquals(1.0f, logits.frame(0, EcgModel.FRAME_QRS), 0.0f)
        assertEquals(0.0f, logits.beat(0, 0), 0.0f)
        assertEquals(0.0f, logits.rhythm(0, 0), 0.0f)
    }
}