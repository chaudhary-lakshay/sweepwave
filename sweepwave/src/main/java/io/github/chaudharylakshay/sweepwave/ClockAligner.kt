package io.github.chaudharylakshay.sweepwave

import android.util.Log
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 *
 * Instead of the broken formula in TimestampUtils.getFormattedTimeWithEpochTime,this class applies
 * a uniform offset calibration for ALL waveform streams.
 *
 * Algorithm:
 *   1. On the first packet for a given (sensorType, paramName) pair,
 *      compute: offset = System.currentTimeMillis() - sensorTimestamp
 *   2. For all subsequent packets, reuse the same offset.
 *   3. calibratedMillis = sensorTimestamp + offset
 *
 * This is format-agnostic — it doesn't care what epoch the sensor uses internally.
 */
object ClockAligner {

    /** Verbose anchor/reset logging. */
    var DEBUG_LOG = false

    // Max ms of offset correction per second of wall time (see slew comment in alignStream).
    private const val MAX_SLEW_MS_PER_SEC = 2.0

    // Backward sensor-timestamp step that counts as a GENUINE discontinuity (sensor reboot /
    // reconnect / clock reset) and so justifies a hard re-anchor. Below it, a backward step is
    // packet REORDERING inside a BLE burst — common under load — and must be slewed through, not
    // re-anchored: a hard re-anchor slams the offset (bypassing the 2 ms/s slew cap), which yanks
    // calibrated time and shows up downstream as a sweep-phase jump (SWEEPWAVE_LAT: RE-ANCHOR
    // backstep=226ms, then FALSE-WRAP interval=8399ms — an early wrap that drops the sweep tail).
    // Real reorder jitter is well under one packet (~250ms); a reboot resets the clock by seconds.
    // TUNING KNOB.
    private const val REANCHOR_BACKSTEP_MS = 1000.0

    private data class CalibrationState(
        val lastTimestamp: Double,
        val offset: Double,
        val lastWallMs: Double
    )

    // Key = (String, paramName) → separate calibration per stream
    private val calibrationMap = mutableMapOf<Pair<String, String>, CalibrationState>()

