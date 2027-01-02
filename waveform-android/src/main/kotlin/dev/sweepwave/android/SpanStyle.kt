package dev.sweepwave.android

import android.graphics.Color
import dev.sweepwave.poc.api.SampleQuality

/** Band colours and labels for no-data spans. Distinct from the three trace colours; no red, it reads as an alarm. */
object SpanStyle {
    fun color(kind: SampleQuality): Int = when (kind) {
        SampleQuality.MISSING -> Color.rgb(154, 160, 168)   // grey
        SampleQuality.INVALID -> Color.rgb(224, 90, 150)    // pink
        SampleQuality.SATURATED -> Color.rgb(176, 120, 240) // violet
        SampleQuality.WARMUP -> Color.rgb(72, 118, 230)     // blue
        SampleQuality.VALID -> Color.rgb(154, 160, 168)     // unused; spans never hold VALID
    }
    fun label(kind: SampleQuality): String = when (kind) {
        SampleQuality.MISSING -> "MISSING"
        SampleQuality.INVALID -> "INVALID"
        SampleQuality.SATURATED -> "SATURATED"
        SampleQuality.WARMUP -> "SETTLING"
        SampleQuality.VALID -> ""
    }
    /** Clip mark colour: drawn samples beyond an axis limit are cut at the edge. */
    val CLIP: Int = Color.rgb(245, 248, 252) // white
    const val CLIP_LABEL = "Beyond axis"
}