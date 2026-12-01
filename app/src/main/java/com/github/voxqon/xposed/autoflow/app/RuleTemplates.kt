package com.github.voxqon.xposed.autoflow.app

import com.github.voxqon.xposed.autoflow.model.*

internal object RuleTemplates {
    val titles = listOf("进入应用后锁定方向", "车载蓝牙音量", "低电量振动提醒", "睡眠勿扰", "到家连接 Wi-Fi")

    fun draft(index: Int): Rule? {
        val title = titles.getOrNull(index) ?: return null
        val base = Rule("template", title, false, emptyList(), emptyList(), emptyList(), emptyList(),
            0, 0, mode = RuleMode.ONE_SHOT)
        return when (index) {
            0 -> base.copy(mode = RuleMode.STATEFUL, conditions = listOf(Condition(ConditionType.APP_FOREGROUND)),
                actions = listOf(Action(ActionType.ROTATION_LOCK, "lock")), exitConditions = listOf(Condition(ConditionType.APP_LEFT)))
            1 -> base.copy(mode = RuleMode.STATEFUL,
                conditions = listOf(Condition(ConditionType.BT_DEVICE, param2 = "connect")),
                actions = listOf(Action(ActionType.MEDIA_VOLUME, "35")),
                exitConditions = listOf(Condition(ConditionType.BT_DEVICE, param2 = "disconnect")))
            2 -> base.copy(conditions = listOf(Condition(ConditionType.BATTERY_BELOW, "15")),
                actions = listOf(Action(ActionType.VIBRATE, "400")), cooldownSeconds = 1800)
            3 -> base.copy(mode = RuleMode.STATEFUL,
                conditions = listOf(Condition(ConditionType.TIMER, "23:00")),
                actions = listOf(Action(ActionType.DND, "on")),
                exitConditions = listOf(Condition(ConditionType.TIME_RANGE, "23:00-07:00", "outside")))
            else -> base.copy(conditions = listOf(Condition(ConditionType.GEOFENCE, param2 = "enter")),
                actions = listOf(Action(ActionType.WIFI_CONNECTION, param2 = "connect")))
        }
    }
}
