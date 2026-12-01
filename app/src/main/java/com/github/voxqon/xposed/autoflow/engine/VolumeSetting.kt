package com.github.voxqon.xposed.autoflow.engine

import android.content.Context
import android.media.AudioManager
import android.os.Build
import com.github.voxqon.xposed.autoflow.model.ActionType
import kotlin.math.round

internal class VolumeSetting(context: Context?, type: ActionType) {
    private val audio = checkNotNull(context?.getSystemService(AudioManager::class.java)) { "音量服务不可用" }
    private val stream = when (type) {
        ActionType.MEDIA_VOLUME -> AudioManager.STREAM_MUSIC
        ActionType.ALARM_VOLUME -> AudioManager.STREAM_ALARM
        ActionType.RING_VOLUME -> AudioManager.STREAM_RING
        else -> error("Unsupported volume stream")
    }
    private val max get() = audio.getStreamMaxVolume(stream)
    private val min get() = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0

    fun index(percent: Int): Int = round(max * percent / 100.0).toInt().coerceIn(min, max)
    fun read(): Int = audio.getStreamVolume(stream)

    fun write(index: Int) {
        check(!audio.isVolumeFixed) { "设备使用固定音量" }
        check(index in min..max) { "当前音频设备不支持此音量档位" }
        audio.setStreamVolume(stream, index, 0)
        check(read() == index) { "音量写入未生效，可能受勿扰模式或 ROM 限制" }
    }
}
