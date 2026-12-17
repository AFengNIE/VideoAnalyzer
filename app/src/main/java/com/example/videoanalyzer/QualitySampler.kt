package com.example.videoanalyzer

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.Keep
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ConnectionState { STOPPED, WAITING, CONNECTING, CONNECTED, UNAVAILABLE }

internal fun counterDelta(previous: Long?, current: Long?): Long? =
    if (previous != null && current != null && current >= previous) current - previous else null

internal data class NetworkQuality(
    val state: ConnectionState, val connection: Long, val counts: List<Long?>,
    val increments: List<Long?>, val rttMs: Double?, val receiveMbps: Double?, val bufferMs: Double?
)

internal data class MediaQuality(
    val connection: Long, val container: String?, val videoCodec: String?, val width: Int?,
    val height: Int?, val sourceFps: Double?, val audioCodec: String?, val audioRate: Int?,
    val channels: Int?, val audioState: String?, val underruns: Long?, val decoded: Long?,
    val errors: Long?, val rendered: Long?, val gapMean: Double?, val gapMax: Double?, val longGaps: Long?,
    val decodeFps: Double? = null, val renderFps: Double? = null
)

internal data class QualityEvent(val sequence: Long, val elapsedMs: Long, val wallMs: Long, val kind: String, val detail: String)
internal data class QualitySample(
    val wallMs: Long, val elapsedMs: Long, val network: NetworkQuality, val media: MediaQuality?,
    val relay: RelaySample? = null
)

internal fun networkQuality(raw: DoubleArray?, previous: NetworkQuality?): NetworkQuality {
    val state = when (raw?.getOrNull(0)?.toInt()) {
        0 -> ConnectionState.STOPPED
        1 -> ConnectionState.WAITING
        2 -> ConnectionState.CONNECTED
        3 -> ConnectionState.CONNECTING
        else -> ConnectionState.UNAVAILABLE
    }
    val connection = raw?.getOrNull(1)?.toLong()?.takeIf { state == ConnectionState.CONNECTED } ?: 0
    fun valid(index: Int) = raw?.getOrNull(index)?.takeIf { connection > 0 && it.isFinite() && it >= 0 }
    val counts = (2..5).map { valid(it)?.toLong() }
    val baseline = previous?.takeIf { connection > 0 && it.connection == connection }
    val increments = counts.mapIndexed { i, count -> counterDelta(baseline?.counts?.get(i), count) }
    return NetworkQuality(state, connection, counts, increments, valid(6), valid(7), valid(8))
}

internal object QualitySampler {
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "VideoAnalyzer-Quality") }
    private val main = Handler(Looper.getMainLooper())
    private val queued = AtomicBoolean()
    private val uiPending = AtomicBoolean()
    private var started = false
    private var observer: ((QualitySample) -> Unit)? = null
    @Volatile var latest: QualitySample? = null
        private set
    private var lastEvent = 0L
    private var lastRelayEvent = 0L
    private var wasRelayBusy = false
    private var store: ExperimentStore? = null

    fun start(store: ExperimentStore) {
        if (started) return
        started = true
        this.store = store
        timer.scheduleWithFixedDelay({
            if (queued.compareAndSet(false, true)) {
                SrtListener.sampleQuality { raw ->
                    val elapsed = SystemClock.elapsedRealtime()
                    val wall = System.currentTimeMillis()
                    timer.execute {
                        try {
                            collect(raw, elapsed, wall)
                        } catch (error: Exception) {
                            android.util.Log.e("VideoAnalyzerQuality", "采样失败", error)
                        } finally {
                            queued.set(false)
                        }
                    }
                }
            }
        }, 0, 1, TimeUnit.SECONDS)
    }

    fun observe(callback: ((QualitySample) -> Unit)?) {
        observer = callback
        latest?.let { callback?.invoke(it) }
    }

    private fun collect(raw: DoubleArray?, elapsed: Long, wall: Long) {
        val previous = latest
        val net = networkQuality(raw, previous?.network)
        val connection = net.connection
        val baseline = previous?.takeIf { connection > 0 && it.network.connection == connection }
        val fields = NativeQuality.media()
        val media = if (connection > 0 && fields[0].toLongOrNull() == connection) {
            fun str(i: Int) = fields[i].takeIf { it.isNotEmpty() }
            fun asInt(i: Int) = str(i)?.toIntOrNull()?.takeIf { it > 0 }
            fun asLong(i: Int) = str(i)?.toLongOrNull()?.takeIf { it >= 0 }
            fun asDouble(i: Int) = str(i)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
            val seconds = baseline?.let { (elapsed - it.elapsedMs) / 1000.0 }?.takeIf { it > 0 }
            fun fps(before: Long?, now: Long?): Double? =
                if (seconds != null) counterDelta(before, now)?.div(seconds) else null
            val hasVideo = str(2) != null
            val decoded = asLong(11)?.takeIf { hasVideo }
            val rendered = asLong(13)?.takeIf { hasVideo }
            MediaQuality(connection, str(1), str(2), asInt(3), asInt(4), asDouble(5), str(6),
                asInt(7), asInt(8), str(9), asLong(10), decoded, asLong(12), rendered,
                asDouble(14), asDouble(15), asLong(16)?.takeIf { asDouble(15) != null },
                fps(baseline?.media?.decoded, decoded), fps(baseline?.media?.rendered, rendered))
        } else null
        val events = NativeQuality.events(lastEvent).mapNotNull { row ->
            val parts = row.split('|', limit = 5)
            if (parts.size != 5) null else QualityEvent(parts[0].toLong(), parts[1].toLong(), parts[2].toLong(), parts[3], parts[4])
        }
        lastEvent = events.lastOrNull()?.sequence ?: lastEvent
        val relay = RelayState.latest
        val relayEvents = if (relay.busy || wasRelayBusy) {
            relayEvents(lastRelayEvent).also { lastRelayEvent = it.lastOrNull()?.sequence ?: lastRelayEvent }
        } else emptyList()
        wasRelayBusy = relay.busy
        val sample = QualitySample(wall, elapsed, net, media,
            relay.sample?.takeIf { relay.phase == RelayPhase.RUNNING && elapsed - it.elapsedMs in 0..2500 })
        latest = sample
        store?.accept(sample, (events + relayEvents).sortedBy(QualityEvent::elapsedMs))
        if (uiPending.compareAndSet(false, true)) main.post {
            uiPending.set(false)
            latest?.let { observer?.invoke(it) }
        }
    }
}

@Keep
private object NativeQuality {
    init { System.loadLibrary("videoanalyzer_srt") }
    external fun media(): Array<String>
    external fun events(after: Long): Array<String>
}
