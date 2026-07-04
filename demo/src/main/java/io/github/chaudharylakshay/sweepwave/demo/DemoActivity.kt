package io.github.chaudharylakshay.sweepwave.demo

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.Switch
import io.github.chaudharylakshay.sweepwave.AmplitudeRange
import io.github.chaudharylakshay.sweepwave.BandedSweepStream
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
 * Replays REAL captured sensor data (the .cap assets — per-sample values + calibrated
 * timestamps logged from a live BLE chest/limb sensor session) through the full
 * sweepwave pipeline. Packet cadence, jitter and micro-gaps come from the recorded
 * timestamps; the toggles overlay the transport pathologies the engine smooths over:
 * bursty delivery (paced drain + adaptive delay) and dropouts (flat-fill + catch-up).
 */
class DemoActivity : Activity() {

    private val ecg = EcgSweepStream()
    private val ppg = BandedSweepStream()
    private val resp = BandedSweepStream()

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
            replayFeeder("ecg.cap") { v, ts -> ecg.feed(v, ts) },
            replayFeeder("ppg.cap") { v, ts -> ppg.feed(v, ts) },
            replayFeeder("resp.cap") { v, ts -> resp.feed(v, ts) }
        )
    }

    override fun onPause() {
        feeders.forEach { it.cancel() }
        ecg.stop(); ppg.stop(); resp.stop()
        ecg.reset(); ppg.reset(); resp.reset()
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Streams a .cap asset on its own recorded timeline, rebased to the wall clock.
     * Loops seamlessly: timestamps stay continuous across the wrap (offset advances by
     * the capture span). Dropout mode discards packets (a real hole in sensor time);
     * burst mode delays delivery (late-but-complete data), matching the two distinct
     * failure modes the engine handles differently.
     */
    private fun replayFeeder(asset: String, push: (v: Double, ts: Double) -> Unit): Job =
        scope.launch {
            val cap = loadCapture(assets, asset)
            if (cap.packets.isEmpty()) return@launch
            var offset = System.currentTimeMillis() - cap.packets.first().ts0
            val startWall = System.currentTimeMillis()
            while (true) {
                for (p in cap.packets) {
                    val due = p.ts0 + offset
                    val wait = due - System.currentTimeMillis()
                    if (wait > 2) delay(wait.toLong())
                    val elapsedSec = (System.currentTimeMillis() - startWall) / 1000
                    if (dropouts && elapsedSec % 10 >= 8) continue
                    if (bursty && Random.nextDouble() < 0.25) delay(Random.nextLong(300, 1200))
                    p.vals.forEachIndexed { i, v -> push(v, due + i * cap.stepMs) }
                }
                offset += cap.spanMs
            }
        }
}
