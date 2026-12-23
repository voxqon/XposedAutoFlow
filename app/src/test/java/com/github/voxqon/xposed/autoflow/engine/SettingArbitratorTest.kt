package com.github.voxqon.xposed.autoflow.engine

import com.github.voxqon.xposed.autoflow.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SettingArbitratorTest {
    private fun rule(id: String, priority: Int, policy: RecoveryPolicy = RecoveryPolicy.RESTORE) = Rule(
        id, id, true, emptyList(), emptyList(), emptyList(), emptyList(), 0, 0,
        priority = priority, settingArbitration = true, recoveryPolicy = policy,
    )

    @Test fun highestPriorityTakesControlAndLowerClaimsResumeOnRelease() {
        val arb = SettingArbitrator()
        val low = rule("low", 10)
        val high = rule("high", 100)
        arb.updateOrder(listOf(low, high))
        var value = "original"
        val read = { value }
        val write: (String) -> Boolean = { value = it; true }
        assertEquals(SettingArbitrator.Status.APPLIED, arb.apply(low, "wifi", "off", read, write).status)
        assertEquals(SettingArbitrator.Status.APPLIED, arb.apply(high, "wifi", "on", read, write).status)
        assertEquals("on", value)
        assertEquals(SettingArbitrator.Status.APPLIED, arb.release(high, { read() }, { _, v -> write(v) }).single().status)
        assertEquals("off", value)
        assertEquals(SettingArbitrator.Status.RESTORED, arb.release(low, { read() }, { _, v -> write(v) }).single().status)
        assertEquals("original", value)
    }

    @Test fun stableListOrderWinsTiesAndManualChangeIsProtected() {
        val arb = SettingArbitrator()
        val first = rule("first", 50)
        val second = rule("second", 50)
        arb.updateOrder(listOf(first, second))
        var value = "base"
        val read = { value }
        val write: (String) -> Boolean = { value = it; true }
        arb.apply(second, "location", "on", read, write)
        assertEquals(SettingArbitrator.Status.APPLIED, arb.apply(first, "location", "off", read, write).status)
        assertEquals("off", value)
        value = "manual"
        assertEquals(SettingArbitrator.Status.PRESERVED,
            arb.release(first, { read() }, { _, v -> write(v) }).single().status)
        assertEquals("manual", value)
    }

    @Test fun recoveryPolicyKeepCurrentAndFailedWriteDoNotClaimSuccess() {
        val arb = SettingArbitrator()
        val keep = rule("keep", 5, RecoveryPolicy.KEEP_CURRENT)
        arb.updateOrder(listOf(keep))
        var value = "base"
        assertEquals(SettingArbitrator.Status.FAILED,
            arb.apply(keep, "screen_timeout", "600", { value }, { false }).status)
        assertTrue(arb.owners().isEmpty())
        assertEquals(SettingArbitrator.Status.APPLIED,
            arb.apply(keep, "screen_timeout", "600", { value }, { value = it; true }).status)
        assertEquals(SettingArbitrator.Status.PRESERVED,
            arb.release(keep, { value }, { _, v -> value = v; true }).single().status)
        assertEquals("600", value)
    }

    @Test fun restorePolicyRestoresOriginalAfterExternalChange() {
        val arb = SettingArbitrator()
        val restore = rule("restore", 10, RecoveryPolicy.RESTORE)
        arb.updateOrder(listOf(restore))
        var value = "base"
        arb.apply(restore, "dnd", "on", { value }, { value = it; true })
        value = "external"
        assertEquals(SettingArbitrator.Status.RESTORED,
            arb.release(restore, { value }, { _, next -> value = next; true }).single().status)
        assertEquals("base", value)
    }

    @Test fun journalRecoversOwnedValueAndRetriesFailedRestore() {
        val directory = File(System.getProperty("java.io.tmpdir"), "arb-${System.nanoTime()}").apply { mkdirs() }
        try {
            val rule = rule("persisted", 20)
            val arb = SettingArbitrator()
            arb.useJournal(directory)
            arb.updateOrder(listOf(rule))
            var value = "before"
            arb.apply(rule, "wifi", "on", { value }, { value = it; true })

            val restored = SettingArbitrator().apply { useJournal(directory) }
            assertEquals(SettingArbitrator.Status.RESTORED,
                restored.recover({ value }, { _, next -> value = next; true }).single().status)
            assertEquals("before", value)

            restored.updateOrder(listOf(rule))
            restored.apply(rule, "wifi", "on", { value }, { value = it; true })
            assertEquals(SettingArbitrator.Status.FAILED,
                restored.release(rule, { value }, { _, _ -> false }).single().status)
            assertEquals(SettingArbitrator.Status.RESTORED,
                restored.retryPending({ value }, { _, next -> value = next; true }).single().status)
            assertEquals("before", value)
        } finally {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }
}
