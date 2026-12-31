package dev.sweepwave.ecg

import java.security.MessageDigest

/**
 * The pinned model this wrapper is built around. [SIZE] and [SHA256] identify exactly one
 * file; a codec refuses to open with any other bytes.
 */
object EcgModel {
    /** Pinned upstream revision of the OpenECG checkout the codec comes from. */
    const val UPSTREAM_REVISION = "d741a4e81f1463a70fc9adceb18dc8372528b56b"

    /** File name of the INT8 codec. */
    const val FILE = "codec_v7_int8.oecq"

    /** Exact size of the model file in bytes. */
    const val SIZE = 1966373

    /** SHA-256 of the model file, lowercase hex. */
    const val SHA256 = "731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7"

    /** Samples in one window: 10 s at [RATE_HZ]. */
    const val SAMPLES = 5000

    /** Sampling rate the codec expects, Hz. */
    const val RATE_HZ = 500

    /** Frame head classes: other, P, QRS, T. */
    const val FRAME_CLASSES = 4

    /** Beat head classes: none, sinus, PVC, paced, fusion, unknown. */
    const val BEAT_CLASSES = 6

    /** Rhythm head classes: sinus, AVB, paced, AF, BBB, ventricular. */
    const val RHYTHM_CLASSES = 6

    /** Frame class index of a QRS sample. */
    const val FRAME_QRS = 2
}

/** The two native calls, so the tests can run against a fake. */
internal interface EcgBridge {
    fun model(): ByteArray?
    fun logits(x: DoubleArray, frame: FloatArray, beat: FloatArray, rhythm: FloatArray): Int
}

/**
 * The real bridge. The externals are declared here (not internal) so their JVM names are
 * exactly `nativeModel` and `nativeLogits`: an internal function would be mangled and the
 * JNI lookup would fail.
 */
internal object NativeEcgBridge : EcgBridge {
    @JvmStatic
    external fun nativeModel(): ByteArray?

    @JvmStatic
    external fun nativeLogits(x: DoubleArray, frame: FloatArray, beat: FloatArray, rhythm: FloatArray): Int

    override fun model(): ByteArray? = nativeModel()

    override fun logits(x: DoubleArray, frame: FloatArray, beat: FloatArray, rhythm: FloatArray): Int =
        nativeLogits(x, frame, beat, rhythm)
}

/** Why a codec could not be opened. */
enum class EcgUnavailable { LIBRARY_MISSING, MODEL_MISMATCH, NATIVE_ERROR }

/** Result of [EcgCodec.open]: a [Ready] codec, or the reason none could exist. */
sealed interface EcgOpen {
    class Ready(val codec: EcgCodec) : EcgOpen
    data class Unavailable(val reason: EcgUnavailable, val detail: String) : EcgOpen
}

/** Why one inference call failed. [NATIVE_ERROR] covers unknown codes and nonfinite output. */
enum class EcgFailure { WRONG_LENGTH, NONFINITE_INPUT, MODEL_INVALID, INFERENCE_FAILED, PANIC, NATIVE_ERROR }

/** Result of [EcgCodec.infer]. */
sealed interface EcgInference {
    class Output(val logits: EcgLogits) : EcgInference
    data class Failed(val reason: EcgFailure) : EcgInference
}

/** A maximal run of samples, both ends inclusive. */
data class SampleRun(val first: Int, val last: Int)

/**
 * Per-sample logits of the three heads. All accessors are range-checked; [copyFrame],
 * [copyBeat] and [copyRhythm] return detached copies.
 */
