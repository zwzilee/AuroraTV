package com.example.auroratv

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSeekTest {
    @Test fun rewindStopsAtZero() { assertEquals(0L, PlaybackSeek.target(4_000, -10_000, 60_000)) }
    @Test fun forwardStopsAtDuration() { assertEquals(60_000L, PlaybackSeek.target(58_000, 10_000, 60_000)) }
    @Test fun unknownDurationStillAllowsSeek() { assertEquals(15_000L, PlaybackSeek.target(5_000, 10_000, -1)) }
    @Test fun forwardDoesNotOverflow() { assertEquals(Long.MAX_VALUE, PlaybackSeek.target(Long.MAX_VALUE - 5, 10_000, -1)) }
}
