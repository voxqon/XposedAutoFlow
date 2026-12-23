package com.github.voxqon.xposed.autoflow.app

import android.content.Intent
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.leaves

import android.content.SharedPreferences
import android.database.ContentObserver
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnPreDraw
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModelProvider
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.backup.AutomaticBackup
import com.github.voxqon.xposed.autoflow.backup.LocalBackup
import com.github.voxqon.xposed.autoflow.backup.WebDavClient
import com.github.voxqon.xposed.autoflow.backup.WebDavConfig
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputLayout

class SettingsActivity : AppCompatActivity() {
    private enum class Section(val headerId: Int, val bodyId: Int, val icon: Int, val title: Int, val summary: Int) {
        AUTOMATION(
            R.id.headerAutomation, R.id.bodyAutomation, R.drawable.ic_shield,
            R.string.settings_section_automation, R.string.settings_section_automation_summary,
        ),
        APPEARANCE(
            R.id.headerAppearance, R.id.bodyAppearance, R.drawable.ic_tune,
            R.string.settings_section_appearance, R.string.settings_section_appearance_summary,
        ),
        LOGS(
            R.id.headerLogs, R.id.bodyLogs, R.drawable.ic_log,
            R.string.settings_section_logs, R.string.settings_section_logs_summary,
        ),
        LOCAL_BACKUP(
            R.id.headerLocalBackup, R.id.bodyLocalBackup, R.drawable.ic_save,
            R.string.settings_section_local_backup, R.string.settings_section_local_backup_summary,
        ),
        WEBDAV(
            R.id.headerWebDav, R.id.bodyWebDav, R.drawable.ic_upload,
            R.string.webdav_title, R.string.settings_section_webdav_summary,
        ),
    }

