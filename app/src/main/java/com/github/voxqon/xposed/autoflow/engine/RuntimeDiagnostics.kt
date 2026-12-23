package com.github.voxqon.xposed.autoflow.engine

import android.content.Context
import android.os.Binder
import android.os.Bundle
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.GeofenceSpec
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import org.json.JSONObject

internal object RuntimeDiagnostics {
    const val MAX_RULES = 100
    const val MAX_CONDITIONS = 24
    const val MAX_AGE = 150_000L
    // The matching implementation historically defaults some unobserved states to false.
    // Keep that behavior for existing rules, but never present those defaults as measurements.
    fun condition(c: Condition, event: Event, state: StateStore, seen: Set<String>, now: Long, wall: Long): Boolean? {
        val known = when (c.type) {
            ConditionType.NOTIFICATION -> return if (ConditionEvaluator.freshFor(c, event)) true else null
            ConditionType.MEDIA_STATE, ConditionType.HOTSPOT_CLIENTS -> return ConditionEvaluator.extendedState(c, state, now)
            ConditionType.GROUP -> return any(c.children.map { condition(it, event, state, seen, now, wall) })
            ConditionType.APP_FOREGROUND, ConditionType.APP_NOT_FOREGROUND -> state.foregroundPkg != null
            ConditionType.APP_LEFT, ConditionType.APP_COLD_START, ConditionType.APP_KILLED ->
                return if (ConditionEvaluator.freshFor(c, event)) true else null
            ConditionType.SCREEN_ON, ConditionType.SCREEN_OFF, ConditionType.SCREEN_ON_FOR,
            ConditionType.SCREEN_OFF_FOR -> state.screenOnSince >= 0 || state.screenOffSince >= 0
            ConditionType.DEVICE_LOCKED, ConditionType.DEVICE_UNLOCKED -> state.keyguardKnown
            ConditionType.BATTERY_ABOVE, ConditionType.BATTERY_BELOW -> state.batteryLevel in 0..100
            ConditionType.WIFI_ON -> EventTypes.WIFI in seen || state.wifiConnected == true
            ConditionType.BT_ON -> EventTypes.BT in seen || state.bluetoothConnected == true
            ConditionType.LOCATION_ON -> EventTypes.LOCATION in seen
            ConditionType.ROTATION_LOCKED -> EventTypes.ROTATION in seen
            ConditionType.DND_ON -> EventTypes.DND in seen
            ConditionType.POWER_SAVE_ON -> state.powerSaveOn != null
            ConditionType.NIGHT_MODE -> state.nightModeOn != null
            ConditionType.HOTSPOT_ON -> state.hotspotOn != null
            ConditionType.AIRPLANE_MODE -> state.airplaneModeOn != null
            ConditionType.HEADSET_CONNECTED, ConditionType.HEADSET_DISCONNECTED -> state.headsetConnected != null
            ConditionType.CHARGER_CONNECTED, ConditionType.CHARGER_DISCONNECTED ->
                EventTypes.CHARGER in seen || state.batteryLevel in 0..100
            ConditionType.WIFI_CONNECTED, ConditionType.WIFI_DISCONNECTED -> state.wifiConnected != null
            ConditionType.BT_CONNECTED, ConditionType.BT_DISCONNECTED -> state.bluetoothConnected != null
            ConditionType.WIFI_SSID, ConditionType.BT_DEVICE -> {
                if (c.param2.isNullOrBlank() || c.param2.equals("any", true))
                    return if (ConditionEvaluator.freshFor(c, event)) true else null
                // A partial connection catalog cannot prove absence of a particular device.
                if (c.type == ConditionType.WIFI_SSID) state.currentSsid != null || state.wifiConnected == false
                else state.bluetoothConnected == false || (c.param?.let(state::isBluetoothDeviceConnected) == true)
            }
            ConditionType.GEOFENCE -> {
                if (!GeofenceSpec.isStateMode(c.param2))
                    return if (ConditionEvaluator.freshFor(c, event)) true else null
                state.locationOn && GeofenceSpec.parse(c.param)?.let { state.geofenceInside(it.id, now) } != null
            }
            ConditionType.TIMER, ConditionType.TIME_RANGE -> true
        }
        return if (known) ConditionEvaluator.satisfiedForCurrentEvent(c, event, state, now, wall) else null
    }

    fun any(conditions: List<Boolean?>): Boolean? = when {
        true in conditions -> true
        null in conditions -> null
        else -> false
    }

    fun all(conditions: List<Boolean?>): Boolean? = when {
        false in conditions -> false
        null in conditions -> null
        else -> true
    }

    fun isFresh(age: Long) = age in 0..MAX_AGE

    fun send(ctx: Context, payload: JSONObject) {
        val token = Binder.clearCallingIdentity()
        try {
            ctx.contentResolver.call(RuleConfigContract.DIAGNOSTICS_URI, RuleConfigContract.REPORT_DIAGNOSTICS,
                null, Bundle().apply { putString("json", payload.toString()) })
        } finally { Binder.restoreCallingIdentity(token) }
    }
}
