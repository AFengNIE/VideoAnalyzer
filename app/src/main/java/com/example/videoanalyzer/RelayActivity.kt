package com.example.videoanalyzer

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

class RelayActivity : AppCompatActivity() {
    private lateinit var root: LinearLayout
    private lateinit var monitor: ScrollView
    private lateinit var experiments: ExperimentPage
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var statusTab: Button
    private lateinit var experimentsTab: Button
    private lateinit var inputPort: EditText
    private lateinit var outputPort: EditText
    private lateinit var previewSwitch: MaterialSwitch
    private lateinit var audioSwitch: MaterialSwitch
    private lateinit var addresses: TextView
    private lateinit var copyIp: Button
    private lateinit var copyInput: Button
    private lateinit var copy: Button
    private lateinit var summary: TextView
    private lateinit var upstream: TextView
    private lateinit var clientList: LinearLayout
    private lateinit var noClients: TextView
    private lateinit var events: TextView
    private lateinit var resultText: TextView
    private lateinit var previewView: View
    private lateinit var preview: PreviewPanel
    private lateinit var experimentsStore: ExperimentStore
    private val main = Handler(Looper.getMainLooper())
    private val clients = linkedMapOf<Long, Pair<View, TextView>>()
    private var shown = false
    private var showingExperiments = false
    private var updating = false
    private var wifiObserved = false
    private var pendingExport: Pair<String, String>? = null
    private var wifiAddress: String? = null

