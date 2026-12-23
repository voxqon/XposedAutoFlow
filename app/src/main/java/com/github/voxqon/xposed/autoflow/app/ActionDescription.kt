package com.github.voxqon.xposed.autoflow.app

import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.ConnectionMode
import com.github.voxqon.xposed.autoflow.model.SoundSpec

fun Action.description(): String {
    val description = when {
        type == ActionType.WAIT_UNTIL -> wait?.let {
            "等待 ${it.condition.description()} · 最多 ${it.timeoutSeconds} 秒 · ${it.onTimeout.label}"
        } ?: "等待直到（未配置）"
        type == ActionType.TASK_REFERENCE -> appName?.let { "运行任务：$it" } ?: "运行任务"
        type == ActionType.HTTP_REQUEST -> if (param == null) "HTTP 请求（未绑定）" else "HTTP 请求（本地凭据）"
        type == ActionType.SCREEN_BRIGHTNESS -> "设置屏幕亮度 $param%"
        type == ActionType.SCREEN_TIMEOUT -> "自动息屏 $param 秒"
        type == ActionType.KEEP_AWAKE -> param?.let { "保持常亮 $it 秒" } ?: "保持常亮至规则退出"
        type == ActionType.IF_ELSE -> branch?.let {
            "如果 ${it.condition.description()}（${it.whenTrue.size} 项），否则（${it.whenFalse.size} 项）"
        } ?: "如果／否则（无效）"
        type == ActionType.PLAY_SOUND -> SoundSpec.parse(param, param2)
            ?.let { "播放${it.kind.label}（${it.seconds} 秒）" }
            ?: type.label
        type == ActionType.VIBRATE -> "振动 $param 毫秒"
        type.isVolumeAction -> "${type.label} $param%"
        type.isAppAction -> {
            val target = appName?.takeIf { it.isNotBlank() }?.let { "$it ($param)" } ?: param.orEmpty()
            "${type.label}：$target"
        }
        type.isSwitchAction -> {
            val state = when (param?.lowercase()) {
                "on" -> "开启"
                "off" -> "关闭"
                "lock" -> "锁定"
                "unlock" -> "解锁"
                else -> "切换当前状态"
            }
            val target = when (type) {
                ActionType.LOCATION -> "定位"
                ActionType.WIFI -> "Wi-Fi"
                ActionType.HOTSPOT -> "个人热点"
                ActionType.BLUETOOTH -> "蓝牙"
                ActionType.ROTATION_LOCK -> "方向锁定"
                ActionType.DND -> "勿扰模式"
                else -> "隐身模式"
            }
            "$target：$state"
        }
        type == ActionType.WIFI_CONNECTION || type == ActionType.BLUETOOTH_CONNECTION -> {
            val direction = ConnectionMode.fromCode(param2)?.label ?: param2.orEmpty()
            val kind = if (type == ActionType.WIFI_CONNECTION) "Wi-Fi" else "蓝牙"
            "$direction $kind ($param)"
        }
        else -> {
            val parameters = listOfNotNull(param, param2)
            if (parameters.isEmpty()) type.label else "${type.label} (${parameters.joinToString(" / ")})"
        }
    }
    return if (delaySeconds > 0) "$description（延迟 $delaySeconds 秒）" else description
}
