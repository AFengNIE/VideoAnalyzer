package com.example.videoanalyzer

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

internal fun AppCompatActivity.showLicenses() {
    val documents = linkedMapOf(
        "VideoAnalyzer · 2.1.0" to "NOTICE.txt",
        "VideoAnalyzer · MIT" to "MIT.txt",
        "FFmpeg · LGPL 2.1+" to "LGPL-2.1.txt",
        "Haivision SRT · MPL 2.0" to "MPL-2.0.txt",
        "Android / Kotlin · Apache 2.0" to "Apache-2.0.txt",
        "LLVM / libc++" to "LLVM.txt",
        "Android 运行依赖" to "runtime.txt"
    )
    val labels = documents.keys.toTypedArray()
    AlertDialog.Builder(this).setTitle(R.string.licenses_title)
        .setItems(labels) { _, index ->
            val label = labels[index]
            val file = documents.getValue(label)
            thread(name = "LicenseReader") {
                val contents = runCatching {
                    assets.open("licenses/$file").bufferedReader().use { it.readText() }
                }.getOrDefault("无法读取许可文件")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this).setTitle(label).setMessage(contents)
                            .setPositiveButton(android.R.string.ok, null).show()
                    }
                }
            }
        }.setNegativeButton(android.R.string.cancel, null).show()
}
