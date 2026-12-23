package com.github.voxqon.xposed.autoflow.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.ExecutionLog
import com.github.voxqon.xposed.autoflow.model.ExecutionStatus
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class ExecutionLogsActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "atlt-log-reader").apply { isDaemon = true }
    }
    private val adapter = LogAdapter { showDetails(it) }
    private val handler = Handler(Looper.getMainLooper())
    private val reload = Runnable { refresh() }
    private var allLogs = emptyList<ExecutionLog>()
    private var currentLimit = ExecutionLogStore.DEFAULT_LIMIT
    private var selectedRule: String? = null
    private var selectedStatus: ExecutionStatus? = null
    private var periodDays = 0
    private var lastLoadError: String? = null
    private var syncingChips = false

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(reload)
            handler.postDelayed(reload, 150)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyNightMode(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_execution_logs)
        selectedRule = savedInstanceState?.getString(EXTRA_RULE_ID) ?: if (savedInstanceState == null) {
            intent.getStringExtra(EXTRA_RULE_ID)
        } else null
        selectedStatus = ExecutionStatus.entries.firstOrNull { it.name == savedInstanceState?.getString("status") }
        periodDays = savedInstanceState?.getInt("period") ?: 0

        findViewById<MaterialToolbar>(R.id.logsToolbar).apply {
            navigationContentDescription = "返回"
            setNavigationOnClickListener { finish() }
            menu.add(0, 1, 0, R.string.logs_refresh).setIcon(R.drawable.ic_refresh)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            menu.add(0, 3, 2, R.string.logs_clear).setIcon(R.drawable.ic_delete)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            (0 until menu.size()).forEach { index ->
                menu.getItem(index).icon?.setTint(ContextCompat.getColor(context, R.color.text_body))
            }
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> refresh()
                    3 -> MaterialAlertDialogBuilder(this@ExecutionLogsActivity)
                        .setTitle(R.string.logs_clear)
                        .setMessage("确定清空所有执行记录？此操作不可撤销。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清空") { _, _ ->
                            worker.execute {
                                runCatching { ExecutionLogStore.get(applicationContext).clear() }
                                    .onFailure { error -> showError(error) }
                            }
                        }.showResponsive()
                }
                true
            }
        }

        findViewById<View>(R.id.chipFilterRule).setOnClickListener { chooseRule() }
        findViewById<View>(R.id.btnOpenTrace).setOnClickListener { chooseTrace() }
        findViewById<View>(R.id.chipClearLogFilter).setOnClickListener { clearFilters() }
        findViewById<View>(R.id.chipLogPeriod).setOnClickListener {
            val days = listOf(0, 1, 7, 30)
            MaterialAlertDialogBuilder(this).setTitle("按记录时间筛选")
                .setSingleChoiceItems(days.map(::periodLabel).toTypedArray(), days.indexOf(periodDays)) { dialog, index ->
                    periodDays = days[index]
                    dialog.dismiss()
                    syncStatusChips()
                    applyFilterAndRender()
                }.setNegativeButton("取消", null).showResponsive()
        }
        bindStatusChips()

        findViewById<RecyclerView>(R.id.recyclerLogs).apply {
            layoutManager = LinearLayoutManager(this@ExecutionLogsActivity)
            adapter = this@ExecutionLogsActivity.adapter
        }
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
    }

    private fun chooseTrace() {
        val rules = AppPrefs.loadRules(this)
        val selected = rules.firstOrNull { it.id == selectedRule }
        if (selected != null) return DiagnosticsUi.timeline(this, selected)
        val dialog = MaterialAlertDialogBuilder(this).setTitle("判断轨迹")
        if (rules.isEmpty()) dialog.setMessage("请先创建规则").setPositiveButton("关闭", null)
        else dialog.setItems(rules.map { it.name }.toTypedArray()) { _, index ->
            DiagnosticsUi.timeline(this, rules[index])
        }.setNegativeButton("取消", null)
        dialog.showResponsive()
    }

    private fun periodLabel(days: Int) = if (days == 0) "全部时间" else "最近 $days 天"

    private fun clearFilters() {
        selectedRule = null
        selectedStatus = null
        periodDays = 0
        syncStatusChips()
        applyFilterAndRender()
    }

    private fun bindStatusChips() {
        val statusChips = listOf(
            R.id.chipStatusAll to null,
            R.id.chipStatusSuccess to ExecutionStatus.SUCCESS,
            R.id.chipStatusFailed to ExecutionStatus.FAILED,
            R.id.chipStatusSkipped to ExecutionStatus.SKIPPED,
            R.id.chipStatusSubmitted to ExecutionStatus.SUBMITTED,
        )
        statusChips.forEach { (id, status) ->
            findViewById<Chip>(id).setOnClickListener {
                if (syncingChips) return@setOnClickListener
                selectedStatus = status
                syncStatusChips()
                applyFilterAndRender()
            }
        }
        syncStatusChips()
    }

    private fun syncStatusChips() {
        syncingChips = true
        val mapping = listOf(
            R.id.chipStatusAll to null,
            R.id.chipStatusSuccess to ExecutionStatus.SUCCESS,
            R.id.chipStatusFailed to ExecutionStatus.FAILED,
            R.id.chipStatusSkipped to ExecutionStatus.SKIPPED,
            R.id.chipStatusSubmitted to ExecutionStatus.SUBMITTED,
        )
        mapping.forEach { (id, status) ->
            findViewById<Chip>(id).isChecked = selectedStatus == status
        }
        val ruleName = selectedRule?.let { id ->
            AppPrefs.loadRules(this).firstOrNull { it.id == id }?.name
                ?: allLogs.firstOrNull { it.ruleId == id }?.ruleName
                ?: id
        }
        findViewById<Chip>(R.id.chipFilterRule).text = ruleName?.let { "规则：$it" } ?: "全部规则"
        findViewById<Chip>(R.id.chipLogPeriod).text = periodLabel(periodDays)
        findViewById<Chip>(R.id.chipClearLogFilter).visibility =
            if (selectedRule != null || selectedStatus != null || periodDays != 0) View.VISIBLE else View.GONE
        syncingChips = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(EXTRA_RULE_ID, selectedRule)
        outState.putString("status", selectedStatus?.name)
        outState.putInt("period", periodDays)
        super.onSaveInstanceState(outState)
    }

    private fun chooseRule() {
        val names = AppPrefs.loadRules(this).associate { it.id to it.name }.toMutableMap()
        allLogs.forEach { names.putIfAbsent(it.ruleId, it.ruleName) }
        val rules = names.entries.sortedBy { it.value }
        MaterialAlertDialogBuilder(this).setTitle("按规则筛选")
            .setItems((listOf("全部规则") + rules.map { it.value }).toTypedArray()) { _, i ->
                selectedRule = rules.getOrNull(i - 1)?.key
                syncStatusChips()
                applyFilterAndRender()
            }.setNegativeButton("取消", null).showResponsive()
    }

    override fun onStart() {
        super.onStart()
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
        contentResolver.registerContentObserver(ExecutionLogStore.CONTENT_URI, true, observer)
        applyContentBottomPadding()
        refresh()
    }

    private fun applyContentBottomPadding() {
        val recycler = findViewById<RecyclerView>(R.id.recyclerLogs)
        val base = resources.getDimensionPixelSize(R.dimen.logs_content_bottom_padding)
        val extra = BottomNavHelper.bottomPaddingForFloating(this)
        recycler.setPadding(0, recycler.paddingTop, 0, base + extra)
        findViewById<View>(R.id.layoutLogsEmpty).apply {
            setPadding(paddingLeft, paddingTop, paddingRight, base + extra)
        }
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacks(reload)
        super.onStop()
    }

    private fun refresh() {
        if (worker.isShutdown) return
        worker.execute {
            runCatching {
                val store = ExecutionLogStore.get(applicationContext)
                val loaded = store.load()
                val limit = store.limit()
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    lastLoadError = null
                    allLogs = loaded
                    currentLimit = limit
                    syncStatusChips()
                    applyFilterAndRender()
                }
            }.onFailure { showError(it) }
        }
    }

    private fun applyFilterAndRender() {
        val since = if (periodDays == 0) Long.MIN_VALUE else System.currentTimeMillis() - periodDays * 86_400_000L
        val logs = allLogs.filter {
            (selectedRule == null || it.ruleId == selectedRule) &&
                (selectedStatus == null || it.status == selectedStatus) && it.startedAt >= since
        }
        adapter.submitList(logs)
        val hasFilter = selectedRule != null || selectedStatus != null || periodDays != 0
        val filterHint = if (hasFilter) " · 筛选后 ${logs.size} 条（共 ${allLogs.size} 条）" else ""
        findViewById<TextView>(R.id.textLogsSummary).text = if (currentLimit == 0) {
            "日志保存已关闭（保留上限为 0 条）"
        } else {
            getString(R.string.logs_summary, logs.size, currentLimit) + filterHint
        }

        val emptyLayout = findViewById<View>(R.id.layoutLogsEmpty)
        val emptyTitle = findViewById<TextView>(R.id.textLogsEmpty)
        val emptyHint = findViewById<TextView>(R.id.textLogsEmptyHint)
        val emptyBtn = findViewById<MaterialButton>(R.id.btnLogsEmptyAction)

        when {
            lastLoadError != null -> {
                emptyLayout.visibility = View.VISIBLE
                emptyTitle.text = "读取日志失败"
                emptyHint.text = lastLoadError
                emptyBtn.visibility = View.VISIBLE
                emptyBtn.text = "重试"
                emptyBtn.setOnClickListener { refresh() }
            }
            logs.isEmpty() && currentLimit == 0 -> {
                emptyLayout.visibility = View.VISIBLE
                emptyTitle.setText(R.string.logs_disabled)
                emptyHint.text = "当前日志保存数量为 0，可在设置中调整保留上限"
                emptyBtn.visibility = View.VISIBLE
                emptyBtn.text = "前往设置"
                emptyBtn.setOnClickListener {
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
            }
            logs.isEmpty() && allLogs.isNotEmpty() && hasFilter -> {
                emptyLayout.visibility = View.VISIBLE
                emptyTitle.text = "没有符合筛选条件的记录"
                emptyHint.text = "尝试切换结果筛选或查看全部规则"
                emptyBtn.visibility = View.VISIBLE
                emptyBtn.text = "清除筛选"
                emptyBtn.setOnClickListener { clearFilters() }
            }
            logs.isEmpty() -> {
                emptyLayout.visibility = View.VISIBLE
                emptyTitle.setText(R.string.logs_empty)
                emptyHint.text = "规则触发、执行或恢复后，记录将自动显示在此处"
                emptyBtn.visibility = View.GONE
            }
            else -> emptyLayout.visibility = View.GONE
        }
    }

    private fun showError(error: Throwable) = runOnUiThread {
        if (isDestroyed) return@runOnUiThread
        lastLoadError = error.message ?: error.javaClass.simpleName
        applyFilterAndRender()
    }

    private fun showDetails(log: ExecutionLog) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_log_detail, null, false)
        val statusView = view.findViewById<TextView>(R.id.detailLogStatus)
        val (bgRes, fgRes) = statusColors(log.status)
        statusView.text = log.status.label
        statusView.setBackgroundResource(bgRes)
        statusView.setTextColor(ContextCompat.getColor(this, fgRes))

        view.findViewById<TextView>(R.id.detailLogPhase).text = log.phase
        view.findViewById<TextView>(R.id.detailLogDuration).text = "${log.durationMs} ms"
        view.findViewById<TextView>(R.id.detailLogTime).text = "触发时间：${formatTime(log.startedAt)}"
        view.findViewById<TextView>(R.id.detailLogReason).text = log.reason.ifBlank { "（无附加触发说明）" }

        val stepsBox = view.findViewById<LinearLayout>(R.id.boxLogSteps)
        if (log.steps.isEmpty()) {
            stepsBox.addView(TextView(this).apply {
                text = "没有需要执行的动作"
                setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                textSize = 13f
            })
        } else {
            val density = resources.displayMetrics.density
            log.steps.forEachIndexed { index, step ->
                val stepCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_item_chip)
                    val pad = (10 * density).toInt()
                    setPadding(pad, pad, pad, pad)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = (8 * density).toInt() }
                }
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val title = TextView(this).apply {
                    text = "${index + 1}. ${step.name}"
                    setTextColor(ContextCompat.getColor(context, R.color.text_title))
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val (sBg, sFg) = statusColors(step.status)
                val badge = TextView(this).apply {
                    text = step.status.label
                    setBackgroundResource(sBg)
                    setTextColor(ContextCompat.getColor(context, sFg))
                    textSize = 11f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding((8 * density).toInt(), (2 * density).toInt(), (8 * density).toInt(), (2 * density).toInt())
                }
                header.addView(title)
                header.addView(badge)
                stepCard.addView(header)
                if (step.detail.isNotBlank()) {
                    stepCard.addView(TextView(this).apply {
                        text = step.detail
                        setTextColor(ContextCompat.getColor(context, R.color.text_body))
                        textSize = 13f
                        setTextIsSelectable(true)
                        setPadding(0, (6 * density).toInt(), 0, 0)
                    })
                }
                stepsBox.addView(stepCard)
            }
        }

        val plainCopyText = buildString {
            append("${formatTime(log.startedAt)}\n${log.phase} · ${log.status.label} · ${log.durationMs} ms")
            append("\n${log.reason}\n")
            if (log.steps.isEmpty()) append("\n没有需要执行的动作")
            log.steps.forEachIndexed { index, step ->
                append("\n${index + 1}. ${step.name} · ${step.status.label}\n${step.detail}\n")
            }
        }

        MaterialAlertDialogBuilder(this).setTitle(log.ruleName)
            .setView(view)
            .setNeutralButton("复制") { _, _ ->
                MaterialAlertDialogBuilder(this).setTitle("复制执行日志")
                    .setMessage("日志可能含应用或设备名称、位置和命令等敏感信息。请检查后再分享。")
                    .setNegativeButton("取消", null).setPositiveButton("复制") { _, _ ->
                        getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("执行日志", plainCopyText))
                    }.showResponsive()
            }
            .setPositiveButton("关闭", null).showResponsive()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RULE_ID = "filter_rule_id"
    }
}

