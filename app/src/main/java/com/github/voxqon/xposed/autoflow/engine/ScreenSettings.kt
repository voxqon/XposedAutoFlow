package com.github.voxqon.xposed.autoflow.engine

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** System-process screen setting access. Every write is read back before it is reported as applied. */
internal object ScreenSettings {
    const val MIN_TIMEOUT_MS = 15_000L
    const val MAX_TIMEOUT_MS = 30L * 24 * 60 * 60 * 1_000
    const val MAX_AWAKE_LEASE_MS = 6L * 60 * 60 * 1_000
    private const val BRIGHTNESS_MAX = 255

    data class Snapshot(
        val automaticBrightness: Boolean?,
        val brightnessPercent: Int?,
        val screenOffTimeoutMs: Long?,
    )

    data class Result<T>(val applied: Boolean, val actual: T?, val detail: String)

    fun read(context: Context): Snapshot {
        val resolver = context.contentResolver
        val mode = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull()
        val brightness = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull()
        val timeout = runCatching {
            Settings.System.getLong(resolver, Settings.System.SCREEN_OFF_TIMEOUT)
        }.getOrNull()
        return Snapshot(
            automaticBrightness = mode?.let { it == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC },
            brightnessPercent = brightness?.let(::toPercent),
            screenOffTimeoutMs = timeout,
        )
    }

    fun setBrightnessPercent(context: Context, percent: Int): Result<Int> {
        require(percent in 0..100) { "亮度百分比必须在 0 到 100 之间" }
        val resolver = context.contentResolver
        val raw = toRaw(percent)
        val modeWritten = runCatching {
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        }.getOrDefault(false)
        val valueWritten = runCatching {
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, raw)
        }.getOrDefault(false)
        val actual = runCatching { Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS) }
            .getOrNull()?.let(::toPercent)
        val automatic = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull() == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        val applied = modeWritten && valueWritten && actual == percent && !automatic
        val detail = when {
            applied -> "亮度已设置为 $actual%（手动模式）"
            actual == null -> "无法读取系统亮度，设置结果未知"
            else -> "系统实际亮度为 $actual%，请求值为 $percent%${if (automatic) "；自动亮度仍开启" else ""}"
        }
        return Result(applied, actual, detail)
    }

    fun setAutomaticBrightness(context: Context, automatic: Boolean): Result<Boolean> {
        val expected = if (automatic) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        val wrote = runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, expected)
        }.getOrDefault(false)
        val actual = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull()?.let { it == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC }
        return Result(wrote && actual == automatic, actual,
            if (actual == automatic) "自动亮度${if (automatic) "已开启" else "已关闭"}"
            else "系统未确认自动亮度设置，当前状态：${actual?.let { if (it) "开启" else "关闭" } ?: "未知"}")
    }

    fun setScreenOffTimeout(context: Context, timeoutMs: Long): Result<Long> {
        require(timeoutMs in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
            "息屏时间必须在 15 秒到 30 天之间"
        }
        val wrote = runCatching {
            Settings.System.putLong(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, timeoutMs)
        }.getOrDefault(false)
        val actual = runCatching {
            Settings.System.getLong(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT)
        }.getOrNull()
        return Result(wrote && actual == timeoutMs, actual,
            if (actual == timeoutMs) "自动息屏时间已设置为 ${formatTimeout(actual)}"
            else "系统实际息屏时间为 ${actual?.let(::formatTimeout) ?: "未知"}，请求 ${formatTimeout(timeoutMs)}")
    }

    /**
     * Hold the display awake for a bounded interval. The owner must still release on normal rule
     * exit; the platform timeout is a fail-safe for a lost exit callback or process interruption.
     */
    fun acquireAwakeLease(context: Context, owner: String, durationMs: Long): Result<Boolean> {
        require(owner.isNotBlank() && owner.length <= 128) { "常亮租约需要有效的执行标识" }
        require(durationMs in 1..MAX_AWAKE_LEASE_MS) { "常亮时长必须在 1 毫秒到 6 小时之间" }
        return runCatching {
            val manager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            synchronized(awakeLeases) {
                val lock = awakeLeases.getOrPut(owner) {
                    @Suppress("DEPRECATION")
                    manager.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "XposedAutoFlow:$owner")
                        .apply { setReferenceCounted(false) }
                }
                if (lock.isHeld) lock.release()
                lock.acquire(durationMs)
            }
            Result(true, true, "屏幕常亮已启用，最长 ${formatTimeout(durationMs)}")
        }.getOrElse { Result(false, null, "无法保持屏幕常亮：${it.message ?: "系统拒绝"}") }
    }

    fun releaseAwakeLease(owner: String): Result<Boolean> {
        val released = runCatching {
            synchronized(awakeLeases) {
                val lock = awakeLeases.remove(owner) ?: return@synchronized false
                if (lock.isHeld) lock.release()
                true
            }
        }.getOrDefault(false)
        return Result(released, released, if (released) "屏幕常亮已释放" else "没有需要释放的常亮租约")
    }

    fun releaseAllAwakeLeases() {
        synchronized(awakeLeases) {
            awakeLeases.values.forEach { lock -> runCatching { if (lock.isHeld) lock.release() } }
            awakeLeases.clear()
        }
    }

    internal fun toRaw(percent: Int): Int = (percent.coerceIn(0, 100) * BRIGHTNESS_MAX / 100.0).roundToInt()
    internal fun toPercent(raw: Int): Int = (raw.coerceIn(0, BRIGHTNESS_MAX) * 100.0 / BRIGHTNESS_MAX).roundToInt()

    private val awakeLeases = mutableMapOf<String, PowerManager.WakeLock>()

    private fun formatTimeout(ms: Long): String = when {
        ms % TimeUnit.HOURS.toMillis(1) == 0L -> "${ms / TimeUnit.HOURS.toMillis(1)} 小时"
        ms % TimeUnit.MINUTES.toMillis(1) == 0L -> "${ms / TimeUnit.MINUTES.toMillis(1)} 分钟"
        ms % TimeUnit.SECONDS.toMillis(1) == 0L -> "${ms / TimeUnit.SECONDS.toMillis(1)} 秒"
        else -> "$ms 毫秒"
    }
}
