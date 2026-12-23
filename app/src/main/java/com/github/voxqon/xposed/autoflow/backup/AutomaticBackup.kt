package com.github.voxqon.xposed.autoflow.backup

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.github.voxqon.xposed.autoflow.app.AppPrefs
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object AutomaticBackup {
    private const val JOB_ID = 0x4154464c
    private val uploading = AtomicBoolean()
    fun prefs(context: Context) = context.getSharedPreferences("automatic_backup", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)

    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled) requireScheduled(context)
        else context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        prefs(context).edit().putBoolean("enabled", enabled).remove("scheduleError").apply()
    }

    fun ensureScheduled(context: Context) {
        if (!enabled(context)) return
        val error = runCatching { requireScheduled(context) }.exceptionOrNull()
        prefs(context).edit().putString("scheduleError", error?.message).apply()
    }

    private fun requireScheduled(context: Context) {
        WebDavClient(WebDavPreferences(context).load()).validate()
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, AutomaticBackupService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.DAYS.toMillis(1))
            .setPersisted(false)
            .build()
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) { "系统拒绝调度 WebDAV 自动备份" }
    }

    fun snapshot(context: Context): BackupData {
        val (rules, groups) = AppPrefs.ruleSet(context)
        return BackupData(rules, ExecutionLogStore.get(context).limit(), groups, AppPrefs.loadTasks(context))
    }

    fun upload(client: WebDavClient, data: BackupData) {
        check(uploading.compareAndSet(false, true)) { "已有 WebDAV 备份正在上传" }
        try { client.backup(data) } finally { uploading.set(false) }
    }

    fun status(context: Context): String {
        val prefs = prefs(context)
        val at = prefs.getLong("lastRun", 0)
        val last = if (at == 0L) "尚未运行" else {
            val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(at))
            "$date · ${prefs.getString("result", "")}"
        }
        val error = prefs.getString("scheduleError", null)
        return listOfNotNull(error, last).joinToString("\n")
    }

    fun record(context: Context, result: String) {
        prefs(context).edit().putLong("lastRun", System.currentTimeMillis()).putString("result", result).apply()
    }
}

class AutomaticBackupService : JobService() {
    private class Run {
        private var stopped = false
        private var client: WebDavClient? = null

        @Synchronized fun attach(client: WebDavClient) {
            check(!stopped) { "系统已停止任务" }
            this.client = client
        }

        @Synchronized fun stop() {
            stopped = true
            client?.cancel()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val active = mutableMapOf<Int, Run>()

    override fun onStartJob(params: JobParameters): Boolean {
        if (!AutomaticBackup.enabled(this)) return false
        val run = Run()
        active.put(params.jobId, run)?.stop()
        Thread({
            val result = runCatching {
                val client = WebDavClient(WebDavPreferences(applicationContext).load())
                run.attach(client)
                client.validate()
                val data = AutomaticBackup.snapshot(applicationContext)
                AutomaticBackup.upload(client, data)
                "成功，共 ${data.rules.size} 条规则"
            }.getOrElse { "失败：${it.message ?: it.javaClass.simpleName}" }
            main.post {
                if (active[params.jobId] === run) {
                    active.remove(params.jobId)
                    AutomaticBackup.record(this, result)
                    jobFinished(params, false)
                }
            }
        }, "atlt-auto-backup").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params.jobId)?.let {
            it.stop()
            AutomaticBackup.record(this, "系统已停止任务")
        }
        return false
    }
}
