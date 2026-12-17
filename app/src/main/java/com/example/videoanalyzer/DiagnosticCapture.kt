package com.example.videoanalyzer

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File

internal class DiagnosticCapture(val directory: File, val peer: String) {
    companion object {
        fun read(context: Context?): DiagnosticCapture? {
            if (context == null || context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
            val directory = File(context.filesDir, "srt-diagnostics")
            val marker = File(directory, "enabled")
            val peer = runCatching {
                if (!marker.isFile || marker.length() > 64) return null
                marker.readText().trim()
            }.getOrNull() ?: return null
            return DiagnosticCapture(directory, peer)
        }
    }
}
