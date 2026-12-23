package com.github.voxqon.xposed.autoflow.engine

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import com.github.voxqon.xposed.autoflow.util.Reflect
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executor

/** A truthful view of Soft AP client data. A null count always means the list is not known yet. */
internal data class HotspotClientSnapshot(
    val availability: Availability,
    val clientCount: Int?,
    val deviceKeys: Set<String>?,
    val sequence: Long,
) {
    enum class Availability { AP_OFF, STARTING, STOPPING, CLIENTS_UNKNOWN, IDLE, CONNECTED, UNKNOWN }

    fun atLeast(count: Int): Boolean? = clientCount?.let { it >= count }

    fun isDeviceConnected(deviceKey: String): Boolean? {
        val known = deviceKeys ?: return null
        return normalizeDeviceKey(deviceKey)?.let(known::contains)
    }

    /** Safe for logs: client identifiers never leave this one-way summary. */
    fun logSummary(): String = when (availability) {
        Availability.CONNECTED -> "$clientCount hotspot client(s) connected"
        Availability.IDLE -> "hotspot enabled with no connected clients"
        Availability.AP_OFF -> "hotspot is off"
        Availability.STARTING -> "hotspot is starting; waiting for client data"
        Availability.STOPPING -> "hotspot is stopping"
        Availability.CLIENTS_UNKNOWN -> "hotspot is on; client list is not available yet"
        Availability.UNKNOWN -> "hotspot state is unknown"
    }
}

/** Reducer is separate from Android callbacks so callback ordering and stale-state cases are testable. */
internal class HotspotClientStateReducer {
    private var apState = AP_UNKNOWN
    private var count: Int? = null
    private var clients: Set<String>? = null
    private var sequence = 0L

    @Synchronized
    fun onApState(state: Int): HotspotClientSnapshot {
        val previous = apState
        apState = state
        if (state != AP_ENABLED || previous != AP_ENABLED) {
            clients = null
            count = null
        }
        return snapshot(++sequence)
    }

    @Synchronized
    fun onClients(deviceIdentifiers: Collection<String?>): HotspotClientSnapshot {
        if (apState == AP_ENABLED) {
            count = deviceIdentifiers.size.takeIf { it <= 128 }
            val normalized = deviceIdentifiers.mapNotNull(::normalizeDeviceKey).toSet()
            clients = normalized.takeIf { it.size == count }
        }
        return snapshot(++sequence)
    }

    @Synchronized
    fun unknown(): HotspotClientSnapshot {
        apState = AP_UNKNOWN
        clients = null
        count = null
        return snapshot(++sequence)
    }

    private fun snapshot(sequence: Long): HotspotClientSnapshot {
        val availability = when (apState) {
            AP_DISABLED -> HotspotClientSnapshot.Availability.AP_OFF
            AP_ENABLING -> HotspotClientSnapshot.Availability.STARTING
            AP_DISABLING -> HotspotClientSnapshot.Availability.STOPPING
            AP_ENABLED -> when (count) {
                null -> HotspotClientSnapshot.Availability.CLIENTS_UNKNOWN
                0 -> HotspotClientSnapshot.Availability.IDLE
                else -> HotspotClientSnapshot.Availability.CONNECTED
            }
            else -> HotspotClientSnapshot.Availability.UNKNOWN
        }
        val validClients = clients.takeIf { apState == AP_ENABLED }
        return HotspotClientSnapshot(availability, count.takeIf { apState == AP_ENABLED }, validClients, sequence)
    }

    companion object {
        // Soft AP state integer values are stable across Android releases.
        const val AP_DISABLING = 10
        const val AP_DISABLED = 11
        const val AP_ENABLING = 12
        const val AP_ENABLED = 13
        const val AP_FAILED = 14
        private const val AP_UNKNOWN = -1
    }
}

/** Android 11+ callback API is accessed by reflection to keep compileSdk 34 compatible. */
@TargetApi(Build.VERSION_CODES.R)
internal class HotspotClientMonitor(
    context: Context,
    private val executor: Executor,
    private val listener: (HotspotClientSnapshot) -> Unit,
) : AutoCloseable {
    private val reducer = HotspotClientStateReducer()
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE)
    private var registered = false
    private var callback: Any? = null

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wifi != null &&
        wifi.javaClass.methods.any { it.name == "registerSoftApCallback" && it.parameterTypes.size == 2 }

    fun start(): Boolean {
        if (!supported || registered) return false
        return runCatching {
            val register = wifi!!.javaClass.methods.first { method ->
                method.name == "registerSoftApCallback" && method.parameterTypes.size == 2 &&
                    Executor::class.java.isAssignableFrom(method.parameterTypes[0]) && method.parameterTypes[1].isInterface
            }
            val callbackType = register.parameterTypes[1]
            val proxy = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { instance, method, args ->
                when (method.name) {
                    "onStateChanged" -> {
                        val state = args?.getOrNull(0) as? Int
                        if (state != null) {
                            listener(if (state == HotspotClientStateReducer.AP_FAILED) reducer.unknown()
                            else reducer.onApState(state))
                        }
                        null
                    }
                    "onConnectedClientsChanged" -> {
                        val clients = args?.getOrNull(0) as? Iterable<*>
                        if (clients != null) listener(reducer.onClients(clients.take(129).map(::clientIdentifier)))
                        null
                    }
                    "hashCode" -> System.identityHashCode(instance)
                    "equals" -> instance === args?.firstOrNull()
                    "toString" -> "XposedAutoFlow.HotspotClientCallback"
                    else -> null
                }
            }
            register.invoke(wifi, executor, proxy)
            callback = proxy
            registered = true
            true
        }.getOrDefault(false)
    }

    override fun close() {
        if (!registered) return
        runCatching {
            val callbackValue = callback ?: return@runCatching
            val unregister = wifi?.javaClass?.methods?.firstOrNull {
                it.name == "unregisterSoftApCallback" && it.parameterTypes.size == 1
            }
            unregister?.invoke(wifi, callbackValue)
        }
        callback = null
        registered = false
    }

    private fun clientIdentifier(client: Any?): String? {
        if (client == null) return null
        val address = runCatching {
            Reflect.findMethodByName(client.javaClass, "getMacAddress", 0)?.invoke(client)?.toString()
        }.getOrNull()
        return address?.takeIf { normalizeDeviceKey(it) != null }
    }
}

internal fun normalizeDeviceKey(value: String?): String? {
    val compact = value?.trim()?.replace('-', ':')?.lowercase(Locale.ROOT) ?: return null
    return compact.takeIf { it.matches(Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")) }
}

internal fun redactDeviceKey(value: String?): String {
    val normalized = normalizeDeviceKey(value) ?: return "device-unknown"
    val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
    return "device-${digest.take(3).joinToString("") { "%02x".format(Locale.ROOT, it) }}"
}
