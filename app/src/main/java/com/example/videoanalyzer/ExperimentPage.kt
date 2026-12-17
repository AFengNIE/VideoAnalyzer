package com.example.videoanalyzer

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import java.util.Locale

internal class ExperimentPage(context: Context, private val store: ExperimentStore,
    private val requestExport: (String, String) -> Unit) : ScrollView(context) {
    private val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
    }
    private val status = TextView(context)
    private val feedback = TextView(context)
    private val name = EditText(context).apply {
        hint = "实验名称"
        setSingleLine()
    }
    private val history = Spinner(context)
    private var records = emptyList<ExperimentInfo>()
    private var selectedId: String? = null
    private var loading = false
    private var reportedFailure: String? = null
    private val start = Button(context).apply { text = "开始记录" }
    private val stop = Button(context).apply { text = "停止记录" }
    private val detail = Button(context).apply { text = "实验详情" }
    private val export = Button(context).apply { text = "导出 CSV" }
    private val delete = Button(context).apply { text = "删除" }

    init {
        addView(body)
        body.addView(TextView(context).apply { text = "实验记录"; textSize = 20f })
        body.addView(status)
        body.addView(name)
        val create = Button(context).apply {
            text = "创建实验"
            setOnClickListener {
                report("")
                store.create(name.text.toString()) { result ->
                    result.onSuccess { id -> name.text.clear(); reload(id) }
                        .onFailure(::showError)
                }
            }
        }
        body.addView(create)
        buttons(start, stop)
        body.addView(TextView(context).apply { text = "历史实验"; textSize = 18f })
        body.addView(history, LinearLayout.LayoutParams(-1, context.dp(48)))
        buttons(detail, export, delete)
        body.addView(feedback)
        history.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>) { selectedId = null; refresh() }
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                selectedId = records.getOrNull(position)?.id
                refresh()
            }
        }
        start.setOnClickListener {
            val id = selectedId ?: return@setOnClickListener
            store.start(id) { result ->
                result.onSuccess { report(""); reload(id) }.onFailure(::showError)
            }
        }
        stop.setOnClickListener {
            stop.isEnabled = false
            store.stop { result ->
                result.onSuccess { report("记录已保存"); reload() }.onFailure { showError(it); refresh() }
            }
        }
        detail.setOnClickListener {
            selected()?.let {
                AlertDialog.Builder(context).setTitle(it.name).setMessage(it.details).setPositiveButton("关闭", null).show()
            }
        }
        export.setOnClickListener {
            val record = selected() ?: return@setOnClickListener
            val names = record.csvNames.toTypedArray()
            AlertDialog.Builder(context).setTitle("选择 CSV 文件").setItems(names) { _, item ->
                requestExport(record.id, names[item])
            }.setNegativeButton("取消", null).show()
        }
        delete.setOnClickListener {
            val item = selected() ?: return@setOnClickListener
            AlertDialog.Builder(context).setTitle("删除实验").setMessage(item.name)
                .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                    store.delete(item.id) { result ->
                        result.onSuccess { report("已删除实验"); reload() }.onFailure(::showError)
                    }
                }.show()
        }
        refresh()
    }

    private fun buttons(vararg actions: Button) {
        body.addView(LinearLayout(context).apply {
            val cfg = resources.configuration
            val stack = cfg.screenWidthDp < actions.size * 116 * cfg.fontScale
            orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            actions.forEach {
                addView(it, if (stack) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
            }
        })
    }

    fun reload(preferred: String? = selectedId) {
        if (loading && preferred == null) return
        loading = true
        store.list { result ->
            loading = false
            result.onSuccess { items ->
                records = items
                history.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                    items.map { it.name + " · " + when (it.status) {
                        "complete" -> "已完成"; "created" -> "待开始"; "recording" -> "记录中"
                        "interrupted" -> "已中断"; else -> "记录异常"
                    } })
                val index = items.indexOfFirst { it.id == preferred }.coerceAtLeast(0)
                selectedId = items.getOrNull(index)?.id
                if (items.isNotEmpty()) history.setSelection(index)
                refresh()
            }.onFailure(::showError)
        }
    }

    private fun selected() = records.firstOrNull { it.id == selectedId }

    fun refresh() {
        val active = store.runningId
        val current = selected()
        if (active == null) status.text = "当前未记录" else {
            val s = (SystemClock.elapsedRealtime() - store.startElapsed).coerceAtLeast(0) / 1000
            status.text = String.format(Locale.ROOT, "记录中  %02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        }
        start.isEnabled = active == null && current?.status == "created"
        stop.isEnabled = active != null
        detail.isEnabled = current != null
        export.isEnabled = current != null && current.id != active && current.csvNames.isNotEmpty()
        delete.isEnabled = current != null && current.id != active
        val failure = store.lastFailure
        if (failure != null && failure != reportedFailure) {
            reportedFailure = failure
            report("记录异常 · " + failure)
            reload()
        }
    }

    fun exportResult(result: Result<Unit>) {
        result.onSuccess { report("CSV 已导出") }.onFailure(::showError)
    }
    private fun showError(error: Throwable) = report(error.message ?: "操作失败")
    private fun report(message: String) { feedback.text = message }
}
