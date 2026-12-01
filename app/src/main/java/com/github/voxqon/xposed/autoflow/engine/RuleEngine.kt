package com.github.voxqon.xposed.autoflow.engine

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.ChinaHoliday
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.GeofenceSpec
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.model.MAX_RULE_COOLDOWN_SECONDS
import com.github.voxqon.xposed.autoflow.model.TriggerSchedule
import com.github.voxqon.xposed.autoflow.model.TimeRangeSpec
import com.github.voxqon.xposed.autoflow.store.RuleStore
import com.github.voxqon.xposed.autoflow.util.XLog
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * 规则引擎 —— 核心流程：
 *
 *   条件监听（各 Hook 注册器 / 接收器 / 观察者产生 Event）
 *        -> onEvent(e)
 *        -> 规则匹配：
 *             触发：日期允许、按规则的全部/任一组合模式满足，且由本事件新满足；冷却期内跳过
 *             -> 标记“已触发”，按顺序执行 actions（先捕获原值；单个动作可延迟）
 *        -> 已触发规则检查退出：
 *             任一退出条件经历“未满足 -> 满足”（或关系；避免触发时已成立就立刻恢复）
 *             -> 执行 restoreActions / 写回原值，回到未触发状态
 *
 * 引擎只评估“已启用”规则；所有逻辑运行在独立 HandlerThread，不阻塞 Hook 调用线程。
 */
