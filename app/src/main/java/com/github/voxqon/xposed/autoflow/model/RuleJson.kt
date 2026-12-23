package com.github.voxqon.xposed.autoflow.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 规则 JSON 序列化/反序列化工具。
 * 使用平台内置 org.json（boot classpath 自带，system_server / SystemUI / 普通 App 均可用），
 * 不引入第三方依赖。
 */
object RuleJson {

    /** 旧规则没有 scheduleMode 时，按 allowedDaysMask 反推日期模式以保留原语义。 */
    fun resolveScheduleMode(mask: Int): ScheduleMode = when (mask and ALL_DAYS_MASK) {
        ALL_DAYS_MASK -> ScheduleMode.EVERYDAY
        WEEKDAYS_MASK -> ScheduleMode.WEEKDAYS
        WEEKEND_MASK -> ScheduleMode.WEEKEND
        else -> ScheduleMode.CUSTOM_DAYS
    }

    private const val WEEKDAYS_MASK = 0b0011111
    private const val WEEKEND_MASK = 0b1100000

    fun conditionToJson(c: Condition): JSONObject = JSONObject()
        .put("type", c.type.code)
        .put("param", c.param ?: "")
        .put("param2", c.param2 ?: "")
        .apply { c.placeName?.let { put("placeName", it) } }
        .apply { c.appName?.let { put("appName", it) } }
        .apply { if (c.sustainSeconds != 0L) put("sustainSeconds", c.sustainSeconds) }
        .apply {
            if (c.type == ConditionType.GROUP) {
                put("children", JSONArray().apply { c.children.forEach { put(conditionToJson(it)) } })
            }
        }

