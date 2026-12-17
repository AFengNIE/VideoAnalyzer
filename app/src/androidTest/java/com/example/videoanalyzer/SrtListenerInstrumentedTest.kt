package com.example.videoanalyzer

import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.net.InetAddress
import java.net.DatagramSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class SrtListenerInstrumentedTest {
    @Test
    fun readsVersionAndCanListenStopAndRebind() {
        assertEquals("1.5.7", await(SrtListener::getVersion))
        try {
            repeat(2) {
                await { SrtListener.start(ADDRESS, PORT, it) }
                assertTrue("LibSRT threads did not start", nativeSrtThreads().isNotEmpty())
                try {
                    withUdpPortBound {}
                    fail("The SRT listener did not claim UDP $PORT")
                } catch (error: ErrnoException) {
                    assertEquals(OsConstants.EADDRINUSE, error.errno)
                }
                await(SrtListener::stop)
                withUdpPortBound {}
                assertWorkersExit()
            }
        } finally {
            await(SrtListener::stop)
        }
    }

    @Test
    fun returnsBindErrorAndCanStartAfterPortIsReleased() {
        try {
            withUdpPortBound {
                try {
                    await { SrtListener.start(ADDRESS, PORT, it) }
                    fail("Listening should fail while UDP $PORT is occupied")
                } catch (error: SrtException) {
                    assertEquals("srt_bind", error.operation)
                    assertTrue(error.code > 0)
                    assertTrue(error.details.isNotBlank())
                }
            }
            await { SrtListener.start(ADDRESS, PORT, it) }
        } finally {
            await(SrtListener::stop)
        }
        withUdpPortBound {}
    }

    @Test
    fun callerConnectsToRelayAndIgnoresStopFromAnotherOwner() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = DatagramSocket(0, loopback).use { it.localPort }
        val owner = Any()
        val accepted = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        assertNull(NativeRelay.start(loopback.hostAddress!!, port))
        try {
            await { completed ->
                SrtListener.startCaller(loopback.hostAddress!!, port, 120, completed,
                    onStats = { if (it.callerAddress == loopback.hostAddress) accepted.countDown() },
                    onFailure = { failure.set(it); accepted.countDown() }, owner = owner)
            }
            assertTrue("SRT Caller did not finish connecting", accepted.await(6, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertTrue("Output Listener did not report the client", NativeRelay.snapshot().size > 1)
            await { SrtListener.stop(Any(), it) }
            val sample = await<DoubleArray?> { done ->
                SrtListener.sampleQuality { done(Result.success(it)) }
            }
            assertEquals(2.0, checkNotNull(sample)[0], 0.0)
        } finally {
            await { SrtListener.stop(owner, it) }
            NativeRelay.stop()
        }
        assertWorkersExit()
    }

    private fun withUdpPortBound(action: () -> Unit) {
        val socket = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP)
        try {
            Os.bind(socket, InetAddress.getByName(ADDRESS), PORT)
            action()
        } finally {
            Os.close(socket)
        }
    }

    private fun assertWorkersExit() {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        do {
            val javaWorker = Thread.getAllStackTraces().keys.any {
                it.name == "VideoAnalyzer-SRT" && it.isAlive
            }
            if (!javaWorker && nativeSrtThreads().isEmpty()) return
            Thread.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("The SRT listener left a Java or LibSRT worker running")
    }

    private fun nativeSrtThreads(): List<String> =
        checkNotNull(File("/proc/self/task").listFiles()).mapNotNull { task ->
            try {
                File(task, "comm").readText().trim().takeIf { it.startsWith("SRT:") }
            } catch (_: FileNotFoundException) {
                // A thread can exit between listing its task directory and reading its name.
                null
            }
        }

    private fun <T> await(submit: ((Result<T>) -> Unit) -> Unit): T {
        val finished = CountDownLatch(1)
        val result = AtomicReference<Result<T>>()
        submit {
            result.set(it)
            finished.countDown()
        }
        assertTrue("SRT operation did not finish", finished.await(10, TimeUnit.SECONDS))
        return checkNotNull(result.get()).getOrThrow()
    }

    private companion object {
        const val ADDRESS = "0.0.0.0"
        const val PORT = 8890
    }
}
