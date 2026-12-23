package com.github.voxqon.xposed.autoflow.app

import android.content.Context
import android.content.SharedPreferences
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleJson
import com.github.voxqon.xposed.autoflow.store.RuleStore
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import org.json.JSONArray
import org.json.JSONObject
import com.github.voxqon.xposed.autoflow.model.AutomationTask
import com.github.voxqon.xposed.autoflow.model.TaskLibrary

/**
 * 模块 App 侧的规则读写（SharedPreferences + JSON）。
 * 文件名/键名与 Hook 侧 RuleStore 严格对应：
 *   prefs "auto_task_rules" key "rules_json"
 *   prefs "auto_task_config" key "allow_shell"
 * 私有首选项通过校验调用 UID 的 ContentProvider 提供给系统规则引擎。
 */
object AppPrefs {

    private val lock = Any()
    private const val KEY_GROUPS = "rule_groups"
    private const val KEY_TASKS = "tasks"
    private const val UI_PREFS = "auto_task_ui"
    private const val KEY_NIGHT_MODE = "night_mode"
    private fun sharedPrefs(ctx: Context, name: String): SharedPreferences =
        ctx.getSharedPreferences(name, Context.MODE_PRIVATE)

    private fun notifyChanged(ctx: Context) {
        runCatching { ctx.contentResolver.notifyChange(RuleConfigContract.URI, null) }
            .onFailure { android.util.Log.w("XposedAutoFlow", "Configuration notification failed", it) }
    }

    private fun prefs(ctx: Context): SharedPreferences = sharedPrefs(ctx, RuleStore.PREFS_NAME)

    private fun config(ctx: Context): SharedPreferences = sharedPrefs(ctx, RuleStore.CONFIG_PREFS)

    fun loadRules(ctx: Context): MutableList<Rule> =
        RuleJson.rulesFromJson(prefs(ctx).getString(RuleStore.KEY_RULES, null)).toMutableList()

    fun saveRules(ctx: Context, rules: List<Rule>) = synchronized(lock) {
        prefs(ctx).edit().putString(RuleStore.KEY_RULES, RuleJson.rulesToJson(rules)).apply()
        notifyChanged(ctx)
    }

    fun groups(ctx: Context): List<String> = synchronized(lock) {
        (prefs(ctx).getStringSet(KEY_GROUPS, emptySet()).orEmpty() + loadRules(ctx).mapNotNull { it.group }).sorted()
    }

    fun ruleSet(ctx: Context): Pair<List<Rule>, List<String>> = synchronized(lock) {
        loadRules(ctx) to groups(ctx)
    }

    fun editRuleSet(ctx: Context, update: (MutableList<Rule>, MutableSet<String>) -> Unit) = synchronized(lock) {
        val rules = loadRules(ctx)
        val groups = groups(ctx).toMutableSet()
        update(rules, groups)
        prefs(ctx).edit().putString(RuleStore.KEY_RULES, RuleJson.rulesToJson(rules))
            .putStringSet(KEY_GROUPS, groups).apply()
        notifyChanged(ctx)
    }

    fun loadTasks(ctx: Context): List<AutomationTask> = runCatching {
        TaskLibrary.decode(JSONArray(prefs(ctx).getString(KEY_TASKS, "[]")))
    }.getOrDefault(emptyList())

    fun editTasks(ctx: Context, edit: (MutableList<AutomationTask>) -> Unit) = synchronized(lock) {
        val tasks = loadTasks(ctx).toMutableList()
        edit(tasks)
        val json = TaskLibrary.encode(tasks)
        TaskLibrary.decode(json).forEach { TaskLibrary.resolve(it.actions, tasks, it.id) }
        check(prefs(ctx).edit().putString(KEY_TASKS, json.toString()).commit()) { "无法保存任务" }
        notifyChanged(ctx)
    }

    fun deleteTask(ctx: Context, id: String, inlineReferences: Boolean) = synchronized(lock) {
        val tasks = loadTasks(ctx)
        val target = requireNotNull(tasks.firstOrNull { it.id == id }) { "任务已经不存在" }
        val remaining = tasks.filterNot { it.id == id }
        val rules = loadRules(ctx)
        val referenced = rules.any { TaskLibrary.references(it.actions + it.restoreActions, id) } ||
            remaining.any { TaskLibrary.references(it.actions, id) }
        require(inlineReferences || !referenced) { "此任务已被引用，请先查看受影响的规则与任务" }
        val now = System.currentTimeMillis()
        val updatedTasks = remaining.map {
            if (!TaskLibrary.references(it.actions, id)) it
            else it.copy(actions = TaskLibrary.inline(it.actions, target), updatedAt = now)
        }
        val updatedRules = rules.map {
            if (!TaskLibrary.references(it.actions + it.restoreActions, id)) it
            else it.copy(actions = TaskLibrary.inline(it.actions, target),
                restoreActions = TaskLibrary.inline(it.restoreActions, target), updatedAt = now)
        }
        TaskLibrary.decode(TaskLibrary.encode(updatedTasks)).forEach { TaskLibrary.resolve(it.actions, updatedTasks, it.id) }
        val roundTrip = RuleJson.rulesFromJson(RuleJson.rulesToJson(updatedRules)).associateBy { it.id }
        require(updatedRules.filter { it.updatedAt == now }.all { rule ->
            roundTrip[rule.id]?.let { it.configIssue == null && it.actions == rule.actions && it.restoreActions == rule.restoreActions } == true
        }) { "转换后的动作数量或分支深度超出上限" }
        replaceRules(ctx, updatedRules, groups(ctx), updatedTasks)
    }

