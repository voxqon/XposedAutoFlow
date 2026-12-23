package com.github.voxqon.xposed.autoflow.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.ALL_DAYS_MASK
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionBranch
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.ConnectionKind
import com.github.voxqon.xposed.autoflow.model.GeofenceSpec
import com.github.voxqon.xposed.autoflow.model.MAX_ACTION_DELAY_SECONDS
import com.github.voxqon.xposed.autoflow.model.MAX_RULE_COOLDOWN_SECONDS
import com.github.voxqon.xposed.autoflow.model.MAX_RULE_PRIORITY
import com.github.voxqon.xposed.autoflow.model.MAX_TIMER_CATCH_UP_MINUTES
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleConflicts
import com.github.voxqon.xposed.autoflow.model.RuleJson
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.model.ScheduleMode
import com.github.voxqon.xposed.autoflow.model.SoundKind
import com.github.voxqon.xposed.autoflow.model.SoundSpec
import com.github.voxqon.xposed.autoflow.model.TimeRangeSpec
import com.github.voxqon.xposed.autoflow.model.TriggerMode
import com.github.voxqon.xposed.autoflow.model.AutomationTask
import com.github.voxqon.xposed.autoflow.model.MAX_SUSTAIN_SECONDS
import com.github.voxqon.xposed.autoflow.model.MAX_WAIT_SECONDS
import com.github.voxqon.xposed.autoflow.model.WaitSpec
import com.github.voxqon.xposed.autoflow.model.WaitTimeout
import com.github.voxqon.xposed.autoflow.model.TaskLibrary
import com.github.voxqon.xposed.autoflow.model.ActionResultBranch
import com.github.voxqon.xposed.autoflow.model.RecoveryPolicy
import com.github.voxqon.xposed.autoflow.model.SignalKey
import com.github.voxqon.xposed.autoflow.model.leaves
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputLayout
import java.util.UUID

/**
 * 规则编辑器：
 * - 清晰呈现「触发条件 → 执行动作 → 退出条件 → 恢复动作」流程；
 * - 区分一次性规则与状态型规则，实时展示规则摘要与校验提示；
 * - 支持条件组、如果/否则分支、动作延迟、排序、常见参数快捷预设与未保存离开保护；
 * - 保存到 SharedPreferences（AppPrefs -> auto_task_rules / rules_json）。
 */
class EditorActivity : AppCompatActivity() {

    private val conditions = mutableListOf<Condition>()
    private val actions = mutableListOf<Action>()
    private val exitConditions = mutableListOf<Condition>()
    private val restoreActions = mutableListOf<Action>()

    private lateinit var boxConditions: LinearLayout
    private lateinit var boxActions: LinearLayout
    private lateinit var boxExitConditions: LinearLayout
    private lateinit var boxRestoreActions: LinearLayout
    private lateinit var spinnerTriggerMode: Spinner
    private lateinit var spinnerRuleMode: Spinner
    private lateinit var spinnerRuleGroup: Spinner
    private lateinit var spinnerAllowedDays: Spinner
    private lateinit var chipGroupAllowedDays: ChipGroup
    private val allowedDayChips = mutableListOf<Pair<Int, Chip>>()
    private var groupOptions: List<String?> = listOf(null)
    private var allowedDaysMask = ALL_DAYS_MASK
    private var advancedExpanded = false

    private var editingId: String? = null
    private val taskMode get() = intent.hasExtra(EXTRA_TASK)
    private var geofenceSustain = 0L
    private var templateIndex = -1
    private var initialSnapshot = ""
    private var geofenceExitCondition = false
    private var geofenceEditIndex = -1
    private var geofenceInGroup = false
    private var groupDraft: MutableList<Condition>? = null
    private var groupExit = false
    private var groupIndex = -1
    private var groupDialog: AlertDialog? = null
    private var groupItems: LinearLayout? = null
    private var itemDialog: AlertDialog? = null
    private var connectionEditor: ConnectionEditor? = null

