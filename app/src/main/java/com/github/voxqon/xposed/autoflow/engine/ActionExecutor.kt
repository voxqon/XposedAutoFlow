package com.github.voxqon.xposed.autoflow.engine

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ResultReceiver
import android.os.VibrationEffect
import android.os.Vibrator
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.ExecutionLog
import com.github.voxqon.xposed.autoflow.model.ExecutionStatus
import com.github.voxqon.xposed.autoflow.model.ExecutionStep
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.MAX_ACTION_DELAY_SECONDS
import com.github.voxqon.xposed.autoflow.model.SoundSpec
import com.github.voxqon.xposed.autoflow.model.WaitTimeout
import com.github.voxqon.xposed.autoflow.store.RuleStore
import com.github.voxqon.xposed.autoflow.util.Reflect
import com.github.voxqon.xposed.autoflow.util.XLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 动作执行器。
 *
 * 职责：把 Action 翻译为系统调用。实例仅由 system_server 的规则引擎持有，
 * 具备写 Secure/Global 设置与反射调用隐藏 API 的权限；失败只记录并降级。
 *
 * 恢复（restore）语义：执行动作前若能捕获“原值”，则记录到 RestoreStore；
 * 退出恢复时优先写回原值，否则按 on/off 反转；恢复失败的快照保留并重试。
 */
class ActionExecutor(private val contextProvider: () -> Context?) {
    internal fun systemContext() = contextProvider()

    private companion object {
        const val SHELL_TIMEOUT_MS = 10_000L
        const val MAX_SHELL_OUTPUT_BYTES = 64 * 1024
        const val TETHERING_WIFI = 0
        val delayedActions by lazy {
            Handler(HandlerThread("atlt-actions").apply { start() }.looper)
        }
    }