private fun statusColors(status: ExecutionStatus): Pair<Int, Int> = when (status) {
    ExecutionStatus.SUCCESS -> R.drawable.bg_pill_success to R.color.accent_success
    ExecutionStatus.FAILED -> R.drawable.bg_pill_danger to R.color.accent_danger
    ExecutionStatus.SUBMITTED -> R.drawable.bg_pill_primary to R.color.primary
    ExecutionStatus.SKIPPED -> R.drawable.bg_pill_warning to R.color.accent_warning
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

private class LogAdapter(private val clicked: (ExecutionLog) -> Unit) :
    ListAdapter<ExecutionLog, LogAdapter.Holder>(object : DiffUtil.ItemCallback<ExecutionLog>() {
        override fun areItemsTheSame(old: ExecutionLog, new: ExecutionLog) = old.id == new.id
        override fun areContentsTheSame(old: ExecutionLog, new: ExecutionLog) = old == new
    }) {
    class Holder(view: View) : RecyclerView.ViewHolder(view)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_execution_log, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val log = getItem(position)
        holder.itemView.apply {
            findViewById<TextView>(R.id.textLogName).text = log.ruleName
            findViewById<TextView>(R.id.textLogMeta).text =
                "${formatTime(log.startedAt)} · ${log.phase} · ${log.durationMs} ms"
            findViewById<TextView>(R.id.textLogReason).text = log.reason
            findViewById<TextView>(R.id.textLogStatus).apply {
                text = log.status.label
                val (bg, fg) = statusColors(log.status)
                setBackgroundResource(bg)
                setTextColor(ContextCompat.getColor(context, fg))
            }
            val stepsSummary = findViewById<TextView>(R.id.textLogStepsSummary)
            if (log.steps.isEmpty()) {
                stepsSummary.visibility = View.GONE
            } else {
                stepsSummary.visibility = View.VISIBLE
                val failedCount = log.steps.count { it.status == ExecutionStatus.FAILED }
                val skippedCount = log.steps.count { it.status == ExecutionStatus.SKIPPED }
                val parts = mutableListOf("${log.steps.size} 个步骤")
                if (failedCount > 0) parts += "$failedCount 失败"
                if (skippedCount > 0) parts += "$skippedCount 跳过"
                if (failedCount == 0 && skippedCount == 0) parts += "点击查看详情"
                stepsSummary.text = parts.joinToString(" · ")
            }
            setOnClickListener { clicked(log) }
        }
    }
}
