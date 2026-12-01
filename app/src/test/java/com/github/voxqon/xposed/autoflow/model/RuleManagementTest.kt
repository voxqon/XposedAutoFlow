package com.github.voxqon.xposed.autoflow.model

import com.github.voxqon.xposed.autoflow.backup.BackupCodec
import com.github.voxqon.xposed.autoflow.backup.BackupData
import com.github.voxqon.xposed.autoflow.backup.LocalBackup
import org.junit.Assert.*
import org.junit.Test

class RuleManagementTest {
    private fun rule(id: String, vararg actions: Action) = Rule(id, id, true,
        listOf(Condition(ConditionType.SCREEN_ON)), actions.toList(), emptyList(), emptyList(), 1, 1)

    @Test fun legacyRuleWithoutExitStaysStatefulAndBackupPreservesExplicitMode() {
        val old = RuleJson.ruleToJson(rule("old", Action(ActionType.VIBRATE, "20")))
        old.remove("ruleMode")
        val legacy = requireNotNull(RuleJson.ruleFromJson(old))
        assertEquals(RuleMode.STATEFUL, legacy.mode)
        val explicit = legacy.copy(mode = RuleMode.ONE_SHOT)
        assertEquals(explicit, BackupCodec.decode(BackupCodec.encode(BackupData(listOf(explicit), 30))).rules.single())
        old.put("ruleMode", "unknown_future_mode")
        assertNull(RuleJson.ruleFromJson(old))
    }

    @Test fun mergePreservesExistingRulesAndRemapsOnlyCollisions() {
        val existing = rule("saved", Action(ActionType.MEDIA_VOLUME, "20"))
        val imported = rule("saved", Action(ActionType.CLOSE_APP, "com.example.app"))
        val extra = rule("extra", Action(ActionType.SHELL, "sensitive"))
        val result = LocalBackup.merge(listOf(existing), listOf(imported, extra))
        assertEquals(existing, result.first())
        assertEquals(3, result.map { it.id }.distinct().size)
        assertEquals("extra", result.last().id)
        assertTrue(result.drop(1).none { it.enabled })
        assertEquals(listOf(ActionType.CLOSE_APP), LocalBackup.risks(imported))
        assertEquals(listOf(ActionType.SHELL), LocalBackup.risks(extra))
    }

    @Test fun collisionsIncludeRestoreActionsAndIgnoreUnrelatedOrDisabledRules() {
        val edited = rule("edited", Action(ActionType.MEDIA_VOLUME, "20"), Action(ActionType.WIFI, "on"))
        val active = rule("active", Action(ActionType.VIBRATE, "40")).copy(
            restoreActions = listOf(Action(ActionType.WIFI_CONNECTION, "Target", "disconnect")))
        val inactive = rule("inactive", Action(ActionType.MEDIA_VOLUME, "100")).copy(enabled = false)
        assertEquals(listOf(active to setOf("Wi-Fi")), RuleConflicts.find(edited,
            listOf(edited, active, inactive, rule("unrelated", Action(ActionType.ROTATION_LOCK, "lock")))))
    }
}