class RuleEngine(
    private val state: StateStore,
    private val executor: ActionExecutor,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val engineThread = HandlerThread("atlt-engine").apply { start() }
    private val handler = Handler(engineThread.looper)
    private val manualBridge = android.os.Messenger(Handler(engineThread.looper) { message ->
        if (RuleStore.isModuleCaller(message.sendingUid)) {
            val id = message.data.getString("id")
            if (id != null && Regex("[A-Za-z0-9_-]{1,128}").matches(id)) {
                runCatching { runOnce(id) }.onFailure { XLog.e("manual run failed", it) }
            }
        }
        true
    })
    private var paused = false
    private var pauseChangedAt = Long.MIN_VALUE
    private var clockChangedAt = Long.MIN_VALUE
    private val timerHistory = TimerHistory()
    private val timerEditedAt = HashMap<String, Long>()
    private var wakeScheduler: ((Long?) -> Unit)? = null
    private var nextWake: Long? = null
    private var wakeInputs: Triple<List<Rule>, Boolean, Set<String>>? = null

    private data class TriggeredState(
        val rule: Rule,
        val exitSatisfiedAtTrigger: BooleanArray,
        val exitObservedFalse: BooleanArray,
        val triggeredAtWall: Long,
    )

    private class PendingActionRun(val rule: Rule)

    /** ruleId -> exit hysteresis state captured when the rule triggered. */
    private val triggered = HashMap<String, TriggeredState>()
    private val lastTriggeredAt = HashMap<String, Long>()
    private val consumedTicks = HashMap<String, Map<Condition, Long>>()
    private val lastSignals = LinkedHashMap<Pair<String, String?>, Pair<String?, String?>>()
    private val pendingActionRuns = HashMap<String, PendingActionRun>()
    private val observedEvents = HashSet<String>()
    private val recentRelevant = HashMap<String, ArrayDeque<Pair<String, Long>>>()
    private var diagnosticsReporter: ((JSONObject) -> Unit)? = null
    private var lastReport = -1L

    private var started = false
    private var tickScheduled = false
    private var nextTickAt = 0L
    private val tick = Runnable {
        tickScheduled = false
        post(Event(EventTypes.TICK))
    }
    private var loadedRules: List<Rule>? = null
    private var enabledRules: List<Rule> = emptyList()
    private var geofenceConditions: List<Condition> = emptyList()
    @Volatile private var geofenceObserver: ((List<Condition>, Boolean) -> Unit)? = null
    private var lastGeofenceConditions: List<Condition>? = null
    private var lastGeofenceLocationEnabled: Boolean? = null

    /** 仅由 30s 心跳驱动的持续型条件类型。 */
    private val tickDriven = setOf(
        ConditionType.TIMER,
        ConditionType.TIME_RANGE,
        ConditionType.SCREEN_ON_FOR,
        ConditionType.SCREEN_OFF_FOR,
    )

    private companion object {
        const val TICK_INTERVAL_MS = 30_000L
        const val RULES_REFRESH_INTERVAL_MS = 60_000L
    }

    init {
        // Persisted action values are restored before the engine begins evaluating events.
        XLog.i("RuleEngine initialized")
    }

    fun post(event: Event) {
        handler.post { runCatching { onEvent(event) }.onFailure { XLog.e("event ${event.type} eval failed", it) } }
    }

    fun refreshHolidayData() {
        handler.post {
            ChinaHoliday.invalidate()
            wakeInputs = null
            if (started) scheduleWake(enabledRules, wallClock(), evaluatedTimer = false)
        }
    }

    fun configurationChanged() = handler.post {
        RuleStore.invalidate()
        evaluateRules(Event(EventTypes.CONFIGURATION))
    }

    fun useRuntimeStorage(directory: java.io.File) = handler.post {
        directory.mkdirs()
        timerHistory.load(directory)
        executor.enableVolumeJournal(directory)
    }

    fun installWakeScheduler(schedule: (Long?) -> Unit) = handler.post {
        wakeScheduler = schedule
        wakeInputs = null
    }

    fun clockChanged() = handler.post {
        clockChangedAt = wallClock()
        timerEditedAt.clear()
        wakeInputs = null
        evaluateRules(Event(EventTypes.CONFIGURATION))
    }

    fun wakeTimer() = handler.post {
        wakeInputs = null
        onEvent(Event(EventTypes.TICK))
    }

    internal fun runOnce(id: String) {
        val rule = RuleStore.loadFresh()?.firstOrNull { it.id == id }
        val now = SystemClock.elapsedRealtime()
        val reason = when {
            !started -> "规则引擎尚未启动"
            RuleStore.automationPaused() -> "自动化已暂停"
            rule == null -> "无法读取已保存的规则"
            !rule.enabled || rule.mode != RuleMode.ONE_SHOT -> "仅已启用的一次性规则可手动运行"
            id in pendingActionRuns || executor.isPending(id) -> "规则仍在执行"
            cooldownRemaining(rule, now) > 0 -> "规则处于冷却期"
            lastTriggeredAt[id]?.let { now - it in 0 until 1_000L } == true -> "忽略重复点击"
            else -> null
        }
        if (reason != null) {
            executor.executeSkipped(id, rule?.name ?: id, "手动执行", reason)
            return
        }
        checkNotNull(rule)
        lastTriggeredAt[id] = now
        executeActions(rule, "手动执行", "用户请求运行一次", rule.actions, capture = false)
    }

    internal fun setDiagnosticsReporter(reporter: (JSONObject) -> Unit) {
        handler.post { diagnosticsReporter = reporter }
    }

    fun recoverPersistedState() {
        handler.post {
            runCatching { executor.restorePersistedAll() }
                .onFailure { XLog.e("persisted state recovery failed", it) }
        }
    }

    /** Observe enabled geofence conditions and location availability without coupling the engine to Android APIs. */
    fun setGeofenceObserver(observer: ((List<Condition>, Boolean) -> Unit)?) {
        handler.post {
            geofenceObserver = observer
            lastGeofenceConditions = null
            lastGeofenceLocationEnabled = null
        }
    }

    /** 引擎入口：先更新状态快照，再评估规则。 */
    private fun onEvent(e: Event) {
        if (e.type == EventTypes.SCREEN_ON && state.screenOn && state.screenOnSince >= 0) {
            evaluateRules(Event(EventTypes.TICK))
            return
        }
        if (e.type == EventTypes.SCREEN_OFF && !state.screenOn && state.screenOffSince >= 0) return
        updateState(e)
        observedEvents += e.type
        val repeated = isRepeatedSignal(e)
        when (e.type) {
            EventTypes.APP_FG -> {
                val key = e.pkg ?: return
                // Ignore redundant resumes without dropping a real A -> B -> A transition.
                if (!state.noteForeground(key)) return
                // 派生“离开应用”事件
                val prev = state.prevForegroundPkg
                if (prev != null && prev != key) {
                    evaluateRules(Event(EventTypes.APP_LEFT, pkg = prev))
                }
            }
        }
        evaluateRules(e, repeated)
        if (e.type == EventTypes.SCREEN_ON) evaluateRules(Event(EventTypes.TICK))
    }

    // Some ROMs emit both a hook callback and an equivalent broadcast. Keep legacy rules'
    // event handling intact; one-shot rules need a changed signal before being armed again.
    private fun isRepeatedSignal(e: Event): Boolean {
        val target = when (e.type) {
            EventTypes.BTDEV -> e.value?.substringAfterLast('|')?.lowercase(java.util.Locale.ROOT)
            EventTypes.GEOFENCE -> e.value2
            EventTypes.SSID, EventTypes.BATTERY, EventTypes.CHARGER, EventTypes.WIFI, EventTypes.BT,
            EventTypes.LOCATION, EventTypes.ROTATION, EventTypes.DND, EventTypes.KEYGUARD, EventTypes.POWER_SAVE,
            EventTypes.NIGHT_MODE, EventTypes.HEADSET, EventTypes.AIRPLANE, EventTypes.HOTSPOT,
            EventTypes.WIFI_CONNECTION -> null
            else -> return false
        }
        if (e.type == EventTypes.BT && e.value == "off") lastSignals.keys.removeAll { it.first == EventTypes.BTDEV }
        if (e.type == EventTypes.WIFI && e.value == "off") lastSignals.remove(EventTypes.SSID to null)
        if (e.type == EventTypes.LOCATION && e.value == "off") lastSignals.keys.removeAll { it.first == EventTypes.GEOFENCE }
        val key = e.type to target
        val signal = (if (e.type == EventTypes.BTDEV) null else e.value) to
            (if (e.type == EventTypes.SSID || e.type == EventTypes.BTDEV) e.value2 else null)
        val previous = lastSignals.remove(key)
        if (lastSignals.size >= 128) lastSignals.remove(lastSignals.keys.first())
        lastSignals[key] = signal
        return previous == signal
    }

    private fun updateState(e: Event) {
        when (e.type) {
            EventTypes.SCREEN_ON -> state.noteScreen(true, SystemClock.elapsedRealtime())
            EventTypes.SCREEN_OFF -> state.noteScreen(false, SystemClock.elapsedRealtime())
            EventTypes.WIFI -> {
                if (e.value == "on") state.wifiOn = true
                if (e.value == "off") {
                    state.wifiOn = false
                    state.currentSsid = null
                    state.wifiConnected = false
                }
            }
            EventTypes.SSID -> {
                // 连接：更新 SSID（Wi-Fi 必然开启）；断开：仅清除 SSID，
                // Wi-Fi 本身未必关闭（断开 != 关闭），不能写 wifiOn=false
                if (e.value2 == "connect") {
                    state.currentSsid = e.value
                    state.wifiOn = true
                    state.wifiConnected = true
                } else {
                    state.currentSsid = null
                    state.wifiConnected = false
                }
            }
            EventTypes.BT -> state.noteBluetooth(e.value == "on")
            EventTypes.BTDEV -> state.noteBluetoothDevice(e.value, e.value2 == "connect")
            EventTypes.LOCATION -> {
                state.locationOn = e.value == "on"
                if (!state.locationOn) state.clearGeofences()
            }
            EventTypes.ROTATION -> state.rotationLocked = e.value == "locked"
            EventTypes.DND -> state.dndOn = e.value == "on"
            EventTypes.CHARGER -> state.charging = e.value == "on"
            EventTypes.BATTERY -> {
                state.batteryLevel = e.value?.toIntOrNull() ?: state.batteryLevel
                if (e.value2 != null) state.charging = e.value2 == "on"
            }
            EventTypes.KEYGUARD -> {
                state.keyguardShown = e.value == "shown"
                state.keyguardKnown = true
            }
            EventTypes.POWER_SAVE -> state.powerSaveOn = e.value == "on"
            EventTypes.NIGHT_MODE -> state.nightModeOn = e.value == "on"
            EventTypes.HEADSET -> state.headsetConnected = e.value == "on"
            EventTypes.AIRPLANE -> state.airplaneModeOn = e.value == "on"
            EventTypes.HOTSPOT -> state.hotspotOn = e.value == "on"
            EventTypes.WIFI_CONNECTION -> {
                state.wifiConnected = e.value == "on"
                if (e.value == "off") state.currentSsid = null
            }
            EventTypes.BT_CONNECTION -> state.noteBluetoothConnectionKnown()
            EventTypes.GEOFENCE -> if (state.locationOn) {
                state.noteGeofence(e.value2, e.value,
                    e.extras["locationElapsedMs"]?.toLongOrNull() ?: SystemClock.elapsedRealtime())
            }
            EventTypes.NOTIF, EventTypes.APP_COLD, EventTypes.APP_KILLED, EventTypes.TICK -> Unit
        }
    }

    /** 规则匹配核心：只评估启用规则；触发 -> 已触发；退出 -> 恢复 -> 未触发。 */
    private fun evaluateRules(e: Event, repeated: Boolean = false) {
        if (!started) return
        val rules: List<Rule> = try {
            val loaded = RuleStore.load()
            if (loaded !== loadedRules) {
                val previousRules = enabledRules
                val previousLoaded = loadedRules?.associateBy { it.id }
                loadedRules = loaded
                enabledRules = loaded.filter { it.enabled }
                val wall = wallClock()
                if (previousLoaded != null) enabledRules.forEach { rule ->
                    val previous = previousLoaded[rule.id]
                    if (previous == null || !previous.enabled || !sameTriggerConfig(previous, rule)) {
                        timerEditedAt[rule.id] = wall
                    }
                }
                val ids = loaded.mapTo(mutableSetOf()) { it.id }
                timerEditedAt.keys.retainAll(ids)
                executor.updateRuleOrder(enabledRules)
                geofenceConditions = enabledRules.asSequence()
                    .flatMap { it.conditions.asSequence() + if (it.mode == RuleMode.STATEFUL)
                        it.exitConditions.asSequence() else emptySequence() }
                    .flatMap { it.leaves().asSequence() }
                    .filter { it.type == ConditionType.GEOFENCE }
                    .distinct()
                    .toList()
                reconcileRules(enabledRules, previousRules)
            }
            enabledRules
        } catch (t: Throwable) {
            XLog.e("load rules failed", t)
            // 载入失败也要维持心跳链，否则定时/持续时长条件永久停摆
            if (e.type == EventTypes.TICK) rescheduleTick(RULES_REFRESH_INTERVAL_MS)
            return
        }
        maybeScheduleTick(rules)
        syncGeofenceObserver()
        val previousPause = paused
        val automation = RuleStore.automationSettings()
        paused = automation.paused
        pauseChangedAt = automation.changedAt

        val now = SystemClock.elapsedRealtime()
        val wallTimeMillis = wallClock()

        val diagnosticMatches = if (diagnosticsReporter != null && reportDue(now)) HashMap<String, Boolean>() else null
        // ---- 触发：未触发规则，按组合模式满足且至少一个条件由本事件新满足 ----
        for (r in rules) {
            if (paused || (previousPause && e.type == EventTypes.TICK) || e.type == EventTypes.CONFIGURATION) break
            if (repeated && r.mode == RuleMode.ONE_SHOT) continue
            if (synchronized(triggered) { triggered.containsKey(r.id) } ||
                pendingActionRuns.containsKey(r.id) || executor.isPending(r.id) || r.conditions.isEmpty()) continue
            if (cooldownRemaining(r, now) > 0) continue
            val stateful = r.mode == RuleMode.STATEFUL
            val opportunities = if (!stateful && e.type == EventTypes.TICK) tickOpportunities(r, now, wallTimeMillis)
                else emptyMap()
            val previous = consumedTicks[r.id].orEmpty()
            val timers = r.conditions.flatMap { it.leaves() }.filter { it.type == ConditionType.TIMER }
                .mapNotNull { condition ->
                    val candidate = TimerSchedule.recent(condition, wallTimeMillis,
                        if (e.type == EventTypes.TICK) r.timerCatchUpMinutes else 0,
                        maxOf(pauseChangedAt.takeIf { it <= wallTimeMillis } ?: Long.MIN_VALUE, clockChangedAt,
                            timerEditedAt[r.id] ?: Long.MIN_VALUE), r)
                    candidate?.takeUnless { timerHistory.contains(r.id, it.key) }?.let { condition to it }
                }.toMap()
            if (timers.isEmpty() && !TriggerSchedule.allowsAtMillis(r.scheduleMode, r.allowedDaysMask, wallTimeMillis))
                continue
            val matches = ConditionEvaluator.triggerSatisfied(r.conditions, r.triggerMode, e, state, now, wallTimeMillis,
                timerMatches = { it in timers }) { c ->
                    opportunities[c]?.let { it != previous[c] } ?: true
            }
            diagnosticMatches?.put(r.id, matches)
            if (!matches) continue
            if (stateful) {
                val snapshot = BooleanArray(r.exitConditions.size) {
                    ConditionEvaluator.satisfiedForCurrentEvent(r.exitConditions[it], e, state, now, wallTimeMillis)
                }
                triggered[r.id] = TriggeredState(r, snapshot, BooleanArray(snapshot.size), wallTimeMillis)
            } else if (opportunities.isNotEmpty()) {
                consumedTicks[r.id] = previous + opportunities
            }
            if (e.type == EventTypes.TICK || r.triggerMode == com.github.voxqon.xposed.autoflow.model.TriggerMode.ALL) {
                timerHistory.consume(r.id, timers.values.map { it.key })
            }
            lastTriggeredAt[r.id] = now
            XLog.i("rule TRIGGER \"${r.name}\" by event ${e.type}(${e.pkg ?: e.value})")
            val reason = if (timers.values.any { it.delayed }) "定时补跑 · ${eventReason(e)}" else eventReason(e)
            executeActions(r, "触发执行", reason, r.actions, capture = stateful)
        }

        // ---- 退出：已触发规则，任一退出条件满足（或关系）即恢复 ----
        for (r in rules) {
            val triggerState = synchronized(triggered) { triggered[r.id] } ?: continue
            if (r.exitConditions.isEmpty()) continue
            val fired = r.exitConditions.indices.any { i ->
                val c = r.exitConditions[i]
                val sNow = c.leaves().any { leaf ->
                    if (leaf.type == ConditionType.TIMER && e.type == EventTypes.TICK)
                        TimerSchedule.recent(leaf, wallTimeMillis, r.timerCatchUpMinutes,
                            maxOf(Math.floorDiv(triggerState.triggeredAtWall, 60_000) * 60_000, clockChangedAt)) != null
                    else ConditionEvaluator.satisfiedForCurrentEvent(leaf, e, state, now, wallTimeMillis)
                }
                if (!sNow) triggerState.exitObservedFalse[i] = true
                ConditionEvaluator.shouldExit(
                    triggerState.exitSatisfiedAtTrigger[i],
                    triggerState.exitObservedFalse[i],
                    sNow,
                )
            }
            if (fired) {
                synchronized(triggered) { triggered.remove(r.id) }
                XLog.i("rule RESTORE \"${r.name}\" by event ${e.type}(${e.pkg ?: e.value})")
                executeActions(r, "退出恢复", eventReason(e), r.restoreActions,
                    capture = false, restoreCaptured = true)
            }
        }

        reportDiagnostics(rules, e, now, wallTimeMillis, repeated, diagnosticMatches)
        scheduleWake(rules, wallTimeMillis, e.type == EventTypes.TICK)

    }

    /** A heartbeat observes an opportunity; it does not create a new one every 30 seconds. */
    private fun tickOpportunities(rule: Rule, now: Long, wall: Long): Map<Condition, Long> =
        rule.conditions.asSequence().flatMap { it.leaves().asSequence() }
            .filter { it.type != ConditionType.TIMER && it.type in tickDriven && ConditionEvaluator.stateSatisfied(it, state, now, wall) }
            .mapNotNull { c ->
                val key = when (c.type) {
                    ConditionType.SCREEN_ON_FOR -> state.screenOnSince
                    ConditionType.SCREEN_OFF_FOR -> state.screenOffSince
                    ConditionType.TIME_RANGE -> {
                        val window = TimeRangeSpec.parse(c.param) ?: return@mapNotNull null
                        val local = Instant.ofEpochMilli(wall).atZone(ZoneId.systemDefault())
                        val start = if (c.param2 == "outside") window.endMinute else window.startMinute
                        val afterStart = local.hour * 60 + local.minute >= start
                        local.toLocalDate().toEpochDay() - if (afterStart) 0L else 1L
                    }
                    else -> return@mapNotNull null
                }
                c to key
            }.toMap()

    private fun cooldownRemaining(r: Rule, now: Long): Long {
        val elapsed = lastTriggeredAt[r.id]?.let { now - it } ?: return 0L
        if (elapsed < 0) return 0L
        return (r.cooldownSeconds.coerceIn(0L, MAX_RULE_COOLDOWN_SECONDS) * 1_000L - elapsed).coerceAtLeast(0)
    }

    private fun reportDue(now: Long) = lastReport < 0 || now - lastReport >= 15_000L

    private fun reportDiagnostics(rules: List<Rule>, event: Event, now: Long, wall: Long, repeated: Boolean,
        matches: Map<String, Boolean>?) {
        val reporter = diagnosticsReporter ?: return
        val sample = rules.take(RuntimeDiagnostics.MAX_RULES)
        for (rule in sample) {
            if ((rule.conditions + rule.exitConditions).none { ConditionEvaluator.relevant(it, event) }) continue
            val events = recentRelevant.getOrPut(rule.id) { ArrayDeque() }
            if (events.lastOrNull()?.let { it.first == event.type && wall - it.second in 0..5_000L } == true) continue
            if (events.size == 3) events.removeFirst()
            events.addLast(event.type.take(40) to wall)
        }
        if (!reportDue(now)) return
        lastReport = now
        val entries = JSONArray()
        for (rule in sample) {
            val cooldown = cooldownRemaining(rule, now)
            val phase = when {
                rule.id in pendingActionRuns || executor.isPending(rule.id) -> "executing"
                rule.id in triggered -> if (rule.exitConditions.isEmpty()) "held" else "exit"
                cooldown > 0 -> "cooldown"
                else -> "waiting"
            }
            val conditions = JSONArray()
            rule.conditions.take(RuntimeDiagnostics.MAX_CONDITIONS).forEach {
                val satisfied = RuntimeDiagnostics.condition(it, event, state, observedEvents, now, wall)
                conditions.put(satisfied ?: JSONObject.NULL)
            }
            entries.put(JSONObject().put("id", rule.id).put("updated", rule.updatedAt).put("phase", phase)
                .put("cooldown", cooldown).put("conditions", conditions)
                .put("date", TriggerSchedule.allowsAtMillis(rule.scheduleMode, rule.allowedDaysMask, wall))
                .put("repeat", repeated && rule.mode == RuleMode.ONE_SHOT)
                .put("matched", matches?.get(rule.id) ?: JSONObject.NULL)
                .put("lastEvents", JSONArray().apply { recentRelevant[rule.id]?.forEach { (type, ts) ->
                    put(JSONObject().put("type", type).put("at", ts))
                } }))
        }
        val payload = JSONObject().put("wall", wall).put("elapsed", now)
            .put("location", if (EventTypes.LOCATION in observedEvents) state.locationOn else JSONObject.NULL)
            .put("rules", entries)
        // Transient IPC failures must not interfere with action execution or generate event logs.
        runCatching { reporter(payload) }
    }

    private fun reconcileRules(rules: List<Rule>, previousRules: List<Rule>) {
        val byId = rules.associateBy { it.id }
        // Exit runs also own pending delays after their triggered state has been removed.
        val active = LinkedHashMap<String, Rule>()
        previousRules.filter { it.id in lastTriggeredAt }.forEach { active[it.id] = it }
        synchronized(triggered) { triggered.values.forEach { active[it.rule.id] = it.rule } }
        pendingActionRuns.values.forEach { active[it.rule.id] = it.rule }
        active.values.forEach { rule ->
            val current = byId[rule.id]
            if (current != null && sameTriggerConfig(rule, current)) return@forEach
            synchronized(triggered) { triggered.remove(rule.id) }
            lastTriggeredAt.remove(rule.id)
            consumedTicks.remove(rule.id)
            recentRelevant.remove(rule.id)
            XLog.i("rule ${rule.id} changed/removed -> cancel pending actions and restore")
            if (rule.mode == RuleMode.ONE_SHOT) {
                pendingActionRuns.remove(rule.id)
                executor.cancelPending(rule.id)
            } else executeActions(rule, if (current == null) "停用恢复" else "规则修改恢复",
                if (current == null) "规则已被禁用或删除" else "规则配置发生变化", emptyList(),
                capture = false, restoreCaptured = true)
        }
        lastTriggeredAt.keys.retainAll(byId.keys)
        recentRelevant.keys.retainAll(rules.take(RuntimeDiagnostics.MAX_RULES).map { it.id }.toSet())
    }

    private fun eventReason(event: Event): String {
        val name = when (event.type) {
            EventTypes.APP_FG -> "应用进入前台"
            EventTypes.APP_LEFT -> "应用离开前台"
            EventTypes.APP_COLD -> "应用冷启动"
            EventTypes.APP_KILLED -> "应用进程退出"
            EventTypes.SCREEN_ON -> "亮屏"
            EventTypes.SCREEN_OFF -> "息屏"
            EventTypes.WIFI -> "Wi-Fi 开关变化"
            EventTypes.SSID -> "Wi-Fi 连接变化"
            EventTypes.BT -> "蓝牙开关变化"
            EventTypes.BTDEV -> "蓝牙连接变化"
            EventTypes.LOCATION -> "定位开关变化"
            EventTypes.ROTATION -> "方向锁定变化"
            EventTypes.DND -> "勿扰模式变化"
            EventTypes.CHARGER -> "充电状态变化"
            EventTypes.BATTERY -> "电量变化"
            EventTypes.TICK -> "时间或持续时长条件满足"
            EventTypes.GEOFENCE -> "地理围栏变化"
            EventTypes.KEYGUARD -> "锁屏状态变化"
            EventTypes.POWER_SAVE -> "省电模式变化"
            EventTypes.NIGHT_MODE -> "夜间模式变化"
            EventTypes.HEADSET -> "有线耳机连接变化"
            EventTypes.AIRPLANE -> "飞行模式变化"
            EventTypes.HOTSPOT -> "个人热点变化"
            EventTypes.WIFI_CONNECTION -> "Wi-Fi 连接状态变化"
            EventTypes.BT_CONNECTION -> "蓝牙连接状态变化"
            else -> event.type
        }
        return listOfNotNull(name, event.pkg, event.value, event.value2).joinToString(" · ")
    }

    private fun executeActions(
        rule: Rule,
        phase: String,
        reason: String,
        actions: List<Action>,
        capture: Boolean,
        restoreCaptured: Boolean = false,
    ) {
        pendingActionRuns.remove(rule.id)
        if (restoreCaptured) executor.cancelPending(rule.id)
        val run = PendingActionRun(rule)
        pendingActionRuns[rule.id] = run
        fun finish() {
            if (pendingActionRuns[rule.id] === run) pendingActionRuns.remove(rule.id)
        }
        try {
            executor.executeLogged(rule, phase, reason, actions, capture, restoreCaptured, handler,
                awaitResults = rule.mode == RuleMode.ONE_SHOT,
                branchState = { condition ->
                    RuntimeDiagnostics.condition(condition, Event(EventTypes.CONFIGURATION), state,
                        observedEvents, SystemClock.elapsedRealtime(), wallClock())
                },
                onDispatched = ::finish)
        } catch (t: Throwable) {
            finish()
            throw t
        }
    }

    private fun sameTriggerConfig(a: Rule, b: Rule): Boolean =
        a.conditions == b.conditions && a.actions == b.actions &&
            a.exitConditions == b.exitConditions && a.restoreActions == b.restoreActions &&
            a.triggerMode == b.triggerMode && a.allowedDaysMask == b.allowedDaysMask &&
            a.scheduleMode == b.scheduleMode && a.cooldownSeconds == b.cooldownSeconds && a.mode == b.mode &&
            a.timerCatchUpMinutes == b.timerCatchUpMinutes && a.volumeArbitration == b.volumeArbitration &&
            a.priority == b.priority

    private fun scheduleWake(rules: List<Rule>, wall: Long, evaluatedTimer: Boolean) {
        val schedule = wakeScheduler ?: return
        val inputs = Triple(rules, paused, triggered.keys.toSet())
        if (inputs == wakeInputs && (!evaluatedTimer || nextWake == null || nextWake!! > wall)) return
        val zone = ZoneId.systemDefault()
        fun deadlines(conditions: List<Condition>, rule: Rule?): List<Long> =
            conditions.flatMap { it.leaves() }.flatMap { condition ->
                when (condition.type) {
                    ConditionType.TIMER -> listOfNotNull(TimerSchedule.next(condition, wall, rule, zone))
                    ConditionType.TIME_RANGE -> TimeRangeSpec.parse(condition.param)?.let { range ->
                        listOfNotNull(TimerSchedule.nextBoundary(range.startMinute, wall, zone),
                            TimerSchedule.nextBoundary(range.endMinute, wall, zone))
                    }.orEmpty()
                    else -> emptyList()
                }
            }
        val due = rules.flatMap { rule ->
            if (rule.id in triggered) deadlines(rule.exitConditions, null)
            else if (!paused) deadlines(rule.conditions, rule)
            else emptyList()
        }.minOrNull()
        runCatching { schedule(due) }.onSuccess {
            nextWake = due
            wakeInputs = inputs
        }.onFailure {
            XLog.w("Inexact timer wake unavailable, polling remains active: ${it.message}")
            wakeInputs = null
        }
    }

    private fun syncGeofenceObserver() {
        val conditions = geofenceConditions
        val locationEnabled = state.locationOn
        if (conditions == lastGeofenceConditions && locationEnabled == lastGeofenceLocationEnabled) return
        lastGeofenceConditions = conditions
        lastGeofenceLocationEnabled = locationEnabled
        state.retainGeofences(conditions.mapNotNull { GeofenceSpec.parse(it.param)?.id }.toSet())
        runCatching { geofenceObserver?.invoke(conditions, locationEnabled) }
            .onFailure { XLog.e("geofence monitor sync failed", it) }
    }

    /** Active time-based rules tick every 30s; idle heartbeats notice newly saved rules. */
    private fun maybeScheduleTick(rules: List<Rule>) {
        val needTick = rules.any { r ->
            (if (r.mode == RuleMode.STATEFUL) r.conditions + r.exitConditions else r.conditions).any { condition ->
                condition.leaves().any { it.type in tickDriven }
            }
        }
        rescheduleTick(if (needTick) TICK_INTERVAL_MS else RULES_REFRESH_INTERVAL_MS)
    }

    private fun rescheduleTick(delayMs: Long) {
        val dueAt = SystemClock.uptimeMillis() + delayMs
        if (tickScheduled && nextTickAt <= dueAt) return
        handler.removeCallbacks(tick)
        nextTickAt = dueAt
        tickScheduled = true
        handler.postDelayed(tick, delayMs)
    }

    /** 首个 TICK：让持续时长/定时条件有机会启动。 */
    fun start() {
        handler.post {
            if (started) return@post
            started = true
            RuleStore.installRunBridge(manualBridge.binder)
            runCatching { onEvent(Event(EventTypes.TICK)) }
                .onFailure { XLog.e("initial rule evaluation failed", it) }
        }
    }
}
