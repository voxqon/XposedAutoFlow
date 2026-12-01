package com.github.voxqon.xposed.autoflow.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.location.LocationManager
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.engine.ConditionEvaluator
import com.github.voxqon.xposed.autoflow.engine.RuntimeDiagnostics
import com.github.voxqon.xposed.autoflow.engine.StateStore
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.TriggerMode
import com.github.voxqon.xposed.autoflow.model.TriggerSchedule
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal object DiagnosticsUi {
    @Volatile private var latest: JSONObject? = null
    fun receive(json: String) { latest = JSONObject(json) }

    fun isEngineFresh(): Boolean = latest?.fresh() == true

    fun rulePhaseLabel(rule: Rule): String? {
        if (!rule.enabled) return null
        val snap = latest ?: return null
        if (!snap.fresh()) return null
        val rules = snap.optJSONArray("rules") ?: return null
        val data = (0 until rules.length()).asSequence().mapNotNull(rules::optJSONObject)
            .firstOrNull { it.optString("id") == rule.id && it.optLong("updated") == rule.updatedAt }
            ?: return null
        return when (data.optString("phase")) {
            "executing" -> "执行中"
            "exit" -> "等待退出"
            "held" -> "已生效"
            "cooldown" -> "冷却中"
            "waiting" -> "等待触发"
            else -> null
        }
    }

    private fun JSONObject.fresh() = RuntimeDiagnostics.isFresh(SystemClock.elapsedRealtime() - getLong("elapsed"))
    private fun time(ms: Long) = DateFormat.getDateTimeInstance().format(Date(ms))
    private fun tri(value: Any?) = when (value) { true -> "满足"; false -> "不满足"; else -> "未知" }

    private fun triStyle(value: Any?): Pair<Int, Int> = when (value) {
        true -> R.drawable.bg_pill_success to R.color.accent_success
        false -> R.drawable.bg_pill_danger to R.color.accent_danger
        else -> R.drawable.bg_pill_neutral to R.color.text_muted
    }

    private fun renderDialog(
        context: Context,
        badgeText: String,
        badgeStyle: Pair<Int, Int>,
        rows: List<Triple<String, String, Pair<Int, Int>?>>,
        disclaimer: String,
    ): android.view.View {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_diagnostics, null, false)
        view.findViewById<TextView>(R.id.diagHeadlineBadge).apply {
            text = badgeText
            setBackgroundResource(badgeStyle.first)
            setTextColor(ContextCompat.getColor(context, badgeStyle.second))
        }
        val box = view.findViewById<LinearLayout>(R.id.boxDiagRows)
        val density = context.resources.displayMetrics.density
        rows.forEach { (label, value, pill) ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_item_chip)
                val p = (10 * density).toInt()
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (6 * density).toInt() }
            }
            val labelTv = TextView(context).apply {
                text = label
                setTextColor(ContextCompat.getColor(context, R.color.text_body))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valueTv = TextView(context).apply {
                text = value
                textSize = 12f
                if (pill != null) {
                    setBackgroundResource(pill.first)
                    setTextColor(ContextCompat.getColor(context, pill.second))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding((8 * density).toInt(), (2 * density).toInt(), (8 * density).toInt(), (2 * density).toInt())
                } else {
                    setTextColor(ContextCompat.getColor(context, R.color.text_title))
                }
                setPadding(paddingLeft.coerceAtLeast((8 * density).toInt()), paddingTop, paddingRight, paddingBottom)
            }
            row.addView(labelTv)
            row.addView(valueTv)
            box.addView(row)
        }
        view.findViewById<TextView>(R.id.diagDisclaimer).text = disclaimer
        return view
    }

    fun environment(context: Context) {
        val snap = latest
        val fresh = snap?.fresh() == true
        val providers = runCatching {
            context.getSystemService(LocationManager::class.java)
                ?.getProviders(true)?.any { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }
        }.getOrNull()
        val notifications = NotificationManagerCompat.from(context).areNotificationsEnabled() && AppPrefs.notifyExecution(context)
        val engineLocation = if (!fresh) null else snap?.opt("location")
        val rows = listOf(
            Triple(
                "引擎通信",
                if (fresh) "近期有通信" else "状态未知（休眠或未运行）",
                if (fresh) R.drawable.bg_pill_success to R.color.accent_success else R.drawable.bg_pill_neutral to R.color.text_muted,
            ),
            Triple("最近通信时间", snap?.let { time(it.getLong("wall")) } ?: "暂无", null),
            Triple("LSPosed 作用域", "无法直接确认", R.drawable.bg_pill_warning to R.color.accent_warning),
            Triple(
                "引擎观察定位开关",
                when (engineLocation) { true -> "开启"; false -> "关闭"; else -> "未知" },
                when (engineLocation) {
                    true -> R.drawable.bg_pill_success to R.color.accent_success
                    false -> R.drawable.bg_pill_danger to R.color.accent_danger
                    else -> R.drawable.bg_pill_neutral to R.color.text_muted
                },
            ),
            Triple(
                "GPS / 网络定位源",
                when (providers) { true -> "已启用"; false -> "未启用"; else -> "未知" },
                when (providers) {
                    true -> R.drawable.bg_pill_success to R.color.accent_success
                    false -> R.drawable.bg_pill_warning to R.color.accent_warning
                    else -> R.drawable.bg_pill_neutral to R.color.text_muted
                },
            ),
            Triple(
                "执行通知权限与开关",
                if (notifications) "均已开启" else "未完整开启",
                if (notifications) R.drawable.bg_pill_success to R.color.accent_success else R.drawable.bg_pill_warning to R.color.accent_warning,
            ),
        )
        val plainCopy = buildString {
            appendLine("引擎通信：" + if (fresh) "近期有通信" else "状态未知（可能休眠或未运行）")
            appendLine("最近通信时间：" + (snap?.let { time(it.getLong("wall")) } ?: "暂无"))
            appendLine("LSPosed 作用域：无法确认")
            appendLine("引擎观察到定位开关：" + if (!fresh) "未知" else when (snap?.opt("location")) {
                true -> "开启"; false -> "关闭"; else -> "未知"
            })
            appendLine("应用可见的 GPS／网络定位源：" + when (providers) { true -> "已启用"; false -> "未启用"; else -> "未知" })
            appendLine("模块执行通知：" + if (notifications) "应用和系统总开关已开启" else "应用或系统总开关已关闭")
            append("开关状态不能确认引擎拥有有效位置或通知成功送达。")
        }
        val view = renderDialog(
            context,
            if (fresh) "引擎状态：近期有通信" else "引擎状态：未知",
            if (fresh) R.drawable.bg_pill_success to R.color.accent_success else R.drawable.bg_pill_neutral to R.color.text_muted,
            rows,
            "开关状态不能确认引擎拥有有效位置或通知成功送达；LSPosed 作用域请在管理器中手动核对。",
        )
        MaterialAlertDialogBuilder(context).setTitle("模块环境检查").setView(view)
            .setNegativeButton("关闭", null).setPositiveButton("复制诊断") { _, _ ->
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("模块环境检查", plainCopy))
            }.showResponsive()
    }

    fun rule(context: Context, rule: Rule) {
        val snap = latest
        val rules = snap?.optJSONArray("rules")
        val data = rules?.let { list ->
            (0 until list.length()).asSequence().mapNotNull(list::optJSONObject)
                .firstOrNull { it.optString("id") == rule.id && it.optLong("updated") == rule.updatedAt }
        }
        val current = data?.takeIf { rule.enabled && snap.fresh() }
        val phase = when (current?.optString("phase")) {
            "executing" -> "执行中"
            "exit" -> "等待退出"
            "held" -> "已生效（无自动退出）"
            "cooldown" -> "冷却中"
            "waiting" -> "等待触发"
            else -> if (rule.enabled) "未知" else "已停用（保存的配置）"
        }
        val badgeStyle = when (current?.optString("phase")) {
            "executing", "waiting" -> R.drawable.bg_pill_success to R.color.accent_success
            "exit", "cooldown", "held" -> R.drawable.bg_pill_warning to R.color.accent_warning
            else -> R.drawable.bg_pill_neutral to R.color.text_muted
        }
        val rows = mutableListOf<Triple<String, String, Pair<Int, Int>?>>()
        rows += Triple("规则快照", data?.let { time(requireNotNull(snap).getLong("wall")) } ?: "暂无当前版本快照", null)
        val dateVal = current?.opt("date")
        rows += Triple("日期允许", tri(dateVal), triStyle(dateVal))
        rows += Triple("快照时冷却剩余", current?.optLong("cooldown")?.let { "${(it + 999) / 1000} 秒" } ?: "未知", null)
        val matchText = if (current?.optBoolean("repeat") == true) "重复信号已忽略"
        else when (current?.opt("matched")) {
            true -> "引擎判定匹配"
            false -> "未形成新触发"
            else -> "未评估或未知"
        }
        rows += Triple("快照事件匹配", matchText, null)
        rule.conditions.take(RuntimeDiagnostics.MAX_CONDITIONS).forEachIndexed { index, condition ->
            val v = current?.optJSONArray("conditions")?.opt(index)
            rows += Triple("${index + 1}. ${condition.type.label}", tri(v), triStyle(v))
        }
        if (rule.conditions.size > RuntimeDiagnostics.MAX_CONDITIONS) {
            rows += Triple("更多条件", "超出快照上限（前 ${RuntimeDiagnostics.MAX_CONDITIONS} 条）", null)
        }
        val events = data?.optJSONArray("lastEvents")
        if (events == null || events.length() == 0) {
            rows += Triple("最近相关事件", "暂无", null)
        } else {
            val eventSummary = (0 until events.length()).mapNotNull { events.optJSONObject(it) }
                .joinToString("\n") { "${time(it.getLong("at"))} · ${it.getString("type")}" }
            rows += Triple("最近相关事件（仅类型）", eventSummary, null)
        }

        val view = renderDialog(
            context,
            "状态：$phase",
            badgeStyle,
            rows,
            "快照非实时监控；超过约 2.5 分钟未报告、无快照或规则配置已变更时显示未知。",
        )
        MaterialAlertDialogBuilder(context).setTitle("${rule.name} · 状态与诊断").setView(view)
            .setNegativeButton("关闭", null).setPositiveButton("只评估逻辑") { _, _ -> simulate(context, rule) }
            .showResponsive()
    }

    private fun simulate(context: Context, rule: Rule) {
        val wall = System.currentTimeMillis()
        val state = StateStore()
        fun evalCalendar(c: Condition): Boolean? = when (c.type) {
            ConditionType.TIMER, ConditionType.TIME_RANGE -> ConditionEvaluator.stateSatisfied(c, state, 0, wall)
            ConditionType.GROUP -> RuntimeDiagnostics.any(c.children.map(::evalCalendar))
            else -> null
        }
        val date = TriggerSchedule.allowsAtMillis(rule.scheduleMode, rule.allowedDaysMask, wall)
        val ranges = rule.conditions.filter { it.type == ConditionType.TIME_RANGE }.map(::evalCalendar)
        val others = rule.conditions.filter { it.type != ConditionType.TIME_RANGE }.map(::evalCalendar)
        val combined = RuntimeDiagnostics.all(listOf(
            date,
            RuntimeDiagnostics.all(ranges),
            when {
                rule.conditions.isEmpty() -> false
                others.isEmpty() -> true
                rule.triggerMode == TriggerMode.ALL -> RuntimeDiagnostics.all(others)
                else -> RuntimeDiagnostics.any(others)
            },
        ))
        val rows = mutableListOf(
            Triple("当前日期允许", tri(date), triStyle(date)),
            Triple("综合逻辑评估", tri(combined), triStyle(combined)),
        )
        rule.conditions.take(RuntimeDiagnostics.MAX_CONDITIONS).forEachIndexed { i, c ->
            val result = evalCalendar(c)
            rows += Triple("${i + 1}. ${c.type.label}", tri(result), triStyle(result))
        }
        val view = renderDialog(
            context,
            "仅日期与时间逻辑评估（非真实执行）",
            R.drawable.bg_pill_primary to R.color.primary,
            rows,
            "仅使用当前设备时间检查日期、定时与时间范围逻辑。设备实时状态、真实事件、冷却与执行状态均未参与；不会执行任何动作，也不能验证系统接口是否可用。",
        )
        MaterialAlertDialogBuilder(context).setTitle("模拟检查 · 当前时间")
            .setView(view)
            .setPositiveButton("关闭", null).showResponsive()
    }
}