    /** ruleId -> 已捕获原值列表，用于退出恢复。 */
    private val captured = HashMap<String, MutableList<Captured>>()
    private val pendingRuns = ConcurrentHashMap<String, () -> Unit>()
    private data class ConditionWait(val deadline: Long, val recheck: () -> Unit)
    private val conditionWaits = ConcurrentHashMap<String, ConditionWait>()
    internal fun waitRemaining(ruleId: String): Long? = conditionWaits[ruleId]?.let {
        (it.deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
    }
    internal fun notifyConditionWaits() = conditionWaits.values.toList().forEach { it.recheck() }
    internal fun cancelConditionWait(ruleId: String): Boolean {
        if (ruleId !in conditionWaits.keys) return false
        cancelPending(ruleId)
        return true
    }
    private val volumeArbitrator = VolumeArbitrator(contextProvider)
    private val settingArbitrator = SettingArbitrator()
    internal fun updateRuleOrder(rules: List<Rule>) {
        volumeArbitrator.updateOrder(rules)
        delayedActions.post { settingArbitrator.updateOrder(rules) }
    }
    internal fun enableVolumeJournal(directory: File) {
        volumeArbitrator.useJournal(directory)
        delayedActions.post { runCatching { settingArbitrator.useJournal(directory) } }
    }
    private val settingRetryQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    internal fun retrySettingRecovery() {
        if (settingRetryQueued.compareAndSet(false, true)) delayedActions.post {
            try { reportSettingRecovery("恢复重试", settingArbitrator.retryPending(::readSetting, ::writeSetting)) }
            finally { settingRetryQueued.set(false) }
        }
    }
    internal fun isPending(ruleId: String) = pendingRuns.containsKey(ruleId)

    data class Captured(val action: Action, val original: String?)

    private fun Action.logName(): String {
        val parameters = if (type in setOf(ActionType.HTTP_REQUEST, ActionType.TASK_REFERENCE)) ""
            else listOfNotNull(appName ?: param, param2).joinToString(" / ")
        val name = if (parameters.isBlank()) type.label else "${type.label}：$parameters"
        return if (delaySeconds > 0) "$name（延迟 $delaySeconds 秒）" else name
    }

    // ---------------------------------------------------------------- entry

    fun executeSkipped(id: String, name: String, phase: String, reason: String) {
        ExecutionLogBridge.record(contextProvider(), ExecutionLog(ruleId = id, ruleName = name, phase = phase,
            reason = reason, steps = listOf(ExecutionStep(phase, ExecutionStatus.SKIPPED, reason))))
    }

    fun executeLogged(rule: Rule, phase: String, reason: String, actions: List<Action>,
        capture: Boolean, restoreCaptured: Boolean = false,
        actionHandler: Handler? = null, awaitResults: Boolean = false,
        branchState: (com.github.voxqon.xposed.autoflow.model.Condition) -> Boolean? = { null },
        eventType: String? = null, batteryPercent: Int? = null,
        onDispatched: () -> Unit = {}) {
        pendingRuns.remove(rule.id)?.invoke()
        val started = android.os.SystemClock.elapsedRealtime()
        val base = ExecutionLog(ruleId = rule.id, ruleName = rule.name, phase = phase,
            reason = reason, steps = emptyList())
        if (actions.isNotEmpty()) {
            NotificationHelper.notifyRunning(contextProvider(), rule.id, rule.name, phase, base.id)
        } else if (restoreCaptured) {
            NotificationHelper.cancel(contextProvider(), rule.id)
        }
        val lock = Any()
        val queue = actions.toMutableList()
        val steps = actions.map { ExecutionStep(it.logName(), ExecutionStatus.SUBMITTED, "等待执行") }
            .toMutableList()
        if (restoreCaptured && rule.volumeArbitration && !rule.settingArbitration) {
            steps.addAll(volumeArbitrator.release(rule))
        }
        var ready = false
        var dispatched = false
        var notified = false
        var cancelled = false
        var callback: Runnable? = null
        var scheduler: Handler? = null
        var cancelAppWork: (() -> Unit)? = null
        var finishingRestore = false
        lateinit var cancelRun: () -> Unit
        fun publish() {
            if (!ready) return
            val log = base.copy(steps = steps.toList(),
                durationMs = android.os.SystemClock.elapsedRealtime() - started)
            ExecutionLogBridge.record(contextProvider(), log)
            if (!notified && (dispatched || cancelled) && actions.isNotEmpty() &&
                steps.none { it.status == ExecutionStatus.SUBMITTED }) {
                notified = true
                pendingRuns.remove(rule.id, cancelRun)
                NotificationHelper.notifyResult(contextProvider(), rule.id, rule.name, log.status, phase, base.id)
            }
        }
        fun update(index: Int, step: ExecutionStep) = synchronized(lock) {
            if (cancelled) return@synchronized
            // A connection callback can complete before its submission returns.
            if (step.status != ExecutionStatus.SUBMITTED || steps[index].status == ExecutionStatus.SUBMITTED) {
                steps[index] = step
            }
            publish()
        }
        cancelRun = {
            synchronized(lock) {
                cancelled = true
                callback?.let { scheduler?.removeCallbacks(it) }
                callback = null
                conditionWaits.remove(rule.id)
                cancelAppWork?.invoke()
                cancelAppWork = null
                steps.indices.filter { steps[it].status == ExecutionStatus.SUBMITTED }.forEach {
                    steps[it] = steps[it].copy(status = ExecutionStatus.SKIPPED, detail = "执行已取消")
                }
                publish()
            }
        }
        if (actions.isNotEmpty()) pendingRuns[rule.id] = cancelRun
        if (!capture) ConnectionActions.cancelRule(rule.id)
        fun execute(index: Int, action: Action, resume: () -> Unit): Boolean {
            val step = runCatching {
                val arbitrated = rule.volumeArbitration && rule.mode == com.github.voxqon.xposed.autoflow.model.RuleMode.STATEFUL
                if (arbitrated && action.type.isVolumeAction) {
                    if (restoreCaptured) return@runCatching ExecutionStep(action.logName(), ExecutionStatus.SKIPPED,
                        "音量由仲裁流程接管或恢复")
                    val percent = action.param?.toIntOrNull()?.takeIf { it in 0..100 }
                        ?: return@runCatching ExecutionStep(action.logName(), ExecutionStatus.FAILED, "参数错误：音量应为 0–100")
                    return@runCatching volumeArbitrator.apply(rule, action.type, percent)
                }
                executeOne(rule.id, action, capture, rule.name) { status, message ->
                    update(index, ExecutionStep(action.logName(), status, message))
                    if (awaitResults) (actionHandler ?: delayedActions).post { resume() }
                }
            }.getOrElse {
                XLog.e("action ${action.type.code} failed (degraded)", it)
                val cause = (it as? InvocationTargetException)?.targetException ?: it
                val raw = cause.message ?: cause.javaClass.simpleName
                val detail = when (cause) {
                    is SecurityException -> "权限不足：$raw"
                    is NoSuchMethodException, is NoSuchFieldException, is NoSuchMethodError -> "系统接口不可用：$raw"
                    else -> raw
                }
                ExecutionStep(action.logName(), ExecutionStatus.FAILED,
                    detail)
            }
            update(index, step)
            return step.status == ExecutionStatus.SUBMITTED
        }
        var index = 0
        fun continueRun(delayElapsed: Boolean = false) {
            synchronized(lock) {
                if (cancelled) return
                callback = null
                var skipDelay = delayElapsed
                while (index < queue.size) {
                    val action = queue[index]
                    if (!skipDelay && action.delaySeconds > 0) {
                        scheduler = actionHandler ?: delayedActions
                        steps[index] = steps[index].copy(detail = "执行前等待 ${action.delaySeconds} 秒")
                        callback = Runnable { continueRun(delayElapsed = true) }
                        scheduler!!.postDelayed(callback!!,
                            action.delaySeconds.coerceIn(0L, MAX_ACTION_DELAY_SECONDS) * 1_000L)
                        publish()
                        return
                    }
                    val global = rule.settingArbitration && rule.mode == com.github.voxqon.xposed.autoflow.model.RuleMode.STATEFUL &&
                        settingKey(action.type) != null
                    if (global || action.type in setOf(ActionType.HOTSPOT, ActionType.SHELL)) {
                        val step = index++
                        val resultHandler = actionHandler ?: delayedActions
                        steps[step] = ExecutionStep(action.logName(), ExecutionStatus.SUBMITTED, "等待系统确认")
                        delayedActions.post {
                            val active = synchronized(lock) { !cancelled }
                            if (!active) return@post
                            val outcome = runCatching {
                                if (global && restoreCaptured) ExecutionStep(action.logName(), ExecutionStatus.SKIPPED,
                                    "由全局设置仲裁接管或恢复")
                                else if (global) applyArbitration(rule, action)
                                else executeOne(rule.id, action, capture, rule.name) { status, message ->
                                    update(step, ExecutionStep(action.logName(), status, message))
                                }
                            }.getOrElse {
                                ExecutionStep(action.logName(), ExecutionStatus.FAILED,
                                    if (it is SecurityException) "权限不足" else it.message ?: "系统未确认操作")
                            }
                            resultHandler.post { update(step, outcome); continueRun() }
                        }
                        publish()
                        return
                    } else if (action.type == ActionType.HTTP_REQUEST || action.type == ActionType.MEDIA_CONTROL) {
                        val step = index++
                        val appHandler = actionHandler ?: delayedActions
                        steps[step] = ExecutionStep(action.logName(), ExecutionStatus.SUBMITTED, "等待应用服务")
                        cancelAppWork = AppActionBridge.start(contextProvider(), appHandler, rule, action, eventType, batteryPercent) { ok, reason ->
                            synchronized(lock) {
                                if (!cancelled) {
                                    cancelAppWork = null
                                    steps[step] = ExecutionStep(action.logName(), when {
                                        !ok -> ExecutionStatus.FAILED
                                        action.type == ActionType.MEDIA_CONTROL -> ExecutionStatus.SUBMITTED
                                        else -> ExecutionStatus.SUCCESS
                                    }, reason)
                                    action.resultBranch?.let {
                                        val branch = if (ok) it.success else it.failure
                                        queue.addAll(index, branch)
                                        steps.addAll(index, branch.map { next ->
                                            ExecutionStep(next.logName(), ExecutionStatus.SUBMITTED, "等待执行")
                                        })
                                    }
                                    continueRun()
                                }
                            }
                        }
                        publish()
                        return
                    } else if (action.type == ActionType.WAIT_UNTIL) {
                        val spec = action.wait
                        if (spec == null || !spec.isValid()) {
                            steps[index] = ExecutionStep(action.logName(), ExecutionStatus.FAILED, "等待参数无效")
                            index++
                            skipDelay = false
                            continue
                        }
                        val waitIndex = index++
                        val clock = android.os.SystemClock::elapsedRealtime
                        val waitDeadline = clock() + spec.timeoutSeconds * 1_000L
                        val waitHandler = actionHandler ?: delayedActions
                        var completed = false
                        lateinit var check: Runnable
                        fun finishWait(success: Boolean) {
                            completed = true
                            waitHandler.removeCallbacks(check)
                            conditionWaits.remove(rule.id)
                            callback = null
                            steps[waitIndex] = ExecutionStep(action.logName(),
                                if (success) ExecutionStatus.SUCCESS else if (spec.onTimeout == WaitTimeout.STOP)
                                    ExecutionStatus.FAILED else ExecutionStatus.SKIPPED,
                                if (success) "条件满足" else spec.onTimeout.label)
                            val next = when {
                                success -> spec.whenSatisfied
                                spec.onTimeout == WaitTimeout.FALLBACK -> spec.whenTimeout
                                else -> emptyList()
                            }
                            if (!success && spec.onTimeout == WaitTimeout.STOP) {
                                for (i in index until queue.size) steps[i] =
                                    steps[i].copy(status = ExecutionStatus.SKIPPED, detail = "等待超时，已停止")
                                index = queue.size
                            }
                            queue.addAll(index, next)
                            steps.addAll(index, next.map { ExecutionStep(it.logName(), ExecutionStatus.SUBMITTED, "等待执行") })
                        }
                        check = Runnable {
                            synchronized(lock) recheck@{
                                if (completed || cancelled) return@recheck
                                val now = clock()
                                val success = now <= waitDeadline && branchState(spec.condition) == true
                                if (!success && now < waitDeadline) return@recheck
                                finishWait(success)
                                continueRun()
                            }
                        }
                        if (branchState(spec.condition) == true) {
                            finishWait(true)
                        } else {
                            scheduler = waitHandler
                            callback = check
                            conditionWaits[rule.id] = ConditionWait(waitDeadline) {
                                if (android.os.Looper.myLooper() == waitHandler.looper) check.run()
                                else waitHandler.post(check)
                            }
                            steps[waitIndex] = steps[waitIndex].copy(
                                detail = "等待 ${spec.condition.type.label}，最多 ${spec.timeoutSeconds} 秒")
                            waitHandler.postDelayed(check, spec.timeoutSeconds * 1_000L)
                            publish()
                            return
                        }
                    } else if (action.type == ActionType.TASK_REFERENCE && action.param == null && action.resultBranch != null) {
                        val selected = action.resultBranch.success
                        steps[index++] = ExecutionStep(action.logName(), ExecutionStatus.SUCCESS, "执行任务快照")
                        queue.addAll(index, selected)
                        steps.addAll(index, selected.map { ExecutionStep(it.logName(), ExecutionStatus.SUBMITTED, "等待执行") })
                    } else if (action.type == ActionType.IF_ELSE) {
                        val branch = action.branch
                        val state = branch?.condition
                            ?.takeIf { com.github.voxqon.xposed.autoflow.model.ActionBranch.validCondition(it) }
                            ?.let { runCatching { branchState(it) }.getOrNull() }
                        val selected = when (state) {
                            true -> branch.whenTrue
                            false -> branch.whenFalse
                            null -> emptyList()
                        }.filter { it.type != ActionType.IF_ELSE }
                        steps[index] = ExecutionStep(action.logName(),
                            if (state == null) ExecutionStatus.SKIPPED else ExecutionStatus.SUCCESS,
                            when (state) {
                                true -> "条件满足，执行如果分支"
                                false -> "条件不满足，执行否则分支"
                                null -> "当前状态未知或条件无效，已跳过分支"
                            })
                        index++
                        queue.addAll(index, selected)
                        steps.addAll(index, selected.map { ExecutionStep(it.logName(), ExecutionStatus.SUBMITTED, "等待执行") })
                    } else if (execute(index++, action) { continueRun() } && awaitResults) {
                        publish()
                        return
                    }
                    skipDelay = false
                }
                if (restoreCaptured && !finishingRestore) {
                    finishingRestore = true
                    if (!rule.settingArbitration && synchronized(captured) {
                        captured[rule.id]?.none { it.action.type == ActionType.HOTSPOT } != false
                    }) {
                        steps.addAll(restoreAll(rule.id))
                        dispatched = true
                        onDispatched()
                        publish()
                        return
                    }
                    val resultHandler = actionHandler ?: delayedActions
                    delayedActions.post {
                        val released = if (rule.settingArbitration) settingArbitrator.release(rule, ::readSetting, ::writeSetting)
                            .map(::arbitrationStep) else emptyList()
                        val restored = restoreAll(rule.id)
                        resultHandler.post {
                            synchronized(lock) {
                                if (!cancelled) {
                                    steps.addAll(released + restored)
                                    continueRun()
                                }
                            }
                        }
                    }
                    return
                }
                dispatched = true
                onDispatched()
                publish()
            }
        }
        continueRun()
        synchronized(lock) {
            ready = true
            publish()
        }
    }

    fun cancelPending(ruleId: String) {
        pendingRuns.remove(ruleId)?.invoke()
        ConnectionActions.cancelRule(ruleId)
        ConnectionActions.cancelRule("exit:$ruleId")
        SoundActions.cancelRule(ruleId)
        SoundActions.cancelRule("exit:$ruleId")
        ScreenSettings.releaseAwakeLease(ruleId)
        NotificationHelper.cancel(contextProvider(), ruleId)
    }

    fun executeAll(ruleId: String, actions: List<Action>, restore: Boolean): List<ExecutionStep> {
        if (!restore) ConnectionActions.cancelRule(ruleId)
        return actions.map { a ->
            runCatching { executeOne(ruleId, a, restore) { _, _ -> } }.getOrElse { t ->
                XLog.e("action ${a.type.code} failed (degraded)", t)
                ExecutionStep(a.logName(), ExecutionStatus.FAILED, t.message.orEmpty())
            }
        }
    }

    fun restoreAll(ruleId: String, screenOnly: Boolean = false): List<ExecutionStep> {
        if (!screenOnly) {
            ConnectionActions.cancelRule(ruleId)
            SoundActions.cancelRule(ruleId)
        }
        ScreenSettings.releaseAwakeLease(ruleId)
        val list = synchronized(captured) { captured[ruleId]?.toList() }
        if (list.isNullOrEmpty()) {
            if (screenOnly) return emptyList()
            // 进程重启后内存恢复态丢失：读取持久化快照兜底
            return restoreFromPersisted(ruleId)
        }
        val results = mutableListOf<ExecutionStep>()
        val failed = list.asReversed().filterNot { c ->
            if (screenOnly && c.action.type !in screenSettings) return@filterNot false
            val ok = runCatching { applyRestore(c) }
                .onFailure { XLog.e("restore ${c.action.type.code} failed (degraded)", it) }
                .getOrDefault(false)
            results.add(ExecutionStep("恢复原值：${c.action.type.label}",
                if (ok) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED,
                if (ok) "原值已写回" else "恢复失败，保留快照以便重试"))
            ok
        }
        synchronized(captured) {
            if (failed.isEmpty()) captured.remove(ruleId)
            else captured[ruleId] = failed.asReversed().toMutableList()
        }
        if (failed.isEmpty()) RestoreStore.clear(ruleId)
        else RestoreStore.save(ruleId, failed.asReversed())
        return results
    }

    /** Restore snapshots left by an interrupted system_server process. */
    fun restorePersistedAll() {
        delayedActions.post {
            reportSettingRecovery("重启恢复", settingArbitrator.recover(::readSetting, ::writeSetting))
        }
        val volumeSteps = volumeArbitrator.recover()
        if (volumeSteps.isNotEmpty()) ExecutionLogBridge.record(contextProvider(),
            ExecutionLog(ruleId = "volume-arbitration", ruleName = "音量仲裁", phase = "重启恢复",
                reason = "检查系统重启前的音量", steps = volumeSteps))
        RestoreStore.ruleIds().forEach { id ->
            val start = android.os.SystemClock.elapsedRealtime()
            val results = restoreFromPersisted(id)
            ExecutionLogBridge.record(contextProvider(), ExecutionLog(ruleId = id, ruleName = id,
                phase = "重启恢复", reason = "恢复系统进程重启前的设置",
                durationMs = android.os.SystemClock.elapsedRealtime() - start, steps = results))
        }
    }

    private fun reportSettingRecovery(phase: String, results: List<SettingArbitrator.Result>) {
        if (results.isNotEmpty()) ExecutionLogBridge.record(contextProvider(),
            ExecutionLog(ruleId = "setting-arbitration", ruleName = "全局设置仲裁", phase = phase,
                reason = "检查待恢复的系统设置", steps = results.map(::arbitrationStep)))
    }

    /** 从 /data/system/autotasklite/restore_<id>.json 恢复（仅 system_server 可写处）。 */
    private fun restoreFromPersisted(ruleId: String): List<ExecutionStep> {
        val arr = RestoreStore.load(ruleId) ?: return emptyList()
        XLog.i("restore rule=$ruleId from persisted state (${arr.length()} items)")
        val failed = mutableListOf<Captured>()
        val results = mutableListOf<ExecutionStep>()
        for (i in arr.length() - 1 downTo 0) {
            val item = runCatching {
                val o = arr.getJSONObject(i)
                val t = ActionType.fromCode(o.optString("type")) ?: return@runCatching null
                val param = o.optString("param").takeIf { it.isNotEmpty() }
                val param2 = o.optString("param2").takeIf { it.isNotEmpty() }
                val original = o.optString("original").takeIf { it.isNotEmpty() }
                Captured(Action(t, param, param2), original)
            }.onFailure { XLog.e("persisted restore item parse failed (degraded)", it) }.getOrNull()
                ?: continue
            val restored = runCatching { applyRestore(item) }
                .onFailure { XLog.e("persisted restore item failed (degraded)", it) }
                .getOrDefault(false)
            if (!restored) failed.add(item)
            results.add(ExecutionStep("恢复原值：${item.action.type.label}",
                if (restored) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED,
                if (restored) "原值已写回" else "恢复失败，保留快照以便重试"))
        }
        if (failed.isEmpty()) RestoreStore.clear(ruleId)
        else RestoreStore.save(ruleId, failed.asReversed())
        return results
    }

    private fun executeOne(ruleId: String, a: Action, restore: Boolean,
        ruleName: String = ruleId,
        onComplete: (ExecutionStatus, String) -> Unit): ExecutionStep {
        val ctx = contextProvider()
        if (a.type in screenSettings || a.type in setOf(ActionType.KEEP_AWAKE, ActionType.RESTORE_SCREEN)) {
            if (ctx == null) return ExecutionStep(a.logName(), ExecutionStatus.FAILED, "系统服务尚未就绪")
            if (a.type == ActionType.RESTORE_SCREEN) {
                val results = restoreAll(ruleId, screenOnly = true)
                return ExecutionStep(a.logName(),
                    if (results.any { it.status == ExecutionStatus.FAILED }) ExecutionStatus.FAILED else ExecutionStatus.SUCCESS,
                    if (results.isEmpty()) "没有捕获的屏幕设置，已释放常亮" else results.joinToString("；") { it.detail.orEmpty() })
            }
            if (restore) captureOriginal(ruleId, a, ctx)
            val result = when (a.type) {
                ActionType.SCREEN_BRIGHTNESS -> ScreenSettings.setBrightnessPercent(ctx, requireNotNull(a.param?.toIntOrNull()))
                ActionType.AUTO_BRIGHTNESS -> ScreenSettings.setAutomaticBrightness(ctx, when (a.param) {
                    "on" -> true
                    "off" -> false
                    else -> error("请选择开启或关闭自动亮度")
                })
                ActionType.SCREEN_TIMEOUT -> ScreenSettings.setScreenOffTimeout(ctx,
                    requireNotNull(a.param?.toLongOrNull()?.takeIf { it in 15L..86_400L }) * 1_000)
                ActionType.KEEP_AWAKE -> {
                    val duration = if (restore && a.param == null) ScreenSettings.MAX_AWAKE_LEASE_MS
                        else requireNotNull(a.param?.toLongOrNull()?.takeIf { it in 1L..3_600L }) * 1_000
                    ScreenSettings.acquireAwakeLease(ctx, ruleId, duration)
                }
                else -> error("不支持的屏幕动作")
            }
            return ExecutionStep(a.logName(), if (result.applied) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED, result.detail)
        }
        if (a.type.highRisk && !RuleStore.shellAllowed()) {
            XLog.w("SHELL action blocked: allow_shell=false (高风险动作默认关闭)")
            return ExecutionStep(a.logName(), ExecutionStatus.SKIPPED, "Shell 高权限动作开关未开启")
        }
        if (a.type.isVolumeAction) {
            val percent = a.param?.toIntOrNull()?.takeIf { it in 0..100 }
                ?: return ExecutionStep(a.logName(), ExecutionStatus.FAILED, "参数错误：音量应为 0–100")
            val audio = VolumeSetting(ctx, a.type)
            val original = if (restore) audio.read() else null
            audio.write(audio.index(percent))
            original?.let { rememberOriginal(ruleId, a, it.toString()) }
            return ExecutionStep(a.logName(), ExecutionStatus.SUCCESS, "已写入并校验音量")
        }
        if (a.type == ActionType.CUSTOM_NOTIFICATION) {
            val failure = NotificationHelper.custom(ctx, a.param, a.param2)
            return ExecutionStep(a.logName(), if (failure == null) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED,
                failure ?: "模块已发送通知")
        }
        if (restore) captureOriginal(ruleId, a, ctx)
        if (a.type == ActionType.SYSTEM_ALARM) {
            return SystemAlarmAction.execute(ctx, ruleName).copy(name = a.logName())
        }
        if (a.type == ActionType.PLAY_SOUND) {
            val accepted = SoundActions.play(ctx, if (restore) ruleId else "exit:$ruleId",
                SoundSpec.parse(a.param, a.param2), onComplete)
            return ExecutionStep(a.logName(), if (accepted) ExecutionStatus.SUBMITTED else ExecutionStatus.FAILED,
                if (accepted) "正在加载声音" else "声音或播放时长无效")
        }
        if (a.type == ActionType.WIFI_CONNECTION || a.type == ActionType.BLUETOOTH_CONNECTION) {
            val owner = if (restore) ruleId else "exit:$ruleId"
            if (a.type == ActionType.WIFI_CONNECTION) {
                ConnectionActions.wifi(ctx, a.param, a.param2, owner, onComplete)
            } else {
                ConnectionActions.bluetooth(ctx, a.param, a.param2, owner, onComplete)
            }
            return ExecutionStep(a.logName(), ExecutionStatus.SUBMITTED, "等待系统处理连接请求")
        }
        val ok = when (a.type) {
            ActionType.OPEN_APP -> openApp(ctx, a.param)
            ActionType.KILL_BACKGROUND_APP -> killBackgroundApp(ctx, a.param)
            ActionType.CLOSE_APP -> forceStopApp(ctx, a.param)
            ActionType.LOCATION -> setLocation(ctx, ToggleResolver.resolve(a.param) {
                ctx?.let { enabledState(readSecureInt(it, "location_mode")) }
            })
            ActionType.WIFI -> setWifi(ctx, ToggleResolver.resolve(a.param) { stateWifiOn(ctx) })
            ActionType.HOTSPOT -> setHotspot(ctx, ToggleResolver.resolve(a.param) { stateHotspotOn(ctx) })
            ActionType.BLUETOOTH -> setBt(ctx, ToggleResolver.resolve(a.param) { stateBtOn() })
            ActionType.WIFI_CONNECTION, ActionType.BLUETOOTH_CONNECTION -> false
            ActionType.ROTATION_LOCK -> setRotationLock(ctx, a.param)
            ActionType.DND -> setDnd(ctx, ToggleResolver.resolve(a.param) {
                ctx?.let { enabledState(readGlobalInt(it, "zen_mode")) }
            })
            ActionType.INCOGNITO -> setIncognito(ctx, ToggleResolver.resolve(a.param) {
                ctx?.let { enabledState(readSecureInt(it, "incognito_mode_enabled")) }
            })
            ActionType.SHELL -> runShell(a.param)
            ActionType.BROADCAST -> sendBroadcast(ctx, a.param, a.param2)
            ActionType.START_SERVICE -> startService(ctx, a.param)
            ActionType.PLAY_SOUND, ActionType.SYSTEM_ALARM -> false
            ActionType.VIBRATE -> vibrate(ctx, a.param)
            ActionType.MEDIA_VOLUME, ActionType.ALARM_VOLUME, ActionType.RING_VOLUME,
            ActionType.CUSTOM_NOTIFICATION -> error("Action already handled")
            ActionType.IF_ELSE, ActionType.WAIT_UNTIL, ActionType.TASK_REFERENCE, ActionType.HTTP_REQUEST,
            ActionType.MEDIA_CONTROL, ActionType.KEEP_AWAKE, ActionType.RESTORE_SCREEN,
            ActionType.SCREEN_BRIGHTNESS, ActionType.AUTO_BRIGHTNESS, ActionType.SCREEN_TIMEOUT -> false
        }
        return ExecutionStep(a.logName(), if (ok) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED,
            if (!ok) "执行失败或系统不支持，请检查参数、权限及系统日志"
            else when (a.type) {
                ActionType.KILL_BACKGROUND_APP -> "已提交后台进程清理请求；系统可能保留仍在使用的进程"
                ActionType.CLOSE_APP -> "系统已接受强制停止请求；应用再次启动后可恢复运行"
                else -> "系统调用已完成"
            })
    }

    // ------------------------------------------------------- capture/restore

    private fun captureOriginal(ruleId: String, a: Action, ctx: Context?) {
        if (ctx == null) return
        val original: String? = when (a.type) {
            ActionType.SCREEN_BRIGHTNESS, ActionType.AUTO_BRIGHTNESS -> {
                val mode = readSystemInt(ctx, "screen_brightness_mode")
                val raw = readSystemInt(ctx, "screen_brightness")
                if (mode in 0..1 && raw >= 0) "$mode:$raw" else null
            }
            ActionType.SCREEN_TIMEOUT -> ScreenSettings.read(ctx).screenOffTimeoutMs?.toString()
            ActionType.LOCATION -> readSecureInt(ctx, "location_mode").takeIf { it >= 0 }?.toString()
            ActionType.WIFI -> stateWifiOn(ctx)?.let { if (it) "1" else "0" }
            ActionType.HOTSPOT -> stateHotspotOn(ctx)?.toString()
            ActionType.BLUETOOTH -> stateBtOn()?.toString()
            ActionType.ROTATION_LOCK -> {
                val rotationMode = readSystemInt(ctx, "accelerometer_rotation")
                val userRotation = readSystemInt(ctx, "user_rotation")
                when {
                    rotationMode < 0 -> null
                    userRotation >= 0 -> "$rotationMode:$userRotation"
                    else -> rotationMode.toString()
                }
            }
            ActionType.DND -> readGlobalInt(ctx, "zen_mode").takeIf { it >= 0 }?.toString()
            ActionType.INCOGNITO -> readSecureInt(ctx, "incognito_mode_enabled").takeIf { it >= 0 }?.toString()
            else -> null
        }
        if (original != null) rememberOriginal(ruleId, a, original)
    }

    private fun rememberOriginal(ruleId: String, action: Action, original: String) {
        synchronized(captured) {
            val items = captured.getOrPut(ruleId) { mutableListOf() }
            items.add(Captured(action, original))
            RestoreStore.save(ruleId, items)
        }
    }

    private fun applyRestore(c: Captured): Boolean {
        val ctx = contextProvider() ?: return false
        val a = c.action
        val orig = c.original
        return when (a.type) {
            ActionType.SCREEN_BRIGHTNESS, ActionType.AUTO_BRIGHTNESS -> {
                val original = orig?.split(':') ?: return false
                val mode = original.firstOrNull()?.toIntOrNull()?.takeIf { it in 0..1 } ?: return false
                val raw = original.getOrNull(1)?.toIntOrNull() ?: return false
                writeSystemInt(ctx, "screen_brightness", raw) &&
                    writeSystemInt(ctx, "screen_brightness_mode", mode) &&
                    readSystemInt(ctx, "screen_brightness_mode") == mode && readSystemInt(ctx, "screen_brightness") == raw
            }
            ActionType.SCREEN_TIMEOUT -> orig?.toLongOrNull()?.let {
                ScreenSettings.setScreenOffTimeout(ctx, it).applied
            } ?: false
            ActionType.LOCATION -> {
                val v = orig?.toIntOrNull()
                    ?: invertCurrent(a, readSecureInt(ctx, "location_mode"), enabledVal = 3, disabledVal = 0)
                v != null && writeSecureInt(ctx, "location_mode", v)
            }
            ActionType.WIFI -> {
                val v = orig?.toIntOrNull()
                    ?: invertCurrent(a, readGlobalInt(ctx, "wifi_on"), enabledVal = 1, disabledVal = 0)
                v != null && setWifi(ctx, v == 1)
            }
            ActionType.HOTSPOT -> {
                val on = orig?.toBooleanStrictOrNull() ?: when ((a.param ?: "toggle").lowercase()) {
                    "on" -> false
                    "off" -> true
                    else -> stateHotspotOn(ctx)?.not()
                }
                on != null && setHotspot(ctx, on)
            }
            ActionType.BLUETOOTH -> {
                // 原值未知时：显式 on/off 取反执行；toggle 只有读到可靠状态才取反，否则跳过
                val on = orig?.toBooleanStrictOrNull() ?: when ((a.param ?: "toggle").lowercase()) {
                    "on" -> false
                    "off" -> true
                    else -> stateBtOn()?.not()
                }
                on != null && setBt(ctx, on)
            }
            ActionType.ROTATION_LOCK -> {
                val parts = orig?.split(':')
                val originalUserRotation = parts?.getOrNull(1)?.toIntOrNull()
                val rotationWriteOk = originalUserRotation == null ||
                    writeSystemInt(ctx, "user_rotation", originalUserRotation)
                val originalMode = parts?.firstOrNull()?.toIntOrNull() ?: orig?.toIntOrNull()
                val v = originalMode
                    ?: invertCurrent(a, readSystemInt(ctx, "accelerometer_rotation"), enabledVal = 0, disabledVal = 1)
                v != null && rotationWriteOk && writeSystemInt(ctx, "accelerometer_rotation", v)
            }
            ActionType.DND -> {
                val v = orig?.toIntOrNull()
                    ?: invertCurrent(a, readGlobalInt(ctx, "zen_mode"), enabledVal = 1, disabledVal = 0)
                v != null && writeGlobalInt(ctx, "zen_mode", v)
            }
            ActionType.INCOGNITO -> {
                val v = orig?.toIntOrNull()
                    ?: invertCurrent(a, readSecureInt(ctx, "incognito_mode_enabled"), enabledVal = 1, disabledVal = 0)
                v != null && writeSecureInt(ctx, "incognito_mode_enabled", v)
            }
            ActionType.MEDIA_VOLUME, ActionType.ALARM_VOLUME, ActionType.RING_VOLUME -> {
                val volume = orig?.toIntOrNull() ?: return false
                VolumeSetting(ctx, a.type).write(volume)
                true
            }
            else -> true
        }
    }

    private val screenSettings = setOf(ActionType.SCREEN_BRIGHTNESS, ActionType.AUTO_BRIGHTNESS, ActionType.SCREEN_TIMEOUT)

    private fun settingKey(type: ActionType): String? = when (type) {
        ActionType.SCREEN_BRIGHTNESS, ActionType.AUTO_BRIGHTNESS -> ActionType.SCREEN_BRIGHTNESS.code
        ActionType.LOCATION, ActionType.WIFI, ActionType.BLUETOOTH, ActionType.DND, ActionType.ROTATION_LOCK,
        ActionType.HOTSPOT, ActionType.SCREEN_TIMEOUT, ActionType.MEDIA_VOLUME, ActionType.ALARM_VOLUME,
        ActionType.RING_VOLUME -> type.code
        else -> null
    }

    private fun readSetting(key: String): String? {
        val ctx = contextProvider() ?: return null
        val type = ActionType.fromCode(key) ?: return null
        if (type.isVolumeAction) return VolumeSetting(ctx, type).read().toString()
        fun observed(v: Int) = v.takeIf { it >= 0 }?.toString()
        return when (type) {
            ActionType.LOCATION -> observed(readSecureInt(ctx, "location_mode"))
            ActionType.WIFI -> stateWifiOn(ctx)?.toString()
            ActionType.BLUETOOTH -> stateBtOn()?.toString()
            ActionType.HOTSPOT -> stateHotspotOn(ctx)?.toString()
            ActionType.DND -> observed(readGlobalInt(ctx, "zen_mode"))
            ActionType.ROTATION_LOCK -> {
                val mode = observed(readSystemInt(ctx, "accelerometer_rotation")) ?: return null
                val rotation = observed(readSystemInt(ctx, "user_rotation")) ?: return null
                "$mode:$rotation"
            }
            ActionType.SCREEN_BRIGHTNESS -> {
                val mode = observed(readSystemInt(ctx, "screen_brightness_mode")) ?: return null
                val raw = observed(readSystemInt(ctx, "screen_brightness")) ?: return null
                "$mode:$raw"
            }
            ActionType.SCREEN_TIMEOUT -> ScreenSettings.read(ctx).screenOffTimeoutMs?.toString()
            else -> null
        }
    }

    private fun writeSetting(key: String, new: String): Boolean {
        val ctx = contextProvider() ?: return false
        val type = ActionType.fromCode(key) ?: return false
        if (type.isVolumeAction) {
            VolumeSetting(ctx, type).write(new.toIntOrNull() ?: return false)
            return true
        }
        return when (type) {
            ActionType.LOCATION -> writeSecureInt(ctx, "location_mode", new.toIntOrNull() ?: return false)
            ActionType.WIFI -> setWifi(ctx, new.toBooleanStrictOrNull())
            ActionType.BLUETOOTH -> setBt(ctx, new.toBooleanStrictOrNull())
            ActionType.HOTSPOT -> new.toBooleanStrictOrNull()?.let { setHotspot(ctx, it) } ?: false
            ActionType.DND -> writeGlobalInt(ctx, "zen_mode", new.toIntOrNull() ?: return false)
            ActionType.ROTATION_LOCK, ActionType.SCREEN_BRIGHTNESS, ActionType.SCREEN_TIMEOUT ->
                applyRestore(Captured(Action(type), new))
            else -> false
        }
    }

    private fun applyArbitration(rule: Rule, action: Action): ExecutionStep {
        val key = requireNotNull(settingKey(action.type))
        val ctx = contextProvider() ?: error("系统服务尚未就绪")
        val previous = readSetting(key) ?: error("无法读取当前设置")
        val target = when (action.type) {
            ActionType.LOCATION, ActionType.DND -> {
                val enabled = requireNotNull(ToggleResolver.resolve(action.param) { (previous.toIntOrNull() ?: 0) > 0 })
                (if (!enabled) 0 else if (action.type == ActionType.LOCATION) 3 else 1).toString()
            }
            ActionType.ROTATION_LOCK -> {
                val mode = when (action.param) {
                    "lock" -> "0"
                    "unlock" -> "1"
                    "toggle", null -> if (previous.substringBefore(':') == "0") "1" else "0"
                    else -> error("方向锁定参数无效")
                }
                val rotation = if (mode == "0") {
                    @Suppress("DEPRECATION")
                    ctx.getSystemService(android.view.WindowManager::class.java)?.defaultDisplay?.rotation
                        ?: error("无法读取当前屏幕方向")
                } else previous.substringAfter(':').toInt()
                "$mode:$rotation"
            }
            ActionType.SCREEN_BRIGHTNESS -> "0:${ScreenSettings.toRaw(requireNotNull(action.param?.toIntOrNull()?.takeIf { it in 0..100 }))}"
            ActionType.AUTO_BRIGHTNESS -> when (action.param) {
                "on" -> "1:${previous.substringAfter(':')}"
                "off" -> "0:${previous.substringAfter(':')}"
                else -> error("自动亮度参数无效")
            }
            ActionType.SCREEN_TIMEOUT -> (requireNotNull(action.param?.toLongOrNull()?.takeIf { it in 15..86_400 }) * 1_000).toString()
            else -> if (action.type.isVolumeAction) {
                VolumeSetting(ctx, action.type).index(requireNotNull(action.param?.toIntOrNull()?.takeIf { it in 0..100 })).toString()
            } else requireNotNull(ToggleResolver.resolve(action.param) { previous.toBooleanStrictOrNull() }).toString()
        }
        return arbitrationStep(settingArbitrator.apply(rule, key, target, { readSetting(key) }, { writeSetting(key, it) }))
    }

    private fun arbitrationStep(result: SettingArbitrator.Result) = ExecutionStep(
        "设置仲裁 · ${ActionType.fromCode(result.setting)?.label ?: result.setting}",
        when (result.status) {
            SettingArbitrator.Status.APPLIED, SettingArbitrator.Status.RESTORED -> ExecutionStatus.SUCCESS
            SettingArbitrator.Status.PRESERVED, SettingArbitrator.Status.WAITING -> ExecutionStatus.SKIPPED
            SettingArbitrator.Status.FAILED -> ExecutionStatus.FAILED
        }, result.detail,
    )

    /**
     * 原值缺失时的恢复兜底（对应类注释“否则按 on/off 反转”）：
     * 显式 on/lock 动作 -> 写 disabledVal；off/unlock -> 写 enabledVal；
     * toggle -> 读当前值取反；当前值未知（非法/越界）则返回 null（不盲目写默认关闭）。
     */
    private fun invertCurrent(a: Action, cur: Int, enabledVal: Int, disabledVal: Int): Int? =
        when ((a.param ?: "toggle").lowercase()) {
            "on", "lock" -> disabledVal
            "off", "unlock" -> enabledVal
            else -> when (cur) {
                enabledVal -> disabledVal
                disabledVal -> enabledVal
                else -> null
            }
        }

    // ------------------------------------------------------------- actions

    @SuppressLint("MissingPermission")
    private fun vibrate(ctx: Context?, value: String?): Boolean {
        val duration = value?.toLongOrNull()?.takeIf { it in 1..10_000 } ?: return false
        val vibrator = ctx?.getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() } ?: return false
        vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
        return true
    }