    private val geofencePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val fence = GeofenceSpec.parse(data.getStringExtra(GeofencePickerActivity.EXTRA_FENCE))
            val direction = data.getStringExtra(GeofencePickerActivity.EXTRA_DIRECTION)
            if (fence != null && GeofenceSpec.isValidDirection(direction)) {
                val item = Condition(
                    ConditionType.GEOFENCE,
                    fence.id,
                    direction ?: "any",
                    data.getStringExtra(GeofencePickerActivity.EXTRA_NAME),
                    sustainSeconds = geofenceSustain.takeIf { GeofenceSpec.isStateMode(direction) } ?: 0L,
                )
                val target = if (geofenceInGroup) groupDraft
                else if (geofenceExitCondition) exitConditions else conditions
                if (target == null) return@registerForActivityResult
                if (geofenceEditIndex in target.indices) target[geofenceEditIndex] = item else target.add(item)
                redraw()
                redrawGroup()
            }
        }
        geofenceEditIndex = -1
        geofenceInGroup = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyNightMode(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleCloseRequest()
        })
        findViewById<View>(R.id.btnBack).setOnClickListener { handleCloseRequest() }

        boxConditions = findViewById(R.id.boxConditions)
        boxActions = findViewById(R.id.boxActions)
        boxExitConditions = findViewById(R.id.boxExitConditions)
        boxRestoreActions = findViewById(R.id.boxRestoreActions)

        spinnerRuleMode = findViewById(R.id.spinnerRuleMode)
        spinnerRuleMode.adapter = ArrayAdapter(this, R.layout.item_spinner_selected, RuleMode.entries.map { it.label })
            .apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        spinnerRuleMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateRuleModeHint()
                updateFlowSummary()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        spinnerRuleGroup = findViewById(R.id.spinnerRuleGroup)
        spinnerTriggerMode = findViewById(R.id.spinnerTriggerMode)
        spinnerTriggerMode.adapter = ArrayAdapter(
            this,
            R.layout.item_spinner_selected,
            TriggerMode.entries.map { it.label },
        ).apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        spinnerTriggerMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateConditionModeHint()
                updateFlowSummary()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        spinnerAllowedDays = findViewById(R.id.spinnerAllowedDays)
        chipGroupAllowedDays = findViewById(R.id.chipGroupAllowedDays)
        spinnerAllowedDays.adapter = ArrayAdapter(
            this,
            R.layout.item_spinner_selected,
            ScheduleMode.entries.map { it.label },
        ).apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        val dayLabels = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        dayLabels.forEachIndexed { index, label ->
            val bit = 1 shl index
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = label
                isCheckable = true
                setEnsureMinTouchTargetSize(true)
            }
            allowedDayChips += bit to chip
            chipGroupAllowedDays.addView(chip)
        }
        spinnerAllowedDays.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                chipGroupAllowedDays.visibility = if (position == ScheduleMode.CUSTOM_DAYS.ordinal) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        editingId = intent.getStringExtra(EXTRA_ID)
        templateIndex = intent.getIntExtra(EXTRA_TEMPLATE, -1)
        geofenceExitCondition = savedInstanceState?.getBoolean(STATE_GEOFENCE_EXIT) ?: false
        geofenceEditIndex = savedInstanceState?.getInt(STATE_GEOFENCE_INDEX, -1) ?: -1
        geofenceInGroup = savedInstanceState?.getBoolean(STATE_GEOFENCE_GROUP) ?: false
        geofenceSustain = savedInstanceState?.getLong("geofence_sustain") ?: 0L
        groupExit = savedInstanceState?.getBoolean(STATE_GROUP_EXIT) ?: false
        groupIndex = savedInstanceState?.getInt(STATE_GROUP_INDEX, -1) ?: -1
        groupDraft = savedInstanceState?.getString(STATE_GROUP_DRAFT)?.let {
            RuleJson.conditionFromJson(org.json.JSONObject(it))?.children?.toMutableList()
        }

        val titleView = findViewById<TextView>(R.id.textEditorTitle)
        titleView.text = if (editingId != null) "编辑规则" else "新建规则"
        val draft = savedInstanceState?.getString(STATE_DRAFT)
            ?.let { RuleJson.rulesFromJson(it).firstOrNull() }
        val existingRule = editingId?.let { id -> AppPrefs.loadRules(this).firstOrNull { it.id == id } }
        val taskId = intent.getStringExtra(EXTRA_TASK)
        val task = if (taskMode) AppPrefs.loadTasks(this).firstOrNull { it.id == taskId } else null
        val source = draft ?: existingRule ?: task?.let {
            Rule(it.id, it.name, false, emptyList(), it.actions, emptyList(), emptyList(),
                it.updatedAt, it.updatedAt, mode = RuleMode.ONE_SHOT)
        } ?: RuleTemplates.draft(templateIndex)
        if (templateIndex >= 0) titleView.text = "模板草稿 · 保存后停用"
        if (taskMode) titleView.text = if (task == null) "新建任务" else "编辑任务"

        val savedGroups = AppPrefs.groups(this)
        val initialGroup = source?.group
        val allGroups = (savedGroups + listOfNotNull(initialGroup)).distinct().sorted()
        groupOptions = listOf(null) + allGroups
        spinnerRuleGroup.adapter = ArrayAdapter(
            this,
            R.layout.item_spinner_selected,
            groupOptions.map { it ?: "未分组" },
        ).apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }

        val cooldownEdit = findViewById<EditText>(R.id.editCooldownSeconds)
        val catchUpEdit = findViewById<EditText>(R.id.editTimerCatchUp)
        val priorityEdit = findViewById<EditText>(R.id.editRulePriority)
        val arbitrationSwitch = findViewById<SwitchMaterial>(R.id.switchVolumeArbitration)
        val settingsSwitch = findViewById<SwitchMaterial>(R.id.switchSettingArbitration)
        val recovery = findViewById<Spinner>(R.id.spinnerRecovery)
        recovery.adapter = ArrayAdapter(this, R.layout.item_spinner_selected, RecoveryPolicy.entries.map { it.label })
            .apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }

        source?.let { r ->
            spinnerRuleMode.setSelection(r.mode.ordinal)
            spinnerRuleGroup.setSelection(groupOptions.indexOf(r.group).coerceAtLeast(0))
            if (savedInstanceState == null) {
                findViewById<EditText>(R.id.editRuleName).setText(r.name)
                spinnerTriggerMode.setSelection(r.triggerMode.ordinal)
                cooldownEdit.setText(r.cooldownSeconds.toString())
                catchUpEdit.setText(r.timerCatchUpMinutes.toString())
                priorityEdit.setText(r.priority.toString())
                arbitrationSwitch.isChecked = r.volumeArbitration
            }
            settingsSwitch.isChecked = r.settingArbitration
            recovery.setSelection(r.recoveryPolicy.ordinal)
            allowedDaysMask = (r.allowedDaysMask and ALL_DAYS_MASK).takeIf { it != 0 } ?: ALL_DAYS_MASK
            spinnerAllowedDays.setSelection(r.scheduleMode.ordinal)
            allowedDayChips.forEach { (bit, chip) -> chip.isChecked = (allowedDaysMask and bit) != 0 }
            conditions.addAll(r.conditions)
            actions.addAll(r.actions)
            exitConditions.addAll(r.exitConditions)
            restoreActions.addAll(r.restoreActions)
        }
        if (source == null) {
            allowedDayChips.forEach { (_, chip) -> chip.isChecked = true }
            cooldownEdit.setText("0")
            catchUpEdit.setText("0")
            priorityEdit.setText("0")
        }

        // Capture initial normalized state BEFORE user edits (or restore from savedInstanceState)
        initialSnapshot = savedInstanceState?.getString(STATE_INITIAL_SNAPSHOT) ?: currentDraftSignature()

        advancedExpanded = savedInstanceState?.getBoolean(STATE_ADVANCED_EXPANDED) ?: (
            (cooldownEdit.text.toString().toLongOrNull() ?: 0L) > 0L ||
                (catchUpEdit.text.toString().toIntOrNull() ?: 0) > 0 ||
                arbitrationSwitch.isChecked ||
                settingsSwitch.isChecked ||
                conditions.any { it.type == ConditionType.TIMER }
            )
        applyAdvancedVisibility()

        findViewById<View>(R.id.btnToggleAdvanced).setOnClickListener {
            advancedExpanded = !advancedExpanded
            applyAdvancedVisibility()
        }
        findViewById<View>(R.id.btnSwitchToStateful).setOnClickListener {
            spinnerRuleMode.setSelection(RuleMode.STATEFUL.ordinal)
        }

        listOf(
            R.id.chipCooldown0 to 0L,
            R.id.chipCooldown60 to 60L,
            R.id.chipCooldown300 to 300L,
            R.id.chipCooldown1800 to 1800L,
            R.id.chipCooldown3600 to 3600L,
        ).forEach { (id, seconds) ->
            findViewById<View>(id).setOnClickListener {
                cooldownEdit.setText(seconds.toString())
            }
        }

        cooldownEdit.doAfterTextChanged { updateCooldownHelper(); updateAdvancedSummary() }
        catchUpEdit.doAfterTextChanged {
            findViewById<TextInputLayout>(R.id.layoutTimerCatchUp).error = null
            updateAdvancedSummary()
        }
        priorityEdit.doAfterTextChanged {
            findViewById<TextInputLayout>(R.id.layoutRulePriority).error = null
        }
        arbitrationSwitch.setOnCheckedChangeListener { _, _ ->
            updateRuleModeHint()
            updateAdvancedSummary()
        }
        settingsSwitch.setOnCheckedChangeListener { _, _ ->
            updateRuleModeHint()
            updateAdvancedSummary()
        }

        findViewById<View>(R.id.btnAddCondition).setOnClickListener { pickType(true) { c, _ -> conditions.add(c as Condition); redraw() } }
        findViewById<View>(R.id.btnAddExitCondition).setOnClickListener { pickType(true, exitCondition = true) { c, _ -> exitConditions.add(c as Condition); redraw() } }
        findViewById<View>(R.id.btnAddConditionGroup).setOnClickListener { openGroup(false) }
        findViewById<View>(R.id.btnAddExitConditionGroup).setOnClickListener { openGroup(true) }
        findViewById<View>(R.id.btnAddAction).setOnClickListener { pickType(false) { _, a -> actions.add(a as Action); redraw() } }
        findViewById<View>(R.id.btnAddRestoreAction).setOnClickListener { pickType(false, restoreAction = true) { _, a -> restoreActions.add(a as Action); redraw() } }
        findViewById<View>(R.id.btnSave).setOnClickListener { save() }
        findViewById<View>(R.id.btnCheckRule).apply {
            visibility = if (taskMode) View.GONE else View.VISIBLE
            setOnClickListener {
                RuleJson.ruleFromJson(org.json.JSONObject(currentDraftSignature()))?.let { draft ->
                    if (draft.configIssue != null || draft.conditions.isEmpty()) {
                        Toast.makeText(this@EditorActivity, draft.configIssue ?: "请先添加触发条件", Toast.LENGTH_LONG).show()
                    } else DiagnosticsUi.simulationInputs(this@EditorActivity, draft)
                }
            }
        }

        updateCooldownHelper()
        updateAdvancedSummary()
        redraw()
        if (taskMode) {
            listOf(R.id.cardFlowSummary, R.id.cardTriggerConditions, R.id.cardRuleOptions,
                R.id.spinnerRuleGroup, R.id.spinnerRuleMode, R.id.textRuleModeHint).forEach {
                findViewById<View>(it).visibility = View.GONE
            }
        }
        if (groupDraft != null) showGroupDialog()
    }

    private fun handleCloseRequest() {
        if (currentDraftSignature() == initialSnapshot) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("尚未保存修改")
            .setMessage("当前规则有未保存的变更，是否保存后再离开？")
            .setPositiveButton("保存") { _, _ -> save() }
            .setNeutralButton("放弃修改") { _, _ -> finish() }
            .setNegativeButton("继续编辑", null)
            .showResponsive()
    }

    private fun applyAdvancedVisibility() {
        findViewById<View>(R.id.boxAdvancedOptions).visibility = if (advancedExpanded) View.VISIBLE else View.GONE
        findViewById<View>(R.id.iconAdvancedExpand).rotation = if (advancedExpanded) 180f else 0f
    }

    private fun updateCooldownHelper() {
        val layout = findViewById<TextInputLayout>(R.id.layoutCooldownSeconds)
        layout.error = null
        val sec = findViewById<EditText>(R.id.editCooldownSeconds).text.toString().trim().toLongOrNull()
        layout.helperText = when {
            sec == null || sec <= 0L -> "从触发开始计时；0 关闭，最长 7 天（604800 秒）"
            sec < 60L -> "当前：${sec} 秒（从触发开始计时）"
            sec < 3600L -> "当前：约 ${sec / 60} 分钟${if (sec % 60 > 0) " ${sec % 60} 秒" else ""}（从触发开始计时）"
            else -> "当前：约 ${sec / 3600} 小时${if ((sec % 3600) / 60 > 0) " ${(sec % 3600) / 60} 分钟" else ""}（从触发开始计时）"
        }
    }

    private fun updateAdvancedSummary() {
        val cooldown = findViewById<EditText>(R.id.editCooldownSeconds).text.toString().trim().toLongOrNull() ?: 0L
        val catchUp = findViewById<EditText>(R.id.editTimerCatchUp).text.toString().trim().toIntOrNull() ?: 0
        val arbitration = selectedRuleMode() == RuleMode.STATEFUL &&
            findViewById<SwitchMaterial>(R.id.switchVolumeArbitration).isChecked
        val parts = mutableListOf<String>()
        if (cooldown > 0L) parts += "冷却 ${cooldown}s"
        if (catchUp > 0) parts += "补跑 ${catchUp}m"
        if (arbitration) parts += "音量仲裁（优先级 ${findViewById<EditText>(R.id.editRulePriority).text.toString().ifBlank { "0" }}）"
        findViewById<TextView>(R.id.textAdvancedSummary).text =
            if (parts.isEmpty()) "默认设置（无冷却、无补跑）" else parts.joinToString(" · ")
    }

    private fun currentDraftSignature(): String = RuleJson.ruleToJson(
        Rule(
            id = editingId ?: "draft",
            name = findViewById<EditText>(R.id.editRuleName).text.toString(),
            enabled = true,
            conditions = conditions.toList(),
            actions = actions.toList(),
            exitConditions = exitConditions.toList(),
            restoreActions = restoreActions.toList(),
            createdAt = 0L,
            updatedAt = 0L,
            triggerMode = TriggerMode.entries.getOrNull(spinnerTriggerMode.selectedItemPosition) ?: TriggerMode.ALL,
            cooldownSeconds = findViewById<EditText>(R.id.editCooldownSeconds).text.toString().trim().toLongOrNull() ?: 0L,
            allowedDaysMask = selectedAllowedDaysMask() ?: allowedDaysMask,
            scheduleMode = ScheduleMode.entries.getOrNull(spinnerAllowedDays.selectedItemPosition) ?: ScheduleMode.EVERYDAY,
            mode = selectedRuleMode(),
            group = groupOptions.getOrNull(spinnerRuleGroup.selectedItemPosition),
            timerCatchUpMinutes = findViewById<EditText>(R.id.editTimerCatchUp).text.toString().trim().toIntOrNull() ?: 0,
            volumeArbitration = findViewById<SwitchMaterial>(R.id.switchVolumeArbitration).isChecked,
            settingArbitration = findViewById<SwitchMaterial>(R.id.switchSettingArbitration).isChecked,
            recoveryPolicy = selectedRecovery(),
            priority = findViewById<EditText>(R.id.editRulePriority).text.toString().trim().toIntOrNull() ?: 0,
        ),
    ).toString()

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("geofence_sustain", geofenceSustain)
        outState.putBoolean(STATE_GEOFENCE_EXIT, geofenceExitCondition)
        outState.putInt(STATE_GEOFENCE_INDEX, geofenceEditIndex)
        outState.putBoolean(STATE_GEOFENCE_GROUP, geofenceInGroup)
        outState.putBoolean(STATE_GROUP_EXIT, groupExit)
        outState.putInt(STATE_GROUP_INDEX, groupIndex)
        outState.putBoolean(STATE_ADVANCED_EXPANDED, advancedExpanded)
        outState.putString(STATE_INITIAL_SNAPSHOT, initialSnapshot)
        groupDraft?.let {
            outState.putString(
                STATE_GROUP_DRAFT,
                RuleJson.conditionToJson(Condition(ConditionType.GROUP, children = it.toList())).toString(),
            )
        }
        outState.putString(
            STATE_DRAFT,
            RuleJson.rulesToJson(
                listOf(
                    Rule(
                        id = editingId ?: "draft",
                        name = findViewById<EditText>(R.id.editRuleName).text.toString(),
                        enabled = true,
                        conditions = conditions.toList(),
                        actions = actions.toList(),
                        exitConditions = exitConditions.toList(),
                        restoreActions = restoreActions.toList(),
                        createdAt = 0L,
                        updatedAt = 0L,
                        scheduleMode = ScheduleMode.entries.getOrNull(spinnerAllowedDays.selectedItemPosition)
                            ?: ScheduleMode.EVERYDAY,
                        allowedDaysMask = selectedAllowedDaysMask() ?: allowedDaysMask,
                        mode = selectedRuleMode(),
                        settingArbitration = findViewById<SwitchMaterial>(R.id.switchSettingArbitration).isChecked,
                        recoveryPolicy = selectedRecovery(),
                        group = groupOptions.getOrNull(spinnerRuleGroup.selectedItemPosition),
                    ),
                ),
            ),
        )
        super.onSaveInstanceState(outState)
    }

    // ------------------------------------------------------------- picking

    private fun pickType(
        condition: Boolean,
        exitCondition: Boolean = false,
        restoreAction: Boolean = false,
        initial: Condition? = null,
        initialAction: Action? = null,
        editIndex: Int = -1,
        groupChild: Boolean = false,
        branchCondition: Boolean = false,
        branchChild: Boolean = false,
        waitCondition: Boolean = false,
        onPicked: (Any, Any) -> Unit,
    ) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_pick_item, null, false)
        val spinner = dialogView.findViewById<Spinner>(R.id.dialogSpinner)
        val conditionPicker = if (condition) {
            ConditionPickerEditor(this, dialogView, initial?.type, groupChild) {
                when {
                    waitCondition -> it != ConditionType.GEOFENCE &&
                        (it in setOf(ConditionType.WIFI_SSID, ConditionType.BT_DEVICE) ||
                            (ActionBranch.supports(it) && Condition(it).supportsSustain()))
                    else -> !branchCondition || ActionBranch.supports(it)
                }
            }
        } else null
        val actionTypes = ActionType.entries.filter { !branchChild || it !in setOf(ActionType.IF_ELSE,
            ActionType.WAIT_UNTIL, ActionType.HTTP_REQUEST) }
        val paramEdit = dialogView.findViewById<EditText>(R.id.dialogParam1)
        val param2Edit = dialogView.findViewById<EditText>(R.id.dialogParam2)
        val paramLayout = dialogView.findViewById<TextInputLayout>(R.id.layoutInputParam1)
        val param2Layout = dialogView.findViewById<TextInputLayout>(R.id.layoutInputParam2)
        val subtitle = dialogView.findViewById<TextView>(R.id.dialogSubtitle)
        val shellWarning = dialogView.findViewById<View>(R.id.dialogShellWarning)
        val quickControlBox = dialogView.findViewById<View>(R.id.dialogQuickControlBox)
        val quickSlider = dialogView.findViewById<Slider>(R.id.dialogQuickSlider)
        val quickPresets = dialogView.findViewById<ChipGroup>(R.id.dialogQuickPresets)
        val delayPresets = dialogView.findViewById<ChipGroup>(R.id.dialogDelayPresets)
        val inner = (dialogView as androidx.core.widget.NestedScrollView).getChildAt(0) as LinearLayout
        val durationBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val durationEdit = EditText(this).apply {
            hint = "持续满足（0 表示关闭）"
            inputType = InputType.TYPE_CLASS_NUMBER
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setText(initial?.sustainSeconds?.takeIf { it > 0 }?.toString())
        }
        val durationUnits = Spinner(this).apply {
            adapter = ArrayAdapter(this@EditorActivity, R.layout.item_spinner_selected, listOf("秒", "分钟", "小时"))
            contentDescription = "持续时间单位"
        }
        durationBox.addView(durationEdit)
        durationBox.addView(durationUnits)
        durationBox.addView(ChipGroup(this).apply {
            listOf("关闭" to (0 to 0), "30 秒" to (30 to 0), "2 分钟" to (2 to 1),
                "5 分钟" to (5 to 1), "20 分钟" to (20 to 1)).forEach { (label, setting) ->
                addView(Chip(this@EditorActivity).apply {
                    text = label
                    setOnClickListener { durationEdit.setText(setting.first.toString()); durationUnits.setSelection(setting.second) }
                })
            }
        })
        inner.addView(durationBox)

        var syncingQuickSlider = false
        paramEdit.doAfterTextChanged {
            paramLayout.error = null
            if (!syncingQuickSlider && quickSlider.visibility == View.VISIBLE) {
                val parsed = it?.toString()?.trim()?.toFloatOrNull()
                if (parsed != null && parsed in quickSlider.valueFrom..quickSlider.valueTo) {
                    syncingQuickSlider = true
                    quickSlider.value = parsed
                    syncingQuickSlider = false
                }
            }
        }
        quickSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !syncingQuickSlider) {
                syncingQuickSlider = true
                paramEdit.setText(value.toInt().toString())
                paramEdit.setSelection(paramEdit.length())
                syncingQuickSlider = false
            }
        }

        val connectionEditor = ConnectionEditor(this, dialogView, initial, initialAction)
        this.connectionEditor = connectionEditor
        val initialApp = initial?.takeIf { it.type.isAppCondition }
        val initialAppAction = initialAction?.takeIf { it.type.isAppAction }
        val appEditor = AppPickerEditor(
            this,
            dialogView,
            initialApp?.param ?: initialAppAction?.param,
            initialApp?.appName ?: initialAppAction?.appName,
        )
        val timerEditor = TimerConditionEditor(this, dialogView, initial)
        val timeRangeEditor = TimeRangeEditor(this, dialogView, initial, exitCondition)
        val switchEditor = SwitchParameterEditor(dialogView, initial, initialAction)
        val soundOptions = dialogView.findViewById<View>(R.id.dialogSoundOptions)
        val actionDelayLayout = dialogView.findViewById<TextInputLayout>(R.id.layoutActionDelay)
        val actionDelayEdit = dialogView.findViewById<EditText>(R.id.dialogActionDelay)
        val soundKind = dialogView.findViewById<Spinner>(R.id.dialogSoundKind)
        soundKind.adapter = ArrayAdapter(this, R.layout.item_spinner_selected, SoundKind.entries.map { it.label })
            .apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        val soundDuration = dialogView.findViewById<EditText>(R.id.dialogSoundDuration)
        initialAction?.takeIf { it.type == ActionType.PLAY_SOUND }?.let {
            soundKind.setSelection(SoundKind.fromCode(it.param)?.ordinal ?: 0)
            soundDuration.setText(it.param2 ?: "5")
        }
        initialAction?.let { actionDelayEdit.setText(it.delaySeconds.toString()) }
        if (!condition) {
            listOf(0L to "立即", 3L to "3 秒", 5L to "5 秒", 10L to "10 秒", 30L to "30 秒").forEach { (sec, label) ->
                delayPresets.addView(Chip(this).apply {
                    text = label
                    setOnClickListener { actionDelayEdit.setText(sec.toString()) }
                })
            }
        }
        val geofenceSummary = dialogView.findViewById<TextView>(R.id.dialogGeofenceSummary)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(
                if (condition) {
                    if (initial != null) "编辑条件" else if (exitCondition) "添加退出条件" else "添加触发条件"
                } else if (initialAction != null) "编辑动作" else if (restoreAction) "添加恢复动作" else "添加执行动作",
            )
            .setView(dialogView)
            .setPositiveButton("确定添加", null)
            .setNegativeButton("取消", null)
            .create()
        itemDialog = dialog

        if (!condition) {
            spinner.adapter = ArrayAdapter(
                this,
                R.layout.item_spinner_selected,
                actionTypes.map { it.label },
            ).apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        }

        fun setupQuickPresets(showSlider: Boolean, presets: List<Pair<String, String>>) {
            if (!showSlider && presets.isEmpty()) {
                quickControlBox.visibility = View.GONE
                quickSlider.visibility = View.GONE
                quickPresets.removeAllViews()
                return
            }
            quickControlBox.visibility = View.VISIBLE
            quickSlider.visibility = if (showSlider) View.VISIBLE else View.GONE
            if (showSlider) {
                val parsed = paramEdit.text.toString().trim().toFloatOrNull()
                if (parsed != null && parsed in 0f..100f) {
                    syncingQuickSlider = true
                    quickSlider.value = parsed
                    syncingQuickSlider = false
                }
            }
            quickPresets.removeAllViews()
            presets.forEach { (label, value) ->
                quickPresets.addView(Chip(this).apply {
                    text = label
                    setOnClickListener {
                        paramEdit.setText(value)
                        paramEdit.setSelection(paramEdit.length())
                    }
                })
            }
        }

        fun updateHints() {
            val type = conditionPicker?.selectedType
            durationBox.visibility = if (type != null && !branchCondition && !waitCondition &&
                (Condition(type).supportsSustain() || type in setOf(ConditionType.WIFI_SSID,
                    ConditionType.BT_DEVICE, ConditionType.GEOFENCE))) View.VISIBLE else View.GONE
            val group = type == ConditionType.GROUP
            val geofence = type == ConditionType.GEOFENCE
            val timer = type == ConditionType.TIMER
            val timeRange = type == ConditionType.TIME_RANGE
            val actionType = if (condition) null else actionTypes[spinner.selectedItemPosition]
            val app = type?.isAppCondition == true || actionType?.isAppAction == true
            val switch = type?.isSwitchCondition == true || actionType?.isSwitchAction == true
            val sound = actionType == ActionType.PLAY_SOUND
            val specialized = geofence || group || app || timer || timeRange || switch || sound ||
                type == ConditionType.NOTIFICATION || actionType in setOf(ActionType.TASK_REFERENCE, ActionType.HTTP_REQUEST)
            soundOptions.visibility = if (sound) View.VISIBLE else View.GONE
            val showDelay = !condition && actionType != ActionType.IF_ELSE
            actionDelayLayout.visibility = if (showDelay) View.VISIBLE else View.GONE
            delayPresets.visibility = if (showDelay) View.VISIBLE else View.GONE
            actionDelayLayout.error = null
            shellWarning.visibility = if (actionType == ActionType.SHELL && !AppPrefs.shellAllowed(this)) View.VISIBLE else View.GONE

            val hint = if (condition) type?.paramHint else actionType?.paramHint
            paramLayout.visibility = if (specialized || hint == null) View.GONE else View.VISIBLE
            param2Layout.visibility = if (specialized || hint == null) View.GONE else View.VISIBLE
            if (condition && type !in setOf(ConditionType.WIFI_SSID, ConditionType.BT_DEVICE,
                    ConditionType.MEDIA_STATE, ConditionType.HOTSPOT_CLIENTS)) {
                param2Layout.visibility = View.GONE
            }
            if (!condition && actionType != ActionType.BROADCAST && actionType != ActionType.CUSTOM_NOTIFICATION &&
                actionType != ActionType.WIFI_CONNECTION && actionType != ActionType.BLUETOOTH_CONNECTION &&
                actionType != ActionType.MEDIA_CONTROL) {
                param2Layout.visibility = View.GONE
            }
            paramLayout.error = null
            param2Layout.error = null
            paramLayout.helperText = if (specialized) null else hint
            paramLayout.hint = when {
                actionType == ActionType.CUSTOM_NOTIFICATION -> "通知标题"
                actionType?.isVolumeAction == true -> "目标音量（0–100%）"
                type in setOf(ConditionType.BATTERY_ABOVE, ConditionType.BATTERY_BELOW) -> "电量阈值（0–100%）"
                type in setOf(ConditionType.SCREEN_ON_FOR, ConditionType.SCREEN_OFF_FOR) -> "持续时长（分钟）"
                else -> "主要参数"
            }
            param2Layout.hint = if (actionType == ActionType.CUSTOM_NOTIFICATION) "通知正文" else "附加参数"
            subtitle.text = when {
                geofence -> getString(R.string.geofence_title)
                group -> "组内条件为「或」关系，点击下方按钮编辑成员"
                actionType == ActionType.IF_ELSE -> "执行时实时检查当前状态，选择执行不同分支"
                actionType == ActionType.WAIT_UNTIL -> "状态不满足时暂停本次执行，到期可继续、停止或执行备用动作"
                type == ConditionType.NOTIFICATION -> "在应用本地筛选，通知正文不会出现在日志中"
                actionType == ActionType.SYSTEM_ALARM -> "调用系统闹钟创建一次性定时（无需参数）"
                hint == null -> "此类型无需额外参数"
                else -> ""
            }
            subtitle.visibility = if (subtitle.text.isEmpty()) View.GONE else View.VISIBLE
            geofenceSummary.visibility = if (geofence) View.VISIBLE else View.GONE
            timerEditor.configure(timer)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setText(
                if (geofence) getString(R.string.geofence_picker_title)
                else if (group) "编辑条件组"
                else if (actionType == ActionType.IF_ELSE) "配置分支"
                else if (initial != null || initialAction != null) "保存" else "确定添加",
            )
            if (condition) {
                param2Layout.helperText = when (type) {
                    ConditionType.WIFI_SSID, ConditionType.BT_DEVICE -> "第二参数：connect / disconnect / any / not_connected"
                    ConditionType.MEDIA_STATE -> "playing（播放中）/ paused（暂停）/ stopped（停止）"
                    ConditionType.HOTSPOT_CLIENTS -> "any（有连接）/ empty（空闲）/ at_least（数量）/ connected / disconnected"
                    else -> null
                }
            } else {
                param2Layout.helperText = when (actionType) {
                    ActionType.BROADCAST -> "广播附加参数：k=v,k2=v2"
                    ActionType.MEDIA_CONTROL -> "play / pause / toggle / previous / next / stop"
                    else -> null
                }
            }
            paramEdit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                if (!condition && actionType == ActionType.SHELL) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
            if (type in setOf(
                    ConditionType.BATTERY_ABOVE, ConditionType.BATTERY_BELOW,
                    ConditionType.SCREEN_ON_FOR, ConditionType.SCREEN_OFF_FOR,
                ) || actionType in setOf(ActionType.VIBRATE, ActionType.SCREEN_BRIGHTNESS,
                    ActionType.SCREEN_TIMEOUT, ActionType.KEEP_AWAKE) || actionType?.isVolumeAction == true) {
                paramEdit.inputType = InputType.TYPE_CLASS_NUMBER
            }

            // Contextual slider & quick preset chips
            when {
                actionType == ActionType.SCREEN_BRIGHTNESS -> setupQuickPresets(true,
                    listOf("15%" to "15", "30%" to "30", "50%" to "50", "100%" to "100"))
                actionType == ActionType.SCREEN_TIMEOUT -> setupQuickPresets(false,
                    listOf("15 秒" to "15", "30 秒" to "30", "1 分钟" to "60", "2 分钟" to "120",
                        "5 分钟" to "300", "10 分钟" to "600"))
                actionType == ActionType.AUTO_BRIGHTNESS -> setupQuickPresets(false, listOf("开启" to "on", "关闭" to "off"))
                actionType?.isVolumeAction == true -> setupQuickPresets(
                    true,
                    listOf("静音 0%" to "0", "30%" to "30", "50%" to "50", "80%" to "80", "100%" to "100"),
                )
                type in setOf(ConditionType.BATTERY_ABOVE, ConditionType.BATTERY_BELOW) -> setupQuickPresets(
                    true,
                    listOf("15%" to "15", "20%" to "20", "50%" to "50", "80%" to "80"),
                )
                actionType == ActionType.VIBRATE -> setupQuickPresets(
                    false,
                    listOf("100ms" to "100", "300ms" to "300", "500ms" to "500", "1000ms" to "1000"),
                )
                type in setOf(ConditionType.SCREEN_ON_FOR, ConditionType.SCREEN_OFF_FOR) -> setupQuickPresets(
                    false,
                    listOf("5 分钟" to "5", "15 分钟" to "15", "30 分钟" to "30", "60 分钟" to "60"),
                )
                else -> setupQuickPresets(false, emptyList())
            }

            val connectionKind = if (condition) {
                when (type) {
                    ConditionType.WIFI_SSID -> ConnectionKind.WIFI
                    ConditionType.BT_DEVICE -> ConnectionKind.BLUETOOTH
                    else -> null
                }
            } else {
                when (actionType) {
                    ActionType.WIFI_CONNECTION -> ConnectionKind.WIFI
                    ActionType.BLUETOOTH_CONNECTION -> ConnectionKind.BLUETOOTH
                    else -> null
                }
            }
            connectionEditor.configure(connectionKind, condition)
            appEditor.configure(app)
            timeRangeEditor.configure(timeRange)
            switchEditor.configure(type, actionType)
        }

        if (conditionPicker != null) {
            conditionPicker.onTypeChanged = ::updateHints
        } else {
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = updateHints()
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        initial?.let {
            paramEdit.setText(it.param)
            param2Edit.setText(it.param2)
        }
        initialAction?.let {
            spinner.setSelection(actionTypes.indexOf(it.type).coerceAtLeast(0))
            paramEdit.setText(it.param)
            param2Edit.setText(it.param2)
        }
        updateHints()

        dialog.setOnShowListener {
            updateHints()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val duration = if (durationBox.visibility != View.VISIBLE) 0L else {
                    val value = durationEdit.text.toString().trim().ifEmpty { "0" }.toLongOrNull()
                    val scale = listOf(1L, 60L, 3_600L).getOrElse(durationUnits.selectedItemPosition) { 1L }
                    if (value == null || value !in 0..(MAX_SUSTAIN_SECONDS / scale)) {
                        durationEdit.error = "持续时间须在 0 到 7 天之间"
                        return@setOnClickListener
                    }
                    value * scale
                }
                val actionDelaySeconds = if (condition) 0L else {
                    val delayText = actionDelayEdit.text.toString().trim()
                    val delay = if (delayText.isEmpty()) 0L else delayText.toLongOrNull()
                    if (delay == null || delay !in 0L..MAX_ACTION_DELAY_SECONDS) {
                        actionDelayLayout.error = "延迟需为 0-${MAX_ACTION_DELAY_SECONDS} 秒"
                        return@setOnClickListener
                    }
                    delay
                }
                if (conditionPicker?.selectedType == ConditionType.GROUP) {
                    dialog.dismiss()
                    openGroup(exitCondition, editIndex)
                    return@setOnClickListener
                }
                if (conditionPicker?.selectedType == ConditionType.GEOFENCE) {
                    dialog.dismiss()
                    geofenceSustain = duration
                    openGeofence(exitCondition, editIndex, groupChild)
                    return@setOnClickListener
                }
                if (condition) {
                    val type = conditionPicker!!.selectedType
                    if (type == ConditionType.NOTIFICATION) {
                        dialog.dismiss()
                        editNotification(initial?.param) { onPicked(Condition(type, it), Unit) }
                        return@setOnClickListener
                    }
                    if (type.isAppCondition) {
                        if (!appEditor.validate()) return@setOnClickListener
                        onPicked(Condition(type, appEditor.packageName(), appName = appEditor.appName(),
                            sustainSeconds = duration), Unit)
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                    if (type == ConditionType.TIME_RANGE) {
                        val range = timeRangeEditor.condition() ?: return@setOnClickListener
                        onPicked(range, Unit)
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                    if (type == ConditionType.TIMER) {
                        onPicked(timerEditor.condition(), Unit)
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                } else {
                    val type = actionTypes[spinner.selectedItemPosition]
                    if (type == ActionType.IF_ELSE) {
                        dialog.dismiss()
                        editBranch(initialAction?.branch, actionDelaySeconds, onPicked = onPicked)
                        return@setOnClickListener
                    }
                    if (type == ActionType.WAIT_UNTIL) {
                        dialog.dismiss()
                        editBranch(null, actionDelaySeconds, initialAction?.wait ?: WaitSpec(Condition(ConditionType.WIFI_CONNECTED), 30),
                            onPicked = onPicked)
                        return@setOnClickListener
                    }
                    if (type == ActionType.TASK_REFERENCE || type == ActionType.HTTP_REQUEST) {
                        dialog.dismiss()
                        if (type == ActionType.HTTP_REQUEST) editWebhook(initialAction, actionDelaySeconds, onPicked)
                        else {
                            val tasks = AppPrefs.loadTasks(this).filterNot { it.id == intent.getStringExtra(EXTRA_TASK) }
                            if (tasks.isEmpty()) Toast.makeText(this, "请先到任务页创建任务", Toast.LENGTH_LONG).show()
                            else MaterialAlertDialogBuilder(this).setTitle("选择任务").setItems(tasks.map { it.name }.toTypedArray()) { _, i ->
                                onPicked(Unit, Action(type, tasks[i].id, appName = tasks[i].name, delaySeconds = actionDelaySeconds))
                            }.setNegativeButton("取消", null).showResponsive()
                        }
                        return@setOnClickListener
                    }
                    if (type == ActionType.PLAY_SOUND) {
                        val kind = SoundKind.entries[soundKind.selectedItemPosition].code
                        val seconds = soundDuration.text.toString().trim()
                        if (seconds.isEmpty() || SoundSpec.parse(kind, seconds) == null) {
                            dialogView.findViewById<TextInputLayout>(R.id.layoutSoundDuration).error = "请输入 1-30 秒"
                            return@setOnClickListener
                        }
                        onPicked(Unit, Action(type, kind, seconds, delaySeconds = actionDelaySeconds))
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                    if (type.isAppAction) {
                        if (!appEditor.validate()) return@setOnClickListener
                        onPicked(
                            Unit,
                            Action(type, appEditor.packageName(), appName = appEditor.appName(), delaySeconds = actionDelaySeconds),
                        )
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                }
                val direction = connectionEditor.direction()
                val p = switchEditor.parameter() ?: if (paramLayout.visibility != View.VISIBLE) null
                else if (direction != null) connectionEditor.targetValue()
                else paramEdit.text.toString().trim().takeIf { it.isNotEmpty() }
                val p2 = direction
                    ?: if (param2Layout.visibility == View.VISIBLE) {
                        param2Edit.text.toString().trim().takeIf { it.isNotEmpty() }
                    } else null
                if (condition) {
                    val t = conditionPicker!!.selectedType
                    if (t.paramHint != null && p == null && t !in setOf(ConditionType.MEDIA_STATE, ConditionType.HOTSPOT_CLIENTS)) {
                        paramLayout.error = "请填写${t.paramHint}"
                        paramEdit.requestFocus()
                        return@setOnClickListener
                    }
                    val parameterError = when (t) {
                        ConditionType.BATTERY_ABOVE, ConditionType.BATTERY_BELOW ->
                            if (p?.toIntOrNull() !in 0..100) "电量需为 0-100 的整数" else null
                        ConditionType.SCREEN_ON_FOR, ConditionType.SCREEN_OFF_FOR ->
                            if (p?.toLongOrNull()?.let { it in 0..(Long.MAX_VALUE / 60_000) } != true) "请输入有效的非负分钟数" else null
                        ConditionType.MEDIA_STATE -> if ((p != null && !SignalKey.packageId.matches(p)) ||
                            p2 !in setOf("playing", "paused", "stopped")) "请检查包名和播放状态" else null
                        ConditionType.HOTSPOT_CLIENTS -> when (p2) {
                            "any", "empty" -> null
                            "at_least" -> if (p?.toIntOrNull() in 1..128) null else "数量需为 1 到 128"
                            "connected", "disconnected" -> if (com.github.voxqon.xposed.autoflow.engine.normalizeDeviceKey(p) != null)
                                null else "请输入设备 MAC 地址"
                            else -> "请选择热点连接状态"
                        }
                        else -> null
                    }
                    if (parameterError != null) {
                        paramLayout.error = parameterError
                        return@setOnClickListener
                    }
                    val result = Condition(t, p, p2, sustainSeconds = duration)
                    if (duration > 0 && !result.supportsSustain()) {
                        durationEdit.error = "请先选择可持续观察的状态"
                        return@setOnClickListener
                    }
                    onPicked(result, Unit)
                } else {
                    val t = actionTypes[spinner.selectedItemPosition]
                    if (t.paramHint != null && p == null && t !in setOf(ActionType.BROADCAST, ActionType.MEDIA_CONTROL, ActionType.KEEP_AWAKE)) {
                        paramLayout.error = "请填写${t.paramHint}"
                        paramEdit.requestFocus()
                        return@setOnClickListener
                    }
                    if ((t == ActionType.VIBRATE && p?.toLongOrNull()?.let { it in 1..10_000 } != true) ||
                        (t.isVolumeAction && p?.toIntOrNull() !in 0..100)) {
                        paramLayout.error = t.paramHint
                        return@setOnClickListener
                    }
                    if (t == ActionType.CUSTOM_NOTIFICATION && (p.orEmpty().length > 120 || p2 == null || p2.length > 1000)) {
                        param2Layout.error = "标题最多 120 字，正文需填写且最多 1000 字"
                        return@setOnClickListener
                    }
                    if (t == ActionType.BROADCAST && p == null) {
                        paramLayout.error = "请填写广播 action"
                        return@setOnClickListener
                    }
                    val valid = when (t) {
                        ActionType.SCREEN_BRIGHTNESS -> p?.toIntOrNull() in 0..100
                        ActionType.AUTO_BRIGHTNESS -> p in setOf("on", "off")
                        ActionType.SCREEN_TIMEOUT -> p?.toLongOrNull()?.let { it in 15..86_400 } == true
                        ActionType.KEEP_AWAKE -> (p == null && selectedRuleMode() == RuleMode.STATEFUL && !restoreAction) ||
                            p?.toLongOrNull()?.let { it in 1..3_600 } == true
                        ActionType.MEDIA_CONTROL -> (p == null || SignalKey.packageId.matches(p)) &&
                            p2 in setOf("play", "pause", "toggle", "previous", "next", "stop")
                        else -> true
                    }
                    if (!valid) {
                        paramLayout.error = "请填写有效参数"
                        return@setOnClickListener
                    }
                    onPicked(Unit, Action(t, p, p2, delaySeconds = actionDelaySeconds))
                }
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            if (itemDialog === dialog) itemDialog = null
            connectionEditor.close()
            if (this.connectionEditor === connectionEditor) this.connectionEditor = null
            appEditor.close()
            timerEditor.close()
            timeRangeEditor.close()
        }
        dialog.showResponsive()
    }

    override fun onDestroy() {
        itemDialog?.dismiss()
        groupDialog?.dismiss()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        connectionEditor?.onResume()
    }

    private fun openGeofence(exitCondition: Boolean, index: Int = -1, inGroup: Boolean = false) {
        geofenceExitCondition = exitCondition
        geofenceEditIndex = index
        geofenceInGroup = inGroup
        val source = (if (inGroup) groupDraft else if (exitCondition) exitConditions else conditions)?.getOrNull(index)
        geofencePicker.launch(Intent(this, GeofencePickerActivity::class.java).apply {
            putExtra(GeofencePickerActivity.EXTRA_FENCE, source?.param)
            putExtra(GeofencePickerActivity.EXTRA_DIRECTION, source?.param2)
            putExtra(GeofencePickerActivity.EXTRA_NAME, source?.placeName)
        })
    }

    private fun openGroup(exit: Boolean, index: Int = -1) {
        val source = (if (exit) exitConditions else conditions).getOrNull(index)
        groupExit = exit
        groupIndex = index
        groupDraft = when {
            source == null -> mutableListOf()
            source.type == ConditionType.GROUP -> source.children.toMutableList()
            else -> mutableListOf(source)
        }
        showGroupDialog()
    }

    private fun showGroupDialog() {
        val content = LayoutInflater.from(this).inflate(R.layout.dialog_condition_group, null, false)
        groupItems = content.findViewById(R.id.boxGroupConditions)
        content.findViewById<View>(R.id.btnAddGroupChild).setOnClickListener {
            if ((groupDraft?.size ?: 0) >= 100) {
                Toast.makeText(this, "每组最多 100 个条件", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickType(true, exitCondition = groupExit, groupChild = true) { value, _ ->
                groupDraft?.add(value as Condition)
                redrawGroup()
            }
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("条件组（任一满足）")
            .setView(content)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消") { _, _ -> groupDraft = null }
            .create()
        groupDialog = dialog
        dialog.setOnCancelListener { groupDraft = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val children = groupDraft?.toList().orEmpty()
                if (children.isEmpty()) {
                    Toast.makeText(this, "条件组至少需要一个条件", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val target = if (groupExit) exitConditions else conditions
                val group = Condition(ConditionType.GROUP, children = children)
                if (groupIndex in target.indices) target[groupIndex] = group else target.add(group)
                groupDraft = null
                dialog.dismiss()
                redraw()
            }
        }
        redrawGroup()
        dialog.showResponsive()
    }

    private fun redrawGroup() {
        val box = groupItems ?: return
        val draft = groupDraft ?: return
        drawList(
            box,
            draft,
            onEdit = { index ->
                val source = draft.getOrNull(index) ?: return@drawList
                if (source.type == ConditionType.GEOFENCE) openGeofence(groupExit, index, true)
                else pickType(true, exitCondition = groupExit, initial = source, editIndex = index, groupChild = true) { value, _ ->
                    draft[index] = value as Condition
                    redrawGroup()
                }
            },
            onChanged = { redrawGroup() },
        ) { draft.removeAt(it) }
    }

    // ------------------------------------------------------------- drawing

    private fun redraw() {
        updateRuleModeHint()
        updateConditionModeHint()
        drawList(boxConditions, conditions, onEdit = { editCondition(false, it) }) { conditions.removeAt(it) }
        drawList(
            boxActions,
            actions,
            onEdit = { editAction(false, it) },
            onMove = { from, to -> actions.add(to, actions.removeAt(from)) },
        ) { actions.removeAt(it) }
        drawList(boxExitConditions, exitConditions, onEdit = { editCondition(true, it) }) { exitConditions.removeAt(it) }
        drawList(
            boxRestoreActions,
            restoreActions,
            onEdit = { editAction(true, it) },
            onMove = { from, to -> restoreActions.add(to, restoreActions.removeAt(from)) },
        ) { restoreActions.removeAt(it) }
        updateFlowSummary()
    }

    private fun selectedRuleMode() = RuleMode.entries.getOrNull(spinnerRuleMode.selectedItemPosition) ?: RuleMode.ONE_SHOT
    private fun selectedRecovery() = RecoveryPolicy.entries.getOrNull(
        findViewById<Spinner>(R.id.spinnerRecovery).selectedItemPosition,
    ) ?: RecoveryPolicy.RESTORE

    private fun updateRuleModeHint() {
        val mode = selectedRuleMode()
        val arbitration = findViewById<SwitchMaterial>(R.id.switchVolumeArbitration)
        val global = findViewById<SwitchMaterial>(R.id.switchSettingArbitration)
        global.visibility = if (mode == RuleMode.STATEFUL) View.VISIBLE else View.GONE
        findViewById<View>(R.id.spinnerRecovery).visibility =
            if (global.visibility == View.VISIBLE && global.isChecked) View.VISIBLE else View.GONE
        arbitration.visibility = if (mode == RuleMode.STATEFUL) View.VISIBLE else View.GONE
        findViewById<View>(R.id.layoutRulePriority).visibility =
            if (mode == RuleMode.STATEFUL && (arbitration.isChecked || global.isChecked)) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.textRuleModeHint).text = when (mode) {
            RuleMode.ONE_SHOT -> "每次新满足触发条件时执行，完成后回到等待。已完成的设置更改会保留，不执行退出恢复。"
            RuleMode.STATEFUL -> if (exitConditions.isEmpty()) {
                "状态型 · 未设置退出条件：触发后保持生效且不会自动退出；仅在停用、删除或修改有效配置时尝试恢复原值。"
            } else {
                "状态型 · 退出时先按顺序执行恢复动作，再尝试写回触发前捕获的原值。触发时已满足的退出条件须先变为不满足。"
            }
        }
        val showExit = mode == RuleMode.STATEFUL || exitConditions.isNotEmpty()
        val showRestore = mode == RuleMode.STATEFUL || restoreActions.isNotEmpty()
        findViewById<View>(R.id.cardExitConditions).visibility = if (showExit) View.VISIBLE else View.GONE
        findViewById<View>(R.id.cardRestoreActions).visibility = if (showRestore) View.VISIBLE else View.GONE
        findViewById<View>(R.id.cardOneShotExitNotice).visibility =
            if (!taskMode && mode == RuleMode.ONE_SHOT && !showExit && !showRestore) View.VISIBLE else View.GONE
        updateAdvancedSummary()
    }

    private fun updateConditionModeHint() {
        val text = if (TriggerMode.entries.getOrNull(spinnerTriggerMode.selectedItemPosition) == TriggerMode.ANY) {
            "任一条件新满足时触发"
        } else "所有条件同时满足时触发"
        findViewById<TextView>(R.id.textConditionModeHint).text =
            if (conditions.any { it.type == ConditionType.TIME_RANGE }) {
                "$text；时间范围仅限制触发窗口（必须满足），不会自动退出规则"
            } else text
    }

    private fun updateFlowSummary() {
        val rulePreview = Rule(
            id = editingId ?: "preview",
            name = "",
            enabled = true,
            conditions = conditions.toList(),
            actions = actions.toList(),
            exitConditions = exitConditions.toList(),
            restoreActions = restoreActions.toList(),
            createdAt = 0L,
            updatedAt = 0L,
            triggerMode = TriggerMode.entries.getOrNull(spinnerTriggerMode.selectedItemPosition) ?: TriggerMode.ALL,
            mode = selectedRuleMode(),
        )
        val triggerText = rulePreview.triggerDescription()
        findViewById<TextView>(R.id.textSummaryTrigger).text =
            if (triggerText.isBlank()) "触发：尚未添加触发条件" else "触发：$triggerText"
        findViewById<TextView>(R.id.textSummaryAction).text =
            if (actions.isEmpty()) "执行：尚未添加执行动作"
            else "执行：${actions.joinToString(" → ") { it.description() }}"
        findViewById<TextView>(R.id.textSummaryExit).text = if (selectedRuleMode() == RuleMode.ONE_SHOT) {
            "退出/恢复：一次性规则（执行后不恢复）"
        } else if (exitConditions.isEmpty()) {
            "退出/恢复：无自动退出（仅停用或修改时尝试恢复原值）"
        } else {
            val exits = exitConditions.joinToString(" 或 ") { it.description() }
            val restore = if (restoreActions.isEmpty()) "自动写回原值"
            else "${restoreActions.joinToString(" → ") { it.description() }} + 写回原值"
            "退出/恢复：当 $exits → $restore"
        }

        val warningView = findViewById<TextView>(R.id.textSummaryWarning)
        val warning = when {
            selectedRuleMode() == RuleMode.ONE_SHOT && (exitConditions.isNotEmpty() || restoreActions.isNotEmpty()) ->
                "提示：当前为一次性规则，已添加的退出条件和恢复动作不会生效，请切换为状态型或移除它们。"
            selectedRuleMode() == RuleMode.STATEFUL && conditions.any { it.type == ConditionType.TIME_RANGE } && exitConditions.isEmpty() ->
                "提示：触发条件中的「时间范围」只限制何时能触发，不会在时段结束时自动退出；如需自动恢复请添加退出条件。"
            actions.any { it.type == ActionType.SHELL } && !AppPrefs.shellAllowed(this) ->
                getString(R.string.shell_action_disabled_hint)
            else -> null
        }
        warningView.visibility = if (warning == null) View.GONE else View.VISIBLE
        warningView.text = warning.orEmpty()
    }

    private fun editCondition(exit: Boolean, index: Int) {
        val target = if (exit) exitConditions else conditions
        val source = target.getOrNull(index) ?: return
        if (source.type == ConditionType.GROUP) openGroup(exit, index)
        else if (source.type == ConditionType.GEOFENCE) openGeofence(exit, index)
        else pickType(true, exitCondition = exit, initial = source, editIndex = index) { c, _ ->
            target[index] = c as Condition
            redraw()
        }
    }

    private fun labelOf(item: Any): String {
        if (item is Condition && item.type == ConditionType.GROUP) return item.description()
        if (item is Condition && (item.type.isSwitchCondition || item.type == ConditionType.GEOFENCE || item.type.isAppCondition ||
                item.type == ConditionType.TIMER ||
                item.type == ConditionType.TIME_RANGE || item.type == ConditionType.WIFI_SSID || item.type == ConditionType.BT_DEVICE)) {
            return item.description()
        }
        if (item is Action) {
            return item.description()
        }
        val name = when (item) {
            is Condition -> item.type.label
            is Action -> item.type.label
            else -> item.toString()
        }
        val params = when (item) {
            is Condition -> listOfNotNull(item.param, item.param2)
            is Action -> listOfNotNull(item.param, item.param2)
            else -> emptyList()
        }
        return if (params.isEmpty()) name else "$name  [${params.joinToString(" / ")}]"
    }

    private fun subDetailOf(item: Any): String? = when (item) {
        is Condition -> when {
            item.type == ConditionType.GROUP && item.children.isNotEmpty() ->
                item.children.joinToString("\n") { "  • ${it.description()}" }
            item.type == ConditionType.TIME_RANGE -> "仅限制当前时段状态（不作为自动退出信号）"
            else -> null
        }
        is Action -> when {
            item.type == ActionType.IF_ELSE && item.branch != null -> buildString {
                if (item.branch.whenTrue.isNotEmpty()) {
                    append("  如果满足：${item.branch.whenTrue.joinToString(" → ") { it.description() }}")
                }
                if (item.branch.whenFalse.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("  否则：${item.branch.whenFalse.joinToString(" → ") { it.description() }}")
                }
            }.takeIf { it.isNotBlank() }
            else -> null
        }
        else -> null
    }

    private fun drawList(
        box: LinearLayout,
        items: List<Any>,
        onEdit: ((Int) -> Unit)? = null,
        onChanged: () -> Unit = { redraw() },
        onMove: ((Int, Int) -> Unit)? = null,
        onRemove: (Int) -> Unit,
    ) {
        box.removeAllViews()
        if (items.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "暂无配置项，点击下方按钮添加"
                textSize = 13f
                setTextColor(getColor(R.color.text_muted))
                val density = resources.displayMetrics.density
                setPadding(0, (6 * density).toInt(), 0, (12 * density).toInt())
            }
            box.addView(emptyTv)
            return
        }
        items.forEachIndexed { idx, item ->
            val v = LayoutInflater.from(this).inflate(R.layout.item_editor_entry, box, false)
            val tv = v.findViewById<TextView>(R.id.textItemContent)
            val subTv = v.findViewById<TextView>(R.id.textItemSubDetail)
            val btnDel = v.findViewById<ImageView>(R.id.btnItemDelete)
            val btnUp = v.findViewById<View>(R.id.btnMoveUp)
            val btnDown = v.findViewById<View>(R.id.btnMoveDown)

            tv.text = "${idx + 1}.  ${labelOf(item)}"
            val subDetail = subDetailOf(item)
            if (subDetail != null) {
                subTv.visibility = View.VISIBLE
                subTv.text = subDetail
            } else {
                subTv.visibility = View.GONE
            }

            val clickDelete = View.OnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle("移除确认")
                    .setMessage("确定移除「${labelOf(item)}」？")
                    .setPositiveButton("移除") { _, _ -> onRemove(idx); onChanged() }
                    .setNegativeButton("取消", null)
                    .showResponsive()
            }
            btnDel.setOnClickListener(clickDelete)

            if (onMove != null && items.size > 1) {
                btnUp.visibility = if (idx > 0) View.VISIBLE else View.INVISIBLE
                btnDown.visibility = if (idx < items.size - 1) View.VISIBLE else View.INVISIBLE
                btnUp.setOnClickListener {
                    if (idx > 0) {
                        onMove(idx, idx - 1)
                        onChanged()
                    }
                }
                btnDown.setOnClickListener {
                    if (idx < items.size - 1) {
                        onMove(idx, idx + 1)
                        onChanged()
                    }
                }
            }
            if (onEdit != null) {
                v.setOnClickListener { onEdit(idx) }
            } else {
                v.setOnClickListener(clickDelete)
            }
            box.addView(v)
        }
    }

    private fun editAction(restore: Boolean, index: Int) {
        val target = if (restore) restoreActions else actions
        val source = target.getOrNull(index) ?: return
        pickType(false, restoreAction = restore, initialAction = source) { _, action ->
            target[index] = action as Action
            redraw()
        }
    }

    private fun editNotification(initial: String?, onSave: (String) -> Unit) {
        val previous = NotificationEditorSpec.parse(initial, "preview")
        val content = featureForm()
        val pkg = content.field("通知应用包名", previous?.filter?.packageName)
        val channel = content.field("渠道 ID（可选）", previous?.filter?.channelId)
        val title = content.field("标题筛选（可选）", previous?.filter?.title)
        val body = content.field("正文筛选（可选）", previous?.filter?.body)
        val match = content.choice("匹配方式", listOf("包含", "精确匹配", "正则"), previous?.filter?.operation?.ordinal ?: 0)
        val lifecycle = Lifecycle.entries.mapIndexed { i, kind ->
            android.widget.CheckBox(this).apply {
                text = listOf("发布", "更新", "移除")[i]
                isChecked = kind in (previous?.lifecycle ?: setOf(Lifecycle.POSTED))
                content.addView(this)
            } to kind
        }
        fun flag(text: String, checked: Boolean) = android.widget.CheckBox(this).apply {
            this.text = text
            isChecked = checked
            content.addView(this)
        }
        val ignoreCase = flag("忽略大小写", previous?.filter?.ignoreCase ?: true)
        val summaries = flag("也匹配通知组摘要", previous?.filter?.includeGroupSummary ?: false)
        val dedupe = flag("忽略内容未变化的更新", previous?.filter?.suppressSameContentUpdates ?: true)
        val sample = content.field("示例正文（仅本地试匹配）", "")
        val status = TextView(this)
        content.addView(status)
        fun read(): NotificationEditorSpec? {
            val name = pkg.text.toString().trim()
            if (!SignalKey.packageId.matches(name)) { pkg.error = "请输入有效的应用包名"; return null }
            val events = lifecycle.filter { it.first.isChecked }.map { it.second }.toSet()
            if (events.isEmpty()) { status.text = "请至少选择一种通知事件"; return null }
            val filter = NotificationFilter("preview", name, channel.optional(), title.optional(), body.optional(),
                NotificationFilter.Operation.entries[match.selectedItemPosition], ignoreCase.isChecked,
                summaries.isChecked, dedupe.isChecked)
            val check = NotificationMatcher.validate(filter)
            if (!check.valid) { status.text = check.reason; return null }
            return NotificationEditorSpec(filter, events)
        }
        content.addView(MaterialButton(this).apply {
            text = "本地试匹配"
            setOnClickListener {
                val spec = read() ?: return@setOnClickListener
                val result = NotificationMatcher.compile(spec.filter).match(NotificationInput(
                    spec.filter.packageName.orEmpty(), spec.filter.channelId, title.text.toString(),
                    sample.text.toString(), "preview"), System.currentTimeMillis())
                status.text = if (result == null) "该示例不匹配" else "该示例符合筛选"
            }
        })
        content.addView(MaterialButton(this).apply {
            text = "前往通知读取授权"
            setOnClickListener { runCatching { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } }
        })
        val dialog = MaterialAlertDialogBuilder(this).setTitle("通知内容筛选").setView(content.inScroll())
            .setNegativeButton("取消", null).setPositiveButton("保存", null).showResponsive()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            read()?.let { onSave(it.encode()); dialog.dismiss() }
        }
    }

    private fun editWebhook(initial: Action?, delay: Long, onPicked: (Any, Any) -> Unit) {
        val credentials = WebhookCredentials(this)
        val old = initial?.param?.let { runCatching { credentials.load(it) }.getOrNull() }
        val form = featureForm()
        val methods = listOf("GET", "POST", "PUT")
        val method = form.choice("请求方法", methods, methods.indexOf(old?.method ?: "POST").coerceAtLeast(0))
        val url = form.field("HTTPS URL（本地保存）", old?.address)
        val headers = form.field("请求头 JSON 对象（可选）", old?.headers?.toString())
        val body = form.field("JSON 请求体（字符串模板：{{ruleName}}、{{eventType}}、{{batteryPercent}}）", old?.body ?: "{}")
        val timeout = form.field("超时秒数（1–15）", (old?.timeoutSeconds ?: 10).toString())
        val retries = form.field("重试次数（GET / PUT，0–2）", (old?.retries ?: 0).toString())
        val status = TextView(this).apply {
            text = if (initial?.param != null && old == null) "缺少本地凭据，请重新绑定" else "地址、请求头与请求体仅保存在本机。"
        }
        form.addView(status)
        var cancelTest: (() -> Unit)? = null
        fun read(): WebhookRequest? = runCatching {
            WebhookRequest(url.text.toString().trim(), methods[method.selectedItemPosition],
                org.json.JSONObject(headers.text.toString().ifBlank { "{}" }), body.text.toString(),
                timeout.text.toString().toInt(), retries.text.toString().toInt()).also { it.request("") }
        }.onFailure { status.text = "无法构造请求，请检查 HTTPS 地址、请求头、JSON 格式和数值范围" }.getOrNull()
        form.addView(MaterialButton(this).apply {
            text = "Home Assistant Webhook 示例"
            setOnClickListener {
                method.setSelection(1)
                url.setText("https://ha.example/api/webhook/替换为本机保存的Webhook密钥")
                body.setText("""{"rule":"{{ruleName}}","mode":"home"}""")
            }
        })
        form.addView(MaterialButton(this).apply {
            text = "预览 / 测试请求"
            setOnClickListener {
                val spec = read() ?: return@setOnClickListener
                val request = spec.request("")
                MaterialAlertDialogBuilder(this@EditorActivity).setTitle("发送一次测试请求？")
                    .setMessage("${spec.method} ${request.url.scheme}://${request.url.host}/…\n" +
                        "${spec.headers.length()} 个请求头 · ${spec.timeoutSeconds} 秒超时。测试可能改变目标服务状态。")
                    .setNegativeButton("取消", null).setPositiveButton("发送一次") { _, _ ->
                        cancelTest?.invoke()
                        status.text = "正在发送测试请求…"
                        cancelTest = WebhookTransport().start(spec.copy(retries = 0),
                            findViewById<EditText>(R.id.editRuleName).text.toString()) { _, message ->
                            runOnUiThread { status.text = message }
                        }
                    }.showResponsive()
            }
        })
        val dialog = MaterialAlertDialogBuilder(this).setTitle("HTTP 请求").setView(form.inScroll())
            .setNegativeButton("取消", null).setPositiveButton("保存并配置分支", null).showResponsive()
        dialog.setOnDismissListener { cancelTest?.invoke() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val request = read() ?: return@setOnClickListener
            runCatching { credentials.save(request) }.onSuccess { id ->
                dialog.dismiss()
                editBranch(null, delay, http = Action(ActionType.HTTP_REQUEST, id, delaySeconds = delay,
                    resultBranch = initial?.resultBranch), onPicked = onPicked)
            }.onFailure { status.text = "无法使用本机安全存储保存请求" }
        }
    }

    private fun featureForm() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val space = (16 * resources.displayMetrics.density).toInt()
        setPadding(space, 0, space, space)
    }
    private fun LinearLayout.inScroll() = android.widget.ScrollView(this@EditorActivity).also { it.addView(this) }
    private fun LinearLayout.field(label: String, value: String?) = EditText(this@EditorActivity).apply {
        hint = label
        contentDescription = label
        minHeight = (48 * resources.displayMetrics.density).toInt()
        setText(value)
        this@field.addView(this)
    }
    private fun LinearLayout.choice(label: String, options: List<String>, selection: Int) =
        Spinner(this@EditorActivity).apply {
            contentDescription = label
            minimumHeight = (48 * resources.displayMetrics.density).toInt()
            adapter = ArrayAdapter(this@EditorActivity, R.layout.item_spinner_selected, options)
                .apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
            setSelection(selection)
            this@choice.addView(this)
        }
    private fun EditText.optional() = text.toString().trim().takeIf { it.isNotEmpty() }

    private fun editBranch(
        initial: ActionBranch?,
        delay: Long,
        wait: WaitSpec? = null,
        http: Action? = null,
        onPicked: (Any, Any) -> Unit,
    ) {
        var condition = wait?.condition ?: initial?.condition
        val yes = (wait?.whenSatisfied ?: http?.resultBranch?.success ?: initial?.whenTrue).orEmpty().toMutableList()
        val no = (wait?.whenTimeout ?: http?.resultBranch?.failure ?: initial?.whenFalse).orEmpty().toMutableList()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_action_branch, null, false) as androidx.core.widget.NestedScrollView
        val conditionButton = view.findViewById<MaterialButton>(R.id.btnBranchCondition)
        val rowsTrue = view.findViewById<LinearLayout>(R.id.boxBranchTrue)
        val rowsFalse = view.findViewById<LinearLayout>(R.id.boxBranchFalse)

        conditionButton.text = condition?.let(::labelOf) ?: "选择要检查的当前状态"
        conditionButton.setOnClickListener {
            pickType(true, initial = condition, branchCondition = true, waitCondition = wait != null) { picked, _ ->
                condition = picked as Condition
                conditionButton.text = labelOf(picked)
            }
        }
        val timeout = EditText(this).apply {
            hint = "最多等待（秒）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(wait?.timeoutSeconds?.toString())
        }
        val policies = Spinner(this).apply {
            adapter = ArrayAdapter(this@EditorActivity, R.layout.item_spinner_selected, WaitTimeout.entries.map { it.label })
            setSelection(wait?.onTimeout?.ordinal ?: 0)
            contentDescription = "超时策略"
        }
        if (wait != null) {
            val box = view.getChildAt(0) as LinearLayout
            box.addView(timeout, 2)
            box.addView(policies, 3)
            view.findViewById<TextView>(R.id.textBranchTrueLabel).text = "满足后"
            view.findViewById<TextView>(R.id.textBranchFalseLabel).text = "超时后（选择执行超时分支时）"
        }
        if (http != null) {
            conditionButton.visibility = View.GONE
            view.findViewById<View>(R.id.textBranchConditionLabel).visibility = View.GONE
            view.findViewById<TextView>(R.id.textBranchTrueLabel).text = "请求成功（2xx）"
            view.findViewById<TextView>(R.id.textBranchFalseLabel).text = "请求失败"
        }

        fun renderList(rows: LinearLayout, items: MutableList<Action>) {
            drawList(
                rows,
                items,
                onEdit = { index ->
                    pickType(false, initialAction = items[index], branchChild = true) { _, picked ->
                        items[index] = picked as Action
                        renderList(rows, items)
                    }
                },
                onChanged = { renderList(rows, items) },
                onMove = { from, to -> items.add(to, items.removeAt(from)) },
                onRemove = { items.removeAt(it) },
            )
        }

        view.findViewById<View>(R.id.btnAddBranchTrue).setOnClickListener {
            if (yes.size >= 100) return@setOnClickListener
            pickType(false, branchChild = true) { _, picked ->
                yes.add(picked as Action)
                renderList(rowsTrue, yes)
            }
        }
        view.findViewById<View>(R.id.btnAddBranchFalse).setOnClickListener {
            if (no.size >= 100) return@setOnClickListener
            pickType(false, branchChild = true) { _, picked ->
                no.add(picked as Action)
                renderList(rowsFalse, no)
            }
        }
        renderList(rowsTrue, yes)
        renderList(rowsFalse, no)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (wait != null) "等待直到" else if (http != null) "HTTP 请求结果" else "如果／否则")
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存分支", null)
            .showResponsive()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val selected = condition
            if (http != null) {
                onPicked(Unit, http.copy(resultBranch = ActionResultBranch(yes.toList(), no.toList())))
                dialog.dismiss()
                return@setOnClickListener
            }
            if (wait != null) {
                val seconds = timeout.text.toString().toLongOrNull()
                val strategy = WaitTimeout.entries[policies.selectedItemPosition.coerceAtLeast(0)]
                val spec = if (selected != null && seconds != null)
                    WaitSpec(selected, seconds, yes.toList(), strategy, no.toList()) else null
                if (spec?.isValid() != true || (strategy == WaitTimeout.FALLBACK && no.isEmpty())) {
                    timeout.error = "请选择可观察的状态，填写 1–$MAX_WAIT_SECONDS 秒及超时动作"
                    return@setOnClickListener
                }
                onPicked(Unit, Action(ActionType.WAIT_UNTIL, delaySeconds = delay, wait = spec))
                dialog.dismiss()
                return@setOnClickListener
            }
            if (selected == null || (yes.isEmpty() && no.isEmpty())) {
                Toast.makeText(this, "请选择条件并添加至少一个分支动作", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onPicked(
                Unit,
                Action(
                    ActionType.IF_ELSE,
                    delaySeconds = delay,
                    branch = ActionBranch(selected, yes.toList(), no.toList()),
                ),
            )
            dialog.dismiss()
        }
    }

    private fun selectedAllowedDaysMask(): Int? = when (
        ScheduleMode.entries.getOrNull(spinnerAllowedDays.selectedItemPosition)
    ) {
        ScheduleMode.CUSTOM_DAYS -> allowedDayChips.filter { (_, chip) -> chip.isChecked }
            .fold(0) { mask, (bit, _) -> mask or bit }
        ScheduleMode.WEEKDAYS -> WEEKDAY_MASK
        ScheduleMode.WEEKEND -> WEEKEND_MASK
        else -> ALL_DAYS_MASK
    }.takeIf { it != 0 }

    // ------------------------------------------------------------- saving

    private fun save() {
        if (taskMode) {
            val name = findViewById<EditText>(R.id.editRuleName)
            val label = name.text.toString().trim()
            if (label.isBlank() || label.length > 100 || actions.isEmpty()) {
                name.error = "请填写任务名称（最多 100 字）并添加动作"
                name.requestFocus()
                return
            }
            val id = intent.getStringExtra(EXTRA_TASK)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            val task = AutomationTask(id, label, actions.toList(), System.currentTimeMillis())
            runCatching { AppPrefs.editTasks(this) { list ->
                val index = list.indexOfFirst { it.id == id }
                if (index < 0) list.add(task) else list[index] = task
            } }.onFailure { Toast.makeText(this, it.message ?: "无法保存任务", Toast.LENGTH_LONG).show() }
                .onSuccess { finish() }
            return
        }
        val mode = selectedRuleMode()
        if (mode == RuleMode.ONE_SHOT && (exitConditions.isNotEmpty() || restoreActions.isNotEmpty())) {
            MaterialAlertDialogBuilder(this).setTitle("一次性规则不使用退出设置")
                .setMessage("切换到状态型规则以保留退出设置，或移除退出条件和恢复动作后保存。")
                .setPositiveButton("切换到状态型") { _, _ -> spinnerRuleMode.setSelection(RuleMode.STATEFUL.ordinal) }
                .setNegativeButton("继续编辑", null).showResponsive()
            return
        }
        val name = findViewById<EditText>(R.id.editRuleName).text.toString().trim()
            .ifBlank { "规则 ${System.currentTimeMillis() % 10000}" }
        if (conditions.isEmpty()) {
            Toast.makeText(this, "至少需要一个触发条件", Toast.LENGTH_SHORT).show()
            return
        }
        if (actions.isEmpty()) {
            Toast.makeText(this, "至少需要一个执行动作", Toast.LENGTH_SHORT).show()
            return
        }
        if ((conditions + exitConditions).any { it.type == ConditionType.GROUP && it.children.isEmpty() }) {
            Toast.makeText(this, "条件组至少需要一个条件", Toast.LENGTH_SHORT).show()
            return
        }
        val leafConditions = (conditions + exitConditions).flatMap { it.leaves() }
        if (leafConditions.any { (it.type.isAppCondition || it.type == ConditionType.BT_DEVICE ||
                it.type == ConditionType.WIFI_SSID) && it.param.isNullOrBlank() }) {
            Toast.makeText(this, "请为条件选择应用、蓝牙设备或 Wi-Fi", Toast.LENGTH_LONG).show()
            return
        }
        val invalidGeofence = leafConditions.firstOrNull { condition ->
            condition.type == ConditionType.GEOFENCE &&
                (GeofenceSpec.parse(condition.param) == null || !GeofenceSpec.isValidDirection(condition.param2))
        }
        if (invalidGeofence != null) {
            Toast.makeText(this, "地理围栏参数无效，请重新添加该条件", Toast.LENGTH_LONG).show()
            return
        }
        if ((actions + restoreActions).any {
                it.type in setOf(ActionType.WIFI_CONNECTION, ActionType.BLUETOOTH_CONNECTION) && it.param.isNullOrBlank()
            }) {
            Toast.makeText(this, "请为连接动作选择设备或 Wi-Fi", Toast.LENGTH_LONG).show()
            return
        }
        if (leafConditions.any {
                it.type == ConditionType.TIME_RANGE &&
                    (TimeRangeSpec.parse(it.param) == null || !TimeRangeSpec.isValidMode(it.param2))
            }) {
            Toast.makeText(this, "时间范围无效，请编辑该条件", Toast.LENGTH_LONG).show()
            return
        }
        val allowedDaysMask = selectedAllowedDaysMask()
        if (allowedDaysMask == null) {
            Toast.makeText(this, "自定义星期至少选择一天", Toast.LENGTH_SHORT).show()
            return
        }
        val cooldownText = findViewById<EditText>(R.id.editCooldownSeconds).text.toString().trim()
        val cooldownSeconds = if (cooldownText.isEmpty()) 0L else cooldownText.toLongOrNull()
        if (cooldownSeconds == null || cooldownSeconds !in 0L..MAX_RULE_COOLDOWN_SECONDS) {
            advancedExpanded = true
            applyAdvancedVisibility()
            findViewById<TextInputLayout>(R.id.layoutCooldownSeconds).error = "冷却时间需为 0-${MAX_RULE_COOLDOWN_SECONDS} 秒"
            Toast.makeText(this, "冷却时间需为 0-${MAX_RULE_COOLDOWN_SECONDS} 秒", Toast.LENGTH_SHORT).show()
            return
        }
        val now = System.currentTimeMillis()
        val catchUpEdit = findViewById<EditText>(R.id.editTimerCatchUp)
        val catchUpText = catchUpEdit.text.toString().trim()
        val catchUp = catchUpText.ifEmpty { "0" }.toIntOrNull()
        if (catchUp == null || catchUp !in 0..MAX_TIMER_CATCH_UP_MINUTES) {
            advancedExpanded = true
            applyAdvancedVisibility()
            findViewById<TextInputLayout>(R.id.layoutTimerCatchUp).error = "请输入 0–$MAX_TIMER_CATCH_UP_MINUTES 分钟"
            catchUpEdit.error = "请输入 0–$MAX_TIMER_CATCH_UP_MINUTES 分钟"
            return
        }
        val arbitration = mode == RuleMode.STATEFUL && findViewById<SwitchMaterial>(R.id.switchVolumeArbitration).isChecked
        val settingArbitration = mode == RuleMode.STATEFUL && findViewById<SwitchMaterial>(R.id.switchSettingArbitration).isChecked
        val priorityInput = findViewById<EditText>(R.id.editRulePriority)
        val priority = if (arbitration || settingArbitration) priorityInput.text.toString().trim().ifEmpty { "0" }.toIntOrNull() else 0
        if (priority == null || priority !in (if (settingArbitration) 0 else -MAX_RULE_PRIORITY)..MAX_RULE_PRIORITY) {
            advancedExpanded = true
            applyAdvancedVisibility()
            findViewById<TextInputLayout>(R.id.layoutRulePriority).error = "请输入 −$MAX_RULE_PRIORITY 到 $MAX_RULE_PRIORITY"
            priorityInput.error = "请输入 −$MAX_RULE_PRIORITY 到 $MAX_RULE_PRIORITY"
            return
        }
        val list = AppPrefs.loadRules(this)
        val existing = list.firstOrNull { it.id == editingId }
        val selectedGroup = groupOptions.getOrNull(spinnerRuleGroup.selectedItemPosition)
        val rule = Rule(
            id = editingId ?: UUID.randomUUID().toString(),
            name = name,
            enabled = existing?.enabled ?: (templateIndex < 0),
            conditions = conditions.toList(),
            actions = actions.toList(),
            exitConditions = exitConditions.toList(),
            restoreActions = restoreActions.toList(),
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
            triggerMode = TriggerMode.entries.getOrNull(spinnerTriggerMode.selectedItemPosition)
                ?: TriggerMode.ALL,
            cooldownSeconds = cooldownSeconds,
            scheduleMode = ScheduleMode.entries.getOrNull(spinnerAllowedDays.selectedItemPosition)
                ?: ScheduleMode.EVERYDAY,
            allowedDaysMask = allowedDaysMask,
            mode = mode,
            group = selectedGroup,
            timerCatchUpMinutes = catchUp,
            volumeArbitration = arbitration,
            settingArbitration = settingArbitration,
            recoveryPolicy = selectedRecovery(),
            priority = priority,
        )
        val conflicts = RuleConflicts.find(rule, list)
        if (conflicts.isNotEmpty()) {
            MaterialAlertDialogBuilder(this).setTitle("可能修改同一设置")
                .setMessage(
                    conflicts.take(12).joinToString("\n") { (other, targets) ->
                        "${other.name}：${targets.joinToString("、")}"
                    } +
                        (if (conflicts.size > 12) "\n另有 ${conflicts.size - 12} 条规则" else "") +
                        "\n\n规则同时运行时，执行与退出顺序可能影响最终设置。保存不会改变恢复方式。",
                )
                .setNegativeButton("继续编辑", null).setPositiveButton("仍然保存") { _, _ -> persist(rule) }
                .showResponsive()
        } else persist(rule)
    }

    private fun persist(rule: Rule) {
        val list = AppPrefs.loadRules(this)
        val idx = list.indexOfFirst { it.id == rule.id }
        if (idx >= 0) {
            list[idx] = rule
        } else {
            list.add(rule)
        }
        AppPrefs.saveRules(this, list)
        Toast.makeText(this, "已保存：${rule.name}", Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        private const val WEEKDAY_MASK = 0b0011111
        private const val WEEKEND_MASK = 0b1100000
        private const val EXTRA_ID = "rule_id"
        internal const val EXTRA_TASK = "task_id"
        private const val EXTRA_TEMPLATE = "rule_template"
        private const val STATE_DRAFT = "rule_draft"
        private const val STATE_INITIAL_SNAPSHOT = "initial_snapshot"
        private const val STATE_ADVANCED_EXPANDED = "advanced_expanded"
        private const val STATE_GEOFENCE_EXIT = "geofence_exit"
        private const val STATE_GEOFENCE_INDEX = "geofence_index"
        private const val STATE_GEOFENCE_GROUP = "geofence_group"
        private const val STATE_GROUP_DRAFT = "group_draft"
        private const val STATE_GROUP_EXIT = "group_exit"
        private const val STATE_GROUP_INDEX = "group_index"
        fun start(ctx: Context, ruleId: String?, template: Int = -1) {
            ctx.startActivity(Intent(ctx, EditorActivity::class.java).apply {
                putExtra(EXTRA_ID, ruleId)
                putExtra(EXTRA_TEMPLATE, template)
            })
        }
    }
}
