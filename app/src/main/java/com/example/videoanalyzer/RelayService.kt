package com.example.videoanalyzer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class RelayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, LinkedBlockingQueue()) {
        Thread(it, "SRT relay controller")
    }
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiRequest: ConnectivityManager.NetworkCallback? = null
    private var input: SrtStats? = null
    private var upstreamSince: Long? = null
    private var lastEvent = 0L
    private var lastCpuTime = 0L
    private var pssKiB: Int? = null
    private var lastMemoryAt = 0L
    private var notificationText = ""
    private var started = false
    private var draining = false
    private var finished = false
    private val tick = Runnable { tick() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> if (started) close(null) else stopSelf(startId)
            ACTION_START -> if (!started && !finished) open()
            else -> if (!started) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun open() {
        started = true
        instance = this
        val state = RelayState.latest
        val config = state.config
        if (state.phase != RelayPhase.STARTING) {
            close("请从应用界面启动中继")
            return
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "SRT 中继",
                    NotificationManager.IMPORTANCE_LOW))
            }
            ServiceCompat.startForeground(this, NOTIFICATION,
                notification("正在启动中继"), if (Build.VERSION.SDK_INT >= 29)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
            acquireNetworkResources()
        } catch (error: Exception) {
            close("无法启动前台中继 · " + (error.message ?: error.javaClass.simpleName))
            return
        }

        QualitySampler.start(ExperimentStore.get(applicationContext))
        worker.execute {
            val failure = runCatching {
                lastEvent = relayEvents(0).lastOrNull()?.sequence ?: 0
                val capture = DiagnosticCapture.read(this)
                NativeRelay.start(BIND_ADDRESS, config.outputPort,
                    RelayWifi.networkHandle(this, BIND_ADDRESS),
                    capture?.directory?.resolve("relay-sent.ts")?.path, capture?.peer)?.let { error(it) }
                NativeRelay.setAudioEnabled(config.audio)
                NativeRelay.setPreview(config.preview)
            }.exceptionOrNull()
            main.post {
                if (!draining) {
                    if (failure == null) startUpstream(config)
                    else close("输出监听启动失败 · " + failure.message)
                }
            }
        }
    }

    private fun startUpstream(config: RelayConfig) {
        SrtListener.start(BIND_ADDRESS, config.inputPort, completed = { result ->
            if (!draining) {
                result.fold(onSuccess = {
                    RelayState.show(RelayState.latest.copy(phase = RelayPhase.RUNNING))
                    tick()
                }, onFailure = { close("输入监听启动失败 · " + it.message) })
            }
        }, onStats = { next ->
            if (!draining) {
                if (next.callerAddress.isEmpty()) upstreamSince = null
                else if (input?.callerAddress != next.callerAddress || input?.callerPort != next.callerPort)
                    upstreamSince = SystemClock.elapsedRealtime()
                input = next
            }
        }, onFailure = { close("上游接收失败 · " + it.message) }, owner = this, context = applicationContext)
    }

    private fun tick() {
        if (draining) return
        val current = RelayState.latest
        val previous = current.sample
        val inputBytes = input?.bytes ?: 0
        val upstream = input?.callerAddress?.takeIf { it.isNotEmpty() }
        val upstreamStarted = upstreamSince
        worker.execute {
            val result = runCatching {
                val raw = NativeRelay.snapshot()
                val summary = raw.firstOrNull()?.split('|') ?: error("无法读取中继状态")
                check(summary.size >= 7 && summary[0] == "1") { "输出监听已退出" }
                val now = SystemClock.elapsedRealtime()
                val interval = previous?.let { now - it.elapsedMs } ?: 0L
                val sent = summary[3].toLong()
                val clients = raw.drop(1).mapNotNull { row ->
                    val fields = row.split('|')
                    if (fields.size < 9) return@mapNotNull null
                    val id = fields[0].toLongOrNull() ?: return@mapNotNull null
                    val clientBytes = fields[3].toLongOrNull() ?: return@mapNotNull null
                    val clientPrevious = previous?.clients?.find { it.id == id }
                    RelayClient(id, fields[1], fields[2].toLong(), clientBytes, fields[4].toLong(),
                        fields[5].toDoubleOrNull(), fields[6].toLongOrNull(), fields[7].toLongOrNull(),
                        fields[8].toLongOrNull(), relayRate(clientPrevious?.sentBytes, clientBytes, interval))
                }
                val cpuTime = Process.getElapsedCpuTime()
                val cpuPercent = processCpuPercent(lastCpuTime, cpuTime, interval)
                lastCpuTime = cpuTime
                if (pssKiB == null || now - lastMemoryAt >= 5000) {
                    val info = Debug.MemoryInfo()
                    Debug.getMemoryInfo(info)
                    pssKiB = info.totalPss
                    lastMemoryAt = now
                }
                val network = QualitySampler.latest?.takeIf { now - it.elapsedMs in 0..2500 }?.network
                    ?.takeIf { (upstream != null) == (it.state == ConnectionState.CONNECTED) }
                val next = RelaySample(now, summary[1].toLong(), inputBytes,
                    relayRate(previous?.receivedBytes, inputBytes, interval), sent,
                    relayRate(previous?.sentBytes, sent, interval), summary[4].toLong(), pssKiB, cpuPercent,
                    upstream, upstreamStarted, network, clients, summary[5].toLong(), summary[6].toLong())
                val events = relayEvents(lastEvent)
                lastEvent = events.lastOrNull()?.sequence ?: lastEvent
                next to (current.events + events).takeLast(8)
            }
            main.post {
                if (!draining) result.fold(onSuccess = { (sample, events) ->
                    RelayState.show(RelayState.latest.copy(sample = sample, events = events))
                    val content = if (sample.upstream == null) "等待上游 · 下游在线 " + sample.clients.size
                        else "上游已连接 · 下游在线 " + sample.clients.size
                    if (content != notificationText) {
                        notificationText = content
                        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(content)) }
                    }
                    main.postDelayed(tick, 1000)
                }, onFailure = { close("中继停止 · " + it.message) })
            }
        }
    }

    private fun updateOptions(preview: Boolean, audio: Boolean) {
        if (draining || RelayState.latest.phase != RelayPhase.RUNNING) return
        RelayState.show(RelayState.latest.let { it.copy(config = it.config.copy(preview = preview, audio = audio)) })
        worker.execute {
            runCatching {
                NativeRelay.setAudioEnabled(audio)
                NativeRelay.setPreview(preview)
            }.onFailure { error -> main.post { close("预览控制失败 · " + error.message) } }
        }
    }

    private fun removeClient(id: Long) {
        if (!draining && RelayState.latest.phase == RelayPhase.RUNNING) worker.execute {
            runCatching { NativeRelay.disconnect(id) }
        }
    }

    private fun close(error: String?) {
        if (draining || finished) return
        draining = true
        main.removeCallbacks(tick)
        RelayState.show(RelayState.latest.copy(phase = RelayPhase.STOPPING, error = error))
        SrtListener.stop(owner = this) { result ->
            worker.execute {
                val nativeError = runCatching { NativeRelay.stop() }.exceptionOrNull()
                main.post {
                    releaseNetworkResources()
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    worker.shutdown()
                    val message = error ?: result.exceptionOrNull()?.message ?: nativeError?.message
                    RelayState.show(RelayState.latest.copy(
                        phase = if (message == null) RelayPhase.STOPPED else RelayPhase.ERROR, error = message))
                    if (instance === this) instance = null
                    finished = true
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        if (started && !finished) {
            releaseNetworkResources()
            close(null)
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireNetworkResources() {
        wakeLock = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
            "VideoAnalyzer:SrtRelay")?.apply { setReferenceCounted(false); acquire() }
        wifiLock = runCatching {
            applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(
                if (Build.VERSION.SDK_INT >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VideoAnalyzer:SrtRelay")
                ?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { RelayWifi.changed() }
            override fun onLost(network: Network) { RelayWifi.changed() }
        }
        getSystemService(ConnectivityManager::class.java)?.let { connectivity ->
            if (runCatching { connectivity.requestNetwork(RelayWifi.request(), watcher) }.isSuccess) wifiRequest = watcher
        }
    }

    private fun releaseNetworkResources() {
        wifiRequest?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        wifiRequest = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun notification(text: String): Notification {
        val show = PendingIntent.getActivity(this, 1, Intent(this, RelayActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 2, Intent(this, RelayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_relay_notification)
            .setContentTitle("VideoAnalyzer SRT 中继").setContentText(text)
            .setContentIntent(show).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, "停止中继", stop).build()
    }

    internal companion object {
        private const val CHANNEL = "srt_relay"
        private const val NOTIFICATION = 8891
        private const val ACTION_START = "com.example.videoanalyzer.RELAY_START"
        private const val ACTION_STOP = "com.example.videoanalyzer.RELAY_STOP"
        const val BIND_ADDRESS = "0.0.0.0"
        private var instance: RelayService? = null
        val busy: Boolean get() = RelayState.latest.busy

        fun start(context: Context, config: RelayConfig) {
            if (busy) return
            require(config.inputPort in 1..65535 && config.outputPort in 1..65535 &&
                config.inputPort != config.outputPort)
            if (SrtListener.isInUseByOther(context)) {
                RelayState.show(RelayStatus(RelayPhase.ERROR, config, error = "请先停止接收模式"))
                return
            }
            RelayState.show(RelayStatus(RelayPhase.STARTING, config))
            try {
                ContextCompat.startForegroundService(context, Intent(context, RelayService::class.java).setAction(ACTION_START))
            } catch (error: Exception) {
                RelayState.show(RelayStatus(RelayPhase.ERROR, config, error = error.message))
            }
        }

        fun stop() { instance?.close(null) }
        fun options(preview: Boolean, audio: Boolean) { instance?.updateOptions(preview, audio) }
        fun disconnect(id: Long) { instance?.removeClient(id) }
    }
}