    private fun openApp(ctx: Context?, pkg: String?): Boolean {
        if (ctx == null || pkg.isNullOrBlank()) return false
        val pm = ctx.packageManager
        val intent = pm.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            XLog.w("openApp: no launch intent for $pkg")
            return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        XLog.i("action: openApp $pkg")
        return true
    }

    // Executed in system_server; this only requests cleanup of eligible background processes.
    @SuppressLint("MissingPermission")
    private fun killBackgroundApp(ctx: Context?, pkg: String?): Boolean {
        if (ctx == null || pkg.isNullOrBlank()) return false
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.killBackgroundProcesses(pkg)
            XLog.i("action: killBackgroundProcesses requested for $pkg")
            true
        }.onFailure { XLog.w("killBackgroundProcesses failed: ${it.message}") }.getOrDefault(false)
    }

    // Force-stop is separate because it also disables the app until it is launched again.
    private fun forceStopApp(ctx: Context?, pkg: String?): Boolean {
        if (ctx == null || pkg.isNullOrBlank()) return false
        return runCatching {
            val amClass = Class.forName("android.app.ActivityManager")
            val m = Reflect.findMethodByName(amClass, "forceStopPackage", 1)
                ?: throw NoSuchMethodException("ActivityManager.forceStopPackage")
            m.invoke(ctx.getSystemService(Context.ACTIVITY_SERVICE), pkg)
            XLog.i("action: forceStopPackage $pkg")
            true
        }.onFailure { XLog.w("forceStopPackage failed: ${it.message}") }.getOrDefault(false)
    }

    private fun setLocation(ctx: Context?, on: Boolean?): Boolean {
        if (ctx == null || on == null) return false
        // 候选 1：LocationManager.setLocationEnabledForUser（隐藏，API 28+，优先）
        val ok = runCatching {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            val m = Reflect.findMethodByName(lm.javaClass, "setLocationEnabledForUser", 2)
                ?: Reflect.findMethodByName(lm.javaClass, "setLocationEnabledForUser", 3)
            val user = Class.forName("android.os.Process").getMethod("myUserHandle").invoke(null)
            if (m != null && m.parameterTypes.size == 2) {
                m.invoke(lm, on, user)
            } else if (m != null) {
                m.invoke(lm, on, user, true)
            } else throw NoSuchMethodException("setLocationEnabledForUser")
            true
        }.getOrDefault(false)
        val applied = if (!ok) {
            // 候选 2：写 Settings.Secure location_mode（0=off，3=high accuracy）
            writeSecureInt(ctx, "location_mode", if (on) 3 else 0)
        } else true
        XLog.i("action: location -> $on")
        return applied
    }

    private fun setWifi(ctx: Context?, on: Boolean?): Boolean {
        if (ctx == null || on == null) return false
        ConnectionActions.cancelWifi()
        // 候选 1：WifiManager.setWifiEnabled（隐藏但长期存在）
        val ok = runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val m = Reflect.findMethodByName(wm.javaClass, "setWifiEnabled", 1)
            m?.invoke(wm, on) == true
        }.getOrDefault(false)
        val applied = if (!ok) {
            // 候选 2：写 Settings.Global wifi_on（部分版本仅影响 UI 状态，尽力而为）
            writeGlobalInt(ctx, "wifi_on", if (on) 1 else 0)
        } else true
        XLog.i("action: wifi -> $on")
        return applied
    }

    private fun stateHotspotOn(ctx: Context?): Boolean? = HotspotActions.state(ctx)?.enabled

    private fun setHotspot(ctx: Context?, on: Boolean?): Boolean {
        check(ctx != null) { "系统上下文不可用，无法控制热点" }
        check(on != null) { "热点状态或开关参数不可用" }
        return HotspotActions.set(ctx, on) {
            setLegacyHotspot(ctx, on)
        }
    }

    private fun setLegacyHotspot(ctx: Context, on: Boolean): Boolean {
        val manager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: error("系统没有 TetheringManager 或 ConnectivityManager")
        val service = Reflect.getField(manager, "mService") ?: error("系统网络服务不可用")
        return try {
            if (!on) {
                val method = service.javaClass.methods.firstOrNull { candidate ->
                    candidate.name == "stopTethering" && candidate.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType
                } ?: error("系统未提供兼容的热点关闭接口")
                val args = candidateArguments(method.parameterTypes, TETHERING_WIFI,
                    opPackageName(ctx), attributionTag(ctx))
                method.isAccessible = true
                method.invoke(service, *args)
                XLog.i("action: hotspot -> off")
                return true
            }

            val completed = CountDownLatch(1)
            val result = AtomicInteger(Int.MIN_VALUE)
            val callback = object : ResultReceiver(null) {
                override fun onReceiveResult(resultCode: Int, resultData: android.os.Bundle?) {
                    result.set(resultCode)
                    completed.countDown()
                }
            }
            val method = service.javaClass.methods.firstOrNull { candidate ->
                val parameters = candidate.parameterTypes
                candidate.name == "startTethering" && parameters.size >= 3 &&
                    parameters[0] == Int::class.javaPrimitiveType &&
                    parameters[1].isAssignableFrom(ResultReceiver::class.java) &&
                    parameters[2] == Boolean::class.javaPrimitiveType
            } ?: error("系统未提供兼容的热点开启接口")
            val args = arrayOfNulls<Any>(method.parameterTypes.size)
            args[0] = TETHERING_WIFI
            args[1] = callback
            args[2] = false
            var stringIndex = 0
            for (index in 3 until args.size) {
                if (method.parameterTypes[index] == String::class.java) {
                    args[index] = if (stringIndex++ == 0) opPackageName(ctx) else attributionTag(ctx)
                }
            }
            method.isAccessible = true
            method.invoke(service, *args)
            check(completed.await(15, TimeUnit.SECONDS)) { "热点开启超时，系统未返回结果" }
            HotspotActions.checkStartResult(result.get())
            XLog.i("action: hotspot -> on (legacy accepted)")
            true
        } catch (t: Throwable) {
            XLog.e("hotspot toggle failed", t)
            throw t
        }
    }

    private fun candidateArguments(
        types: Array<Class<*>>,
        type: Int,
        packageName: String,
        attributionTag: String?,
    ): Array<Any?> {
        var stringIndex = 0
        return Array(types.size) { index ->
            when {
                index == 0 && types[index] == Int::class.javaPrimitiveType -> type
                types[index] == String::class.java ->
                    if (stringIndex++ == 0) packageName else attributionTag
                else -> null
            }
        }
    }

    private fun attributionTag(ctx: Context): String? = runCatching {
        ctx.javaClass.getMethod("getAttributionTag").invoke(ctx) as? String
    }.getOrNull()

    /** getOpPackageName is public only since API 29; both names match in system_server. */
    private fun opPackageName(ctx: Context): String =
        if (Build.VERSION.SDK_INT >= 29) ctx.opPackageName else ctx.packageName

    private fun setBt(ctx: Context?, on: Boolean?): Boolean {
        if (ctx == null || on == null) return false
        ConnectionActions.cancelBluetooth()
        // 候选 1：BluetoothAdapter.enable()/disable()（隐藏，uid=1000 可用）
        val ok = runCatching {
            val adapter = Class.forName("android.bluetooth.BluetoothAdapter")
                .getMethod("getDefaultAdapter").invoke(null) ?: return@runCatching false
            val m = Reflect.findMethodByName(adapter.javaClass, if (on) "enable" else "disable", 0)
            m?.invoke(adapter) == true
        }.getOrDefault(false)
        if (!ok) XLog.w("bluetooth toggle unavailable on this build (degraded)")
        XLog.i("action: bluetooth -> $on")
        return ok
    }

    /** 蓝牙是否开启；null 表示读取失败（状态未知），不能当 original 捕获。 */
    private fun stateBtOn(): Boolean? = runCatching {
        val adapter = Class.forName("android.bluetooth.BluetoothAdapter")
            .getMethod("getDefaultAdapter").invoke(null) ?: return@runCatching null
        (adapter as android.bluetooth.BluetoothAdapter).isEnabled
    }.getOrNull()

    private fun stateWifiOn(ctx: Context?): Boolean? = runCatching {
        val wm = ctx?.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            ?: return@runCatching null
        wm.isWifiEnabled
    }.getOrNull()

    /**
     * 方向锁定：写 Settings.System.ACCELEROMETER_ROTATION（0=锁定，1=自动旋转），
     * 并把当前方向写进 USER_ROTATION 以锁定画面（尽力而为）。
     * 这是“启动相机时自动锁定方向”最小示例的执行终点。
     */
    private fun setRotationLock(ctx: Context?, p: String?): Boolean {
        if (ctx == null) return false
        val command = when (p?.lowercase()) {
            "lock" -> "on"
            "unlock" -> "off"
            else -> p
        }
        val lock = ToggleResolver.resolve(command) {
            when (readSystemInt(ctx, "accelerometer_rotation")) {
                0 -> true
                1 -> false
                else -> null
            }
        } ?: return false
        if (lock) {
            val rotation = runCatching {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
                @Suppress("DEPRECATION")
                wm?.defaultDisplay?.rotation
            }.getOrNull()?.takeIf { it in 0..3 } ?: return false
            if (!writeSystemInt(ctx, "user_rotation", rotation)) return false
        }
        val applied = writeSystemInt(ctx, "accelerometer_rotation", if (lock) 0 else 1)
        XLog.i("action: rotationLock locked=$lock")
        return applied
    }

    private fun setDnd(ctx: Context?, on: Boolean?): Boolean {
        if (ctx == null || on == null) return false
        // 候选 1：NotificationManager.setInterruptionFilter（反射，优先）
        val ok = runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.setInterruptionFilter(
                if (on) android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else android.app.NotificationManager.INTERRUPTION_FILTER_ALL
            )
            true
        }.getOrDefault(false)
        val applied = if (!ok) {
            // 候选 2：写 Settings.Global zen_mode（0=off）
            writeGlobalInt(ctx, "zen_mode", if (on) 1 else 0)
        } else true
        XLog.i("action: dnd -> $on")
        return applied
    }

    /**
     * 隐身模式（HyperOS 私有）：无公开稳定 API。
     * 候选优先级：
     *  1. Settings.Secure "incognito_mode_enabled"（HyperOS 12+/13 常用键）
     *  2. 广播 miui.intent.action.SECURITY_CENTER_INCOGNITO_MODE_CHANGED
     * 两个都失败则记录降级日志（不 crash、不重试轰炸）。
     */
    private fun setIncognito(ctx: Context?, on: Boolean?): Boolean {
        if (ctx == null || on == null) return false
        val v = if (on) 1 else 0
        val ok = runCatching { writeSecureInt(ctx, "incognito_mode_enabled", v) }
            .getOrDefault(false)
        if (!ok || readSecureInt(ctx, "incognito_mode_enabled") != v) {
            runCatching {
                ctx.sendBroadcast(Intent("miui.intent.action.SECURITY_CENTER_INCOGNITO_MODE_CHANGED")
                    .putExtra("enabled", on))
                XLog.i("action: incognito via broadcast -> $on")
                return true
            }
            XLog.w("incognito toggle not supported on this build (degraded)")
            return false
        }
        XLog.i("action: incognito -> $on")
        return true
    }

    /** 高风险：仅当 allow_shell=true 才会到达这里（见 executeOne 前置拦截）。 */
    private fun runShell(cmd: String?): Boolean {
        if (cmd.isNullOrBlank()) return false
        return runCatching {
            val proc = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()

            // Drain output concurrently so a verbose command cannot block on a full pipe.
            val output = ByteArrayOutputStream()
            val reader = Thread({
                runCatching {
                    proc.inputStream.use { input ->
                        val buffer = ByteArray(4096)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            val remaining = MAX_SHELL_OUTPUT_BYTES - output.size()
                            if (remaining > 0) output.write(buffer, 0, minOf(count, remaining))
                        }
                    }
                }
            }, "atlt-shell-output").apply {
                isDaemon = true
                start()
            }

            if (!proc.waitFor(SHELL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(1, TimeUnit.SECONDS)
                reader.join(1_000)
                XLog.w("shell timeout (${SHELL_TIMEOUT_MS}ms), killed: $cmd")
                return@runCatching false
            }
            reader.join(1_000)
            val out = String(output.toByteArray(), Charsets.UTF_8).trim()
            XLog.i("shell executed (exit=${proc.exitValue()}): $cmd -> ${out.take(200)}")
            proc.exitValue() == 0
        }.onFailure { XLog.e("shell failed (degraded)", it) }.getOrDefault(false)
    }

    private fun sendBroadcast(ctx: Context?, action: String?, extras: String?): Boolean {
        if (ctx == null || action.isNullOrBlank()) return false
        val i = Intent(action)
        extras?.split(",")?.forEach { kv ->
            val p = kv.split("=", limit = 2)
            if (p.size == 2) i.putExtra(p[0].trim(), p[1].trim())
        }
        ctx.sendBroadcast(i)
        XLog.i("action: broadcast $action")
        return true
    }

    private fun startService(ctx: Context?, comp: String?): Boolean {
        if (ctx == null || comp.isNullOrBlank()) return false
        val component = ComponentName.unflattenFromString(comp)
        if (component == null) {
            XLog.w("startService param must be pkg/cls")
            return false
        }
        return runCatching {
            val started = ctx.startService(Intent().setComponent(component))
            XLog.i("action: startService $comp")
            started != null
        }.onFailure { XLog.w("startService failed (degraded): ${it.message}") }.getOrDefault(false)
    }

    // ------------------------------------------------------- settings helpers

    private fun cr(ctx: Context) = ctx.contentResolver

    private fun enabledState(value: Int): Boolean? = value.takeIf { it >= 0 }?.let { it > 0 }

    private fun readSecureInt(ctx: Context, key: String): Int =
        android.provider.Settings.Secure.getInt(cr(ctx), key, -1)

    private fun readGlobalInt(ctx: Context, key: String): Int =
        android.provider.Settings.Global.getInt(cr(ctx), key, -1)

    private fun readSystemInt(ctx: Context, key: String): Int =
        android.provider.Settings.System.getInt(cr(ctx), key, -1)

    private fun writeSecureInt(ctx: Context, key: String, v: Int): Boolean =
        runCatching { android.provider.Settings.Secure.putInt(cr(ctx), key, v) }
            .onFailure { XLog.w("write secure $key failed: ${it.message}") }
            .getOrDefault(false)

    private fun writeGlobalInt(ctx: Context, key: String, v: Int): Boolean =
        runCatching { android.provider.Settings.Global.putInt(cr(ctx), key, v) }
            .onFailure { XLog.w("write global $key failed: ${it.message}") }
            .getOrDefault(false)

    private fun writeSystemInt(ctx: Context, key: String, v: Int): Boolean =
        runCatching { android.provider.Settings.System.putInt(cr(ctx), key, v) }
            .onFailure { XLog.w("write system $key failed: ${it.message}") }
            .getOrDefault(false)
}

