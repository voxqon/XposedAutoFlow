package com.github.voxqon.xposed.autoflow.engine

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import com.github.voxqon.xposed.autoflow.store.RuleStore
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Engine side of App-only work. Neither Binder I/O nor HTTP runs on the rule handler. */
internal object AppActionBridge {
    private val ipc = Executors.newSingleThreadExecutor { Thread(it, "atlt-app-control").apply { isDaemon = true } }

    fun start(context: Context?, handler: Handler, rule: Rule, action: Action, eventType: String?, batteryPercent: Int?,
        result: (Boolean, String) -> Unit): () -> Unit {
        val id = UUID.randomUUID().toString()
        val done = AtomicBoolean(false)
        fun send(method: String, data: Bundle?) {
            val token = Binder.clearCallingIdentity()
            try {
                checkNotNull(context).contentResolver.call(RuleConfigContract.URI, method, id, data)
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
        fun cancelRemote() { ipc.execute { runCatching { send(RuleConfigContract.CANCEL_APP_ACTION, null) } } }
        val timeout = Runnable {
            if (done.compareAndSet(false, true)) {
                cancelRemote()
                result(false, "应用服务未在时限内返回")
            }
        }
        val receiver = Messenger(Handler(handler.looper) { msg ->
            if (RuleStore.isModuleCaller(msg.sendingUid) && msg.data.getString("id") == id &&
                msg.data.getLong("version", -1) == rule.updatedAt && done.compareAndSet(false, true)) {
                handler.removeCallbacks(timeout)
                result(msg.data.getBoolean("ok"), msg.data.getString("detail")?.take(160) ?: "应用服务返回未知结果")
            }
            true
        })
        handler.postDelayed(timeout, 52_000L)
        ipc.execute {
            if (!done.get()) runCatching {
                send(RuleConfigContract.START_APP_ACTION, Bundle().apply {
                    putString("type", action.type.code)
                    putString("value", action.param)
                    putString("operation", action.param2)
                    putString("rule", rule.name.take(120))
                    putString("eventType", eventType)
                    putInt("batteryPercent", batteryPercent ?: -1)
                    putLong("version", rule.updatedAt)
                    putParcelable("reply", receiver)
                })
            }.onFailure {
                handler.post {
                    if (done.compareAndSet(false, true)) {
                        handler.removeCallbacks(timeout)
                        result(false, "应用服务未连接")
                    }
                }
            }
        }
        return {
            if (done.compareAndSet(false, true)) {
                handler.removeCallbacks(timeout)
                cancelRemote()
            }
        }
    }
}
