package com.example.videoanalyzer

import android.content.Context

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Keep
internal class SrtException(
    val code: Int,
    val operation: String,
    val details: String
) : Exception("$operation (SRT $code) $details")

@Keep
internal data class SrtStats(
    val callerAddress: String,
    val callerPort: Int,
    val streamIdLength: Int,
    val messages: Long,
    val bytes: Long
)

internal object SrtListener {
    private const val TAG = "VideoAnalyzerSrt"
    private const val REPORT_INTERVAL_MS = 250L
    private val main = Handler(Looper.getMainLooper())

    // Serialize the LibSRT lifetime. The worker exits after the queue goes idle.
    private val worker = ThreadPoolExecutor(
        0, 1, 250, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
    ) { task -> Thread(task, "VideoAnalyzer-SRT") }
    @Volatile private var activeSession: ReceiveSession? = null

    private class ReceiveSession(
        val owner: Any?,
        val onStats: (SrtStats) -> Unit,
        val onFailure: (Throwable) -> Unit
    ) {
        var nextReport = 0L
        var lastStats: SrtStats? = null
    }

    fun getVersion(completed: (Result<String>) -> Unit) = submit(completed) {
        versionString()
    }

    fun start(
        address: String,
        port: Int,
        completed: (Result<Unit>) -> Unit,
        onStats: (SrtStats) -> Unit = {},
        onFailure: (Throwable) -> Unit = {},
        owner: Any? = null,
        context: Context? = null
    ) = submit(completed) {
        check(activeSession == null) { "已有 SRT 接收或中继任务" }
        NativeSrt.configureCapture(DiagnosticCapture.read(context)?.directory?.path)
        NativeSrt.start(address, port, RelayWifi.networkHandle(context, address))
        scheduleReceive(owner, onStats, onFailure)
        Unit
    }

    fun startCaller(
        address: String,
        port: Int,
        latencyMs: Int?,
        completed: (Result<Unit>) -> Unit,
        onStats: (SrtStats) -> Unit = {},
        onFailure: (Throwable) -> Unit = {},
        owner: Any? = null,
        context: Context? = null
    ) = submit(completed) {
        check(activeSession == null) { "已有 SRT 接收或中继任务" }
        NativeSrt.configureCapture(DiagnosticCapture.read(context)?.directory?.path)
        NativeSrt.startCaller(address, port, latencyMs ?: -1,
            RelayWifi.networkHandle(context, address, caller = true))
        scheduleReceive(owner, onStats, onFailure)
        Unit
    }

    private fun scheduleReceive(owner: Any?, onStats: (SrtStats) -> Unit, onFailure: (Throwable) -> Unit) {
        val session = ReceiveSession(owner, onStats, onFailure)
        activeSession = session
        worker.execute { receive(session) }
    }

    fun isInUseByOther(owner: Any): Boolean = activeSession?.let { it.owner !== owner } ?: false

    fun stop(completed: (Result<Unit>) -> Unit) = stop(null, completed)

    fun stop(owner: Any?, completed: (Result<Unit>) -> Unit) = submit(completed) {
        val session = activeSession
        if (session != null && session.owner === owner) stopNative()
    }

    // The sampler schedules this at 1 Hz. Read on the socket owner to serialize with srt_close.
    fun sampleQuality(completed: (DoubleArray?) -> Unit) {
        worker.execute { completed(runCatching { NativeSrt.quality() }.getOrNull()) }
    }

    private fun stopNative() {
        activeSession = null
        NativeSrt.stop()
    }

    private fun receive(session: ReceiveSession) {
        if (activeSession !== session) return
        try {
            NativeSrt.poll()
            val now = SystemClock.elapsedRealtime()
            if (now >= session.nextReport) {
                session.nextReport = now + REPORT_INTERVAL_MS
                val stats = NativeSrt.snapshot()
                if (stats != session.lastStats) {
                    session.lastStats = stats
                    main.post { session.onStats(stats) }
                }
            }
        } catch (error: Exception) {
            runCatching(::stopNative).exceptionOrNull()?.let(error::addSuppressed)
            Log.e(TAG, "SRT receive loop stopped", error)
            main.post { session.onFailure(error) }
            return
        }
        // Requeue behind any pending stop so socket operations stay serialized.
        worker.execute { receive(session) }
    }

    private fun versionString(): String {
        val version = NativeSrt.version()
        val major = (version ushr 16) and 0xff
        val minor = (version ushr 8) and 0xff
        val patch = version and 0xff
        return "$major.$minor.$patch"
    }

    private fun <T> submit(completed: (Result<T>) -> Unit, action: () -> T) {
        worker.execute {
            val result = runCatching(action)
            result.exceptionOrNull()?.let { Log.e(TAG, it.message ?: "SRT operation failed") }
            main.post { completed(result) }
        }
    }
}

@Keep
private object NativeSrt {
    init {
        System.loadLibrary("videoanalyzer_srt")
    }

    external fun version(): Int
    external fun start(address: String, port: Int, network: Long)
    external fun configureCapture(path: String?)
    external fun startCaller(address: String, port: Int, latencyMs: Int, network: Long)
    external fun poll()
    external fun snapshot(): SrtStats
    external fun quality(): DoubleArray
    external fun stop(): Boolean
}