/**
 * 恢复状态持久化：system_server 可写 /data/system/（system uid 属主），
 * 用于 system_server 重启后恢复动作原值；写入失败时仅保留内存态（明确降级）。
 */
object RestoreStore {
    private const val DIR = "/data/system/autotasklite"
    private val validRuleId = Regex("[A-Za-z0-9_-]{1,128}")

    private fun file(ruleId: String): File? =
        if (validRuleId.matches(ruleId)) File(DIR, "restore_$ruleId.json") else null

    fun save(ruleId: String, captured: List<ActionExecutor.Captured>?) {
        runCatching {
            val target = file(ruleId) ?: return
            val dir = File(DIR)
            if (!dir.exists()) dir.mkdirs()
            val arr = JSONArray()
            captured?.forEach { c ->
                arr.put(JSONObject()
                    .put("type", c.action.type.code)
                    .put("param", c.action.param ?: "")
                .put("param2", c.action.param2 ?: "")
                    .put("original", c.original ?: ""))
            }
            val temp = File(dir, "${target.name}.tmp")
            temp.writeText(arr.toString())
            runCatching {
                Files.move(temp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }.getOrElse {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure { XLog.w("restore persist failed (memory-only): ${it.message}") }
    }

    fun load(ruleId: String): JSONArray? = runCatching {
        val f = file(ruleId) ?: return null
        if (f.exists()) JSONArray(f.readText()) else null
    }.getOrNull()

    fun ruleIds(): List<String> = runCatching {
        File(DIR).listFiles().orEmpty().mapNotNull { entry ->
            if (!entry.isFile || !entry.name.startsWith("restore_") || !entry.name.endsWith(".json")) {
                return@mapNotNull null
            }
            entry.name.removePrefix("restore_").removeSuffix(".json")
                .takeIf(validRuleId::matches)
        }
    }.getOrDefault(emptyList())

    fun clear(ruleId: String) {
        runCatching { file(ruleId)?.delete() }
    }
}
