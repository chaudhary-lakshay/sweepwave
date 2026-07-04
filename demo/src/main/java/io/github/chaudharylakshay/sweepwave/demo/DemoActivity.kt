package io.github.chaudharylakshay.sweepwave.demo

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.Switch
import io.github.chaudharylakshay.sweepwave.AmplitudeRange
import io.github.chaudharylakshay.sweepwave.BandedSweepStream
import io.github.chaudharylakshay.sweepwave.ClockAligner
import io.github.chaudharylakshay.sweepwave.EcgSweepStream
import io.github.chaudharylakshay.sweepwave.SweepStream
import io.github.chaudharylakshay.sweepwave.SweepView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Replays synthetic vitals through the full sweepwave pipeline at the real packet
 * cadences seen from BLE chest/limb sensors (ECG 26 samples / ~101 ms, PPG 17 / ~266 ms,
 * RESP 7 / ~269 ms). Toggles simulate the transport pathologies the engine smooths over:
 * bursty delivery (paced drain + adaptive delay) and dropouts (flat-fill + catch-up).
 */
class DemoActivity : Activity() {

    private val ecg = EcgSweepStream()
    private val ppg = BandedSweepStream()
    private val resp = BandedSweepStream()

    private val ecgSynth = EcgSynth()
    private val ppgSynth = PlethSynth()
    private val respSynth = RespSynth()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var feeders: List<Job> = emptyList()

    @Volatile private var bursty = false
    @Volatile private var dropouts = false

    private val gains = listOf(
        "ECG gain 1x" to AmplitudeRange(-1.25, 1.25),
        "ECG gain 2x" to AmplitudeRange(-0.625, 0.625),
        "ECG gain 0.5x" to AmplitudeRange(-2.5, 2.5)
    )
    private var gainIdx = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_demo)

        ecg.configure(SweepStream.StreamKind.ECG)
        ppg.configure(SweepStream.StreamKind.PPG_IR)
        resp.configure(SweepStream.StreamKind.Resp)

        ecg.attach(findViewById<SweepView>(R.id.ecgView), Color.parseColor("#00E676"), -1.25f, 1.25f)
        ppg.attach(findViewById<SweepView>(R.id.ppgView), Color.parseColor("#00E5FF"))
        resp.attach(findViewById<SweepView>(R.id.respView), Color.parseColor("#FFEB3B"))

        findViewById<Switch>(R.id.swBurst).setOnCheckedChangeListener { _, on -> bursty = on }
        findViewById<Switch>(R.id.swDropout).setOnCheckedChangeListener { _, on -> dropouts = on }
        findViewById<Switch>(R.id.swNoise).setOnCheckedChangeListener { _, on -> ecgSynth.noisy = on }
        findViewById<Button>(R.id.btnZoom).setOnClickListener { btn ->
            gainIdx = (gainIdx + 1) % gains.size
            (btn as Button).text = gains[gainIdx].first
            ecg.setGainRange(gains[gainIdx].second)
        }
    }

    override fun onResume() {
        super.onResume()
        ecg.start(); ppg.start(); resp.start()
        feeders = listOf(
            feeder("ECG", 26, 256.0) { ecg.feed(ecgSynth.next(), it) },
            feeder("PPG", 17, 64.0) { ppg.feed(ppgSynth.next(), it) },
            feeder("RESP", 7, 26.0) { resp.feed(respSynth.next(), it) }
        )
    }

    override fun onPause() {
        feeders.forEach { it.cancel() }
        ecg.stop(); ppg.stop(); resp.stop()
        ecg.reset(); ppg.reset(); resp.reset()
        ClockAligner.reset()
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Emits [batch]-sample packets on a simulated sensor clock (constant skew vs wall
     * clock so ClockAligner has something real to learn), with optional burst latency
     * and periodic 2 s dropouts.
     */
    private fun feeder(
        stream: String,
        batch: Int,
        rateHz: Double,
        push: (Double) -> Unit
    ): Job = scope.launch {
        val stepMs = 1000.0 / rateHz
        val packetMs = (batch * stepMs).toLong()
        var sensorTs = System.currentTimeMillis().toDouble() - 12_345.0
        val startWall = System.currentTimeMillis()
        while (true) {
            val elapsed = System.currentTimeMillis() - startWall
            val inDropout = dropouts && (elapsed / 1000) % 10 >= 8
            if (!inDropout) {
                if (bursty && Random.nextDouble() < 0.3) delay(Random.nextLong(300, 1200))
                repeat(batch) {
                    push(ClockAligner.alignStream(sensorTs, "DEMO", stream))
                    sensorTs += stepMs
                }
            } else {
                sensorTs += batch * stepMs
            }
            delay(packetMs)
        }
    }
}
