package com.github.voxqon.xposed.autoflow.hook

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.github.voxqon.xposed.autoflow.engine.RuleEngine

internal class RuleWakeAlarm(private val context: Context, private val engine: RuleEngine) {
    private val wakeAction = "com.github.voxqon.xposed.autoflow.INTERNAL_TIMER_WAKE"
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val intent = PendingIntent.getBroadcast(context, 0x4154464c,
        Intent(wakeAction).setPackage(context.packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun register() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> engine.clockChanged()
                    wakeAction -> engine.wakeTimer()
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED ->
                        if (!context.getSystemService(PowerManager::class.java).isDeviceIdleMode) engine.wakeTimer()
                }
            }
        }
        val filter = IntentFilter(wakeAction).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            // Android 8–12 has no receiver export flag. The sender must hold a system-only permission.
            registerLegacy(receiver, filter)
        }
        engine.installWakeScheduler(::schedule)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerLegacy(receiver: BroadcastReceiver, filter: IntentFilter) {
        context.registerReceiver(receiver, filter, "android.permission.DEVICE_POWER", null)
    }

    private fun schedule(wall: Long?) {
        if (wall == null) alarms.cancel(intent)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wall, intent)
    }
}
