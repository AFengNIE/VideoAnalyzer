package com.example.videoanalyzer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import java.util.ArrayDeque
import java.util.Locale

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
internal fun ConnectionState.display() = when (this) {
    ConnectionState.STOPPED -> "监听已停止"
    ConnectionState.WAITING -> "等待 SRT Caller"
    ConnectionState.CONNECTING -> "正在连接 SRT Listener"
    ConnectionState.CONNECTED -> "SRT 已连接"
    ConnectionState.UNAVAILABLE -> "统计暂不可用"
}

internal class QualityPage(context: Context) : ScrollView(context) {
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(12))
    }
    private val trend = ArrayDeque<QualitySample>(60)
    private val charts = mutableListOf<TrendView>()
    private val network = card("SRT 网络", true)
    private val video = card("视频播放质量")
    private val audio = card("音频播放质量")

    init {
        addView(content)
        show(null)
    }

    private fun card(title: String, plots: Boolean = false): TextView {
        val card = MaterialCardView(context)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        card.addView(body)
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(8) })
        body.addView(TextView(context).apply { text = title; textSize = 18f })
        val values = TextView(context).apply { textSize = 14f }
        body.addView(values)
        if (plots) {
            listOf("接收速率 Mbps", "RTT ms", "接收缓冲 ms").forEachIndexed { index, label ->
                val plot = TrendView(context, label, index, trend)
                charts += plot
                body.addView(plot, LinearLayout.LayoutParams(-1, context.dp(76)))
            }
            body.addView(TextView(context).apply {
                text = "最近 60 秒。丢失为接收序列缺口，重传为收到的重传数据包，丢弃为 SRT 最终丢弃。NAK 为控制包数量。RTT 为往返时间，接收速率为传输实测值，缓冲为未交付数据的时间跨度。"
                textSize = 12f
            })
        }
        return values
    }

    fun show(sample: QualitySample?) {
        if (sample != null && trend.peekLast()?.elapsedMs != sample.elapsedMs) {
            if (trend.size == 60) trend.removeFirst()
            trend.addLast(sample)
            charts.forEach { it.invalidate() }
        }
        val n = sample?.network
        val m = sample?.media
        fun pair(i: Int) = fmt(n?.counts?.get(i)) + " / " +
            (n?.increments?.get(i)?.let { "+$it" } ?: "N/A")
        val drop = if ((n?.increments?.get(2) ?: 0) > 0) "\n本窗口出现 SRT 最终丢弃" else ""
        network.text = (n?.state?.display() ?: "等待采样") + "\n接收 " + fmt(n?.receiveMbps) + " Mbps · RTT " +
            fmt(n?.rttMs) + " ms · 缓冲 " + fmt(n?.bufferMs) + " ms\n累计 / 窗口增量\n丢失 " +
            pair(0) + " · 重传 " + pair(1) + "\n丢弃 " + pair(2) + " · NAK " + pair(3) + drop
        video.text = "封装 " + fmt(m?.container) + " · 编码 " + fmt(m?.videoCodec) +
            "\n分辨率 " + if (m?.width != null && m.height != null) {
                fmt(m.width) + " × " + fmt(m.height) + videoRates(m)
            } else "N/A" + videoRates(m)
        val state = when (m?.audioState) {
            "playing" -> "播放中"
            "buffering" -> "缓冲中"
            "absent" -> "无音轨"
            "unsupported" -> "不支持该编码"
            "error" -> "播放错误"
            "stopped" -> "已停止"
            else -> "N/A"
        }
        audio.text = state + " · " + fmt(m?.audioCodec) + "\n音轨采样率 " + fmt(m?.audioRate) +
            " Hz · 声道 " + fmt(m?.channels) + " · 欠载 " + fmt(m?.underruns)
    }

    private fun videoRates(m: MediaQuality?) = " · 源帧率（探测） " + fmt(m?.sourceFps) +
        " fps\n解码 " + fmt(m?.decodeFps) + " fps · 渲染 " + fmt(m?.renderFps) +
        " fps\n解码帧 " + fmt(m?.decoded) + " · 提交帧 " + fmt(m?.rendered) +
        " · 解码错误 " + fmt(m?.errors) + "\n帧间隔均值 / 最大 " + fmt(m?.gapMean) +
        " / " + fmt(m?.gapMax) + " ms · ≥100 ms " + fmt(m?.longGaps)

    private class TrendView(context: Context, private val label: String, private val index: Int,
        private val history: ArrayDeque<QualitySample>) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val lineColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary)
        private val textColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
        init { contentDescription = label + "最近 60 秒" }

        private fun value(s: QualitySample) = when (index) {
            0 -> s.network.receiveMbps
            1 -> s.network.rttMs
            else -> s.network.bufferMs
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = history.peekLast()?.elapsedMs ?: 0
            val window = history.filter { it.elapsedMs >= now - 60_000 }
            val maximum = maxOf(window.mapNotNull(::value).maxOrNull() ?: 0.0, 0.1)
            val bottom = height - context.dp(5).toFloat()
            val top = context.dp(20).toFloat()
            val right = width - context.dp(4).toFloat()
            val left = context.dp(4).toFloat()
            if (right <= left || bottom <= top) return
            paint.color = textColor
            paint.textSize = context.dp(11).toFloat()
            canvas.drawText(label + "  0–" + fmt(maximum), left, context.dp(13).toFloat(), paint)
            paint.alpha = 70
            canvas.drawLine(left, bottom, right, bottom, paint)
            paint.color = lineColor
            paint.strokeWidth = context.dp(2).toFloat()
            var previous: Pair<Float, Float>? = null
            var previousTime = 0L
            var previousConnection = 0L
            for (sample in window) {
                val v = value(sample)
                if (v == null) { previous = null; continue }
                val x = right - (right - left) * (now - sample.elapsedMs) / 60_000f
                val y = bottom - (bottom - top) * (v / maximum).toFloat()
                val from = previous
                if (from != null && sample.elapsedMs - previousTime < 2500 &&
                    previousConnection == sample.network.connection) {
                    canvas.drawLine(from.first, from.second, x, y, paint)
                } else canvas.drawCircle(x, y, context.dp(2).toFloat(), paint)
                previous = x to y
                previousTime = sample.elapsedMs
                previousConnection = sample.network.connection
            }
        }
    }
}

private fun fmt(value: Any?): String = when (value) {
    null -> "N/A"
    is Double -> String.format(Locale.ROOT, "%.2f", value)
    else -> value.toString()
}