    fun replaceRules(ctx: Context, rules: List<Rule>, groups: List<String> = groups(ctx),
        tasks: List<AutomationTask> = loadTasks(ctx)) = synchronized(lock) {
        check(prefs(ctx).edit().putString(RuleStore.KEY_RULES, RuleJson.rulesToJson(rules))
            .putStringSet(KEY_GROUPS, groups.toSet()).putString(KEY_TASKS, TaskLibrary.encode(tasks).toString()).commit()) {
            "无法写入恢复的规则"
        }
        notifyChanged(ctx)
    }

    fun shellAllowed(ctx: Context): Boolean =
        config(ctx).getBoolean(RuleStore.KEY_SHELL, false)

    fun setShellAllowed(ctx: Context, allow: Boolean) {
        config(ctx).edit().putBoolean(RuleStore.KEY_SHELL, allow).apply()
        notifyChanged(ctx)
    }

    fun floatingBottomBar(ctx: Context): Boolean =
        config(ctx).getBoolean(RuleStore.KEY_FLOATING_BOTTOM_BAR, false)

    fun setFloatingBottomBar(ctx: Context, floating: Boolean) {
        config(ctx).edit().putBoolean(RuleStore.KEY_FLOATING_BOTTOM_BAR, floating).apply()
        notifyChanged(ctx)
    }

    fun notifyExecution(ctx: Context): Boolean =
        config(ctx).getBoolean(RuleStore.KEY_NOTIFY_EXECUTION, true)

    fun setNotifyExecution(ctx: Context, notify: Boolean) {
        config(ctx).edit().putBoolean(RuleStore.KEY_NOTIFY_EXECUTION, notify).apply()
        notifyChanged(ctx)
    }

    fun automationPaused(ctx: Context): Boolean = config(ctx).getBoolean(RuleStore.KEY_AUTOMATION_PAUSED, false)
    fun pauseChangedAt(ctx: Context): Long = config(ctx).getLong("pause_changed_at", Long.MIN_VALUE)

    fun setAutomationPaused(ctx: Context, paused: Boolean) {
        if (automationPaused(ctx) == paused) return
        config(ctx).edit().putBoolean(RuleStore.KEY_AUTOMATION_PAUSED, paused)
            .putLong("pause_changed_at", System.currentTimeMillis()).apply()
        notifyChanged(ctx)
    }

    fun runOnce(ctx: Context, id: String): String =
        ctx.contentResolver.call(RuleConfigContract.URI, RuleConfigContract.MANUAL_RUN, id, null)
            ?.getString("message") ?: "规则引擎不可用"

    fun taskRequest(ctx: Context, id: String, cancel: Boolean = false): String =
        ctx.contentResolver.call(RuleConfigContract.URI,
            if (cancel) RuleConfigContract.CANCEL_RUN else RuleConfigContract.RUN_TASK,
            if (cancel) "task-$id" else id, null)?.getString("message") ?: "规则引擎不可用"

    fun nightMode(ctx: Context): Int =
        sharedPrefs(ctx, UI_PREFS).getInt(KEY_NIGHT_MODE, androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    fun setNightMode(ctx: Context, mode: Int) {
        sharedPrefs(ctx, UI_PREFS).edit().putInt(KEY_NIGHT_MODE, mode).apply()
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(mode)
    }

    fun applyNightMode(ctx: Context) {
        val mode = nightMode(ctx)
        if (androidx.appcompat.app.AppCompatDelegate.getDefaultNightMode() != mode) {
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    fun configurationSnapshot(ctx: Context): String = synchronized(lock) {
        JSONObject().put("rules", prefs(ctx).getString(RuleStore.KEY_RULES, "[]"))
            .put("tasks", prefs(ctx).getString(KEY_TASKS, "[]"))
            .put("initialized", prefs(ctx).contains(RuleStore.KEY_RULES))
            .put("shellAllowed", shellAllowed(ctx))
            .put("floatingBottomBar", floatingBottomBar(ctx))
            .put("notifyExecution", notifyExecution(ctx)).toString()
    }

    /** Never overwrite a saved list, including an intentionally saved empty list. */
    fun importLegacy(ctx: Context, json: String?): Boolean = synchronized(lock) {
        if (json == null || json.toByteArray(Charsets.UTF_8).size > RuleConfigContract.MAX_SNAPSHOT_BYTES ||
            prefs(ctx).contains(RuleStore.KEY_RULES)) return false
        val valid = runCatching {
            val array = JSONArray(json)
            (0 until array.length()).all { RuleJson.ruleFromJson(array.getJSONObject(it)) != null }
        }.getOrDefault(false)
        if (!valid) return false
        if (!prefs(ctx).edit().putString(RuleStore.KEY_RULES, json).commit()) return false
        notifyChanged(ctx)
        true
    }
}
