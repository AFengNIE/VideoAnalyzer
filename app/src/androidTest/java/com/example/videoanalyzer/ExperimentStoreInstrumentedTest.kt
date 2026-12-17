package com.example.videoanalyzer

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ExperimentStoreInstrumentedTest {
    @Test fun createsRecordsExportsAndDeletesAnExperiment() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val store = ExperimentStore(app)
        val id = await { store.create("Instrumentation", it) }
        val exported = File.createTempFile("experiment", ".csv", app.cacheDir)
        val dir = File(app.filesDir, "VideoAnalyzer/Experiments/$id")
        try {
            await<Unit> { store.start(id, it) }
            val elapsed = SystemClock.elapsedRealtime()
            val wall = System.currentTimeMillis()
            val waiting = networkQuality(doubleArrayOf(1.0, 0.0), null)
            store.accept(QualitySample(wall, elapsed, waiting, null),
                listOf(QualityEvent(1, elapsed, wall, "caller_disconnected", "1")))
            await<Unit> { done ->
                store.stop(done)
                store.accept(QualitySample(System.currentTimeMillis(), SystemClock.elapsedRealtime() + 1, waiting, null),
                    emptyList())
            }
            val events = File(dir, "events.csv").readText()
            assertTrue(events.contains("experiment_started"))
            assertTrue(events.contains("caller_disconnected"))
            assertTrue(events.contains("experiment_ended"))
            val stored = await<List<ExperimentInfo>> { store.list(it) }.first { it.id == id }
            assertEquals("complete", stored.status)
            await<Unit> { store.export(id, "network_stats.csv", Uri.fromFile(exported), it) }
            val lines = exported.readLines()
            assertTrue(lines.first().contains("pktRcvDrop_total"))
            assertTrue(lines.drop(1).any { it.contains(",WAITING,N/A,N/A,") })
        } finally {
            if (store.runningId == id) await<Unit> { done ->
                store.stop(done)
                store.accept(QualitySample(System.currentTimeMillis(), SystemClock.elapsedRealtime() + 1,
                    networkQuality(null, null), null), emptyList())
            }
            await<Unit> { store.delete(id, it) }
            exported.delete()
        }
        assertTrue(!dir.exists())
    }

    private fun <T> await(action: ((Result<T>) -> Unit) -> Unit): T {
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<T>>()
        action { result.set(it); done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        return checkNotNull(result.get()).getOrThrow()
    }
}
