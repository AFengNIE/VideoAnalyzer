package com.example.videoanalyzer

import android.os.Handler
import android.os.Looper
import androidx.annotation.Keep

@Keep
internal object NativeRelay {
    init { System.loadLibrary("videoanalyzer_srt") }
    external fun start(address: String, port: Int, network: Long = 0,
        capture: String? = null, peer: String? = null): String?
    external fun stop()
    external fun setPreview(enabled: Boolean)
    external fun setAudioEnabled(enabled: Boolean)
    external fun snapshot(): Array<String>
    external fun disconnect(clientId: Long)
    external fun events(after: Long): Array<String>
}

internal enum class RelayPhase { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

internal data class RelayConfig(val inputPort: Int = 8890, val outputPort: Int = 8891,
    val preview: Boolean = false, val audio: Boolean = true)

internal data class RelayClient(
    val id: Long, val ip: String, val ageMs: Long, val sentBytes: Long, val queuedBytes: Long,
    val rttMs: Double?, val sendLoss: Long?, val sendRetrans: Long?, val sendDrop: Long?,
    val sendMbps: Double? = null
)

internal data class RelaySample(
    val elapsedMs: Long, val uptimeMs: Long, val receivedBytes: Long, val receiveMbps: Double?,
    val sentBytes: Long, val sendMbps: Double?, val queuedBytes: Long, val pssKiB: Int?,
    val cpuPercent: Double?, val upstream: String?, val upstreamSince: Long?,
    val network: NetworkQuality?, val clients: List<RelayClient>, val accepted: Long, val dropped: Long
)

internal data class RelayStatus(
    val phase: RelayPhase = RelayPhase.STOPPED, val config: RelayConfig = RelayConfig(),
    val sample: RelaySample? = null, val events: List<QualityEvent> = emptyList(), val error: String? = null
) {
    val busy: Boolean get() = phase in setOf(RelayPhase.STARTING, RelayPhase.RUNNING, RelayPhase.STOPPING)
}

internal object RelayState {
    private val main = Handler(Looper.getMainLooper())
    private val observers = LinkedHashSet<(RelayStatus) -> Unit>()
    @Volatile var latest = RelayStatus()
        private set

    fun show(status: RelayStatus) {
        check(Looper.myLooper() == main.looper)
        latest = status
        observers.toList().forEach { it(status) }
    }

    fun add(observer: (RelayStatus) -> Unit) {
        observers.add(observer)
        observer(latest)
    }

    fun remove(observer: (RelayStatus) -> Unit) { observers.remove(observer) }
}

internal fun relayEvents(after: Long): List<QualityEvent> = NativeRelay.events(after).mapNotNull { row ->
    val cells = row.split('|', limit = 5)
    if (cells.size != 5) return@mapNotNull null
    QualityEvent(cells[0].toLongOrNull() ?: return@mapNotNull null,
        cells[1].toLongOrNull() ?: return@mapNotNull null,
        cells[2].toLongOrNull() ?: return@mapNotNull null, cells[3], cells[4])
}

// Sum of all threads' CPU time. Two fully occupied cores yield 200%.
internal fun processCpuPercent(previous: Long?, current: Long, intervalMs: Long): Double? =
    if (intervalMs > 0) counterDelta(previous, current)?.let { it * 100.0 / intervalMs } else null

internal fun relayRate(previous: Long?, current: Long, intervalMs: Long): Double? =
    if (intervalMs > 0) counterDelta(previous, current)?.let { it * 8.0 / intervalMs / 1000.0 } else null
