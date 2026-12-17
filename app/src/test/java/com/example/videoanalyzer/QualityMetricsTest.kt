package com.example.videoanalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class QualityMetricsTest {
    @Test fun previewReservesControlsInPortraitAndSplitsWideWindows() {
        assertFalse(useSplitPreview(320, 480))
        assertFalse(useSplitPreview(360, 220))
        assertFalse(useSplitPreview(412, 915))
        assertTrue(useSplitPreview(480, 320))
        assertTrue(useSplitPreview(915, 412))
        assertFalse(useSplitPreview(915, 0))
    }

    @Test fun processCpuIsNotClampedToOneCore() {
        assertEquals(150.0, processCpuPercent(100L, 1600L, 1000L)!!, 0.001)
        assertEquals(0.0, processCpuPercent(100L, 100L, 500L)!!, 0.001)
        assertNull(processCpuPercent(null, 10, 100))
        assertNull(processCpuPercent(100, 90, 100))
        assertNull(processCpuPercent(100, 150, 0))
    }

    @Test fun addressClipboardUsesACompleteEndpointOnlyWhenReady() {
        assertEquals("srt://192.0.2.11:8890", srtUrl("192.0.2.11", 8890))
        assertEquals("srt://192.0.2.11:65535", srtUrl("192.0.2.11", 65535))
        assertNull(srtUrl(null, 8890))
        assertNull(srtUrl("0.0.0.0", 8890))
        assertNull(srtUrl("192.0.2.11", 0))
        assertNull(srtUrl("192.0.2.11", 65536))
        assertNull(srtUrl("192.0.2.11", null))
    }

    @Test fun counterDeltaKeepsZeroAndRejectsCounterRollback() {
        assertEquals(0L, counterDelta(7, 7))
        assertEquals(3L, counterDelta(7, 10))
        assertNull(counterDelta(10, 1))
        assertNull(counterDelta(null, 1))
        assertNull(counterDelta(1, null))
    }

    @Test fun csvPreservesUnavailableAndEscapesData() {
        assertEquals("N/A,0,\"codec,variant\",\"say \"\"hi\"\"\"", csvLine(null, 0, "codec,variant", "say \"hi\""))
        assertEquals("\"two\nlines\"", csvLine("two\nlines"))
    }

    @Test fun networkCountersDoNotCarryAcrossConnectionsOrDisconnection() {
        val before = networkQuality(doubleArrayOf(2.0, 1.0, 4.0, 2.0, 1.0, 7.0, 3.0, 5.0, 10.0), null)
        val after = doubleArrayOf(2.0, 1.0, 9.0, 5.0, 1.0, 11.0, 7.0, 4.0, 20.0)
        assertEquals(listOf(5L, 3L, 0L, 4L), networkQuality(after, before).increments)
        after[1] = 2.0
        assertTrue(networkQuality(after, before).increments.all { it == null })
        after[0] = 1.0
        val disconnected = networkQuality(after, before)
        assertEquals(ConnectionState.WAITING, disconnected.state)
        assertTrue(disconnected.counts.all { it == null })
        assertNull(disconnected.receiveMbps)
    }

    @Test fun wifiAddressFilterAcceptsOnlyUsableIpv4() {
        assertTrue(wifiIpv4(InetAddress.getByName("192.0.2.10")))
        for (address in listOf("127.0.0.1", "0.0.0.0", "169.254.5.1", "224.0.0.1", "fe80::1", "255.255.255.255")) {
            assertFalse(address, wifiIpv4(InetAddress.getByName(address)))
        }
    }
}
