package com.example.auroratv

/** Pure seek policy shared by remote control and tests. */
internal object PlaybackSeek {
    const val STEP_MS = 10_000L
    fun target(positionMs: Long, deltaMs: Long, durationMs: Long): Long {
        val position = positionMs.coerceAtLeast(0L)
        val shifted = if (deltaMs > 0 && position > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE else position + deltaMs
        val maximum = if (durationMs > 0) durationMs else Long.MAX_VALUE
        return shifted.coerceIn(0L, maximum)
    }
}
