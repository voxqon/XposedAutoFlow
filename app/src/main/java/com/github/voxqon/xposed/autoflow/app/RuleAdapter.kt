package com.github.voxqon.xposed.autoflow.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.AsyncDifferConfig
import androidx.recyclerview.widget.RecyclerView
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.model.TimeRangeSpec
import com.github.voxqon.xposed.autoflow.model.TriggerSchedule
import com.google.android.material.switchmaterial.SwitchMaterial

class RuleAdapter(
    private val onToggle: (Rule, Boolean) -> Unit,
    private val onClick: (Rule) -> Unit,
    private val onLongClick: (Rule) -> Unit,
) : ListAdapter<Rule, RuleAdapter.VH>(AsyncDifferConfig.Builder(object : DiffUtil.ItemCallback<Rule>() {
    override fun areItemsTheSame(oldItem: Rule, newItem: Rule): Boolean = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: Rule, newItem: Rule): Boolean = oldItem == newItem
}).setBackgroundThreadExecutor { it.run() }.build()) {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.textName)
        val textRuleMode: TextView? = v.findViewById(R.id.textRuleMode)
        val textRuleGroup: TextView? = v.findViewById(R.id.textRuleGroup)
        val textRuleSnapshot: TextView? = v.findViewById(R.id.textRuleSnapshot)
        val textConditionContent: TextView? = v.findViewById(R.id.textConditionContent)
        val sw: SwitchMaterial = v.findViewById(R.id.switchEnabled)
        val menu: View = v.findViewById(R.id.btnRuleMenu)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_rule, parent, false))

    override fun onBindViewHolder(h: VH, pos: Int) {
        val r = getItem(pos)
        val ctx = h.itemView.context
        h.name.text = r.name
        h.name.alpha = if (r.enabled) 1.0f else 0.55f

        h.textRuleMode?.apply {
            if (r.mode == RuleMode.STATEFUL) {
                text = "状态型"
                setBackgroundResource(R.drawable.bg_pill_primary)
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
            } else {
                text = "一次性"
                setBackgroundResource(R.drawable.bg_pill_neutral)
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            }
        }

        h.textRuleGroup?.apply {
            if (r.group.isNullOrBlank()) {
                visibility = View.GONE
            } else {
                visibility = View.VISIBLE
                text = r.group
            }
        }

        val conditions = r.triggerDescription().ifBlank { "无触发条件" }
        val steps = r.actions.take(2).joinToString("、") { it.description() }.ifBlank { "无动作" }
        h.textConditionContent?.text = "当 $conditions → 执行 $steps" +
            if (r.actions.size > 2) " 等 ${r.actions.size} 项" else ""
        val phase = DiagnosticsUi.rulePhaseLabel(r)
        h.textRuleSnapshot?.apply {
            val timerMinutes = r.conditions.flatMap { it.leaves() }.filter { it.type == ConditionType.TIMER }
                .mapNotNull { it.param?.let(TimeRangeSpec::parseMinute) }
            text = when {
                r.configIssue != null -> r.configIssue
                !r.enabled -> "已停用 · 判断轨迹"
                phase != null && phase != "等待触发" -> phase
                timerMinutes.isNotEmpty() -> TriggerSchedule.nextAllowedText(r.scheduleMode, r.allowedDaysMask,
                    System.currentTimeMillis(), timerMinutes = timerMinutes)
                else -> "查看判断轨迹"
            }
            val warning = r.configIssue != null || phase == "冷却中" || phase?.startsWith("等待条件") == true
            val active = phase in setOf("执行中", "已生效", "等待退出")
            setBackgroundResource(when {
                warning -> R.drawable.bg_pill_warning
                active -> R.drawable.bg_pill_success
                else -> R.drawable.bg_pill_neutral
            })
            setTextColor(ContextCompat.getColor(ctx, when {
                warning -> R.color.accent_warning
                active -> R.color.accent_success
                else -> R.color.text_muted
            }))
            contentDescription = "$text，查看判断轨迹"
            setOnClickListener { DiagnosticsUi.timeline(ctx, r) }
        }

        h.sw.setOnCheckedChangeListener(null)
        h.sw.isChecked = r.enabled
        h.sw.setOnCheckedChangeListener { _, checked ->
            h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }
                ?.let { onToggle(getItem(it), checked) }
        }
        h.sw.isEnabled = r.configIssue == null
        h.itemView.setOnClickListener {
            h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { onClick(getItem(it)) }
        }
        h.itemView.setOnLongClickListener {
            h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { onLongClick(getItem(it)) }
            true
        }
        h.menu.setOnClickListener {
            h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { onLongClick(getItem(it)) }
        }
    }
}
