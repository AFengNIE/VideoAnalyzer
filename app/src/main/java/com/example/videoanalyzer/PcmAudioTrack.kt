package com.example.videoanalyzer

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import androidx.annotation.Keep

/** Owned by the native audio worker. All AudioTrack calls stay on that worker. */
@Keep
internal class PcmAudioTrack {
    private val track: AudioTrack

    init {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val rate = 48_000
        val channels = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBytes = AudioTrack.getMinBufferSize(rate, channels, encoding)
        check(minBytes > 0) { "AudioTrack output format unavailable" }
        val builder = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(rate).setChannelMask(channels).setEncoding(encoding).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBytes, rate / 10 * 4))
        if (Build.VERSION.SDK_INT >= 26) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        track = builder.build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            error("AudioTrack initialization failed")
        }
    }

    fun writePcm(data: ByteArray, offset: Int, size: Int): Int =
        track.write(data, offset, size, AudioTrack.WRITE_NON_BLOCKING)

    fun start() = track.play()

    fun flush() {
        track.pause()
        track.flush()
    }

    fun close() {
        try {
            flush()
        } finally {
            track.release()
        }
    }

    fun head(): Int = track.playbackHeadPosition

    fun volume(level: Float) {
        track.setVolume(level)
    }

    fun underruns(): Int = track.underrunCount
}

@Keep
internal object NativeAudio {
    init {
        System.loadLibrary("videoanalyzer_srt")
    }

    external fun setVolume(volume: Int)
    external fun status(): String
}
