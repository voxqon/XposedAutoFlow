package com.github.voxqon.xposed.autoflow.model

/** A warning, not a prediction: conditions may never overlap, and arbitrary actions are opaque. */
internal object RuleConflicts {
    private fun targets(rule: Rule): Set<String> = (rule.actions +
        if (rule.mode == RuleMode.STATEFUL) rule.restoreActions else emptyList()).flatMap(Action::leaves).mapNotNull {
        when (it.type) {
            ActionType.LOCATION, ActionType.HOTSPOT, ActionType.ROTATION_LOCK, ActionType.DND,
            ActionType.INCOGNITO, ActionType.MEDIA_VOLUME, ActionType.ALARM_VOLUME, ActionType.RING_VOLUME -> it.type.label
            ActionType.WIFI, ActionType.WIFI_CONNECTION -> "Wi-Fi"
            ActionType.BLUETOOTH, ActionType.BLUETOOTH_CONNECTION -> "蓝牙"
            ActionType.AUTO_BRIGHTNESS, ActionType.SCREEN_BRIGHTNESS, ActionType.RESTORE_SCREEN -> "屏幕亮度及模式"
            ActionType.SCREEN_TIMEOUT, ActionType.KEEP_AWAKE -> "自动息屏"
            else -> null
        }
    }.toSet()

    fun find(rule: Rule, others: List<Rule>): List<Pair<Rule, Set<String>>> {
        val targets = targets(rule)
        return others.filter { it.enabled && it.id != rule.id }.mapNotNull { other ->
            targets.intersect(targets(other)).takeIf { it.isNotEmpty() }?.let { other to it }
        }
    }
}
