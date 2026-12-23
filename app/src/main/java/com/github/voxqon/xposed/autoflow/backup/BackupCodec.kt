package com.github.voxqon.xposed.autoflow.backup

import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleJson
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.ScheduleMode
import com.github.voxqon.xposed.autoflow.model.ALL_DAYS_MASK
import com.github.voxqon.xposed.autoflow.model.MAX_ACTION_DELAY_SECONDS
import com.github.voxqon.xposed.autoflow.model.MAX_RULE_GROUP_LENGTH
import com.github.voxqon.xposed.autoflow.model.MAX_RULE_PRIORITY
import com.github.voxqon.xposed.autoflow.model.MAX_TIMER_CATCH_UP_MINUTES
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.AutomationTask
import com.github.voxqon.xposed.autoflow.model.TaskLibrary
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import org.json.JSONArray
import org.json.JSONObject

data class BackupData(val rules: List<Rule>, val logLimit: Int, val groups: List<String> = emptyList(),
    val tasks: List<AutomationTask> = emptyList())

object BackupCodec {
    const val MAX_BYTES = 5 * 1024 * 1024
    private const val FORMAT = "autotasklite.backup"

    fun encode(data: BackupData): String = JSONObject().put("format", FORMAT)
        .put("version", 2).put("createdAt", System.currentTimeMillis())
        .put("rules", JSONArray(RuleJson.rulesToJson(data.rules)))
        .put("groups", JSONArray(data.groups))
        .put("tasks", TaskLibrary.encode(data.tasks))
        .put("logLimit", data.logLimit).toString(2)

    internal fun encodeForStorage(data: BackupData): String = encode(data).also { decode(it) }

    fun decode(json: String): BackupData {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "备份文件超过 5 MiB" }
        val o = JSONObject(json)
        require(o.getString("format") == FORMAT && integer(o, "version") in 1L..2L) {
            "不支持的备份格式或版本"
        }
        val limit = integer(o, "logLimit")
        require(limit in 0L..ExecutionLogStore.MAX_LIMIT.toLong()) { "备份中的日志数量无效" }
        val array = o.getJSONArray("rules")
        require(array.length() <= 1000) { "备份中的规则过多" }
        val ids = mutableSetOf<String>()
        val rules = (0 until array.length()).map { i ->
            val raw = array.getJSONObject(i)
            require(raw.get("enabled") is Boolean) { "规则状态无效" }
            val rule = requireNotNull(RuleJson.ruleFromJson(raw)) { "规则内容无效" }
            require(!raw.getBoolean("enabled") || rule.configIssue == null) { "启用的备份规则包含无效条件或动作" }
            require(!raw.has("group") || validGroup(raw.opt("group"))) { "规则分组名称无效" }
            require(integer(raw, "timerCatchUpMinutes", 0) in 0..MAX_TIMER_CATCH_UP_MINUTES.toLong()) { "定时补跑窗口无效" }
            require(integer(raw, "priority", 0) in -MAX_RULE_PRIORITY.toLong()..MAX_RULE_PRIORITY.toLong()) { "规则优先级无效" }
            require(!raw.has("volumeArbitration") || raw.opt("volumeArbitration") is Boolean) { "音量仲裁开关无效" }
            require(Regex("[A-Za-z0-9_-]{1,128}").matches(rule.id) && ids.add(rule.id)) {
                "规则标识无效或重复"
            }
            listOf("conditions" to rule.conditions.size, "actions" to rule.actions.size,
                "exitConditions" to rule.exitConditions.size, "restoreActions" to rule.restoreActions.size)
                .forEach { (key, count) ->
                    require(raw.getJSONArray(key).length() == count) { "备份包含无法识别的条件或动作" }
                }
            require(raw.optString("triggerMode", "all") in setOf("all", "any")) { "条件组合方式无效" }
            require(integer(raw, "cooldownSeconds", 0L) in 0L..604800L) { "冷却时间无效" }
            require(integer(raw, "allowedDaysMask", ALL_DAYS_MASK.toLong()) in 1L..ALL_DAYS_MASK.toLong()) { "触发日期无效" }
            val scheduleMode = raw.optString("scheduleMode", "everyday")
            require(ScheduleMode.fromCode(scheduleMode) != null) { "触发日期模式无效" }
            fun validateActions(items: JSONArray, top: Boolean) {
                for (index in 0 until items.length()) {
                    val item = items.getJSONObject(index)
                    require(integer(item, "delaySeconds", 0L) in 0L..MAX_ACTION_DELAY_SECONDS) {
                        "动作延迟无效"
                    }
                    if (item.optString("type") == ActionType.IF_ELSE.code) {
                        require(top && RuleJson.actionFromJson(item)?.branch != null) { "条件分支无效或嵌套" }
                        validateActions(item.getJSONArray("then"), false)
                        validateActions(item.getJSONArray("else"), false)
                    }
                }
            }
            validateActions(raw.getJSONArray("actions"), true)
            validateActions(raw.getJSONArray("restoreActions"), true)
            (rule.conditions + rule.exitConditions).forEach {
                require(it.type != ConditionType.GROUP ||
                    (it.children.isNotEmpty() && it.children.none { child -> child.type == ConditionType.GROUP })) {
                    "条件组为空、嵌套或包含无法识别的条件"
                }
            }
            rule
        }
        val groups = if (o.has("groups")) o.getJSONArray("groups").let { groups ->
            require(groups.length() <= 1000) { "备份中的分组过多" }
            (0 until groups.length()).map { index ->
                val name = groups.get(index)
                require(validGroup(name)) { "分组名称无效" }
                name as String
            }.distinct()
        } else emptyList()
        val tasks = if (o.has("tasks")) TaskLibrary.decode(o.getJSONArray("tasks")) else emptyList()
        tasks.forEach { TaskLibrary.resolve(it.actions, tasks, it.id) }
        rules.forEach {
            TaskLibrary.resolve(it.actions + it.restoreActions, tasks)
        }
        return BackupData(rules, limit.toInt(), groups, tasks)
    }

    private fun validGroup(name: Any?) = name is String && name.isNotBlank() && name.length <= MAX_RULE_GROUP_LENGTH

    private fun integer(json: JSONObject, key: String, default: Long? = null): Long {
        if (!json.has(key) && default != null) return default
        val value = json.opt(key)
        require(value is Number && value.toDouble().isFinite() &&
            value.toDouble() == value.toLong().toDouble()) { "备份中的 $key 必须为整数" }
        return value.toLong()
    }
}
