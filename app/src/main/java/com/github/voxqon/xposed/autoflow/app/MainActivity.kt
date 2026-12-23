package com.github.voxqon.xposed.autoflow.app

import android.content.Intent
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.MAX_RULE_GROUP_LENGTH
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var adapter: RuleAdapter
    private lateinit var emptyLayout: View
    private lateinit var recyclerRules: RecyclerView
    private lateinit var search: EditText
    private lateinit var clearSearchBtn: View
    private lateinit var filter: Spinner
    private var groupFilter: String? = null
    private var filterByGroup = false
    private var visibleRules = emptyList<Rule>()
    private val runtimeUiHandler = Handler(Looper.getMainLooper())
    private var lastPhases = emptyMap<String, String?>()
    private val refreshRuntimeUi = object : Runnable {
        override fun run() {
            val current = AppPrefs.loadRules(this@MainActivity)
            val phases = current.associate { it.id to DiagnosticsUi.rulePhaseLabel(it) }
            if (phases != lastPhases) {
                val previous = lastPhases
                lastPhases = phases
                if (filter.selectedItemPosition == 3) refresh(current)
                else adapter.currentList.forEachIndexed { index, rule ->
                    if (previous[rule.id] != phases[rule.id]) adapter.notifyItemChanged(index)
                }
            }
            updateEngineStatusPill()
            runtimeUiHandler.postDelayed(this, if (phases.values.any { it?.startsWith("等待条件") == true }) 1_000 else 5_000)
        }
    }
    private val notificationPermission = ExecutionNotificationPermission(this)
    private val configurationObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refresh(AppPrefs.loadRules(this@MainActivity))
            AutomationPauseUi.refresh(this@MainActivity)
            updateEngineStatusPill()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyNightMode(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        HolidayUpdates.initialize(applicationContext)
        HolidayUpdates.check(applicationContext)
        AutomationPauseUi.bind(this)
        com.github.voxqon.xposed.autoflow.backup.AutomaticBackup.ensureScheduled(applicationContext)

        emptyLayout = findViewById(R.id.layoutEmpty)
        search = findViewById(R.id.editRuleSearch)
        clearSearchBtn = findViewById(R.id.btnClearSearch)
        filter = findViewById(R.id.spinnerRuleFilter)
        groupFilter = savedInstanceState?.getString("groupFilter")
        filterByGroup = savedInstanceState?.getBoolean("filterByGroup") ?: false

        adapter = RuleAdapter(
            onToggle = { rule, checked ->
                val list = AppPrefs.loadRules(this)
                list.indexOfFirst { it.id == rule.id }.takeIf { it >= 0 }?.let { idx ->
                    val old = list[idx]
                    val failure = if (checked && !old.configIssue.isNullOrBlank()) old.configIssue else runCatching {
                        list[idx] = old.copy(enabled = checked, updatedAt = System.currentTimeMillis())
                        AppPrefs.saveRules(this, list)
                    }.exceptionOrNull()?.let { "保存启停状态失败，请重试" }
                    if (failure == null) refresh(list) else {
                        adapter.notifyItemChanged(visibleRules.indexOfFirst { it.id == rule.id }.coerceAtLeast(0))
                        Snackbar.make(recyclerRules, failure, Snackbar.LENGTH_LONG).show()
                    }
                }
            },
            onClick = { rule ->
                EditorActivity.start(this, rule.id)
            },
            onLongClick = ::ruleMenu,
        )

        search.doAfterTextChanged {
            clearSearchBtn.visibility = if (it.isNullOrEmpty()) View.GONE else View.VISIBLE
            refresh(AppPrefs.loadRules(this))
        }
        clearSearchBtn.setOnClickListener { search.text.clear() }
        filter.adapter = ArrayAdapter(this, R.layout.item_spinner_selected, listOf("全部", "已启用", "已停用", "运行中", "异常"))
            .apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        filter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refresh(AppPrefs.loadRules(this@MainActivity))
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        recyclerRules = findViewById<RecyclerView>(R.id.recyclerRules).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            (itemAnimator as? DefaultItemAnimator)?.supportsChangeAnimations = false
            adapter = this@MainActivity.adapter
        }

        findViewById<View>(R.id.btnNewRule).setOnClickListener { EditorActivity.start(this, null) }
        findViewById<View>(R.id.btnNewRule).setOnLongClickListener { showTemplates(); true }
        findViewById<View>(R.id.btnTemplates).setOnClickListener { showTemplates() }
        findViewById<View>(R.id.btnEmptyTemplates).setOnClickListener { showTemplates() }
        findViewById<View>(R.id.btnEmptyClearFilters).setOnClickListener { clearFilters() }
        findViewById<View>(R.id.btnRuleGroups).setOnClickListener { groupMenu() }
        findViewById<View>(R.id.btnEngineSnapshot).setOnClickListener { DiagnosticsUi.environment(this) }
        findViewById<View>(R.id.btnResumeFromBanner).setOnClickListener {
            AppPrefs.setAutomationPaused(this, false)
            AutomationPauseUi.refresh(this)
        }
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
        emptyLayout.setOnClickListener { if (AppPrefs.loadRules(this).isEmpty()) EditorActivity.start(this, null) }

        contentResolver.registerContentObserver(RuleConfigContract.URI, false, configurationObserver)
        notificationPermission.requestIfNeeded()
    }

    private fun clearFilters() {
        search.text.clear()
        filter.setSelection(0)
        filterByGroup = false
        groupFilter = null
        refresh(AppPrefs.loadRules(this))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("groupFilter", groupFilter)
        outState.putBoolean("filterByGroup", filterByGroup)
        super.onSaveInstanceState(outState)
    }

    private fun showTemplates() {
        MaterialAlertDialogBuilder(this).setTitle("从模板新建")
            .setItems(RuleTemplates.titles.toTypedArray()) { _, index ->
                EditorActivity.start(this, null, template = index)
            }.setNegativeButton("取消", null).showResponsive()
    }

    private fun ruleMenu(rule: Rule) {
        val items = mutableListOf(
            "编辑规则",
            "查看状态与诊断",
            "查看该规则日志",
            "复制为停用规则",
            "移动到分组",
            "删除规则",
            "将执行动作提取为任务",
        )
        if (rule.enabled && rule.mode == RuleMode.ONE_SHOT) {
            items.add("立即运行一次")
        }
        MaterialAlertDialogBuilder(this).setTitle(rule.name)
            .setItems(items.toTypedArray()) { _, selected ->
                when (selected) {
                    0 -> EditorActivity.start(this, rule.id)
                    1 -> DiagnosticsUi.rule(this, rule)
                    2 -> startActivity(
                        Intent(this, ExecutionLogsActivity::class.java)
                            .putExtra(ExecutionLogsActivity.EXTRA_RULE_ID, rule.id),
                    )
                    3 -> {
                        val now = System.currentTimeMillis()
                        val list = AppPrefs.loadRules(this)
                        val copy = rule.copy(
                            id = UUID.randomUUID().toString(),
                            enabled = false,
                            name = "${rule.name}（副本）",
                            createdAt = now,
                            updatedAt = now,
                        )
                        list += copy
                        AppPrefs.saveRules(this, list)
                        search.text.clear()
                        filter.setSelection(0)
                        refresh(list)
                        Toast.makeText(this, "已复制为停用规则，请核对后启用", Toast.LENGTH_SHORT).show()
                        EditorActivity.start(this, copy.id)
                    }
                    4 -> chooseGroup("移动到分组") { group ->
                        AppPrefs.editRuleSet(this) { rules, _ ->
                            rules.replaceAll { if (it.id == rule.id) it.copy(group = group, updatedAt = System.currentTimeMillis()) else it }
                        }
                    }
                    5 -> confirmDelete(rule)
                    6 -> extractTask(rule)
                    7 -> Toast.makeText(
                        this,
                        runCatching { AppPrefs.runOnce(this, rule.id) }.getOrElse { "无法提交：${it.message}" },
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }.setNegativeButton("关闭", null).showResponsive()
    }

    private fun extractTask(rule: Rule) {
        if (rule.actions.isEmpty()) {
            Snackbar.make(recyclerRules, "这条规则没有可提取的执行动作", Snackbar.LENGTH_LONG).show()
            return
        }
        val name = EditText(this).apply {
            hint = "任务名称"
            setSingleLine()
            setText(rule.name.take(100))
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("提取为可复用任务")
            .setMessage("复制规则的执行动作。触发条件、退出和恢复动作仍留在该规则。")
            .setView(name).setNegativeButton("取消", null).setPositiveButton("创建任务", null).showResponsive()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val label = name.text.toString().trim()
            if (label.isBlank() || label.length > 100) {
                name.error = "请输入 1–100 字的任务名称"
                return@setOnClickListener
            }
            val id = UUID.randomUUID().toString()
            runCatching {
                AppPrefs.editTasks(this) {
                    it += com.github.voxqon.xposed.autoflow.model.AutomationTask(id, label, rule.actions,
                        System.currentTimeMillis())
                }
            }.onSuccess {
                dialog.dismiss()
                startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_TASK, id))
            }.onFailure { name.error = it.message ?: "无法创建任务" }
        }
    }

    private fun chooseGroup(title: String, includeUngrouped: Boolean = true, selected: (String?) -> Unit) {
        val groups = (if (includeUngrouped) listOf(null) else emptyList<String?>()) + AppPrefs.groups(this)
        if (groups.isEmpty()) {
            Toast.makeText(this, "请先创建分组", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this).setTitle(title)
            .setItems(groups.map { it ?: "未分组" }.toTypedArray()) { _, index -> selected(groups[index]) }
            .setNegativeButton("取消", null).showResponsive()
    }

    private fun groupMenu() {
        MaterialAlertDialogBuilder(this).setTitle("规则分组与批量操作")
            .setItems(arrayOf("筛选分组", "显示全部分组", "创建分组", "重命名分组", "删除分组", "批量启停")) { _, index ->
                when (index) {
                    0 -> chooseGroup("筛选分组") { group ->
                        groupFilter = group
                        filterByGroup = true
                        refresh(AppPrefs.loadRules(this))
                    }
                    1 -> {
                        filterByGroup = false
                        groupFilter = null
                        refresh(AppPrefs.loadRules(this))
                    }
                    2 -> editGroup(null)
                    3 -> chooseGroup("选择要重命名的分组", false, ::editGroup)
                    4 -> chooseGroup("选择要删除的分组", false) { target ->
                        if (target != null) confirmDeleteGroup(target)
                    }
                    5 -> batchToggle()
                }
            }.setNegativeButton("取消", null).showResponsive()
    }

    private fun confirmDeleteGroup(group: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除分组")
            .setMessage("确定删除分组「$group」？分组内的规则不会被删除，将转为「未分组」。")
            .setPositiveButton("删除") { _, _ ->
                AppPrefs.editRuleSet(this) { rules, groups ->
                    groups.remove(group)
                    rules.replaceAll { if (it.group == group) it.copy(group = null) else it }
                    if (groupFilter == group) {
                        groupFilter = null
                        filterByGroup = false
                    }
                }
            }
            .setNegativeButton("取消", null)
            .showResponsive()
    }

    private fun editGroup(previous: String?) {
        val padding = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            setSingleLine()
            setText(previous)
            hint = "分组名称（1–60 字）"
        }
        val wrapper = android.widget.FrameLayout(this).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (previous == null) "创建分组" else "重命名分组")
            .setView(wrapper)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .showResponsive()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = input.text.toString().trim()
            if (name.length !in 1..MAX_RULE_GROUP_LENGTH || name == "未分组" ||
                (name != previous && name in AppPrefs.groups(this))) {
                input.error = "请输入唯一的分组名称（1–60 字）"
                return@setOnClickListener
            }
            AppPrefs.editRuleSet(this) { rules, groups ->
                if (previous != null) {
                    groups.remove(previous)
                    rules.replaceAll { if (it.group == previous) it.copy(group = name) else it }
                    if (groupFilter == previous) groupFilter = name
                }
                groups.add(name)
            }
            dialog.dismiss()
        }
    }

    private fun batchToggle() {
        val candidates = visibleRules
        if (candidates.isEmpty()) {
            Toast.makeText(this, "当前列表没有可操作的规则", Toast.LENGTH_SHORT).show()
            return
        }
        val selected = mutableSetOf<String>()
        fun applyEnabled(enabled: Boolean) {
            if (selected.isEmpty()) return
            AppPrefs.editRuleSet(this) { rules, _ ->
                rules.replaceAll {
                    if (it.id in selected && it.enabled != enabled) {
                        it.copy(enabled = enabled, updatedAt = System.currentTimeMillis())
                    } else it
                }
            }
        }
        MaterialAlertDialogBuilder(this).setTitle("选择要批量启停的规则")
            .setMultiChoiceItems(candidates.map { it.name }.toTypedArray(), null) { _, index, checked ->
                if (checked) selected.add(candidates[index].id) else selected.remove(candidates[index].id)
            }
            .setPositiveButton("启用所选") { _, _ -> applyEnabled(true) }
            .setNeutralButton("停用所选") { _, _ -> applyEnabled(false) }
            .setNegativeButton("取消", null)
            .showResponsive()
    }

    private fun confirmDelete(rule: Rule) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除规则")
            .setMessage("确定删除「${rule.name}」？")
            .setPositiveButton("删除") { _, _ ->
                val list = AppPrefs.loadRules(this)
                val removedIndex = list.indexOfFirst { it.id == rule.id }
                if (removedIndex < 0) return@setPositiveButton
                val removed = list.removeAt(removedIndex)
                AppPrefs.saveRules(this, list)
                refresh(list)
                Snackbar.make(recyclerRules, "已删除「${removed.name}」", Snackbar.LENGTH_LONG)
                    .setAnchorView(R.id.btnNewRule)
                    .setAction("撤销") {
                        val current = AppPrefs.loadRules(this)
                        if (current.none { it.id == removed.id }) {
                            val insertAt = removedIndex.coerceIn(0, current.size)
                            current.add(insertAt, removed.copy(updatedAt = System.currentTimeMillis()))
                            AppPrefs.saveRules(this, current)
                            refresh(current)
                        }
                    }.show()
            }
            .setNegativeButton("取消", null)
            .showResponsive()
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(configurationObserver)
        super.onDestroy()
    }

    private fun updateEngineStatusPill() {
        val fresh = DiagnosticsUi.isEngineFresh()
        findViewById<TextView>(R.id.btnEngineSnapshot).apply {
            text = if (fresh) "引擎：近期有通信 · 点击检查" else "引擎：状态未知 · 点击检查"
            setBackgroundResource(if (fresh) R.drawable.bg_pill_success else R.drawable.bg_pill_neutral)
            setTextColor(ContextCompat.getColor(context, if (fresh) R.color.accent_success else R.color.text_muted))
        }
    }

    override fun onResume() {
        super.onResume()
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
        applyContentBottomPadding()
        val list = AppPrefs.loadRules(this)
        refresh(list)
        AutomationPauseUi.refresh(this)
        updateEngineStatusPill()
        runtimeUiHandler.removeCallbacks(refreshRuntimeUi)
        runtimeUiHandler.postDelayed(refreshRuntimeUi, 1_000)
    }

    override fun onPause() {
        runtimeUiHandler.removeCallbacks(refreshRuntimeUi)
        super.onPause()
    }

    private fun applyContentBottomPadding() {
        val base = resources.getDimensionPixelSize(R.dimen.main_content_bottom_padding)
        val extra = BottomNavHelper.bottomPaddingForFloating(this)
        recyclerRules.setPadding(0, recyclerRules.paddingTop, 0, base + extra)
        emptyLayout.setPadding(
            emptyLayout.paddingLeft,
            emptyLayout.paddingTop,
            emptyLayout.paddingRight,
            base + extra,
        )
        findViewById<View>(R.id.btnNewRule).updateLayoutParams<ViewGroup.MarginLayoutParams> {
            bottomMargin = resources.getDimensionPixelSize(R.dimen.fab_bottom_margin) + extra
        }
    }

    private fun refresh(list: List<Rule>) {
        val query = search.text.toString().trim()
        val visible = list.filter { rule ->
            val groupMatch = !filterByGroup || rule.group == groupFilter
            val queryMatch = query.isEmpty() ||
                rule.name.contains(query, ignoreCase = true) ||
                rule.triggerDescription().contains(query, ignoreCase = true) ||
                rule.actions.any { it.description().contains(query, ignoreCase = true) }
            val statusMatch = when (filter.selectedItemPosition) {
                1 -> rule.enabled
                2 -> !rule.enabled
                3 -> DiagnosticsUi.rulePhaseLabel(rule)?.let {
                    it == "执行中" || it == "已生效" || it == "等待退出" || it.startsWith("等待条件")
                } == true
                4 -> rule.configIssue != null
                else -> true
            }
            groupMatch && queryMatch && statusMatch
        }
        adapter.submitList(visible)
        visibleRules = visible
        findViewById<TextView>(R.id.btnRuleGroups).text =
            if (filterByGroup) groupFilter ?: "未分组" else "分组"
        findViewById<TextView>(R.id.textRuleCount).text =
            getString(R.string.rules_count, list.size, list.count { it.enabled })

        val hasFilter = query.isNotEmpty() || filter.selectedItemPosition != 0 || filterByGroup
        findViewById<TextView>(R.id.textEmpty).setText(if (list.isEmpty()) R.string.rules_empty else R.string.rules_no_matches)
        findViewById<TextView>(R.id.textEmptyHint).text = when {
            list.isEmpty() -> "点击右下角「新建规则」，或从常用模板快速开始"
            hasFilter -> "尝试修改搜索词或清除当前状态/分组筛选"
            else -> ""
        }
        findViewById<View>(R.id.btnEmptyTemplates).visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnEmptyClearFilters).visibility = if (list.isNotEmpty() && hasFilter) View.VISIBLE else View.GONE
        emptyLayout.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
    }
}
