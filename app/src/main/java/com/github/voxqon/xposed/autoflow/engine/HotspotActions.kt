package com.github.voxqon.xposed.autoflow.engine

import android.content.Context
import android.net.wifi.WifiManager
import com.github.voxqon.xposed.autoflow.util.Reflect
import com.github.voxqon.xposed.autoflow.util.XLog
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Android 11+ moved tethering out of ConnectivityService into TetheringManager. */
internal object HotspotActions {
    private const val TETHER_ERROR_INTERNAL_ERROR = 5
    private const val MAX_START_ATTEMPTS = 3

    enum class ApState(val code: Int, val enabled: Boolean? = null, val transitioning: Boolean = false) {
        DISABLING(10, transitioning = true),
        DISABLED(11, false),
        ENABLING(12, transitioning = true),
        ENABLED(13, true),
        FAILED(14),
    }

    fun state(context: Context?): ApState? = runCatching {
        val wifi = context?.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching null
        val code = Reflect.findMethodByName(wifi.javaClass, "getWifiApState", 0)?.invoke(wifi) as? Int
        ApState.entries.firstOrNull { it.code == code }
    }.getOrNull()

    fun set(context: Context, enabled: Boolean, legacy: () -> Boolean): Boolean =
        setAndConfirm(enabled, { state(context) }) {
            ConnectionActions.cancelWifi()
            val manager = context.getSystemService("tethering")
            manager?.let { request(it, enabled) } ?: legacy()
        }

    internal fun setAndConfirm(
        enabled: Boolean,
        readState: () -> ApState?,
        timeoutMs: Long = 8_000L,
        pollMs: Long = 100L,
        retryDelayMs: Long = 400L,
        submit: () -> Boolean,
    ): Boolean {
        val operation = if (enabled) "开启" else "关闭"
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val settleDeadline = System.nanoTime() + timeoutNanos
        fun pauseUntil(deadline: Long, ms: Long = pollMs): Boolean {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            Thread.sleep(minOf(ms, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)))
            return true
        }

        for (attempt in 1..MAX_START_ATTEMPTS) {
            var state = readState()
            while (state?.transitioning == true && pauseUntil(settleDeadline)) state = readState()
            if (state?.enabled == enabled) return true
            check(state?.transitioning != true) { "等待热点完成上一次操作超时，无法${operation}热点" }
            try {
                if (!submit()) return false
            } catch (error: StartFailure) {
                // Wi-Fi may reject a new start while the previous Soft AP is still stopping.
                if (!enabled || error.code != TETHER_ERROR_INTERNAL_ERROR ||
                    attempt == MAX_START_ATTEMPTS || !pauseUntil(settleDeadline, retryDelayMs * attempt)
                ) throw error
                XLog.i("action: hotspot start returned ${error.code}, will recheck state")
                continue
            }
            // Some older ROMs expose the tethering call but no readable Soft AP state.
            if (state == null) return true
            val confirmationDeadline = System.nanoTime() + timeoutNanos
            do {
                if (readState()?.enabled == enabled) {
                    XLog.i("action: hotspot confirmed ${if (enabled) "on" else "off"}")
                    return true
                }
            } while (pauseUntil(confirmationDeadline))
            error("热点${operation}超时，系统未达到预期状态")
        }
        error("无法${operation}热点")
    }

    internal fun checkStartResult(code: Int) {
        if (code != 0) throw StartFailure(code)
    }

    private class StartFailure(val code: Int) :
        IllegalStateException("系统拒绝开启热点，Tethering 错误码 $code")

    internal fun request(manager: Any, enabled: Boolean, timeoutMs: Long = 15_000L): Boolean? {
        if (!enabled) {
            val stop = manager.javaClass.methods.firstOrNull {
                it.name == "stopTethering" &&
                    it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            } ?: return null
            stop.invoke(manager, 0)
            XLog.i("action: hotspot -> off (TetheringManager)")
            return true
        }
        val start = manager.javaClass.methods.firstOrNull {
            it.name == "startTethering" && it.parameterTypes.size == 3 &&
                !it.parameterTypes[0].isPrimitive &&
                Executor::class.java.isAssignableFrom(it.parameterTypes[1]) &&
                it.parameterTypes[2].isInterface
        } ?: return null
        val requestClass = start.parameterTypes[0]
        val builderClass = Class.forName("${requestClass.name}\$Builder", true, requestClass.classLoader)
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(0)
        builderClass.methods.firstOrNull { it.name == "setShouldShowEntitlementUi" }
            ?.invoke(builder, false)
        val request = builderClass.getMethod("build").invoke(builder)
        val completed = CountDownLatch(1)
        val result = AtomicInteger(Int.MIN_VALUE)
        val callbackClass = start.parameterTypes[2]
        val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { proxy, method, args ->
            when (method.name) {
                "onTetheringStarted" -> { result.set(0); completed.countDown(); null }
                "onTetheringFailed" -> {
                    result.set(args?.firstOrNull() as? Int ?: -1)
                    completed.countDown()
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "AutoTaskLite.StartTetheringCallback"
                else -> null
            }
        }
        start.invoke(manager, request, Executor { it.run() }, callback)
        check(completed.await(timeoutMs, TimeUnit.MILLISECONDS)) { "热点开启超时，系统未返回结果" }
        checkStartResult(result.get())
        XLog.i("action: hotspot -> on (TetheringManager accepted)")
        return true
    }
}
