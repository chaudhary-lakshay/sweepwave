package io.github.chaudharylakshay.sweepwave.demo

import android.content.res.AssetManager

/** One captured BLE packet: calibrated timestamp of its first sample + the samples. */
class CapPacket(val ts0: Double, val vals: DoubleArray)

/** A parsed .cap asset: real sensor data logged from the bedside app (WAVE_CAP lines). */
class Capture(val rateHz: Int, val packets: List<CapPacket>) {
    val stepMs: Double get() = 1000.0 / rateHz

    /** Capture span including the last packet's own duration — the loop period. */
    val spanMs: Double
        get() {
            if (packets.isEmpty()) return 0.0
            val last = packets.last()
            return last.ts0 + last.vals.size * stepMs - packets.first().ts0
        }
}

/**
 * Parses a .cap asset: first line `rate=<hz>`, then one packet per line as
 * `<ts0>;<v1,v2,...>` with ts0 in calibrated epoch millis (full Double precision).
 */
fun loadCapture(assets: AssetManager, name: String): Capture {
    assets.open(name).bufferedReader().useLines { lines ->
        var rate = 0
        val packets = ArrayList<CapPacket>()
        for (line in lines) {
            if (line.startsWith("rate=")) {
                rate = line.removePrefix("rate=").trim().toInt()
                continue
            }
            val semi = line.indexOf(';')
            if (semi <= 0) continue
            val ts0 = line.substring(0, semi).toDoubleOrNull() ?: continue
            val vals = line.substring(semi + 1).split(',')
                .mapNotNull { it.toDoubleOrNull() }.toDoubleArray()
            if (vals.isNotEmpty()) packets.add(CapPacket(ts0, vals))
        }
        return Capture(rate, packets)
    }
}
