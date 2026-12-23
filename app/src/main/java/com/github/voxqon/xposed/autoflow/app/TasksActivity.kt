package com.github.voxqon.xposed.autoflow.app

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.AutomationTask
import com.github.voxqon.xposed.autoflow.model.TaskLibrary
import com.github.voxqon.xposed.autoflow.model.leaves
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.UUID

class TasksActivity : AppCompatActivity() {
    private lateinit var rows: LinearLayout
    private lateinit var search: EditText
    private val runTaps = mutableMapOf<String, Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyNightMode(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tasks)
        rows = findViewById(R.id.taskRows)
        search = findViewById(R.id.taskSearch)
        findViewById<MaterialButton>(R.id.newTask).setOnClickListener { open("") }
        search.doAfterTextChanged { draw() }
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav))
    }

    override fun onResume() {
        super.onResume()
        draw()
    }

    private fun open(id: String) = startActivity(Intent(this, EditorActivity::class.java)
        .putExtra(EditorActivity.EXTRA_TASK, id))

    private fun draw() {
        val all = AppPrefs.loadTasks(this)
        val rules = AppPrefs.loadRules(this)
        val logs = ExecutionLogStore.get(this).load()
        rows.removeAllViews()
        val filtered = all.filter { it.name.contains(search.text.toString().trim(), ignoreCase = true) }
        if (filtered.isEmpty()) {
            rows.addView(TextView(this).apply {
                text = if (all.isEmpty()) "还没有任务。新建一个任务后，可在多个规则中复用。" else "没有匹配的任务"
                setPadding(0, dp(16), 0, dp(16))
            })
        }
        filtered.forEach { task ->
            val refs = rules.filter { TaskLibrary.references(it.actions + it.restoreActions, task.id) }
            val tasks = all.filter { it.id != task.id && TaskLibrary.references(it.actions, task.id) }
            val log = logs.firstOrNull { it.ruleId == "task-${task.id}" }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(12), 0, dp(8))
            }
            box.addView(TextView(this).apply {
                text = task.name
                textSize = 18f
            })
            box.addView(TextView(this).apply {
                text = "${task.actions.size} 项动作 · ${refs.size + tasks.size} 处引用" +
                    (log?.let { " · 最近：${it.status.label}" } ?: "")
            })
            val bar = LinearLayout(this)
            fun button(label: String, act: () -> Unit) {
                bar.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    minHeight = dp(48)
                    text = label
                    setOnClickListener { act() }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            button("运行") {
                val now = android.os.SystemClock.elapsedRealtime()
                if (runTaps[task.id]?.let { now - it < 1_000 } != true) {
                    runTaps[task.id] = now
                    val risks = runCatching { TaskLibrary.resolve(task.actions, all, task.id) }.getOrDefault(task.actions)
                        .flatMap { it.leaves() }.any { it.type.highRisk }
                    if (risks) MaterialAlertDialogBuilder(this).setTitle("运行包含高权限动作的任务？")
                        .setNegativeButton("取消", null).setPositiveButton("运行") { _, _ -> run(task.id) }.showResponsive()
                    else run(task.id)
                }
            }
            button("编辑") { open(task.id) }
            button("更多") {
                val actions = arrayOf("取消本次运行", "查看引用", "复制", "添加到桌面", "设为快捷磁贴任务", "删除")
                MaterialAlertDialogBuilder(this).setTitle(task.name).setItems(actions) { _, i ->
                    when (i) {
                        0 -> toast(AppPrefs.taskRequest(this, task.id, cancel = true))
                        1 -> MaterialAlertDialogBuilder(this).setTitle("引用此任务")
                            .setItems((refs.map { "规则 · ${it.name}" } + tasks.map { "任务 · ${it.name}" })
                                .ifEmpty { listOf("尚无引用") }.toTypedArray()) { _, index ->
                                if (index in refs.indices) EditorActivity.start(this, refs[index].id)
                                else tasks.getOrNull(index - refs.size)?.let { open(it.id) }
                            }.setPositiveButton("完成", null).showResponsive()
                        2 -> change { it.add(task.copy(id = UUID.randomUUID().toString(), name = (task.name + " 副本").take(100))) }
                        3 -> pin(task)
                        4 -> {
                            tilePrefs(this).edit().putString("id", task.id).apply()
                            toast("已选择任务。请从系统快捷设置编辑区添加「运行任务」磁贴。")
                        }
                        5 -> {
                            val owners = refs.map { "规则 · ${it.name}" } + tasks.map { "任务 · ${it.name}" }
                            val confirm = MaterialAlertDialogBuilder(this).setTitle("删除 ${task.name}？")
                                .setNegativeButton("取消", null)
                            if (owners.isNotEmpty()) confirm.setMessage("以下引用将改为当前动作，之后不再随任务更新：\n\n" +
                                owners.joinToString("\n"))
                            confirm.setPositiveButton(if (owners.isEmpty()) "删除" else "转换后删除") { _, _ ->
                                runCatching { AppPrefs.deleteTask(this, task.id, owners.isNotEmpty()) }
                                    .onSuccess { draw() }.onFailure { toast(it.message ?: "删除任务失败") }
                            }.showResponsive()
                        }
                    }
                }.showResponsive()
            }
            box.addView(bar)
            rows.addView(box)
        }
    }

    private fun change(edit: (MutableList<AutomationTask>) -> Unit) {
        runCatching { AppPrefs.editTasks(this, edit) }
            .onFailure { toast(it.message ?: "无法保存任务") }.onSuccess { draw() }
    }

    private fun pin(task: AutomationTask) {
        val manager = getSystemService(ShortcutManager::class.java)
        if (manager?.isRequestPinShortcutSupported != true) return toast("当前桌面不支持固定快捷方式")
        val info = ShortcutInfo.Builder(this, "task-${task.id}").setShortLabel(task.name.take(28))
            .setIcon(Icon.createWithResource(this, R.drawable.ic_play))
            .setIntent(Intent(this, TaskShortcutActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("id", task.id))
            .build()
        runCatching { manager.requestPinShortcut(info, null) }
            .onFailure { toast("无法添加桌面快捷方式") }
    }

    private fun run(id: String) = toast(runCatching { AppPrefs.taskRequest(this, id) }.getOrDefault("无法连接规则引擎"))
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}