    fun conditionFromJson(o: JSONObject): Condition? {
        val t = ConditionType.fromCode(o.optString("type")) ?: return null
        if (t == ConditionType.GROUP) {
            val array = o.optJSONArray("children")
            val children = mutableListOf<Condition>()
            if (array == null || array.length() !in 1..100) return Condition(t)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return Condition(t)
                // Reject malformed or nested groups as a whole instead of broadening their meaning.
                if (item.optString("type") == ConditionType.GROUP.code) return Condition(t)
                children += conditionFromJson(item) ?: return Condition(t)
            }
            return Condition(t, children = children)
        }
        val p = o.optString("param").takeIf { it.isNotEmpty() }
        val p2 = o.optString("param2").takeIf { it.isNotEmpty() }
        val placeName = o.optString("placeName").takeIf { it.isNotBlank() }
        val appName = o.optString("appName").takeIf { it.isNotBlank() }
        val duration = o.optLong("sustainSeconds", 0L)
        return Condition(t, p, p2, placeName, appName, sustainSeconds = duration).takeIf {
            duration in 0L..MAX_SUSTAIN_SECONDS && (duration == 0L || it.supportsSustain())
        }
    }

    fun actionToJson(a: Action): JSONObject = JSONObject()
        .put("type", a.type.code)
        .put("param", a.param ?: "")
        .put("param2", a.param2 ?: "")
        .put("delaySeconds", a.delaySeconds.coerceIn(0L, MAX_ACTION_DELAY_SECONDS))
        .apply { a.appName?.let { put("appName", it) } }
        .apply { a.branch?.let { branch ->
            put("condition", conditionToJson(branch.condition))
            put("then", JSONArray().apply { branch.whenTrue.forEach { put(actionToJson(it)) } })
            put("else", JSONArray().apply { branch.whenFalse.forEach { put(actionToJson(it)) } })
        } }
        .apply { a.wait?.let { wait ->
            put("condition", conditionToJson(wait.condition))
            put("timeoutSeconds", wait.timeoutSeconds)
            put("onTimeout", wait.onTimeout.name)
            put("then", JSONArray().apply { wait.whenSatisfied.forEach { put(actionToJson(it)) } })
            put("else", JSONArray().apply { wait.whenTimeout.forEach { put(actionToJson(it)) } })
        } }
        .apply { a.resultBranch?.let { result ->
            put("success", JSONArray().apply { result.success.forEach { put(actionToJson(it)) } })
            put("failure", JSONArray().apply { result.failure.forEach { put(actionToJson(it)) } })
        } }

    fun actionFromJson(o: JSONObject): Action? = decodeAction(o, 0, intArrayOf(MAX_CONFIG_ACTIONS))

    private fun decodeAction(o: JSONObject, depth: Int, remaining: IntArray): Action? {
        if (--remaining[0] < 0 || depth > MAX_ACTION_DEPTH) return null
        val t = ActionType.fromCode(o.optString("type")) ?: return null
        val p = o.optString("param").takeIf { it.isNotEmpty() }
        val p2 = o.optString("param2").takeIf { it.isNotEmpty() }
        val appName = o.optString("appName").takeIf { it.isNotBlank() }
        val delaySeconds = o.optLong("delaySeconds", 0L).coerceIn(0L, MAX_ACTION_DELAY_SECONDS)
        fun children(key: String, required: Boolean = true): List<Action> {
            if (!required && !o.has(key)) return emptyList()
            val array = o.getJSONArray(key)
            require(array.length() <= MAX_CONFIG_ACTIONS)
            return (0 until array.length()).map {
                requireNotNull(decodeAction(array.getJSONObject(it), depth + 1, remaining))
            }
        }
        val action = Action(t, p, p2, appName, delaySeconds)
        if (t == ActionType.WAIT_UNTIL) return runCatching {
            val wait = WaitSpec(
                requireNotNull(conditionFromJson(o.getJSONObject("condition"))), o.getLong("timeoutSeconds"),
                children("then"), WaitTimeout.valueOf(o.getString("onTimeout")), children("else"),
            )
            require(wait.isValid())
            action.copy(wait = wait)
        }.getOrNull()
        if (t == ActionType.HTTP_REQUEST) return runCatching {
            require(p != null && CREDENTIAL_ID.matches(p) && p2 == null)
            action.copy(resultBranch = if (o.has("success") || o.has("failure"))
                ActionResultBranch(children("success", false), children("failure", false)) else null)
        }.getOrNull()
        if (t == ActionType.TASK_REFERENCE && (p == null || !CREDENTIAL_ID.matches(p))) return null
        if (t != ActionType.IF_ELSE) return action
        if (depth > 0) return null
        // Keep an invalid branch as an inert step. Never choose "else" for malformed data.
        val branch = runCatching {
            val condition = requireNotNull(conditionFromJson(o.getJSONObject("condition")))
            require(ActionBranch.validCondition(condition))
            ActionBranch(condition, children("then"), children("else")).also {
                require(it.whenTrue.isNotEmpty() || it.whenFalse.isNotEmpty())
            }
        }.getOrNull()
        return Action(t, delaySeconds = delaySeconds, branch = branch)
    }

    fun ruleToJson(r: Rule): JSONObject = JSONObject()
        .put("id", r.id)
        .put("name", r.name)
        .put("enabled", r.enabled)
        .put("conditions", JSONArray().apply { r.conditions.forEach { put(conditionToJson(it)) } })
        .put("actions", JSONArray().apply { r.actions.forEach { put(actionToJson(it)) } })
        .put("exitConditions", JSONArray().apply { r.exitConditions.forEach { put(conditionToJson(it)) } })
        .put("restoreActions", JSONArray().apply { r.restoreActions.forEach { put(actionToJson(it)) } })
        .put("createdAt", r.createdAt)
        .put("updatedAt", r.updatedAt)
        .put("triggerMode", r.triggerMode.code)
        .put("cooldownSeconds", r.cooldownSeconds.coerceIn(0L, MAX_RULE_COOLDOWN_SECONDS))
        .put("allowedDaysMask", (r.allowedDaysMask and ALL_DAYS_MASK).takeIf { it != 0 } ?: ALL_DAYS_MASK)
        .put("scheduleMode", r.scheduleMode.code)
        .put("ruleMode", r.mode.code)
        .apply { r.group?.let { put("group", it) } }
        .put("timerCatchUpMinutes", r.timerCatchUpMinutes)
        .put("volumeArbitration", r.volumeArbitration)
        .put("priority", r.priority)
        .apply {
            if (r.settingArbitration) put("settingArbitration", true)
            if (r.recoveryPolicy != RecoveryPolicy.RESTORE) put("recoveryPolicy", r.recoveryPolicy.name)
            r.configIssue?.let { put("configIssue", it) }
        }

    fun ruleFromJson(o: JSONObject): Rule? {
        val id = o.optString("id").takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
        // No field in legacy rules: even rules without exits used to stay active.
        val mode = if (o.has("ruleMode")) RuleMode.fromCode(o.optString("ruleMode")) ?: return null
            else RuleMode.STATEFUL
        val conditions = mutableListOf<Condition>()
        val actions = mutableListOf<Action>()
        val exitConditions = mutableListOf<Condition>()
        val restoreActions = mutableListOf<Action>()
        var configIssue = o.optString("configIssue").take(100).takeIf { it.isNotBlank() }
        val budget = intArrayOf(MAX_CONFIG_ACTIONS)
        val invalid = "配置包含无法识别、无效或超出上限的条件或动作"
        fun appendItems(key: String, destination: MutableList<Condition>, decode: (JSONObject) -> Condition?) {
            val array = o.optJSONArray(key) ?: run { if (o.has(key)) configIssue = invalid; return }
            if (array.length() > 100) configIssue = invalid
            for (i in 0 until minOf(array.length(), 100)) {
                val item = array.optJSONObject(i)
                val parsed = item?.let { runCatching { decode(it) }.getOrNull() }
                if (parsed == null || (parsed.type == ConditionType.GROUP && parsed.children.isEmpty())) configIssue = invalid
                if (parsed != null) destination.add(parsed)
            }
        }
        fun appendActions(key: String, destination: MutableList<Action>) {
            val array = o.optJSONArray(key) ?: run { if (o.has(key)) configIssue = invalid; return }
            if (array.length() > MAX_CONFIG_ACTIONS) configIssue = invalid
            for (i in 0 until minOf(array.length(), MAX_CONFIG_ACTIONS)) {
                val item = array.optJSONObject(i)
                val parsed = item?.let { runCatching { decodeAction(it, 0, budget) }.getOrNull() }
                if (parsed == null || (parsed.type == ActionType.IF_ELSE && parsed.branch == null)) configIssue = invalid
                if (parsed != null) destination.add(parsed)
            }
        }
        appendItems("conditions", conditions) { conditionFromJson(it) }
        appendActions("actions", actions)
        appendItems("exitConditions", exitConditions) { conditionFromJson(it) }
        appendActions("restoreActions", restoreActions)

        val recovery = runCatching { RecoveryPolicy.valueOf(o.optString("recoveryPolicy", "RESTORE")) }.getOrNull()
        if (recovery == null || (o.has("settingArbitration") && o.opt("settingArbitration") !is Boolean)) configIssue = invalid
        return Rule(
            id = id,
            name = o.optString("name").takeIf { it.isNotBlank() } ?: id,
            enabled = configIssue == null && o.optBoolean("enabled", true),
            conditions = conditions,
            actions = actions,
            exitConditions = exitConditions,
            restoreActions = restoreActions,
            createdAt = o.optLong("createdAt", 0L),
            updatedAt = o.optLong("updatedAt", 0L),
            triggerMode = TriggerMode.fromCode(o.optString("triggerMode")) ?: TriggerMode.ALL,
            cooldownSeconds = o.optLong("cooldownSeconds", 0L)
                .coerceIn(0L, MAX_RULE_COOLDOWN_SECONDS),
            allowedDaysMask = (o.optInt("allowedDaysMask", ALL_DAYS_MASK) and ALL_DAYS_MASK)
                .takeIf { it != 0 } ?: ALL_DAYS_MASK,
            scheduleMode = ScheduleMode.fromCode(o.optString("scheduleMode", ""))
                ?: resolveScheduleMode(o.optInt("allowedDaysMask", ALL_DAYS_MASK)),
            mode = mode,
            group = o.optString("group").takeIf { it.isNotBlank() && it.length <= MAX_RULE_GROUP_LENGTH },
            timerCatchUpMinutes = o.optInt("timerCatchUpMinutes").coerceIn(0, MAX_TIMER_CATCH_UP_MINUTES),
            volumeArbitration = o.optBoolean("volumeArbitration"),
            priority = o.optInt("priority").coerceIn(-MAX_RULE_PRIORITY, MAX_RULE_PRIORITY),
            settingArbitration = o.optBoolean("settingArbitration"),
            recoveryPolicy = recovery ?: RecoveryPolicy.RESTORE,
            configIssue = configIssue,
        )
    }

    private val CREDENTIAL_ID = Regex("[A-Za-z0-9_-]{1,128}")

    /** 规则列表 -> JSON 字符串（写入 SharedPreferences 的单个 key）。 */
    fun rulesToJson(rules: List<Rule>): String {
        val arr = JSONArray()
        rules.forEach { arr.put(ruleToJson(it)) }
        return arr.toString()
    }

    /** JSON 字符串 -> 规则列表，坏数据逐条跳过并尽量多恢复。 */
    fun rulesFromJson(json: String?): List<Rule> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val out = mutableListOf<Rule>()
            for (i in 0 until arr.length()) {
                val rule = runCatching { ruleFromJson(arr.getJSONObject(i)) }.getOrNull()
                if (rule != null) out.add(rule)
            }
            out
        }.getOrDefault(emptyList())
    }
}
