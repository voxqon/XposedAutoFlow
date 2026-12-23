package com.github.voxqon.xposed.autoflow.app

import com.github.voxqon.xposed.autoflow.model.*

internal object RuleTemplates {
    val titles = listOf("进入应用后锁定方向", "车载蓝牙音量", "低电量振动提醒", "睡眠勿扰", "到家连接 Wi-Fi",
        "车载热点", "扫码提亮", "通知提醒", "睡前暂停", "离家防抖", "回家联动")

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
            4 -> base.copy(conditions = listOf(Condition(ConditionType.GEOFENCE, param2 = "enter")),
                actions = listOf(Action(ActionType.WIFI_CONNECTION, param2 = "connect")))
            5 -> base.copy(mode = RuleMode.STATEFUL,
                conditions = listOf(Condition(ConditionType.BT_DEVICE, param2 = "connect")),
                actions = listOf(Action(ActionType.HOTSPOT, "on")),
                exitConditions = listOf(Condition(ConditionType.HOTSPOT_CLIENTS, param2 = "empty", sustainSeconds = 180)),
                restoreActions = listOf(Action(ActionType.HOTSPOT, "off")))
            6 -> base.copy(mode = RuleMode.STATEFUL,
                conditions = listOf(Condition(ConditionType.APP_FOREGROUND)),
                actions = listOf(Action(ActionType.SCREEN_BRIGHTNESS, "100")),
                exitConditions = listOf(Condition(ConditionType.APP_LEFT)),
                restoreActions = listOf(Action(ActionType.RESTORE_SCREEN)))
            7 -> base.copy(conditions = listOf(Condition(ConditionType.NOTIFICATION)),
                actions = listOf(Action(ActionType.VIBRATE, "400")))
            8 -> base.copy(conditions = listOf(Condition(ConditionType.MEDIA_STATE, param2 = "playing", sustainSeconds = 1_800),
                Condition(ConditionType.TIME_RANGE, "22:00-03:00", "inside")),
                actions = listOf(Action(ActionType.MEDIA_CONTROL, param2 = "pause")))
            9 -> base.copy(conditions = listOf(Condition(ConditionType.WIFI_SSID, param2 = "disconnect",
                sustainSeconds = 120)), actions = listOf(Action(ActionType.HOTSPOT, "off")))
            10 -> base.copy(conditions = listOf(Condition(ConditionType.WIFI_SSID, param2 = "connect")),
                actions = listOf(Action(ActionType.HTTP_REQUEST)))
            else -> null
        }
    }
}