class EcgLogits internal constructor(
    private val frame: FloatArray,
    private val beat: FloatArray,
    private val rhythm: FloatArray,
) {
    init {
        require(frame.size == EcgModel.SAMPLES * EcgModel.FRAME_CLASSES) { "frame head: ${frame.size} floats" }
        require(beat.size == EcgModel.SAMPLES * EcgModel.BEAT_CLASSES) { "beat head: ${beat.size} floats" }
        require(rhythm.size == EcgModel.SAMPLES * EcgModel.RHYTHM_CLASSES) { "rhythm head: ${rhythm.size} floats" }
    }

    /** Argmax of one row; the first index wins a tie, as in numpy. */
    private fun argmax(row: FloatArray, offset: Int, k: Int): Int {
        var best = 0
        var bestValue = row[offset]
        for (c in 1 until k) {
            val v = row[offset + c]
            if (v > bestValue) {
                bestValue = v
                best = c
            }
        }
        return best
    }

    /** Logit of frame class [c] at sample [i]. */
    fun frame(i: Int, c: Int): Float {
        require(i in 0 until EcgModel.SAMPLES) { "sample $i" }
        require(c in 0 until EcgModel.FRAME_CLASSES) { "frame class $c" }
        return frame[i * EcgModel.FRAME_CLASSES + c]
    }

    /** Logit of beat class [c] at sample [i]. */
    fun beat(i: Int, c: Int): Float {
        require(i in 0 until EcgModel.SAMPLES) { "sample $i" }
        require(c in 0 until EcgModel.BEAT_CLASSES) { "beat class $c" }
        return beat[i * EcgModel.BEAT_CLASSES + c]
    }

    /** Logit of rhythm class [c] at sample [i]. */
    fun rhythm(i: Int, c: Int): Float {
        require(i in 0 until EcgModel.SAMPLES) { "sample $i" }
        require(c in 0 until EcgModel.RHYTHM_CLASSES) { "rhythm class $c" }
        return rhythm[i * EcgModel.RHYTHM_CLASSES + c]
    }

    /** Frame class of sample [i]: 0 other, 1 P, 2 QRS, 3 T. Ties go to the first index. */
    fun frameClass(i: Int): Int {
        require(i in 0 until EcgModel.SAMPLES) { "sample $i" }
        return argmax(frame, i * EcgModel.FRAME_CLASSES, EcgModel.FRAME_CLASSES)
    }

    /** Detached copy of the whole frame head, row-major. */
    fun copyFrame(): FloatArray = frame.copyOf()

    /** Detached copy of the whole beat head, row-major. */
    fun copyBeat(): FloatArray = beat.copyOf()

    /** Detached copy of the whole rhythm head, row-major. */
    fun copyRhythm(): FloatArray = rhythm.copyOf()

    /**
     * Maximal runs of consecutive samples whose [frameClass] is [EcgModel.FRAME_QRS], each
     * end inclusive. Runs touching sample 0 or the last sample are included.
     */
    fun qrsRuns(): List<SampleRun> {
        val runs = ArrayList<SampleRun>()
        var start = -1
        for (i in 0 until EcgModel.SAMPLES) {
            if (frameClass(i) == EcgModel.FRAME_QRS) {
                if (start < 0) {
                    start = i
                }
            } else if (start >= 0) {
                runs.add(SampleRun(start, i - 1))
                start = -1
            }
        }
        if (start >= 0) {
            runs.add(SampleRun(start, EcgModel.SAMPLES - 1))
        }
        return runs
    }
}

/**
 * Experimental, research-only wrapper around the pinned OpenECG INT8 codec: **not for
 * diagnosis** and no clinical claim of any kind.
 *
 * [infer] is blocking and slow (about 0.9 s per 10 s window measured on one SM6115 device): never call it on the
 * engine owner thread or the UI thread. An accepted result is **not** evidence of a clean
 * signal: the network happily classifies artefacts.
 */
