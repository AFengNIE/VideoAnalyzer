package com.example.videoanalyzer

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicLong

internal fun useSplitPreview(widthDp: Int, heightDp: Int): Boolean =
    widthDp >= 480 && heightDp > 0 && widthDp > heightDp

/** Reserve space for connection controls with a large font or a short portrait window. */
internal class PreviewViewport(context: android.content.Context, attrs: android.util.AttributeSet) :
    android.widget.ScrollView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val spec = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST)
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(heightMeasureSpec) * 3 / 5, MeasureSpec.AT_MOST)
        else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, spec)
    }
}

internal class PreviewPanel(root: View, panel: View) : SurfaceHolder.Callback {
    private val owner = nextOwner.incrementAndGet()
    private val surfaceView = panel.findViewById<SurfaceView>(R.id.video_surface)
    private val container = panel.findViewById<View>(R.id.preview_container)
    private val statsText = panel.findViewById<TextView>(R.id.preview_stats)
    private val errorText = panel.findViewById<TextView>(R.id.preview_error)
    private val audioEnabled = panel.resources.getBoolean(R.bool.audio_enabled)
    private val audioStatus = panel.findViewById<TextView>(R.id.audio_status)
    private val volume = panel.findViewById<SeekBar>(R.id.audio_volume)
    private val mute = panel.findViewById<CompoundButton>(R.id.audio_mute)
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var previous: PreviewStats? = null
    private var sampledAt = 0L
    private val refresh = object : Runnable {
        override fun run() {
            if (!active) return
            val stats = NativePreview.snapshot()
            val now = SystemClock.elapsedRealtime()
            val before = previous?.takeIf { it.session == stats.session }
            val seconds = (now - sampledAt) / 1000.0
            if (stats.posted > 0 && stats.width > 0) {
                val decodeFps = if (before != null && seconds > 0) (stats.decoded - before.decoded) / seconds else 0.0
                val renderFps = if (before != null && seconds > 0) (stats.posted - before.posted) / seconds else 0.0
                statsText.text = statsText.context.getString(
                    R.string.preview_stats_format, stats.width, stats.height, decodeFps, renderFps
                )
            } else {
                statsText.text = when {
                    stats.error.isNotEmpty() -> "视频初始化或播放失败"
                    stats.decoded > 0 -> statsText.context.getString(R.string.preview_first_frame)
                    stats.mediaStage == 2 -> statsText.context.getString(R.string.preview_keyframe)
                    stats.mediaStage == 1 -> "正在识别媒体流"
                    stats.session != 0 -> "已连接，等待媒体数据"
                    else -> statsText.context.getString(R.string.preview_waiting)
                }
            }
            errorText.visibility = if (stats.error.isEmpty()) View.GONE else View.VISIBLE
            if (stats.error.isNotEmpty()) {
                errorText.text = errorText.context.getString(R.string.preview_error_format, stats.error)
            }
            if (audioEnabled) showAudioStatus(NativeAudio.status())
            previous = stats
            sampledAt = now
            handler.postDelayed(this, 1000)
        }
    }

    init {
        surfaceView.holder.addCallback(this)
        val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (container.width > 0 && root.height > 0) {
                val height = minOf(container.width * 9 / 16, root.height / 2).coerceAtLeast(1)
                if (container.layoutParams.height != height) {
                    container.layoutParams = container.layoutParams.apply { this.height = height }
                }
            }
        }
        root.addOnLayoutChangeListener(resize)
        container.addOnLayoutChangeListener(resize)
        if (audioEnabled) bindAudioControls(panel)
    }

    private fun bindAudioControls(panel: View) {
        panel.findViewById<View>(R.id.audio_controls).visibility = View.VISIBLE
        mute.setOnCheckedChangeListener { _, _ -> applyVolume() }
        volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) = applyVolume()
            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
        mute.isEnabled = false
        volume.isEnabled = false
    }

    private fun applyVolume() {
        if (active) NativeAudio.setVolume(if (mute.isChecked) 0 else volume.progress)
    }

    private fun showAudioStatus(status: String) {
        val detail = status.substringAfter(':', "")
        val label = when (status.substringBefore(':')) {
            "absent" -> R.string.audio_absent
            "buffering" -> R.string.audio_buffering
            "playing" -> R.string.audio_playing
            "unsupported" -> R.string.audio_unsupported
            "error" -> R.string.audio_error
            else -> R.string.audio_waiting
        }
        val text = audioStatus.context.getString(label, detail)
        if (audioStatus.text != text) audioStatus.text = text
    }

    fun setActive(enabled: Boolean) {
        if (active == enabled) return
        active = enabled
        if (audioEnabled) {
            mute.isEnabled = enabled
            volume.isEnabled = enabled
            applyVolume()
        }
        container.keepScreenOn = enabled
        surfaceView.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
        if (enabled) {
            handler.postDelayed(refresh, 1000)
        } else {
            NativePreview.setSurface(owner, null, 0, 0)
            handler.removeCallbacks(refresh)
            previous = null
            statsText.setText(R.string.preview_waiting)
            errorText.visibility = View.GONE
            audioStatus.setText(R.string.audio_waiting)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (active) NativePreview.setSurface(owner, holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        NativePreview.setSurface(owner, null, 0, 0)
    }

    private companion object {
        val nextOwner = AtomicLong()
    }
}

@Keep
internal data class PreviewStats(
    val session: Int,
    val mediaStage: Int,
    val width: Int,
    val height: Int,
    val decoded: Long,
    val posted: Long,
    val dropped: Long,
    val error: String
)

@Keep
private object NativePreview {
    init {
        System.loadLibrary("videoanalyzer_srt")
    }

    external fun setSurface(owner: Long, surface: Surface?, width: Int, height: Int)
    external fun snapshot(): PreviewStats
}
