package com.github.voxqon.xposed.autoflow.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import com.github.voxqon.xposed.autoflow.backup.BackupData
import com.github.voxqon.xposed.autoflow.backup.AutomaticBackup
import com.github.voxqon.xposed.autoflow.backup.LocalBackup
import com.github.voxqon.xposed.autoflow.backup.WebDavClient
import com.github.voxqon.xposed.autoflow.backup.WebDavConfig
import com.github.voxqon.xposed.autoflow.backup.WebDavPreferences
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import java.util.concurrent.Executors

data class BackupUiState(
    val busy: Boolean = false,
    val message: String = "",
    val failed: Boolean = false,
    val pendingRestore: BackupData? = null,
    val isLocal: Boolean = false,
)

class SettingsViewModel(private val app: Application) : AndroidViewModel(app) {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "atlt-webdav").apply { isDaemon = true }
    }
    val state = MutableLiveData(BackupUiState())
    var draft: WebDavConfig = runCatching { WebDavPreferences(app).load() }.getOrElse {
        state.value = BackupUiState(message = "无法读取已保存的凭据，请重新填写并保存", failed = true)
        WebDavConfig()
    }

    fun run(label: String, config: WebDavConfig) {
        if (state.value?.busy == true || state.value?.pendingRestore != null) return
        draft = config
        state.value = BackupUiState(busy = true, message = "正在${label}…")
        // Snapshot local data on the main thread before starting network work.
        val backup = if (label == "备份") snapshot() else null
        worker.execute {
            val result = runCatching {
                val client = WebDavClient(config)
                client.validate()
                when (label) {
                    "保存配置" -> {
                        WebDavPreferences(app).save(config)
                        BackupUiState(message = "WebDAV 配置已保存")
                    }
                    "测试连接" -> {
                        val exists = client.testConnection()
                        BackupUiState(message = if (exists) "连接成功，WebDAV 目录可读取"
                            else "连接成功，父目录可读取；备份目录将在首次备份时创建，写权限届时确认")
                    }
                    "备份" -> {
                        AutomaticBackup.upload(client, requireNotNull(backup))
                        BackupUiState(message = "备份成功，共 ${backup.rules.size} 条规则")
                    }
                    else -> BackupUiState(message = "备份已下载并通过校验",
                        pendingRestore = client.restore())
                }
            }.getOrElse { BackupUiState(message = "$label 失败：${it.message ?: it.javaClass.simpleName}", failed = true) }
            state.postValue(result)
        }
    }

    fun cancelRestore() {
        state.value = BackupUiState(message = "已取消恢复", isLocal = state.value?.isLocal == true)
    }

    private fun snapshot() = AutomaticBackup.snapshot(app)

    fun importFile(uri: Uri?) = local("读取备份") {
        val data = if (uri == null) LocalBackup.readPrevious(app) else LocalBackup.read(app, uri)
        BackupUiState(message = "备份已通过校验", pendingRestore = data)
    }

    fun exportFile(uri: Uri) = local("导出") {
        LocalBackup.write(app, uri, snapshot())
        BackupUiState(message = "已导出本地备份")
    }

    fun applyRestore(data: BackupData, merge: Boolean) = local(if (merge) "合并" else "替换", allowPending = true) {
        val before = snapshot()
        val existing = before.tasks.mapTo(hashSetOf()) { it.id }
        val used = (before.tasks + data.tasks).mapTo(hashSetOf()) { it.id }
        val mapped = if (merge) data.tasks.filter { it.id in existing }.associate {
            it.id to generateSequence { java.util.UUID.randomUUID().toString() }.first(used::add)
        } else emptyMap()
        fun remap(steps: List<com.github.voxqon.xposed.autoflow.model.Action>) =
            com.github.voxqon.xposed.autoflow.model.TaskLibrary.remap(steps, mapped)
        val incoming = data.rules.map { it.copy(actions = remap(it.actions), restoreActions = remap(it.restoreActions)) }
        val tasks = (if (merge) before.tasks else emptyList()) + data.tasks.map {
            it.copy(id = mapped[it.id] ?: it.id, actions = remap(it.actions))
        }
        val rules = if (merge) LocalBackup.merge(before.rules, incoming) else incoming.map {
            // Force a new diagnostics generation even for a replacement with matching IDs/timestamps.
            it.copy(updatedAt = System.currentTimeMillis())
        }
        if (!merge) LocalBackup.preserve(app, before)
        AppPrefs.replaceRules(app, rules, if (merge) (before.groups + data.groups).distinct() else data.groups, tasks)
        if (!merge) ExecutionLogStore.get(app).setLimit(data.logLimit)
        BackupUiState(message = if (merge) "已合并 ${data.rules.size} 条停用规则" else "已替换为 ${rules.size} 条规则")
    }

    private fun local(label: String, allowPending: Boolean = false, operation: () -> BackupUiState) {
        val current = state.value
        if (current?.busy == true || (!allowPending && current?.pendingRestore != null)) return
        // Restore results belong in the section that supplied the backup.
        val isLocal = current?.pendingRestore == null || current.isLocal
        state.value = BackupUiState(busy = true, message = "正在$label…", isLocal = isLocal)
        worker.execute {
            val result = runCatching(operation).getOrElse {
                BackupUiState(message = "$label 失败：${it.message ?: it.javaClass.simpleName}", failed = true)
            }
            state.postValue(result.copy(isLocal = isLocal))
        }
    }

    override fun onCleared() {
        worker.shutdownNow()
        super.onCleared()
    }
}