class EcgCodec private constructor(private val bridge: EcgBridge) {
    /**
     * Run the network on one window of exactly [EcgModel.SAMPLES] finite samples at
     * [EcgModel.RATE_HZ]. The input is copied first; only the copy is checked and used.
     * Fresh output arrays per call, so one codec is safe to use from several threads.
     */
    fun infer(x: DoubleArray): EcgInference {
        val input = x.copyOf()
        if (input.size != EcgModel.SAMPLES) {
            return EcgInference.Failed(EcgFailure.WRONG_LENGTH)
        }
        var inputFinite = true
        for (v in input) {
            if (!v.isFinite()) {
                inputFinite = false
                break
            }
        }
        if (!inputFinite) {
            return EcgInference.Failed(EcgFailure.NONFINITE_INPUT)
        }
        val frame = FloatArray(EcgModel.SAMPLES * EcgModel.FRAME_CLASSES)
        val beat = FloatArray(EcgModel.SAMPLES * EcgModel.BEAT_CLASSES)
        val rhythm = FloatArray(EcgModel.SAMPLES * EcgModel.RHYTHM_CLASSES)
        return when (val status = bridge.logits(input, frame, beat, rhythm)) {
            0 -> {
                var outputFinite = true
                for (v in frame) {
                    if (!v.isFinite()) {
                        outputFinite = false
                    }
                }
                for (v in beat) {
                    if (!v.isFinite()) {
                        outputFinite = false
                    }
                }
                for (v in rhythm) {
                    if (!v.isFinite()) {
                        outputFinite = false
                    }
                }
                if (outputFinite) {
                    EcgInference.Output(EcgLogits(frame, beat, rhythm))
                } else {
                    EcgInference.Failed(EcgFailure.NATIVE_ERROR)
                }
            }
            1 -> EcgInference.Failed(EcgFailure.WRONG_LENGTH)
            2 -> EcgInference.Failed(EcgFailure.NONFINITE_INPUT)
            3 -> EcgInference.Failed(EcgFailure.MODEL_INVALID)
            4 -> EcgInference.Failed(EcgFailure.INFERENCE_FAILED)
            5 -> EcgInference.Failed(EcgFailure.PANIC)
            6 -> EcgInference.Failed(EcgFailure.NATIVE_ERROR)
            else -> EcgInference.Failed(EcgFailure.NATIVE_ERROR)
        }
    }

    companion object {
        /**
         * Load the library and verify the embedded model before any codec exists. Only
         * [UnsatisfiedLinkError] and [SecurityException] from [load] and from the model call
         * are handled; anything else propagates.
         */
        fun open(load: () -> Unit = { System.loadLibrary("sweepwave_ecg") }): EcgOpen = open(NativeEcgBridge, load)

        internal fun open(bridge: EcgBridge, load: () -> Unit): EcgOpen {
            try {
                load()
            } catch (e: UnsatisfiedLinkError) {
                return EcgOpen.Unavailable(EcgUnavailable.LIBRARY_MISSING, e.message ?: "library load failed")
            } catch (e: SecurityException) {
                return EcgOpen.Unavailable(EcgUnavailable.LIBRARY_MISSING, e.message ?: "load blocked")
            }
            val bytes = try {
                bridge.model()
            } catch (e: UnsatisfiedLinkError) {
                return EcgOpen.Unavailable(EcgUnavailable.NATIVE_ERROR, e.message ?: "nativeModel failed")
            }
            if (bytes == null) {
                return EcgOpen.Unavailable(EcgUnavailable.NATIVE_ERROR, "nativeModel() returned null")
            }
            if (bytes.size != EcgModel.SIZE) {
                return EcgOpen.Unavailable(
                    EcgUnavailable.MODEL_MISMATCH,
                    "model size ${bytes.size}, expected ${EcgModel.SIZE}",
                )
            }
            val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (hex != EcgModel.SHA256) {
                return EcgOpen.Unavailable(
                    EcgUnavailable.MODEL_MISMATCH,
                    "model SHA-256 $hex, expected ${EcgModel.SHA256}",
                )
            }
            return EcgOpen.Ready(EcgCodec(bridge))
        }

        /** Test hook: a codec bound to [bridge], skipping the library and model checks. */
        internal fun forTests(bridge: EcgBridge): EcgCodec = EcgCodec(bridge)
    }
}