    private val stateObserver: (RelayStatus) -> Unit = { update(it) }
    private val wifiObserver: () -> Unit = { refreshAddress() }
    private val refresh = Runnable { if (shown) refreshAddress() }
    private val wifiCallback = RelayWifi.callback {
        main.removeCallbacks(refresh)
        main.post(refresh)
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!hasLocalPermission()) resultText.text = getString(R.string.srt_permission_denied)
        else startRelay()
    }
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val selection = pendingExport
        pendingExport = null
        if (uri != null && selection != null) experimentsStore.export(selection.first, selection.second, uri) {
            if (!isDestroyed) experiments.exportResult(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        root = column()
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        experimentsStore = ExperimentStore.get(applicationContext)
        QualitySampler.start(experimentsStore)

        val mode = row(root)
        button(mode, "接收模式") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
        }
        mode.addView(TextView(this).apply { text = "SRT 中继模式"; textSize = 18f },
            LinearLayout.LayoutParams(0, -2, 1f))

        val tabs = row(root)
        statusTab = button(tabs, "中继状态") { showPage(false) }
        experimentsTab = button(tabs, "实验记录") { showPage(true) }

        val container = FrameLayout(this)
        root.addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
        monitor = ScrollView(this).apply { isFillViewport = true }
        container.addView(monitor, FrameLayout.LayoutParams(-1, -1))
        experiments = ExperimentPage(this, experimentsStore) { id, name ->
            pendingExport = id to name
            export.launch(id.take(8) + "_" + name)
        }
        container.addView(experiments, FrameLayout.LayoutParams(-1, -1))
        val body = column(16)
        monitor.addView(body, ViewGroup.LayoutParams(-1, -2))

        val config = RelayState.latest.config
        val connection = card(body, "连接设置")
        addresses = text(connection)
        val clipboard = getSystemService(ClipboardManager::class.java)
        val actions = row(connection)
        copyIp = button(actions, "复制 IPv4") {
            wifiAddress?.let { clipboard.setPrimaryClip(ClipData.newPlainText("Wi-Fi IPv4", it)) }
        }
        copyInput = button(actions, "复制输入地址") {
            srtUrl(wifiAddress, inputPort.text.toString().toIntOrNull())?.let {
                clipboard.setPrimaryClip(ClipData.newPlainText("SRT input", it))
            }
        }
        copy = button(row(connection), "复制完整 SRT 输出地址") {
            shareUrl()?.let { url ->
                clipboard.setPrimaryClip(ClipData.newPlainText("SRT output", url))
            }
        }
        val ports = row(connection)
        inputPort = portInput(ports, "输入端口", savedInstanceState?.getString("input") ?: config.inputPort.toString())
        outputPort = portInput(ports, "输出端口", savedInstanceState?.getString("output") ?: config.outputPort.toString())
        inputPort.doAfterTextChanged { showAddresses() }
        outputPort.doAfterTextChanged { showAddresses() }

        val options = row(connection).apply {
            if (resources.configuration.screenWidthDp < 380 || resources.configuration.fontScale > 1.15f)
                orientation = LinearLayout.VERTICAL
        }
        previewSwitch = option(options, "本地视频预览", savedInstanceState?.getBoolean("preview") ?: config.preview)
        audioSwitch = option(options, "本地音频", savedInstanceState?.getBoolean("audio") ?: config.audio)
        val buttons = row(connection)
        start = button(buttons, "开始中继") { requestStart() }
        stop = button(buttons, "停止中继") { RelayService.stop() }
        resultText = text(connection)

        previewView = layoutInflater.inflate(R.layout.video_preview, body, false)
        body.addView(previewView)
        preview = PreviewPanel(root, previewView)

        summary = text(card(body, "总体状态"))
        upstream = text(card(body, "上游输入"))
        clientList = card(body, "下游客户端")
        noClients = text(clientList, "等待下游 Caller 接入")
        events = text(card(body, "近期连接事件"))

        val optionChanged = android.widget.CompoundButton.OnCheckedChangeListener { _, _ ->
            if (!updating) RelayService.options(previewSwitch.isChecked, audioSwitch.isChecked)
        }
        previewSwitch.setOnCheckedChangeListener(optionChanged)
        audioSwitch.setOnCheckedChangeListener(optionChanged)

        pendingExport = savedInstanceState?.getString("export_id")?.let { id ->
            savedInstanceState.getString("export_name")?.let { id to it }
        }
        showPage(savedInstanceState?.getBoolean("experiments") ?: false)
        refreshAddress()
        update(RelayState.latest)
    }

    override fun onStart() {
        super.onStart()
        shown = true
        RelayWifi.watch(wifiObserver)
        val cm = getSystemService(ConnectivityManager::class.java)
        wifiObserved = runCatching { cm.registerNetworkCallback(RelayWifi.request(), wifiCallback) }.isSuccess
        refreshAddress()
        RelayState.add(stateObserver)
    }

    override fun onStop() {
        shown = false
        RelayState.remove(stateObserver)
        RelayWifi.unwatch(wifiObserver)
        if (wifiObserved) runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(wifiCallback) }
        wifiObserved = false
        main.removeCallbacks(refresh)
        main.removeCallbacks(refreshExperiments)
        preview.setActive(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("input", inputPort.text.toString())
        outState.putString("output", outputPort.text.toString())
        outState.putBoolean("preview", previewSwitch.isChecked)
        outState.putBoolean("audio", audioSwitch.isChecked)
        outState.putBoolean("experiments", showingExperiments)
        pendingExport?.let { (id, name) -> outState.putString("export_id", id); outState.putString("export_name", name) }
        super.onSaveInstanceState(outState)
    }

    private val refreshExperiments = object : Runnable {
        override fun run() {
            if (shown && showingExperiments) {
                experiments.refresh()
                main.postDelayed(this, 1000)
            }
        }
    }

    private fun showPage(recording: Boolean) {
        showingExperiments = recording
        monitor.visibility = if (recording) View.GONE else View.VISIBLE
        experiments.visibility = if (recording) View.VISIBLE else View.GONE
        statusTab.isEnabled = recording
        experimentsTab.isEnabled = !recording
        if (recording) {
            experiments.reload()
            main.removeCallbacks(refreshExperiments)
            if (shown) main.post(refreshExperiments)
        }
        updatePreview(RelayState.latest)
    }

    private fun hasLocalPermission() = Build.VERSION.SDK_INT < 37 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun requestStart() {
        val needed = mutableListOf<String>()
        if (!hasLocalPermission()) needed.add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED && !notificationPermissionAsked) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
            notificationPermissionAsked = true
        }
        if (needed.isEmpty()) startRelay() else permissions.launch(needed.toTypedArray())
    }

    private fun startRelay() {
        val input = inputPort.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }
        val output = outputPort.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }
        if (input == null || output == null) {
            resultText.text = getString(R.string.srt_port_error)
            return
        }
        if (input == output) {
            resultText.text = "输入端口和输出端口必须不同"
            return
        }
        RelayService.start(this, RelayConfig(input, output, previewSwitch.isChecked, audioSwitch.isChecked))
    }

    private fun refreshAddress() {
        wifiAddress = RelayWifi.address(this)
        showAddresses()
    }

    private fun shareUrl(): String? {
        val ip = wifiAddress ?: return null
        val port = outputPort.text.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return srtUrl(ip, port)
    }

    private fun showAddresses() {
        val ip = wifiAddress ?: getString(R.string.wifi_unavailable)
        val input = inputPort.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }
        val output = outputPort.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }
        val share = shareUrl()
        addresses.text = "Wi-Fi IPv4  $ip\n输入监听  " + (input?.let { "0.0.0.0:$it" } ?: "N/A") +
            "\n上游推流目标  " + (srtUrl(wifiAddress, input) ?: "N/A") +
            "\n输出监听  " + (output?.let { "0.0.0.0:$it" } ?: "N/A") + "\n下游 Caller  " + (share ?: "N/A")
        copyIp.isEnabled = wifiAddress != null
        copyInput.isEnabled = srtUrl(wifiAddress, input) != null
        copy.isEnabled = share != null
    }

    private fun update(status: RelayStatus) {
        if (shown && showingExperiments) {
            main.removeCallbacks(refreshExperiments)
            main.post(refreshExperiments)
        }
        start.isEnabled = !status.busy
        stop.isEnabled = status.phase == RelayPhase.RUNNING
        inputPort.isEnabled = !status.busy
        outputPort.isEnabled = !status.busy
        previewSwitch.isEnabled = status.phase != RelayPhase.STARTING && status.phase != RelayPhase.STOPPING
        audioSwitch.isEnabled = previewSwitch.isEnabled
        if (status.busy) {
            updating = true
            if (inputPort.text.toString() != status.config.inputPort.toString()) inputPort.setText(status.config.inputPort.toString())
            if (outputPort.text.toString() != status.config.outputPort.toString()) outputPort.setText(status.config.outputPort.toString())
            previewSwitch.isChecked = status.config.preview
            audioSwitch.isChecked = status.config.audio
            updating = false
        }
        updatePreview(status)
        resultText.text = status.error.orEmpty()
        val sample = status.sample
        val live = sample?.takeIf { status.phase == RelayPhase.RUNNING }
        val phase = when (status.phase) {
            RelayPhase.STOPPED -> "中继已停止"
            RelayPhase.STARTING -> "正在启动中继"
            RelayPhase.RUNNING -> "中继运行中"
            RelayPhase.STOPPING -> "正在停止中继"
            RelayPhase.ERROR -> "中继发生错误"
        }
        summary.text = "$phase\n运行时间  " + fmtDuration(sample?.uptimeMs) +
            "\n下游在线  " + (if (status.busy) sample?.clients?.size ?: 0 else 0) +
            " 台 · 累计接入 " + (sample?.accepted ?: 0) + " 次 · 隔离 " + (sample?.dropped ?: 0) + " 次" +
            "\n接收  " + fmtRate(live?.receiveMbps) + " · 发送  " + fmtRate(live?.sendMbps) +
            "\n累计接收  " + fmtBytes(sample?.receivedBytes) + " · 累计发送  " + fmtBytes(sample?.sentBytes) +
            "\n队列内存上界  " + fmtBytes(live?.queuedBytes) +
            " · 进程 PSS  " + fmtBytes(live?.pssKiB?.toLong()?.times(1024)) +
            "\n进程 CPU（单核 = 100%）  " + (live?.cpuPercent?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "N/A")
        val net = live?.network
        val upstreamHost = live?.upstream
        upstream.text = when {
            upstreamHost != null -> "已连接  $upstreamHost"
            status.phase == RelayPhase.RUNNING -> "等待上游连接"
            else -> "上游未运行"
        } + "\n持续时间  " + fmtDuration(live?.upstreamSince?.let {
            (live.elapsedMs - it).coerceAtLeast(0)
        }) + " · 输入速率  " + fmtRate(live?.receiveMbps) +
            "\n累计接收  " + fmtBytes(sample?.receivedBytes) + " · RTT  " + fmtMs(net?.rttMs) +
            "\n丢包 " + (net?.counts?.getOrNull(0) ?: "N/A") + " · 重传 " +
            (net?.counts?.getOrNull(1) ?: "N/A") + " · 最终丢弃 " + (net?.counts?.getOrNull(2) ?: "N/A")
        showClients(if (status.phase == RelayPhase.RUNNING) sample?.clients.orEmpty() else emptyList())
        events.text = status.events.takeLast(6).joinToString("\n") {
            DateFormat.format("HH:mm:ss", it.wallMs).toString() + "  " + it.kind +
                (if (it.detail.isBlank()) "" else " · " + it.detail)
        }.ifEmpty { "暂无连接事件" }
    }

    private fun updatePreview(status: RelayStatus) {
        val active = shown && !showingExperiments && status.phase == RelayPhase.RUNNING && status.config.preview
        previewView.visibility = if (active) View.VISIBLE else View.GONE
        preview.setActive(active)
    }

    private fun showClients(samples: List<RelayClient>) {
        val ids = samples.mapTo(mutableSetOf()) { it.id }
        clients.keys.filterNot(ids::contains).forEach { id -> clients.remove(id)?.let { clientList.removeView(it.first) } }
        noClients.visibility = if (samples.isEmpty()) View.VISIBLE else View.GONE
        samples.forEach { sample ->
            val row = clients.getOrPut(sample.id) {
                val body = column()
                clientList.addView(body, LinearLayout.LayoutParams(-1, -2))
                val label = text(body)
                button(row(body), "断开 " + sample.ip) { RelayService.disconnect(sample.id) }
                body to label
            }
            val connectedAt = DateFormat.format("HH:mm:ss", System.currentTimeMillis() - sample.ageMs)
            row.second.text = "#" + sample.id + "  " + sample.ip + " · 已连接" +
                "\n连接时间  $connectedAt · " + fmtDuration(sample.ageMs) +
                "\n发送  " + fmtRate(sample.sendMbps) + " · 累计  " + fmtBytes(sample.sentBytes) +
                " · 排队  " + fmtBytes(sample.queuedBytes) + "\nRTT  " + fmtMs(sample.rttMs) +
                " · 丢包 " + (sample.sendLoss ?: "N/A") + " · 重传 " + (sample.sendRetrans ?: "N/A") +
                " · 丢弃 " + (sample.sendDrop ?: "N/A")
        }
    }

    private fun column(padding: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val dp = context.dp(padding)
        setPadding(dp, dp, dp, dp)
    }

    private fun row(parent: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun button(parent: LinearLayout, label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
        parent.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout {
        val card = MaterialCardView(this)
        parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val body = column(12)
        card.addView(body, ViewGroup.LayoutParams(-1, -2))
        text(body, title).textSize = 18f
        return body
    }

    private fun text(parent: LinearLayout, value: String = "") = TextView(this).apply {
        text = value
        setPadding(0, 0, 0, context.dp(6))
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun portInput(parent: LinearLayout, label: String, value: String): EditText {
        val container = column()
        parent.addView(container, LinearLayout.LayoutParams(0, -2, 1f))
        text(container, label)
        return EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setSelectAllOnFocus(true)
            contentDescription = label
            setText(value)
            container.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun option(parent: LinearLayout, label: String, selected: Boolean) = MaterialSwitch(this).apply {
        text = label
        isChecked = selected
        parent.addView(this, if (parent.orientation == LinearLayout.VERTICAL)
            LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
    }

    private companion object {
        var notificationPermissionAsked = false
        fun fmtRate(rate: Double?) = rate?.let { String.format(Locale.ROOT, "%.2f Mbps", it) } ?: "N/A"
        fun fmtMs(time: Double?) = time?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "N/A"
        fun fmtBytes(bytes: Long?) = when {
            bytes == null -> "N/A"
            bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.2f MiB", bytes / 1048576.0)
            bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
            else -> "$bytes B"
        }
        fun fmtDuration(ms: Long?) = ms?.div(1000)?.let { seconds ->
            String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        } ?: "N/A"
    }
}
