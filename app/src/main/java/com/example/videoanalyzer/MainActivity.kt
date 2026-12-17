package com.example.videoanalyzer

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewStub
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.net.URI
import java.net.URISyntaxException

class MainActivity : AppCompatActivity() {
    private enum class State { LOADING, UNAVAILABLE, IDLE, STARTING, LISTENING, CONNECTING, CONNECTED, STOPPING }

    private lateinit var addressInput: EditText
    private lateinit var portInput: EditText
    private lateinit var targetInput: EditText
    private lateinit var targetPortInput: EditText
    private lateinit var latencyInput: EditText
    private lateinit var receiveMode: RadioGroup
    private lateinit var relayButton: Button
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var versionText: TextView
    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private var preview: PreviewPanel? = null
    private var state = State.LOADING
    private lateinit var wifi: WifiAddress
    private lateinit var quality: QualityPage
    private lateinit var experiments: ExperimentPage
    private lateinit var experimentStore: ExperimentStore
    private val receiveOwner = Any()
    private var exportSelection: Pair<String, String>? = null
    private val csvPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val selection = exportSelection
        exportSelection = null
        if (uri != null && selection != null) {
            experimentStore.export(selection.first, selection.second, uri) {
                if (!isDestroyed) experiments.exportResult(it)
            }
        }
    }

    private val requestLocalNetwork =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startReceiving() else statusText.setText(R.string.srt_permission_denied)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        addressInput = findViewById(R.id.srt_bind_address)
        portInput = findViewById(R.id.srt_port)
        targetInput = findViewById(R.id.srt_target_address)
        targetPortInput = findViewById(R.id.srt_target_port)
        latencyInput = findViewById(R.id.srt_target_latency)
        receiveMode = findViewById(R.id.srt_receive_mode)
        relayButton = findViewById(R.id.open_relay)
        startButton = findViewById(R.id.srt_start)
        stopButton = findViewById(R.id.srt_stop)
        versionText = findViewById(R.id.srt_version)
        statusText = findViewById(R.id.srt_status)
        statsText = findViewById(R.id.srt_receiver_stats)
        wifi = WifiAddress(findViewById(R.id.preview_page), portInput, addressInput)
        findViewById<Button>(R.id.open_licenses).setOnClickListener { showLicenses() }
        experimentStore = ExperimentStore.get(applicationContext)
        QualitySampler.start(experimentStore)
        exportSelection = savedInstanceState?.getString("export_id")?.let { id ->
            savedInstanceState.getString("export_name")?.let { id to it }
        }
        quality = QualityPage(this)
        experiments = ExperimentPage(this, experimentStore) { id, name ->
            exportSelection = id to name
            csvPicker.launch(id.take(8) + "_" + name)
        }
        bindPages()

        if (resources.getBoolean(R.bool.preview_enabled)) {
            val panel = findViewById<ViewStub>(R.id.preview_stub).inflate()
            val root = findViewById<LinearLayout>(R.id.main)
            val viewport = findViewById<View>(R.id.preview_viewport)
            val controls = findViewById<View>(R.id.controls)
            // Release handles rotation without recreating this activity. Keep the same SurfaceView.
            root.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val density = resources.displayMetrics.density
                val split = useSplitPreview(((view.width - view.paddingLeft - view.paddingRight) / density).toInt(),
                    ((view.height - view.paddingTop - view.paddingBottom) / density).toInt())
                if (split != (root.orientation == LinearLayout.HORIZONTAL)) {
                    root.orientation = if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    viewport.layoutParams = (viewport.layoutParams as LinearLayout.LayoutParams).apply {
                        width = if (split) 0 else LinearLayout.LayoutParams.MATCH_PARENT
                        height = if (split) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT
                        weight = if (split) 1f else 0f
                    }
                    controls.layoutParams = if (split) LinearLayout.LayoutParams(0, -1, 1f)
                        else LinearLayout.LayoutParams(-1, 0, 1f)
                }
            }
            preview = PreviewPanel(root, panel)
        }
        receiveMode.setOnCheckedChangeListener { _, _ ->
            updateReceiveMode()
            if (state == State.IDLE) render(State.IDLE, idleText())
        }
        updateReceiveMode()
        relayButton.setOnClickListener { startActivity(Intent(this, RelayActivity::class.java)) }

        startButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 37 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_LOCAL_NETWORK) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            } else {
                startReceiving()
            }
        }
        stopButton.setOnClickListener { stopReceiving() }

        render(State.LOADING, getString(R.string.srt_loading))
        SrtListener.getVersion { result ->
            if (isDestroyed) return@getVersion
            result.fold(
                onSuccess = { version ->
                    versionText.text = getString(R.string.srt_version, version)
                    render(State.IDLE, idleText())
                },
                onFailure = { error ->
                    render(State.UNAVAILABLE, getString(R.string.srt_error, error.message))
                }
            )
        }
    }

    private fun bindPages() {
        val frame = findViewById<FrameLayout>(R.id.page_content)
        val nav = findViewById<LinearLayout>(R.id.navigation)
        val pages = listOf(findViewById<View>(R.id.preview_page), quality, experiments)
        frame.addView(quality, FrameLayout.LayoutParams(-1, -1))
        frame.addView(experiments, FrameLayout.LayoutParams(-1, -1))
        val buttons = listOf("实时预览", "质量监测", "实验记录").map { title ->
            Button(this).apply {
                text = title
                setPaddingRelative(4, paddingTop, 4, paddingBottom)
                minWidth = 0
                nav.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        buttons.forEachIndexed { selected, button ->
            button.setOnClickListener {
                pages.forEachIndexed { index, page -> page.visibility = if (selected == index) View.VISIBLE else View.GONE }
                buttons.forEachIndexed { index, item -> item.isEnabled = selected != index }
                if (selected == 2) experiments.reload()
            }
        }
        buttons[0].performClick()
    }

    override fun onStart() {
        super.onStart()
        wifi.start()
        refreshAvailability()
        QualitySampler.observe { sample ->
            quality.show(sample)
            experiments.refresh()
            refreshAvailability()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        exportSelection?.let { (id, name) ->
            outState.putString("export_id", id)
            outState.putString("export_name", name)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        wifi.stop()
        QualitySampler.observe(null)
        if (state.isReceiving()) stopReceiving()
        super.onStop()
    }

    private fun isCaller() = receiveMode.checkedRadioButtonId == R.id.srt_mode_caller

    private fun idleText() = getString(if (isCaller()) R.string.srt_caller_idle else R.string.srt_idle)

    private fun updateReceiveMode() {
        val caller = isCaller()
        val listenerVisibility = if (caller) View.GONE else View.VISIBLE
        findViewById<View>(R.id.receive_wifi_address).visibility = listenerVisibility
        findViewById<View>(R.id.srt_bind_address_field).visibility = listenerVisibility
        findViewById<View>(R.id.srt_bind_port_field).visibility = listenerVisibility
        findViewById<View>(R.id.srt_caller_fields).visibility = if (caller) View.VISIBLE else View.GONE
        startButton.setText(when {
            caller -> R.string.srt_caller_start
            preview != null -> R.string.preview_start
            else -> R.string.srt_start
        })
        stopButton.setText(when {
            caller -> R.string.srt_caller_stop
            preview != null -> R.string.preview_stop
            else -> R.string.srt_stop
        })
    }

    private fun refreshAvailability() {
        if (state != State.IDLE) return
        val busy = RelayService.busy || SrtListener.isInUseByOther(receiveOwner)
        startButton.isEnabled = !busy
        if (busy) statusText.setText(R.string.srt_session_busy)
        else if (statusText.text.toString() == getString(R.string.srt_session_busy)) statusText.text = idleText()
    }

    private fun startReceiving() {
        if (state != State.IDLE) return
        if (RelayService.busy || SrtListener.isInUseByOther(receiveOwner)) {
            refreshAvailability()
            return
        }
        val caller = isCaller()
        val addressField = if (caller) targetInput else addressInput
        val portField = if (caller) targetPortInput else portInput
        val enteredAddress = addressField.text.toString()
        var address = enteredAddress.trim().replace('。', '.').replace('．', '.')
        var port = portField.text.toString().trim().toIntOrNull()
        if (caller && address.startsWith("srt://", ignoreCase = true)) {
            val uri = try {
                URI(address)
            } catch (_: URISyntaxException) {
                null
            }
            val ip = uri?.host
            if (uri == null || ip == null || uri.rawUserInfo != null || uri.rawQuery != null ||
                uri.rawFragment != null || (uri.rawPath != "" && uri.rawPath != "/")) {
                addressField.error = getString(R.string.srt_invalid_target)
                return
            }
            address = ip
            if (uri.port != -1) port = uri.port
        }
        if (caller && address.isEmpty()) {
            addressField.error = getString(R.string.srt_invalid_target)
            return
        }
        if (port == null || port !in 1..65535) {
            portField.error = getString(R.string.srt_port_error)
            return
        }
        val latencyText = if (caller) latencyInput.text.toString().trim() else ""
        val latency = latencyText.toIntOrNull()
        if (latencyText.isNotEmpty() && (latency == null || latency < 0)) {
            latencyInput.error = getString(R.string.srt_invalid_latency)
            return
        }
        if (address != enteredAddress) addressField.setText(address)
        if (portField.text.toString() != port.toString()) portField.setText(port.toString())
        render(State.STARTING,
            if (caller) getString(R.string.srt_connecting, address, port) else getString(R.string.srt_starting))
        statsText.text = ""
        val completed: (Result<Unit>) -> Unit = { result ->
            if (!isDestroyed && state == State.STARTING) {
                result.fold(
                    onSuccess = {
                        if (caller) {
                            render(State.CONNECTING, getString(R.string.srt_connecting, address, port))
                        } else {
                            render(State.LISTENING, getString(R.string.srt_listening, address, port))
                        }
                    },
                    onFailure = { error ->
                        val message = if (caller) R.string.srt_connection_failed else R.string.srt_error
                        render(State.IDLE, getString(message, error.message))
                    }
                )
            }
        }
        val onStats: (SrtStats) -> Unit = { stats ->
            if (!isDestroyed && state.isReceiving()) {
                if (caller && state == State.CONNECTING && stats.callerAddress.isNotEmpty()) {
                    render(State.CONNECTED, getString(R.string.srt_connected, address, port))
                }
                if (!caller || state == State.CONNECTED) showStats(stats, caller)
            }
        }
        val onFailure: (Throwable) -> Unit = { error ->
            if (!isDestroyed && state.isReceiving()) {
                val message = if (state == State.CONNECTING) R.string.srt_connection_failed else R.string.srt_interrupted
                statsText.text = ""
                render(State.IDLE, getString(message, error.message))
            }
        }
        if (caller) {
            SrtListener.startCaller(address, port, latency, completed, onStats, onFailure, receiveOwner, applicationContext)
        } else {
            SrtListener.start(address, port, completed, onStats, onFailure, receiveOwner, applicationContext)
        }
    }

    private fun showStats(stats: SrtStats, callerMode: Boolean) {
        val caller = if (stats.callerAddress.isEmpty()) {
            getString(R.string.srt_waiting_caller)
        } else if (callerMode) {
            getString(R.string.srt_target_peer, stats.callerAddress, stats.callerPort)
        } else {
            val streamId = when {
                stats.streamIdLength < 0 -> getString(R.string.srt_stream_id_unavailable)
                stats.streamIdLength == 0 -> getString(R.string.srt_stream_id_absent)
                else -> getString(R.string.srt_stream_id_length, stats.streamIdLength)
            }
            getString(R.string.srt_caller, stats.callerAddress, stats.callerPort, streamId)
        }
        statsText.text = getString(R.string.srt_receiver_stats, caller, stats.messages, stats.bytes)
    }

    private fun stopReceiving() {
        val caller = isCaller()
        render(State.STOPPING, getString(if (caller) R.string.srt_caller_stopping else R.string.srt_stopping))
        SrtListener.stop(receiveOwner) { result ->
            if (isDestroyed) return@stop
            val error = result.exceptionOrNull()
            val message = if (error == null) getString(if (caller) R.string.srt_caller_stopped else R.string.srt_stopped)
            else getString(R.string.srt_error, error.message)
            render(State.IDLE, message)
        }
    }

    private fun render(newState: State, message: String) {
        state = newState
        val editable = newState == State.IDLE
        addressInput.isEnabled = editable
        portInput.isEnabled = editable
        targetInput.isEnabled = editable
        targetPortInput.isEnabled = editable
        latencyInput.isEnabled = editable
        for (index in 0 until receiveMode.childCount) receiveMode.getChildAt(index).isEnabled = editable
        startButton.isEnabled = editable
        stopButton.isEnabled = newState.isReceiving()
        relayButton.isEnabled = !newState.isReceiving() && newState != State.STOPPING
        statusText.text = message
        preview?.setActive(stopButton.isEnabled)
        refreshAvailability()
    }

    private fun State.isReceiving() = this == State.STARTING || this == State.LISTENING ||
        this == State.CONNECTING || this == State.CONNECTED
}
