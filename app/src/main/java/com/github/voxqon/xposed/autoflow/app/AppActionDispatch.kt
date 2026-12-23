package com.github.voxqon.xposed.autoflow.app

import android.content.Context
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.SignalKey
import java.util.concurrent.Executors

internal object AppActionDispatch {
    private val transport = WebhookTransport()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "autoflow-app-actions").apply { isDaemon = true } }
    private class Job(var cancel: (() -> Unit)? = null)
    private val jobs = mutableMapOf<String, Job>()
    private val lock = Any()

    fun cancel(id: String) {
        synchronized(lock) { jobs.remove(id)?.cancel }?.invoke()
    }

    @Suppress("DEPRECATION")
    fun start(context: Context, id: String, data: Bundle) {
        val reply = requireNotNull(data.getParcelable<Messenger>("reply"))
        val version = data.getLong("version", -1L)
        val type = requireNotNull(ActionType.fromCode(data.getString("type").orEmpty()))
        require(type == ActionType.HTTP_REQUEST || type == ActionType.MEDIA_CONTROL)
        val value = data.getString("value")?.also { require(it.length <= 255) }
        val operation = data.getString("operation").also { require(it.orEmpty().length <= 24) }
        val name = data.getString("rule").orEmpty().take(120)
        fun deliver(ok: Boolean, reason: String) {
            runCatching { reply.send(Message.obtain().apply {
                this.data = Bundle().apply {
                    putString("id", id)
                    putLong("version", version)
                    putBoolean("ok", ok)
                    putString("detail", reason.take(160))
                }
            }) }
        }
        val item = synchronized(lock) {
            if (id in jobs) return
            if (jobs.size >= 4) null else Job().also { jobs[id] = it }
        } ?: return deliver(false, "应用任务并发已达上限")
        fun finish(ok: Boolean, reason: String) {
            if (synchronized(lock) { jobs.remove(id, item) }) deliver(ok, reason)
        }
        worker.execute {
            if (synchronized(lock) { jobs[id] !== item }) return@execute
            if (AppPrefs.automationPaused(context)) return@execute finish(false, "自动化已暂停")
            runCatching {
                when (type) {
                    ActionType.HTTP_REQUEST -> {
                        val alias = value?.takeIf(SignalKey.ruleId::matches)
                        val spec = alias?.let { WebhookCredentials(context).load(it) }
                            ?: return@execute finish(false, "缺少本地请求配置或凭据，请重新绑定")
                        val eventType = data.getString("eventType")?.takeIf {
                            it in setOf("manual", "task") || com.github.voxqon.xposed.autoflow.engine.EventTypes.isKnown(it)
                        }
                        val battery = data.getInt("batteryPercent", -1).takeIf { it in 0..100 }
                        val cancel = transport.start(spec, name, eventType, battery, ::finish)
                        val alive = synchronized(lock) {
                            if (jobs[id] === item) { item.cancel = cancel; true } else false
                        }
                        if (!alive) cancel()
                    }
                    ActionType.MEDIA_CONTROL -> {
                        val (ok, detail) = AutomationNotificationListener.control(context, value, operation.orEmpty())
                        finish(ok, detail)
                    }
                    else -> finish(false, "不支持的操作")
                }
            }.onFailure { finish(false, "请求配置、权限或本地凭据不可用") }
        }
    }
}
