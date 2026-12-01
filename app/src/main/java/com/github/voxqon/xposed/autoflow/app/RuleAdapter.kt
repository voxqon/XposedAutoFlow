package com.github.voxqon.xposed.autoflow.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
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
) : ListAdapter<Rule, RuleAdapter.VH>(object : DiffUtil.ItemCallback<Rule>() {
    override fun areItemsTheSame(oldItem: Rule, newItem: Rule): Boolean = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: Rule, newItem: Rule): Boolean = oldItem == newItem
}) {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.textName)
        val textRuleMode: TextView? = v.findViewById(R.id.textRuleMode)
        val textRuleGroup: TextView? = v.findViewById(R.id.textRuleGroup)
        val textRuleSnapshot: TextView? = v.findViewById(R.id.textRuleSnapshot)
        val textConditionContent: TextView? = v.findViewById(R.id.textConditionContent)
        val textActionContent: TextView? = v.findViewById(R.id.textActionContent)
        val textNextExecution: TextView? = v.findViewById(R.id.textNextExecution)
        val tagExitLabel: TextView? = v.findViewById(R.id.tagExitLabel)
        val textExitContent: TextView? = v.findViewById(R.id.textExitContent)
        val layoutExitRow: View? = v.findViewById(R.id.layoutExitRow)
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

        val phase = DiagnosticsUi.rulePhaseLabel(r)
        h.textRuleSnapshot?.apply {
            if (!r.enabled) {
                visibility = View.VISIBLE
                text = "已停用"
                setBackgroundResource(R.drawable.bg_pill_neutral)
                setTextColor(ContextCompat.getColor(ctx, R.color.text_hint))
            } else if (phase != null) {
                visibility = View.VISIBLE
                text = phase
                val bg = if (phase == "冷却中" || phase == "等待退出") R.drawable.bg_pill_warning else R.drawable.bg_pill_success
                val fg = if (phase == "冷却中" || phase == "等待退出") R.color.accent_warning else R.color.accent_success
                setBackgroundResource(bg)
                setTextColor(ContextCompat.getColor(ctx, fg))
            } else {
                visibility = View.GONE
            }
        }

        val conditionText = r.triggerDescription()
        val actionText = r.actions.joinToString("、") { it.description() }
        val exitText = r.exitConditions.joinToString(" 或 ") { it.description() }

        h.textConditionContent?.text = conditionText.ifBlank { "（无条件）" }
        h.textActionContent?.text = actionText.ifBlank { "（无动作）" }
        h.textNextExecution?.text = if (r.enabled) {
            val timerMinutes = r.conditions.filter { it.type == ConditionType.TIMER }
                .mapNotNull { it.param?.let(TimeRangeSpec::parseMinute) }
            TriggerSchedule.nextAllowedText(
                r.scheduleMode,
                r.allowedDaysMask,
                System.currentTimeMillis(),
                timerMinutes = timerMinutes,
            )
        } else {
            "下次可执行：规则已停用"
        }

        if (r.mode == RuleMode.STATEFUL) {
            h.layoutExitRow?.visibility = View.VISIBLE
            if (exitText.isNotBlank()) {
                h.tagExitLabel?.apply {
                    text = "退出"
                    setBackgroundResource(R.drawable.bg_tag_exit)
                    setTextColor(ContextCompat.getColor(ctx, R.color.tag_exit_condition_text))
                }
                val restoreHint = if (r.restoreActions.isNotEmpty()) {
                    "（${r.restoreActions.size} 项恢复动作 + 自动写回原值）"
                } else ""
                h.textExitContent?.text = exitText + restoreHint
            } else {
                h.tagExitLabel?.apply {
                    text = "保持"
                    setBackgroundResource(R.drawable.bg_tag_restore)
                    setTextColor(ContextCompat.getColor(ctx, R.color.tag_restore_action_text))
                }
                h.textExitContent?.text = "无自动退出条件（停用或修改时尝试恢复原值）"
            }
        } else if (exitText.isNotBlank()) {
            h.layoutExitRow?.visibility = View.VISIBLE
            h.tagExitLabel?.apply {
                text = "退出"
                setBackgroundResource(R.drawable.bg_tag_exit)
                setTextColor(ContextCompat.getColor(ctx, R.color.tag_exit_condition_text))
            }
            h.textExitContent?.text = exitText
        } else {
            h.layoutExitRow?.visibility = View.GONE
        }

        h.sw.setOnCheckedChangeListener(null)
        h.sw.isChecked = r.enabled
        h.sw.setOnCheckedChangeListener { _, checked ->
            h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }
                ?.let { onToggle(getItem(it), checked) }
        }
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
