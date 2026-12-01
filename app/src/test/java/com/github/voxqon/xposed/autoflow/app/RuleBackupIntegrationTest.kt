package com.github.voxqon.xposed.autoflow.app

import android.app.job.JobScheduler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ViewModelProvider
import com.github.voxqon.xposed.autoflow.backup.AutomaticBackup
import com.github.voxqon.xposed.autoflow.backup.BackupCodec
import com.github.voxqon.xposed.autoflow.backup.BackupData
import com.github.voxqon.xposed.autoflow.backup.LocalBackup
import com.github.voxqon.xposed.autoflow.backup.WebDavConfig
import com.github.voxqon.xposed.autoflow.backup.WebDavPreferences
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionBranch
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuleBackupIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun parsedBackupShowsGroupsAndNestedRiskThenMergesOrReplacesWithoutDroppingFields() {
        val branch = Action(ActionType.IF_ELSE, branch = ActionBranch(Condition(ConditionType.SCREEN_ON),
            listOf(Action(ActionType.SHELL, "true")), emptyList()))
        val original = Rule("match", "Local", true, emptyList(), emptyList(), emptyList(), emptyList(), 1, 2)
        AppPrefs.replaceRules(app, listOf(original), listOf("Local Empty"))
        val remote = original.copy(name = "Remote", group = "Remote Group", timerCatchUpMinutes = 15,
            volumeArbitration = true, priority = 7, actions = listOf(branch))
        val incoming = BackupCodec.decode(BackupCodec.encode(BackupData(listOf(remote), 42, listOf("Remote Empty"))))
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        val model = ViewModelProvider(activity)[SettingsViewModel::class.java]

        fun preview(): AlertDialog {
            model.state.value = BackupUiState(pendingRestore = incoming)
            return ShadowAlertDialog.getLatestDialog() as AlertDialog
        }
        fun awaitRestore(expected: String) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                val state = model.state.value
                if (state?.message?.startsWith(expected) == true || state?.failed == true) break
                Thread.sleep(10)
            }
            assertTrue(model.state.value?.message.orEmpty(), model.state.value?.message?.startsWith(expected) == true)
        }

        val merge = preview()
        val message = merge.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
        assertTrue(message.contains("Remote Empty") && message.contains("Remote Group") && message.contains("Shell"))
        merge.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        awaitRestore("已合并")
        val merged = AppPrefs.loadRules(app)
        assertEquals(original, merged[0])
        assertNotEquals(original.id, merged[1].id)
        assertFalse(merged[1].enabled)
        assertEquals(remote, merged[1].copy(id = remote.id, enabled = true, updatedAt = remote.updatedAt))
        assertEquals(listOf("Local Empty", "Remote Empty", "Remote Group"), AppPrefs.groups(app))

        preview().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        awaitRestore("已替换")
        assertEquals(remote, AppPrefs.loadRules(app).single().copy(updatedAt = remote.updatedAt))
        assertEquals(listOf("Remote Empty", "Remote Group"), AppPrefs.groups(app))
        assertEquals(merged, LocalBackup.readPrevious(app).rules)
        controller.pause().stop().destroy()
    }

    @Test
    fun automaticBackupRecreatesANonPersistedPeriodicNetworkJobAfterReopening() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        assertFalse(AutomaticBackup.enabled(app))
        WebDavPreferences(app).save(WebDavConfig("https://example.org/backup/"))
        AutomaticBackup.setEnabled(app, true)
        val job = scheduler.allPendingJobs.single()
        assertTrue(job.isPeriodic)
        assertFalse(job.isPersisted)
        assertNotNull(job.requiredNetwork)
        scheduler.cancelAll()
        AutomaticBackup.ensureScheduled(app)
        assertEquals(job.id, scheduler.allPendingJobs.single().id)
        AutomaticBackup.setEnabled(app, false)
        assertTrue(scheduler.allPendingJobs.isEmpty())
    }
}