    /**
     * Calibrate a raw sensor timestamp and return only the calibrated wall-clock millis as Double.
     * Used by waveform rendering to get per-sample calibrated timestamps without string formatting overhead.
     *
     * @param sensorTimestamp The raw timestamp from the sensor SDK (dataPackage.timestamp)
     * @param sensorType     The sensor type (CHEST, LIMB, etc.)
     * @param paramName      The stream identifier ("ECG", "RESP", "PPG", etc.)
     * @return Calibrated wall-clock timestamp in milliseconds (Double for sub-ms precision)
     */
    @Synchronized
    fun alignStream(sensorTimestamp: Double, sensorType: String, paramName: String): Double {
        val key = Pair(sensorType, paramName)
        val existing = calibrationMap[key]
        val now = System.currentTimeMillis().toDouble()

        // Raw lateness = (true offset) + (delivery delay). Delivery delay is never negative, so the
        // MINIMUM raw lateness is the best available estimate of the true offset (NTP's minimum
        // filter). Anchoring on a SINGLE packet (what the original code did) permanently bakes that
        // one packet's delivery delay into the offset: an unlucky late first packet left calibrated
        // time running seconds AHEAD of wall clock forever (SWEEPWAVE_LAT med=-2514ms), which the
        // drain gate turns into seconds of extra display lag plus an unbounded backlog (q=1294 ≈ 5 s
        // of ECG). The 2 ms/s slew cannot walk that out (~21 min for 2.5 s).
        val rawLateness = now - sensorTimestamp

        // Re-anchor ONLY on a genuine discontinuity (first packet, or a backward sensor-clock jump
        // larger than REANCHOR_BACKSTEP_MS = reboot / reconnect / clock reset). A smaller backward
        // step is packet REORDERING inside a BLE burst — routine under load — and must not
        // re-anchor: the original code re-anchored on ANY backward step, bypassing the slew cap on
        // every reordered packet and yanking calibrated time (RE-ANCHOR backstep=226ms → sweep jump).
        val isDiscontinuity = existing != null &&
            (existing.lastTimestamp - sensorTimestamp) > REANCHOR_BACKSTEP_MS

        if (existing == null || isDiscontinuity) {
            if (DEBUG_LOG) {
                Log.d("TSCalibrator", "Anchor $sensorType/$paramName: offset=$rawLateness (sensorTs=$sensorTimestamp)")
            }
            calibrationMap[key] = CalibrationState(sensorTimestamp, rawLateness, now)
            return sensorTimestamp + rawLateness
        }

        // Running minimum with a slow upward leak.
        //  - LOWER lateness than the current offset is strictly better evidence of the true offset
        //    (delivery delay cannot be negative) ⇒ adopt it immediately. calTs steps back; the
        //    monotonic render clock in SweepStream absorbs that without wiping/overlapping.
        //  - HIGHER lateness carries NO information — it is just this packet's delivery delay — so
        //    it must never raise the offset beyond the slow drift-tracking rate. Sensor clocks do
        //    drift vs the tablet (measured −66..−210 ms/h per stream), so the offset must be allowed
        //    to creep, capped at MAX_SLEW_MS_PER_SEC (far above real drift ~0.06 ms/s, far below
        //    delivery jitter) and never past the current observation.
        // This is robust to sustained bad delivery BY CONSTRUCTION: a stalled stretch simply fails
        // to lower the offset. A windowed-minimum snap was tried instead and oscillated — a window
        // containing only late packets snapped the offset UP and jumped the timeline forward
        // (Resp FALSE-WRAP interval=610ms).
        val dtSec = ((now - existing.lastWallMs) / 1000.0).coerceAtLeast(0.0)
        val offset = if (rawLateness < existing.offset) {
            rawLateness
        } else {
            minOf(existing.offset + MAX_SLEW_MS_PER_SEC * dtSec, rawLateness)
        }

        // Keep the discontinuity baseline monotonic: a reordered packet must not lower
        // lastTimestamp, or the NEXT in-order packet reads as a forward jump and the one after it
        // as a backward one — manufacturing the very backsteps this filters out.
        val newLastTimestamp = maxOf(existing.lastTimestamp, sensorTimestamp)

        calibrationMap[key] = CalibrationState(newLastTimestamp, offset, now)
        return sensorTimestamp + offset
    }

    /**
     * Calibrate a raw sensor timestamp into a wall-clock (formatted string, epoch millis) pair.
     *
     * @param sensorTimestamp The raw timestamp from the sensor SDK (dataPackage.timestamp)
     * @param sensorType     The sensor type (CHEST, LIMB, etc.)
     * @param paramName      The stream identifier ("ECG", "RESP", "PPG", etc.)
     * @return Pair of (ISO-8601 formatted timestamp string, epoch millis)
     */
    @Synchronized
    fun align(sensorTimestamp: Double, sensorType: String, paramName: String): Pair<String, Long> {
        val calibratedMs = alignStream(sensorTimestamp, sensorType, paramName)
        val calibratedMillis = calibratedMs.toLong()
        val formatted = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(calibratedMillis),
            java.time.ZoneId.systemDefault()
        ).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

        return Pair(formatted, calibratedMillis)
    }

    /**
     * Reset calibration for a specific sensor type.
     * Call this when a sensor disconnects so offsets are recalculated on reconnection.
     */
    @Synchronized
    fun resetSource(sensorType: String) {
        val keysToRemove = calibrationMap.keys.filter { it.first == sensorType }
        keysToRemove.forEach { calibrationMap.remove(it) }
        if (DEBUG_LOG && keysToRemove.isNotEmpty()) {
            Log.d("TSCalibrator", "Reset ${keysToRemove.size} calibration entries for $sensorType")
        }
    }

    /**
     * Reset all calibration data. Call on full teardown.
     */
    @Synchronized
    fun reset() {
        calibrationMap.clear()
        if (DEBUG_LOG) {
            Log.d("TSCalibrator", "All calibration data reset")
        }
    }
}
