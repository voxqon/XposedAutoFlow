package com.github.voxqon.xposed.autoflow.model

import com.github.voxqon.xposed.autoflow.backup.BackupCodec
import com.github.voxqon.xposed.autoflow.backup.BackupData
import org.junit.Assert.*
import org.junit.Test

class TaskLibraryTest {
    private val ref = Action(ActionType.TASK_REFERENCE, "drive", delaySeconds = 10)
    private val steps = listOf(Action(ActionType.LOCATION, "on", delaySeconds = 2), Action(ActionType.HOTSPOT, "on"))
    private val task = AutomationTask("drive", "驾车", steps, 1)

    @Test
    fun executionSnapshotKeepsOldActionsAfterTaskReplacement() {
        val previous = TaskLibrary.resolve(listOf(ref), listOf(task))
        val changed = task.copy(actions = listOf(Action(ActionType.LOCATION, "off")))
        val next = TaskLibrary.resolve(listOf(ref), listOf(changed))
        assertEquals(10L, previous.single().delaySeconds)
        assertEquals(steps, previous.single().resultBranch?.success)
        assertEquals("off", next.single().resultBranch?.success?.single()?.param)
    }

    @Test
    fun duplicateIdsAndCyclesFailBeforeBackupCanBeApplied() {
        val cycle = task.copy(actions = listOf(ref))
        assertThrows(IllegalArgumentException::class.java) {
            BackupCodec.decode(BackupCodec.encode(BackupData(emptyList(), 100, tasks = listOf(cycle))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupCodec.decode(BackupCodec.encode(BackupData(emptyList(), 100, tasks = listOf(task, task))))
        }
    }

    @Test
    fun remapsNestedReferencesAndInliningPreservesCombinedDelay() {
        val action = Action(ActionType.WAIT_UNTIL,
            wait = WaitSpec(Condition(ConditionType.WIFI_CONNECTED), 30, whenSatisfied = listOf(ref)))
        assertEquals("other-drive", TaskLibrary.remap(listOf(action), mapOf("drive" to "other-drive"))
            .single().wait?.whenSatisfied?.single()?.param)
        val inline = TaskLibrary.inline(listOf(action), task).single().wait!!.whenSatisfied
        assertEquals(steps.first().copy(delaySeconds = 12), inline.first())
        assertEquals(steps.last(), inline.last())
        assertFalse(TaskLibrary.references(inline, "drive"))
        assertEquals(listOf(task), BackupCodec.decode(BackupCodec.encode(BackupData(emptyList(), 100, tasks = listOf(task)))).tasks)
    }
}