private fun tilePrefs(ctx: Context) = ctx.getSharedPreferences("task_tile", Context.MODE_PRIVATE)

class TaskShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("id")
        val all = AppPrefs.loadTasks(this)
        val task = all.firstOrNull { it.id == id }
        if (task == null) {
            Toast.makeText(this, "任务已删除或未设置，请在任务页选择", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, TasksActivity::class.java))
            finish()
            return
        }
        fun run() {
            Toast.makeText(this, runCatching { AppPrefs.taskRequest(this, task.id) }
                .getOrDefault("无法连接规则引擎"), Toast.LENGTH_SHORT).show()
            finish()
        }
        val steps = runCatching { TaskLibrary.resolve(task.actions, all, task.id) }.getOrDefault(task.actions)
        if (steps.flatMap { it.leaves() }.any { it.type.highRisk }) {
            android.app.AlertDialog.Builder(this).setTitle("运行包含高权限动作的任务？")
                .setNegativeButton("取消") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .setPositiveButton("运行") { _, _ -> run() }.show()
        } else run()
    }
}

class TaskTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val launch = Intent(this, TaskShortcutActivity::class.java).setAction(Intent.ACTION_VIEW)
            .putExtra("id", tilePrefs(this).getString("id", null)).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        unlockAndRun {
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 76, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            else launchOnOlderAndroid(launch)
        }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun launchOnOlderAndroid(intent: Intent) {
        // The PendingIntent overload was added in API 34.
        if (Build.VERSION.SDK_INT < 34) startActivityAndCollapse(intent)
    }
}
