package com.example.videoanalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayRateTest {
    @Test fun throughputUsesElapsedTimeAndDecimalMegabits() {
        assertEquals(4.0, relayRate(5000L, 255000L, 500L)!!, 0.0001)
        assertEquals(0.0, relayRate(7, 7, 1000)!!, 0.0001)
    }

    @Test fun newOrResetCountersHaveNoRateYet() {
        assertNull(relayRate(null, 28L, 1000L))
        assertNull(relayRate(500L, 2L, 1000L))
        assertNull(relayRate(1L, 25L, 0L))
    }
}
