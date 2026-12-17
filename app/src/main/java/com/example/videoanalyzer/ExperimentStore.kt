package com.example.videoanalyzer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun csvLine(vararg cells: Any?): String = cells.joinToString(",") { value ->
    val text = value?.toString() ?: "N/A"
    if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
        "\"" + text.replace("\"", "\"\"") + "\""
    } else text
}

internal data class ExperimentInfo(
    val id: String, val name: String, val status: String, val details: String, val csvNames: List<String>
)

internal class ExperimentStore(private val app: Context) {
    private val root = File(app.filesDir, "VideoAnalyzer/Experiments")
    private val main = Handler(Looper.getMainLooper())
    private val io = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(24)) {
        Thread(it, "VideoAnalyzer-ExperimentIO")
    }
    private val overflow = AtomicBoolean()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    @Volatile var runningId: String? = null
        private set
    @Volatile var startElapsed = 0L
        private set
    @Volatile var lastFailure: String? = null
        private set
    private var active: Run? = null

    private data class Run(val id: String, val meta: JSONObject, val started: Long, val network: BufferedWriter,
        val media: BufferedWriter, val events: BufferedWriter, var endAt: Long? = null, var endWall: Long = 0,
        var completed: ((Result<Unit>) -> Unit)? = null, var relay: BufferedWriter? = null,
        var relayClients: BufferedWriter? = null, var lastRelayElapsed: Long = 0)

    init {
        io.execute {
            root.listFiles()?.filter(File::isDirectory)?.forEach { dir ->
                runCatching {
                    val meta = read(dir.name)
                    if (meta.optString("status") == "recording") {
                        meta.put("status", "interrupted")
                        meta.put("end_time_utc", JSONObject.NULL)
                        eventAppend(dir, "recording_interrupted")
                        write(dir.name, meta)
                    }
                }
            }
        }
    }

    private fun eventAppend(dir: File, kind: String) {
        File(dir, "events.csv").appendText(csvLine(iso(System.currentTimeMillis()), null, kind, null) + "\n")
    }

    private fun iso(ms: Long) = dateFormat.format(Date(ms))
    private fun directory(id: String): File {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        return File(root, id)
    }

    private fun read(id: String): JSONObject =
        JSONObject(AtomicFile(File(directory(id), "session_info.json")).readFully().toString(Charsets.UTF_8))

    private fun write(id: String, meta: JSONObject) {
        val file = AtomicFile(File(directory(id), "session_info.json"))
        val stream = file.startWrite()
        try {
            stream.write(meta.toString(2).toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun list(completed: (Result<List<ExperimentInfo>>) -> Unit) = task(completed) {
        root.listFiles()?.filter(File::isDirectory)?.mapNotNull { dir ->
            runCatching {
                val meta = read(dir.name)
                ExperimentInfo(dir.name, meta.getString("name"), meta.getString("status"), meta.toString(2),
                    allCsvNames.filter { File(dir, it).isFile })
            }.getOrNull()
        }?.sortedByDescending { File(directory(it.id), "session_info.json").lastModified() }.orEmpty()
    }

    fun create(name: String, completed: (Result<String>) -> Unit) = task(completed) {
        val id = UUID.randomUUID().toString()
        check(directory(id).mkdirs()) { "无法创建实验目录" }
        write(id, JSONObject().put("id", id).put("name", name.trim().take(120).ifBlank { "实验 " + id.take(8) })
            .put("status", "created").put("device_model", Build.MODEL).put("android_version", Build.VERSION.RELEASE)
            .put("app_version", app.packageManager.getPackageInfo(app.packageName, 0).versionName)
            .put("created_at_utc", iso(System.currentTimeMillis())))
        id
    }

    fun start(id: String, completed: (Result<Unit>) -> Unit) = task(completed) {
        check(active == null) { "已有正在记录的实验" }
        val meta = read(id)
        check(meta.optString("status") == "created") { "请选择尚未开始的实验" }
        val dir = directory(id)
        val opened = mutableListOf<BufferedWriter>()
        fun log(name: String, columns: String): BufferedWriter =
            File(dir, name).bufferedWriter(Charsets.UTF_8).also { writer ->
                opened += writer
                writer.appendLine(columns)
                writer.flush()
            }
        try {
            val network = log("network_stats.csv", NETWORK_COLUMNS)
            val media = log("media_stats.csv", MEDIA_COLUMNS)
            val events = log("events.csv", EVENT_COLUMNS)
            val started = SystemClock.elapsedRealtime()
            val now = System.currentTimeMillis()
            val run = Run(id, meta, started, network, media, events)
            events.appendLine(csvLine(iso(now), 0, "experiment_started", null))
            events.flush()
            meta.put("status", "recording").put("start_time_utc", iso(now))
            meta.put("start_elapsed_realtime_ms", started)
            updateMetadata(run, QualitySampler.latest)
            write(id, meta)
            lastFailure = null
            overflow.set(false)
            startElapsed = started
            runningId = id
            active = run
        } catch (error: Exception) {
            opened.forEach { runCatching { it.close() } }
            throw error
        }
    }

    fun stop(completed: (Result<Unit>) -> Unit) {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        task<Unit>({ result -> if (result.isFailure) completed(result) }) {
            val run = checkNotNull(active) { "当前没有正在记录的实验" }
            check(run.endAt == null) { "正在停止记录" }
            run.endAt = elapsed
            run.endWall = now
            run.completed = completed
        }
    }

    fun accept(sample: QualitySample, events: List<QualityEvent>) {
        if (runningId == null) return
        try {
            io.execute {
                val run = active ?: return@execute
                if (sample.elapsedMs < run.started) return@execute
                try {
                    if (overflow.getAndSet(false)) throw IOException("存储队列已满，停止记录")
                    val end = run.endAt
                    events.asSequence().filter {
                        it.elapsedMs >= run.started && (end == null || it.elapsedMs <= end)
                    }.forEach { event ->
                        run.events.appendLine(csvLine(iso(event.wallMs), event.elapsedMs - run.started, event.kind, event.detail))
                    }
                    if (end == null || sample.elapsedMs <= end) {
                        updateMetadata(run, sample)
                        writeSample(run, sample)
                    }
                    run.events.flush()
                    if (end != null && sample.elapsedMs >= end) finish(run, null, end, run.endWall)
                } catch (error: Exception) {
                    finish(run, error, sample.elapsedMs, sample.wallMs)
                }
            }
        } catch (_: RejectedExecutionException) {
            overflow.set(true)
        }
    }

    private fun updateMetadata(run: Run, sample: QualitySample?) {
        val net = sample?.network
        if (!run.meta.has("initial_connection_state")) run.meta.put("initial_connection_state", net?.state?.name ?: "UNAVAILABLE")
        run.meta.put("last_connection_state", net?.state?.name ?: "UNAVAILABLE")
        val media = sample?.media ?: return
        fun field(key: String, value: Any?) { if (value != null) run.meta.put(key, value) }
        field("container", media.container)
        field("video_codec", media.videoCodec)
        field("video_width", media.width)
        field("video_height", media.height)
        field("source_fps", media.sourceFps)
        field("audio_codec", media.audioCodec)
        field("audio_rate_hz", media.audioRate)
        field("audio_channels", media.channels)
    }

    private fun writeSample(run: Run, sample: QualitySample) {
        val timestamp = iso(sample.wallMs)
        val elapsed = sample.elapsedMs - run.started
        val net = sample.network
        val counters = (0..3).flatMap { listOf(net.counts[it], net.increments[it]) }.toTypedArray()
        val id = net.connection.takeIf { it > 0 }
        run.network.appendLine(csvLine(timestamp, elapsed, net.state.name, id, *counters,
            net.rttMs, net.receiveMbps, net.bufferMs))
        val media = sample.media
        run.media.appendLine(csvLine(timestamp, elapsed, net.state.name, id, media?.decoded, media?.decodeFps,
            media?.errors, media?.rendered, media?.renderFps, media?.gapMean, media?.gapMax, media?.longGaps,
            media?.audioState, media?.underruns, media?.container, media?.videoCodec, media?.width,
            media?.height, media?.sourceFps, media?.audioCodec, media?.audioRate, media?.channels))
        run.network.flush()
        run.media.flush()
        sample.relay?.takeIf { it.elapsedMs >= run.started && it.elapsedMs > run.lastRelayElapsed }?.let { relay ->
            writeRelay(run, sample, relay)
        }
    }

    private fun relayLog(id: String, file: String, columns: String): BufferedWriter {
        val writer = File(directory(id), file).bufferedWriter(Charsets.UTF_8)
        try {
            writer.appendLine(columns)
            return writer
        } catch (error: Exception) {
            runCatching { writer.close() }
            throw error
        }
    }

    private fun writeRelay(run: Run, sample: QualitySample, relay: RelaySample) {
        val overview = run.relay ?: relayLog(run.id, RELAY_FILE, RELAY_COLUMNS).also { run.relay = it }
        val clients = run.relayClients ?: relayLog(run.id, RELAY_CLIENT_FILE, RELAY_CLIENT_COLUMNS)
            .also { run.relayClients = it }
        val timestamp = iso(sample.wallMs - (sample.elapsedMs - relay.elapsedMs))
        val elapsed = relay.elapsedMs - run.started
        val net = relay.network
        run.meta.put("relay_statistics", true)
        overview.appendLine(csvLine(timestamp, elapsed, relay.uptimeMs,
            if (relay.upstream == null) "WAITING" else "CONNECTED",
            net?.connection?.takeIf { it > 0 }, relay.receivedBytes, relay.receiveMbps,
            net?.rttMs, net?.counts?.getOrNull(0), net?.counts?.getOrNull(1), net?.counts?.getOrNull(2),
            relay.sentBytes, relay.sendMbps,
            relay.clients.size, relay.accepted, relay.dropped, relay.queuedBytes, relay.pssKiB, relay.cpuPercent))
        for (client in relay.clients) clients.appendLine(csvLine(timestamp, elapsed, client.id, client.ip,
            "CONNECTED", client.ageMs, client.sentBytes, client.sendMbps, client.queuedBytes,
            client.rttMs, client.sendLoss, client.sendRetrans, client.sendDrop))
        overview.flush()
        clients.flush()
        run.lastRelayElapsed = relay.elapsedMs
    }

    private fun finish(run: Run, error: Exception?, elapsed: Long, wall: Long) {
        var failure = error
        fun safely(action: () -> Unit) {
            try { action() } catch (err: Exception) { if (failure == null) failure = err }
        }
        safely {
            if (error != null) run.events.appendLine(csvLine(iso(wall), elapsed - run.started, "recording_error", error.javaClass.simpleName))
            run.events.appendLine(csvLine(iso(wall), elapsed - run.started, "experiment_ended", null))
        }
        listOfNotNull(run.network, run.media, run.events, run.relay, run.relayClients)
            .forEach { writer -> safely { writer.close() } }
        safely {
            run.meta.put("status", if (failure == null) "complete" else "error")
                .put("end_time_utc", iso(wall)).put("duration_ms", elapsed - run.started)
            write(run.id, run.meta)
        }
        active = null
        runningId = null
        lastFailure = failure?.message
        run.completed?.let { callback ->
            val result = failure?.let { Result.failure(it) } ?: Result.success(Unit)
            main.post { callback(result) }
        }
    }

    fun export(id: String, name: String, target: Uri, completed: (Result<Unit>) -> Unit) = task(completed) {
        require(name in allCsvNames)
        check(runningId != id) { "请先停止记录" }
        File(directory(id), name).inputStream().use { input ->
            val output = checkNotNull(app.contentResolver.openOutputStream(target, "w"))
            output.use { input.copyTo(it) }
        }
    }

    fun delete(id: String, completed: (Result<Unit>) -> Unit) = task(completed) {
        check(runningId != id) { "请先停止记录" }
        check(directory(id).deleteRecursively()) { "删除实验失败" }
    }

    private fun <T> task(completed: (Result<T>) -> Unit, action: () -> T) {
        try {
            io.execute { val result = runCatching(action); main.post { completed(result) } }
        } catch (error: RejectedExecutionException) {
            completed(Result.failure(error))
        }
    }

    companion object {
        @Volatile private var shared: ExperimentStore? = null

        fun get(context: Context): ExperimentStore = shared ?: synchronized(this) {
            shared ?: ExperimentStore(context.applicationContext).also { shared = it }
        }

        private const val NETWORK_COLUMNS = "timestamp_utc,elapsed_ms,connection_state,connection_id,pktRcvLoss_total,pktRcvLoss_delta,pktRcvRetrans_total,pktRcvRetrans_delta,pktRcvDrop_total,pktRcvDrop_delta,pktSentNAK_total,pktSentNAK_delta,msRTT,mbpsRecvRate,msRcvBuf"
        private const val MEDIA_COLUMNS = "timestamp_utc,elapsed_ms,connection_state,connection_id,decodedFrames,decodeFPS,decodeErrors,renderedFrames,renderFPS,frameIntervalMean_ms,frameIntervalMax_ms,frameIntervals_ge_100ms,audio_state,audio_underruns,container,video_codec,video_width,video_height,sourceFPS,audio_codec,audio_rate_hz,audio_channels"
        private const val EVENT_COLUMNS = "timestamp_utc,elapsed_ms,event,detail"
        val CSV_NAMES = arrayOf("network_stats.csv", "media_stats.csv", "events.csv")
        private const val RELAY_FILE = "relay_stats.csv"
        private const val RELAY_CLIENT_FILE = "relay_clients.csv"
        private val allCsvNames = CSV_NAMES.toList() + listOf(RELAY_FILE, RELAY_CLIENT_FILE)
        private const val RELAY_COLUMNS = "timestamp_utc,elapsed_ms,relay_uptime_ms,upstream_state,upstream_connection_id,rx_bytes,rx_mbps,upstream_rtt_ms,upstream_loss_packets,upstream_retrans_packets,upstream_drop_packets,tx_bytes,tx_mbps,online_clients,accepted_clients,isolated_clients,queue_charge_bytes,process_pss_kib,process_cpu_percent"
        private const val RELAY_CLIENT_COLUMNS = "timestamp_utc,elapsed_ms,client_id,client_ipv4,state,connection_uptime_ms,tx_bytes,tx_mbps,queued_bytes,rtt_ms,send_loss_packets,send_retrans_packets,send_drop_packets"
    }
}
