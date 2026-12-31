package dev.sweepwave.demo

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import dev.sweepwave.ecg.EcgCodec
import dev.sweepwave.ecg.EcgInference
import dev.sweepwave.ecg.EcgLogits
import dev.sweepwave.ecg.EcgModel
import dev.sweepwave.ecg.EcgOpen
import dev.sweepwave.ecg.SampleRun
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Experimental engineering self-test for the ECG codec (parity and latency
 * inputs). RESEARCH ONLY, NOT FOR DIAGNOSIS.
 *
 * Nothing beat-like is shown or logged: the screen only carries the
 * disclaimer, the "window k of N" progress and the final status, and the
 * only log lines are the start and the finish with the run id.
 */
class EcgSelfTestActivity : Activity() {

    private lateinit var text: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = TextView(this)
        setContentView(view)
        text = view
        show(DISCLAIMER)
        if (savedInstanceState == null) {
            val runId = intent.getStringExtra(EXTRA_RUN) ?: "none"
            if (RUNNING.compareAndSet(false, true)) {
                val worker = Thread({ selfTest(runId) })
                worker.name = "ecg-selftest"
                worker.isDaemon = true
                worker.start()
            } else {
                show("failed: a run is already in progress")
            }
        }
    }

    private fun show(message: String) {
        runOnUiThread {
            if (!isDestroyed) {
                text.text = message
            }
        }
    }

    // ------------------------------------------------------------------
    // The self test
    // ------------------------------------------------------------------

    private fun selfTest(runId: String) {
        Log.i(TAG, "started run=$runId")
        val report = JSONObject()
        report.put("format", REPORT_FORMAT)
        report.put("run", runId)
        report.put("model_sha256", EcgModel.SHA256)
        report.put("upstream_revision", EcgModel.UPSTREAM_REVISION)
        report.put("device_model", Build.MODEL)
        report.put("sdk", Build.VERSION.SDK_INT)
        report.put("abi", Build.SUPPORTED_ABIS[0])
        report.put("build_time", Build.TIME)
        var dir: File? = null
        var status = "ERROR"
        var detail = ""
        try {
            dir = getExternalFilesDir("ecg")
            if (dir == null) {
                status = "ERROR"
                detail = "getExternalFilesDir returned null"
                show("failed: $detail")
                return
            }
            File(dir, "report.json").delete()
            File(dir, "report.json.tmp").delete()
            File(dir, "logits.f32le").delete()

            val input = File(dir, "windows.f64le")
            if (!input.isFile) {
                status = "NO_INPUT"
                detail = "windows.f64le is missing"
                show("failed: NO_INPUT")
                return
            }
            val totalBytes = input.length()
            val n = if (totalBytes > 0 && totalBytes % WINDOW_BYTES == 0L) {
                (totalBytes / WINDOW_BYTES).toInt()
            } else {
                0
            }
            if (n < 1 || n > MAX_WINDOWS) {
                status = "BAD_INPUT"
                detail = "windows.f64le is $totalBytes bytes, not 1..$MAX_WINDOWS windows of $WINDOW_BYTES"
                show("failed: BAD_INPUT")
                return
            }
            report.put("windows", n)

            val memory = JSONObject()
            report.put("memory", memory)

            // 1. memory before load
            memory.put("before_load", memoryRecord())

            // 2. a load that must fail, to confirm the failure path
            val absent = EcgCodec.open { System.loadLibrary("sweepwave_ecg_absent") }
            report.put("missing_library", when (absent) {
                is EcgOpen.Unavailable -> absent.reason.name
                is EcgOpen.Ready -> "READY"
            })

            // 3. open with the default loader, timed
            val codec: EcgCodec
            val openStart = System.nanoTime()
            val opened = EcgCodec.open()
            val openNs = System.nanoTime() - openStart
            report.put("open_ns", openNs)
            if (opened is EcgOpen.Unavailable) {
                status = "UNAVAILABLE"
                detail = opened.reason.name + ": " + opened.detail
                show("failed: " + detail)
                return
            }
            codec = (opened as EcgOpen.Ready).codec

            // 4. memory after open
            memory.put("after_open", memoryRecord())

            // 5. typed errors
            val errors = JSONArray()
            errors.put(outcomeName(codec.infer(DoubleArray(EcgModel.SAMPLES - 1))))
            errors.put(outcomeName(codec.infer(DoubleArray(EcgModel.SAMPLES + 1))))
            val nanInput = DoubleArray(EcgModel.SAMPLES)
            nanInput[100] = Double.NaN
            errors.put(outcomeName(codec.infer(nanInput)))
            val infInput = DoubleArray(EcgModel.SAMPLES)
            infInput[200] = Double.POSITIVE_INFINITY
            errors.put(outcomeName(codec.infer(infInput)))
            report.put("errors", errors)

            val raf = RandomAccessFile(input, "r")
            try {
                // 6. first infer on window 0, timed
                val firstBytes = ByteArray(WINDOW_BYTES)
                raf.seek(0L)
                raf.readFully(firstBytes)
                val firstInput = decodeWindow(firstBytes)
                val firstStart = System.nanoTime()
                val firstResult = codec.infer(firstInput)
                val firstNs = System.nanoTime() - firstStart
                report.put("first_call_ns", firstNs)
                val firstOutSha = when (firstResult) {
                    is EcgInference.Output -> sha256(outputBytes(firstResult.logits))
                    is EcgInference.Failed -> null
                }

                // memory after the first call
                memory.put("after_first", memoryRecord())

                // 7. every window, in order, each timed alone
                val results = JSONArray()
                val outShas = arrayOfNulls<String>(n)
                var failedWindow: String? = null
                val logitsStream = BufferedOutputStream(FileOutputStream(File(dir, "logits.f32le")))
                try {
                    for (i in 0 until n) {
                        show("window ${i + 1} of $n")
                        val bytes = if (i == 0) firstBytes else readWindow(raf, i)
                        val input = decodeWindow(bytes)
                        val inSha = sha256(bytes)
                        val cpuStart = Debug.threadCpuTimeNanos()
                        val inferStart = System.nanoTime()
                        val result = codec.infer(input)
                        val inferNs = System.nanoTime() - inferStart
                        val cpuNs = Debug.threadCpuTimeNanos() - cpuStart
                        val record = JSONObject()
                        record.put("index", i)
                        record.put("input_sha256", inSha)
                        val outBytes: ByteArray = when (result) {
                            is EcgInference.Output -> {
                                record.put("qrs_runs", runsJson(result.logits.qrsRuns()))
                                outputBytes(result.logits)
                            }
                            is EcgInference.Failed -> {
                                record.put("failed", result.reason.name)
                                failedWindow = result.reason.name + " at window $i"
                                ByteArray(LOGITS_PER_WINDOW)
                            }
                        }
                        val outSha = sha256(outBytes)
                        outShas[i] = outSha
                        record.put("output_sha256", outSha)
                        record.put("infer_ns", inferNs)
                        record.put("cpu_ns", cpuNs)
                        logitsStream.write(outBytes)
                        results.put(record)
                    }
                } finally {
                    logitsStream.flush()
                    logitsStream.close()
                }
                report.put("results", results)
                val firstEqualsRepeat = outShas[0] != null && outShas[0] == firstOutSha
                report.put("first_equals_repeat", firstEqualsRepeat)

                // 8. memory after all windows
                memory.put("after_all", memoryRecord())

                // 9. four threads over the same windows, bit-equal check
                val threads = threadCheck(input, codec, outShas)
                report.put("threads", threads)
            } finally {
                raf.close()
            }

            if (resultsFailed(report)) {
                status = "INFERENCE_FAILED"
                detail = "at least one window failed"
                show("failed: INFERENCE_FAILED")
            } else {
                status = "OK"
                detail = ""
                show("finished")
            }
        } catch (e: Throwable) {
            status = "ERROR"
            detail = e.javaClass.name + ": " + (e.message ?: "no message")
            show("failed: $detail")
        } finally {
            report.put("status", status)
            report.put("detail", detail)
            try {
                writeReport(report, dir)
            } catch (e: Throwable) {
                status = "REPORT_FAILED"
                detail = e.javaClass.name + ": " + (e.message ?: "no message")
                show("failed: $detail")
            }
            RUNNING.set(false)
            Log.i(TAG, "finished run=$runId status=$status")
        }
    }

    /** Step 9: four threads infer windows 0..min(n,4)-1; all outputs must be bit-equal. */
    private fun threadCheck(
        input: File,
        codec: EcgCodec,
        outShas: Array<String?>,
    ): JSONObject {
        val count = minOf(outShas.size, 4)
        val bitEqual = AtomicBoolean(true)
        val failures = JSONArray()
        val failuresLock = Any()
        val wallStart = System.nanoTime()
        val workers = ArrayList<Thread>(4)
        for (t in 0 until 4) {
            val worker = Thread {
                var raf: RandomAccessFile? = null
                try {
                    raf = RandomAccessFile(input, "r")
                    for (i in 0 until count) {
                        val bytes = readWindow(raf, i)
                        when (val result = codec.infer(decodeWindow(bytes))) {
                            is EcgInference.Output -> {
                                if (sha256(outputBytes(result.logits)) != outShas[i]) {
                                    bitEqual.set(false)
                                }
                            }
                            is EcgInference.Failed -> {
                                bitEqual.set(false)
                                synchronized(failuresLock) {
                                    failures.put("window $i failed: " + result.reason.name)
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    bitEqual.set(false)
                    synchronized(failuresLock) {
                        failures.put(e.javaClass.name + ": " + (e.message ?: "no message"))
                    }
                } finally {
                    try {
                        raf?.close()
                    } catch (_: Throwable) {
                    }
                }
            }
            workers.add(worker)
        }
        for (worker in workers) {
            worker.start()
        }
        for (worker in workers) {
            worker.join()
        }
        val wallNs = System.nanoTime() - wallStart
        val threads = JSONObject()
        threads.put("bit_equal", bitEqual.get())
        threads.put("wall_ns", wallNs)
        threads.put("failures", failures)
        return threads
    }

    private fun resultsFailed(report: JSONObject): Boolean {
        val results = report.optJSONArray("results") ?: return false
        for (i in 0 until results.length()) {
            if (results.getJSONObject(i).has("failed")) {
                return true
            }
        }
        return false
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** gc, then PSS, native heap and /proc/self/status; never inside a timed section. */
    private fun memoryRecord(): JSONObject {
        Runtime.getRuntime().gc()
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        var vmRss = -1L
        var vmHwm = -1L
        try {
            for (line in File("/proc/self/status").readLines()) {
                if (line.startsWith("VmRSS:")) {
                    vmRss = line.substring(6).trim().removeSuffix("kB").trim().toLong()
                } else if (line.startsWith("VmHWM:")) {
                    vmHwm = line.substring(6).trim().removeSuffix("kB").trim().toLong()
                }
            }
        } catch (_: Throwable) {
            // keep -1 markers if the status file cannot be read
        }
        val record = JSONObject()
        record.put("total_pss_kb", info.totalPss)
        record.put("native_pss_kb", info.nativePss)
        record.put("dalvik_pss_kb", info.dalvikPss)
        record.put("native_heap_allocated", Debug.getNativeHeapAllocatedSize())
        record.put("vm_rss_kb", vmRss)
        record.put("vm_hwm_kb", vmHwm)
        return record
    }

    private fun readWindow(raf: RandomAccessFile, index: Int): ByteArray {
        val bytes = ByteArray(WINDOW_BYTES)
        raf.seek(index.toLong() * WINDOW_BYTES)
        raf.readFully(bytes)
        return bytes
    }

    private fun decodeWindow(bytes: ByteArray): DoubleArray =
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer()
            .let { buffer -> DoubleArray(EcgModel.SAMPLES).also { buffer.get(it) } }

    /** frame, then beat, then rhythm logits, little-endian float32. */
    private fun outputBytes(logits: EcgLogits): ByteArray {
        val buffer = ByteBuffer.allocate(LOGITS_PER_WINDOW).order(ByteOrder.LITTLE_ENDIAN)
        val floats = buffer.asFloatBuffer()
        floats.put(logits.copyFrame())
        floats.put(logits.copyBeat())
        floats.put(logits.copyRhythm())
        return buffer.array()
    }

    private fun runsJson(runs: List<SampleRun>): JSONArray {
        val array = JSONArray()
        for (run in runs) {
            array.put(JSONArray().put(run.first).put(run.last))
        }
        return array
    }

    private fun outcomeName(result: EcgInference): String = when (result) {
        is EcgInference.Output -> "OUTPUT"
        is EcgInference.Failed -> result.reason.name
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** report.json.tmp, flush, fsync, close, then rename over report.json. */
    private fun writeReport(report: JSONObject, dir: File?) {
        if (dir == null) {
            return
        }
        val tmp = File(dir, "report.json.tmp")
        val out = FileOutputStream(tmp)
        try {
            out.write(report.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        } finally {
            out.close()
        }
        val final = File(dir, "report.json")
        if (!tmp.renameTo(final)) {
            throw IllegalStateException("could not rename report.json.tmp to report.json")
        }
    }

    companion object {
        private const val TAG = "SweepEcgTest"
        private const val DISCLAIMER = "Experimental engineering self-test, not for diagnosis"
        private const val EXTRA_RUN = "run"
        private const val REPORT_FORMAT = "sweepwave-ecg-selftest-1"
        private const val WINDOW_BYTES = EcgModel.SAMPLES * 8
        private const val LOGITS_PER_WINDOW = EcgModel.SAMPLES * (
            EcgModel.FRAME_CLASSES + EcgModel.BEAT_CLASSES + EcgModel.RHYTHM_CLASSES
        ) * 4
        private const val MAX_WINDOWS = 400

        /** One self-test run at a time, for the whole process. */
        private val RUNNING = AtomicBoolean(false)
    }
}