    private var expandedSection: Section? = null
    private lateinit var model: SettingsViewModel
    private var restoreDialog: AlertDialog? = null
    private var updatingIcon = false
    private var initializingNightMode = true
    private val backupListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        refreshAutomaticBackup()
    }
    private val configurationObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            AutomationPauseUi.refresh(this@SettingsActivity)
            updateEnvironmentSummary()
            updateShellStatus()
        }
    }
    private val notificationPermission = ExecutionNotificationPermission(this) { updateNotificationStatus() }
    private val operationButtons = intArrayOf(
        R.id.btnSaveWebDav, R.id.btnTestWebDav,
        R.id.btnBackupWebDav, R.id.btnRestoreWebDav, R.id.btnUseJianguoyun,
        R.id.btnImportBackup, R.id.btnExportBackup, R.id.btnPreviousBackup,
    )
    private val chooseImport = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importFile(uri)
    }
    private val chooseExport = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) model.exportFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyNightMode(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setupSections(savedInstanceState)
        AutomationPauseUi.bind(this)
        val shellToggle = findViewById<SwitchMaterial>(R.id.btnShellToggle)
        shellToggle.setOnCheckedChangeListener { _, checked ->
            val allowed = AppPrefs.shellAllowed(this)
            if (checked != allowed) {
                shellToggle.isChecked = allowed
                confirmShellChange(allowed)
            }
        }

        val automatic = findViewById<SwitchMaterial>(R.id.switchAutomaticBackup)
        automatic.setOnClickListener {
            runCatching { AutomaticBackup.setEnabled(this, automatic.isChecked) }.onFailure { e ->
                Toast.makeText(this, "无法更改自动备份：${e.message}", Toast.LENGTH_LONG).show()
            }
            refreshAutomaticBackup()
        }
        model = ViewModelProvider(this)[SettingsViewModel::class.java]
        val holidayStatus = findViewById<TextView>(R.id.textHolidayStatus)
        val updateHoliday = findViewById<View>(R.id.btnHolidayUpdate)
        fun showHolidayStatus() = HolidayUpdates.status(applicationContext) {
            if (!isDestroyed) holidayStatus.text = it
        }
        showHolidayStatus()
        updateHoliday.setOnClickListener {
            updateHoliday.isEnabled = false
            holidayStatus.text = "正在检查节假日数据…"
            HolidayUpdates.check(applicationContext, manual = true) {
                if (!isDestroyed) {
                    updateHoliday.isEnabled = true
                    showHolidayStatus()
                }
            }
        }

        findViewById<View>(R.id.btnEnvironment).setOnClickListener { DiagnosticsUi.environment(this) }
        findViewById<View>(R.id.btnImportBackup).setOnClickListener {
            chooseImport.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        findViewById<View>(R.id.btnPreviousBackup).setOnClickListener { model.importFile(null) }
        findViewById<View>(R.id.btnExportBackup).setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle("导出本地备份")
                .setMessage("规则可能含应用、设备、位置和 Shell 命令等参数；文件不包含 WebDAV 凭据或 Shell 授权。")
                .setNegativeButton("取消", null).setPositiveButton("选择文件") { _, _ ->
                    chooseExport.launch(WebDavClient.FILE_NAME)
                }.showResponsive()
        }
        findViewById<MaterialToolbar>(R.id.settingsToolbar).apply {
            navigationContentDescription = "返回"
            setNavigationOnClickListener { finish() }
        }
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
        applyContentBottomPadding()

        setupNightModeSpinner()

        val floating = findViewById<SwitchMaterial>(R.id.switchFloatingBottomBar)
        floating.isChecked = AppPrefs.floatingBottomBar(this)
        floating.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setFloatingBottomBar(this, checked)
            BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
            applyContentBottomPadding()
        }
        val notifyExec = findViewById<SwitchMaterial>(R.id.switchNotifyExecution)
        notifyExec.isChecked = AppPrefs.notifyExecution(this)
        notifyExec.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setNotifyExecution(this, checked)
            if (checked) notificationPermission.requestIfNeeded(userInitiated = true)
            updateNotificationStatus()
        }
        findViewById<View>(R.id.btnNotificationSettings).setOnClickListener { notificationPermission.openSettings() }
        findViewById<View>(R.id.btnNotificationAccess).setOnClickListener {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .onFailure { Toast.makeText(this, "此系统没有通知访问设置入口", Toast.LENGTH_LONG).show() }
        }
        findViewById<EditText>(R.id.editLogLimit).setText(ExecutionLogStore.get(this).limit().toString())
        findViewById<View>(R.id.btnSaveLogLimit).setOnClickListener { saveLogLimit() }
        val hide = findViewById<SwitchMaterial>(R.id.switchHideIcon)
        hide.isChecked = LauncherIcon.hidden(this)
        hide.setOnCheckedChangeListener { _, checked ->
            if (updatingIcon) return@setOnCheckedChangeListener
            runCatching { LauncherIcon.setHidden(this, checked) }.onFailure {
                updatingIcon = true
                hide.isChecked = LauncherIcon.hidden(this)
                updatingIcon = false
                Toast.makeText(this, "无法更改桌面图标：${it.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<EditText>(R.id.editWebDavUrl).setText(model.draft.url)
        findViewById<EditText>(R.id.editWebDavUsername).setText(model.draft.username)
        findViewById<EditText>(R.id.editWebDavPassword).setText(model.draft.password)
        findViewById<EditText>(R.id.editWebDavUrl).doAfterTextChanged { updateWebDavHints() }
        updateWebDavHints()
        findViewById<View>(R.id.btnUseJianguoyun).setOnClickListener {
            findViewById<EditText>(R.id.editWebDavUrl).setText(WebDavConfig.JIANGUOYUN_BACKUP_URL)
            findViewById<TextInputLayout>(R.id.inputWebDavUrl).error = null
        }
        findViewById<View>(R.id.btnSaveWebDav).setOnClickListener { runOperation("保存配置") }
        findViewById<View>(R.id.btnTestWebDav).setOnClickListener { runOperation("测试连接") }
        findViewById<View>(R.id.btnBackupWebDav).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.webdav_backup)
                .setMessage("将当前规则和日志保存数量备份到配置的 WebDAV 目录，覆盖同名备份文件。")
                .setNegativeButton("取消", null)
                .setPositiveButton("备份") { _, _ -> runOperation("备份") }.showResponsive()
        }
        findViewById<View>(R.id.btnRestoreWebDav).setOnClickListener { runOperation("下载备份") }
        model.state.observe(this) { state ->
            findViewById<View>(R.id.progressWebDav).visibility =
                if (state.busy && !state.isLocal) View.VISIBLE else View.GONE
            val canOperate = !state.busy && state.pendingRestore == null
            operationButtons.forEach { findViewById<View>(it).isEnabled = canOperate }
            showBackupStatus(R.id.textLocalBackupStatus, state, visible = state.isLocal)
            showBackupStatus(R.id.textWebDavStatus, state, visible = !state.isLocal)
            val backup = state.pendingRestore
            if (backup != null && restoreDialog == null) {
                val preview = buildString {
                    appendLine("备份摘要：${backup.rules.size} 条规则 · ${backup.tasks.size} 个任务 · 日志上限 ${backup.logLimit} 条")
                    val allSteps = (backup.rules.flatMap { it.actions + it.restoreActions } +
                        backup.tasks.flatMap { it.actions }).flatMap { it.leaves() }
                    val missing = allSteps.filter { it.type == ActionType.HTTP_REQUEST }.map { it.param }.distinct()
                        .count { !WebhookCredentials(this@SettingsActivity).exists(it) }
                    if (missing > 0) appendLine("有 $missing 份 HTTP 请求配置或凭据缺失，导入后请重新绑定。")
                    val existing = AppPrefs.loadTasks(this@SettingsActivity).mapTo(hashSetOf()) { it.id }
                    val conflicts = backup.tasks.count { it.id in existing }
                    if (conflicts > 0) appendLine("有 $conflicts 个任务 ID 冲突；合并时会改写导入的任务 ID 和引用。")
                    if (backup.rules.flatMap { it.conditions + it.exitConditions }.flatMap { it.leaves() }
                            .any { it.type == ConditionType.NOTIFICATION || it.type == ConditionType.MEDIA_STATE } ||
                        allSteps.any { it.type == ActionType.MEDIA_CONTROL }) {
                        appendLine("含通知或媒体配置；请在本机核对通知访问授权。")
                    }
                    val riskyTasks = backup.tasks.filter { task -> task.actions.flatMap { it.leaves() }.any { it.type.highRisk } }
                    if (riskyTasks.isNotEmpty()) appendLine("含高权限动作的任务：${riskyTasks.joinToString("、") { it.name }}")
                    val groups = (backup.groups + backup.rules.mapNotNull { it.group }).distinct()
                    if (groups.isNotEmpty()) appendLine("包含分组：${groups.joinToString("、")}")
                    appendLine()
                    appendLine("• 合并：保留现有规则与日志设置；导入规则一律设为停用，冲突 ID 自动重建。")
                    appendLine("• 替换：先在本地保存「替换前备份」，再恢复备份中的启用状态与日志上限（日志可能被裁剪）。")
                    appendLine()
                    backup.rules.forEach { rule ->
                        val risks = LocalBackup.risks(rule).joinToString("、") { it.label }
                        appendLine(
                            "• ${rule.name.take(120)}（${rule.group ?: "未分组"} · ${if (rule.enabled) "启用" else "停用"}）" +
                                (if (rule.volumeArbitration) " · 音量优先级 ${rule.priority}" else "") +
                                (if (rule.timerCatchUpMinutes > 0) " · 补跑 ${rule.timerCatchUpMinutes} 分钟" else "") +
                                (if (risks.isEmpty()) "" else " · 含高风险：$risks"),
                        )
                    }
                }
                restoreDialog = MaterialAlertDialogBuilder(this)
                    .setTitle("预览备份")
                    .setMessage(preview)
                    .setNegativeButton("取消") { _, _ -> model.cancelRestore() }
                    .setOnCancelListener { model.cancelRestore() }
                    .setNeutralButton("替换") { _, _ -> model.applyRestore(backup, merge = false) }
                    .setPositiveButton("合并") { _, _ -> model.applyRestore(backup, merge = true) }
                    .create().also { dialog ->
                        dialog.setOnDismissListener { restoreDialog = null }
                        dialog.showResponsive()
                    }
            }
            if (!state.busy && state.message.startsWith("已替换")) {
                findViewById<EditText>(R.id.editLogLimit).setText(ExecutionLogStore.get(this).limit().toString())
            }
        }
    }

    private fun setupSections(savedInstanceState: Bundle?) {
        val expandedHeaderId = savedInstanceState?.getInt(STATE_EXPANDED_HEADER)
        expandedSection = Section.entries.firstOrNull { it.headerId == expandedHeaderId }
        for (section in Section.entries) {
            val header = findViewById<View>(section.headerId)
            val title = getText(section.title)
            val summary = getText(section.summary)
            header.findViewById<TextView>(R.id.settingsSectionTitle).text = title
            header.findViewById<TextView>(R.id.settingsSectionSummary).text = summary
            header.findViewById<ImageView>(R.id.settingsSectionIcon).setImageResource(section.icon)
            header.contentDescription = getString(R.string.settings_section_description, title, summary)
            ViewCompat.setAccessibilityHeading(header, true)
            ViewCompat.setAccessibilityDelegate(header, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
            updateSection(section, section == expandedSection, animate = false)
            header.setOnClickListener {
                val previous = expandedSection
                expandedSection = section.takeUnless { it == previous }
                previous?.let { updateSection(it, expanded = false, animate = true) }
                if (expandedSection == section) {
                    updateSection(section, expanded = true, animate = true)
                    keepSectionHeaderInView(section, header)
                }
            }
        }
    }

    private fun updateSection(section: Section, expanded: Boolean, animate: Boolean) {
        val header = findViewById<View>(section.headerId)
        val body = findViewById<View>(section.bodyId)
        if (!expanded) {
            val focused = body.findFocus()
            if (focused is EditText) {
                WindowCompat.getInsetsController(window, focused).hide(WindowInsetsCompat.Type.ime())
                focused.clearFocus()
            }
        }
        body.visibility = if (expanded) View.VISIBLE else View.GONE
        header.isActivated = expanded
        ViewCompat.setStateDescription(
            header, getText(if (expanded) R.string.settings_section_expanded else R.string.settings_section_collapsed),
        )

        val arrow = header.findViewById<View>(R.id.settingsSectionArrow)
        val angle = if (expanded) 180f else 0f
        arrow.animate().cancel()
        if (animate) arrow.animate().rotation(angle).setDuration(180L).start()
        else arrow.rotation = angle
    }

    private fun keepSectionHeaderInView(section: Section, header: View) {
        val scroll = findViewById<NestedScrollView>(R.id.settingsScroll)
        val content = findViewById<ViewGroup>(R.id.settingsScrollContent)
        scroll.doOnPreDraw {
            if (expandedSection != section) return@doOnPreDraw
            val bounds = Rect()
            header.getDrawingRect(bounds)
            content.offsetDescendantRectToMyCoords(header, bounds)
            if (bounds.top < scroll.scrollY || bounds.bottom + header.height > scroll.scrollY + scroll.height) {
                scroll.smoothScrollTo(0, (bounds.top - content.paddingTop).coerceAtLeast(0))
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_EXPANDED_HEADER, expandedSection?.headerId ?: View.NO_ID)
        super.onSaveInstanceState(outState)
    }

    private fun showBackupStatus(id: Int, state: BackupUiState, visible: Boolean) {
        findViewById<TextView>(id).apply {
            text = if (visible) state.message else ""
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            val color = if (state.failed) R.color.accent_danger else R.color.text_body
            setTextColor(ContextCompat.getColor(this@SettingsActivity, color))
        }
    }

    private fun setupNightModeSpinner() {
        val options = listOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM to "跟随系统",
            AppCompatDelegate.MODE_NIGHT_NO to "浅色模式",
            AppCompatDelegate.MODE_NIGHT_YES to "深色模式",
        )
        val spinner = findViewById<Spinner>(R.id.spinnerNightMode)
        spinner.adapter = ArrayAdapter(this, R.layout.item_spinner_selected, options.map { it.second })
            .apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        val current = AppPrefs.nightMode(this)
        initializingNightMode = true
        spinner.setSelection(options.indexOfFirst { it.first == current }.coerceAtLeast(0))
        spinner.post { initializingNightMode = false }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (initializingNightMode) return
                val mode = options[position].first
                if (mode != AppPrefs.nightMode(this@SettingsActivity)) {
                    AppPrefs.setNightMode(this@SettingsActivity, mode)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun applyContentBottomPadding() {
        val content = findViewById<View>(R.id.settingsScrollContent)
        val base = resources.getDimensionPixelSize(R.dimen.settings_content_bottom_padding)
        val extra = BottomNavHelper.bottomPaddingForFloating(this)
        content.setPadding(
            content.paddingLeft,
            content.paddingTop,
            content.paddingRight,
            base + extra,
        )
    }

    private fun updateEnvironmentSummary() {
        val fresh = DiagnosticsUi.isEngineFresh()
        findViewById<TextView>(R.id.textEnvironmentSummary).text = if (fresh) {
            "引擎通信：近期有通信 · LSPosed 作用域请在管理器中核对"
        } else {
            "引擎通信：状态未知 · LSPosed 作用域无法直接确认"
        }
    }

    private fun updateNotificationStatus() {
        val blocked = AppPrefs.notifyExecution(this) && !ExecutionNotifications.permitted(this)
        findViewById<TextView>(R.id.textNotificationStatus).setText(
            if (blocked) R.string.execution_notify_blocked else R.string.execution_notify_note,
        )
        findViewById<View>(R.id.btnNotificationSettings).visibility = if (blocked) View.VISIBLE else View.GONE
        val access = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        findViewById<TextView>(R.id.textNotificationAccess).text = if (access)
            "读取其他应用通知：已授权 · 用于通知筛选和媒体会话"
        else "读取其他应用通知：未授权 · 通知触发和媒体会话不可用，其他规则可正常使用"
    }

    private fun confirmShellChange(allowed: Boolean) {
        val next = !allowed
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.shell_high_privilege_actions)
            .setMessage(getString(R.string.shell_warning) + "\n\n当前状态：${if (allowed) "已开启" else "已关闭"} → ${if (next) "开启" else "关闭"}")
            .setPositiveButton(if (next) "确认开启" else "确认关闭") { _, _ ->
                AppPrefs.setShellAllowed(this, next)
                updateShellStatus()
            }
            .setNegativeButton("取消", null)
            .showResponsive()
    }

    private fun updateShellStatus() {
        val allowed = AppPrefs.shellAllowed(this)
        findViewById<SwitchMaterial>(R.id.btnShellToggle).isChecked = allowed
        findViewById<TextView>(R.id.textShellDesc).apply {
            setText(if (allowed) R.string.shell_enabled else R.string.shell_disabled)
            val color = if (allowed) R.color.accent_warning else R.color.text_muted
            setTextColor(ContextCompat.getColor(context, color))
        }
    }

    private fun saveLogLimit() {
        val value = findViewById<EditText>(R.id.editLogLimit).text.toString().toIntOrNull()
        val input = findViewById<TextInputLayout>(R.id.inputLogLimit)
        if (value == null || value !in 0..ExecutionLogStore.MAX_LIMIT) {
            input.error = "请输入 0 至 10000 之间的整数"
            return
        }
        input.error = null
        runCatching { ExecutionLogStore.get(this).setLimit(value) }.onSuccess {
            Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        }.onFailure { input.error = it.message }
    }

    private fun config() = WebDavConfig(
        findViewById<EditText>(R.id.editWebDavUrl).text.toString().trim(),
        findViewById<EditText>(R.id.editWebDavUsername).text.toString().trim(),
        findViewById<EditText>(R.id.editWebDavPassword).text.toString(),
    )

    private fun updateWebDavHints() {
        val jianguoyun = config().isJianguoyun
        findViewById<TextInputLayout>(R.id.inputWebDavUsername).setHint(
            if (jianguoyun) R.string.webdav_jianguoyun_username else R.string.webdav_username,
        )
        findViewById<TextInputLayout>(R.id.inputWebDavPassword).apply {
            setHint(if (jianguoyun) R.string.webdav_jianguoyun_password else R.string.webdav_password)
            helperText = if (jianguoyun) getString(R.string.webdav_jianguoyun_password_hint) else null
        }
    }

    private fun runOperation(label: String) {
        val config = config()
        val input = findViewById<TextInputLayout>(R.id.inputWebDavUrl)
        val username = findViewById<TextInputLayout>(R.id.inputWebDavUsername)
        val password = findViewById<TextInputLayout>(R.id.inputWebDavPassword)
        input.error = null
        username.error = null
        password.error = null
        if (config.isJianguoyun) {
            if (config.username.isBlank()) username.error = "请输入坚果云账号邮箱"
            if (config.password.isEmpty()) password.error = "请输入坚果云第三方应用密码"
            if (username.error != null || password.error != null) return
        }
        runCatching { WebDavClient(config).validate() }.onFailure {
            input.error = it.message ?: "请输入有效的 HTTPS WebDAV 目录地址"
            return
        }
        model.run(label, config)
    }

    override fun onResume() {
        super.onResume()
        AutomaticBackup.prefs(this).registerOnSharedPreferenceChangeListener(backupListener)
        contentResolver.registerContentObserver(RuleConfigContract.URI, false, configurationObserver)
        refreshAutomaticBackup()
        AutomationPauseUi.refresh(this)
        updateEnvironmentSummary()
        updateShellStatus()
        BottomNavHelper.apply(this, findViewById(R.id.bottomNav), ::applyContentBottomPadding)
        applyContentBottomPadding()
        updateNotificationStatus()
    }

    override fun onPause() {
        AutomaticBackup.prefs(this).unregisterOnSharedPreferenceChangeListener(backupListener)
        contentResolver.unregisterContentObserver(configurationObserver)
        model.draft = config()
        super.onPause()
    }

    private fun refreshAutomaticBackup() {
        findViewById<SwitchMaterial>(R.id.switchAutomaticBackup).isChecked = AutomaticBackup.enabled(this)
        findViewById<TextView>(R.id.textAutomaticBackup).text = AutomaticBackup.status(this)
    }

    override fun onDestroy() {
        restoreDialog?.dismiss()
        restoreDialog = null
        super.onDestroy()
    }

    private companion object {
        const val STATE_EXPANDED_HEADER = "settings_expanded_header"
    }
}
