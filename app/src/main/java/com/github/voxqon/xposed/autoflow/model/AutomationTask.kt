package com.github.voxqon.xposed.autoflow.model

import org.json.JSONArray
import org.json.JSONObject

data class AutomationTask(val id: String, val name: String, val actions: List<Action>, val updatedAt: Long)

object TaskLibrary {
    fun encode(tasks: List<AutomationTask>): JSONArray = JSONArray().apply {
        tasks.forEach { task ->
            put(JSONObject().put("id", task.id).put("name", task.name).put("updatedAt", task.updatedAt)
                .put("actions", JSONArray().apply { task.actions.forEach { put(RuleJson.actionToJson(it)) } }))
        }
    }

    fun decode(array: JSONArray): List<AutomationTask> {
        require(array.length() <= 500) { "任务数量超过上限" }
        val ids = HashSet<String>()
        return List(array.length()) { i ->
            val item = array.getJSONObject(i)
            val id = item.getString("id")
            val name = item.getString("name")
            val actions = item.getJSONArray("actions")
            require(SignalKey.ruleId.matches(id) && id.length <= 100 && ids.add(id)) { "任务标识无效或重复" }
            require(name.isNotBlank() && name.length <= 100 && actions.length() in 1..MAX_CONFIG_ACTIONS) { "任务名称或动作数量无效" }
            AutomationTask(id, name, List(actions.length()) { step ->
                requireNotNull(RuleJson.actionFromJson(actions.getJSONObject(step))) { "任务包含不可识别的动作" }
            }, item.optLong("updatedAt"))
        }
    }

    fun resolve(actions: List<Action>, tasks: List<AutomationTask>, originalId: String? = null): List<Action> {
        if (actions.none { action -> action.leaves().any { it.type == ActionType.TASK_REFERENCE } }) return actions
        val byId = tasks.associateBy { it.id }
        var budget = MAX_CONFIG_ACTIONS
        fun visit(sequence: List<Action>, stack: Set<String>, depth: Int): List<Action> {
            require(depth <= 8) { "任务或分支嵌套过深" }
            return sequence.flatMap { item ->
                require(--budget >= 0) { "任务展开后的动作数量超过上限" }
                if (item.type == ActionType.TASK_REFERENCE) {
                    val id = requireNotNull(item.param) { "未选择要运行的任务" }
                    require(id !in stack) { "检测到任务循环引用" }
                    val task = requireNotNull(byId[id]) { "引用的任务不存在" }
                    val expanded = visit(task.actions, stack + id, depth + 1)
                    if (item.delaySeconds > 0L) {
                        // A dedicated delay preserves the first step's own delay, including branch steps.
                        val gate = Action(ActionType.TASK_REFERENCE, delaySeconds = item.delaySeconds,
                            resultBranch = ActionResultBranch(expanded, emptyList()))
                        listOf(gate)
                    } else expanded
                } else listOf(item.copy(
                    branch = item.branch?.let { it.copy(
                        whenTrue = visit(it.whenTrue, stack, depth + 1),
                        whenFalse = visit(it.whenFalse, stack, depth + 1),
                    ) },
                    wait = item.wait?.let { it.copy(
                        whenSatisfied = visit(it.whenSatisfied, stack, depth + 1),
                        whenTimeout = visit(it.whenTimeout, stack, depth + 1),
                    ) },
                    resultBranch = item.resultBranch?.let { it.copy(
                        success = visit(it.success, stack, depth + 1),
                        failure = visit(it.failure, stack, depth + 1),
                    ) },
                ))
            }
        }
        return visit(actions, setOfNotNull(originalId), 0)
    }

    fun references(actions: List<Action>, id: String): Boolean =
        actions.any { action -> action.leaves().any { it.type == ActionType.TASK_REFERENCE && it.param == id } }

    fun inline(actions: List<Action>, target: AutomationTask): List<Action> = actions.flatMap { item ->
        if (item.type == ActionType.TASK_REFERENCE && item.param == target.id) {
            val first = target.actions.first()
            val combined = first.delaySeconds + item.delaySeconds
            require(combined in 0..MAX_ACTION_DELAY_SECONDS) { "转换后的动作延迟超出上限" }
            listOf(first.copy(delaySeconds = combined)) + target.actions.drop(1)
        } else listOf(item.copy(
            branch = item.branch?.let { it.copy(whenTrue = inline(it.whenTrue, target), whenFalse = inline(it.whenFalse, target)) },
            wait = item.wait?.let { it.copy(whenSatisfied = inline(it.whenSatisfied, target), whenTimeout = inline(it.whenTimeout, target)) },
            resultBranch = item.resultBranch?.let { it.copy(success = inline(it.success, target), failure = inline(it.failure, target)) },
        ))
    }

    fun remap(actions: List<Action>, ids: Map<String, String>): List<Action> = actions.map { item ->
        item.copy(
            param = if (item.type == ActionType.TASK_REFERENCE) ids[item.param] ?: item.param else item.param,
            branch = item.branch?.let { it.copy(whenTrue = remap(it.whenTrue, ids), whenFalse = remap(it.whenFalse, ids)) },
            wait = item.wait?.let { it.copy(whenSatisfied = remap(it.whenSatisfied, ids), whenTimeout = remap(it.whenTimeout, ids)) },
            resultBranch = item.resultBranch?.let { it.copy(success = remap(it.success, ids), failure = remap(it.failure, ids)) },
        )
    }
}
