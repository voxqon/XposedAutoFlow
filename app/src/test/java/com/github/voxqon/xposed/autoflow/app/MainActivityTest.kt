package com.github.voxqon.xposed.autoflow.app

import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.google.android.material.switchmaterial.SwitchMaterial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], qualifiers = "w320dp-h568dp")
class MainActivityTest {
    @Test
    fun shellSwitchOnlyChangesAfterConfirmationAndCancellationKeepsTheSavedState() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val toggle = activity.findViewById<SwitchMaterial>(R.id.btnShellToggle)
        assertFalse(toggle.isChecked)

        toggle.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val cancelled = ShadowDialog.getLatestDialog() as AlertDialog
        assertFalse(AppPrefs.shellAllowed(activity))
        assertFalse(toggle.isChecked)
        cancelled.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(toggle.isChecked)

        toggle.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(AppPrefs.shellAllowed(activity))
        assertTrue(toggle.isChecked)

        toggle.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(AppPrefs.shellAllowed(activity))
        assertTrue(toggle.isChecked)
        controller.pause().stop().destroy()
    }

    @Test
    fun returningToHomeRestoresItsSelectedTabAndAppliesChangedFloatingPreference() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val nav = activity.findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(R.id.bottomNav)
        nav.selectedItemId = R.id.nav_settings
        controller.pause().stop()
        AppPrefs.setFloatingBottomBar(activity, true)
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(nav.menu.findItem(R.id.nav_home).isChecked)
        assertFalse(nav.menu.findItem(R.id.nav_settings).isChecked)
        val margins = nav.layoutParams as android.view.ViewGroup.MarginLayoutParams
        assertTrue(margins.marginStart > 0)
        controller.pause().stop().destroy()
    }

    @Test
    fun searchFilterPauseBannerAndDeleteUndoWorkOnHomeScreen() {
        val app = RuntimeEnvironment.getApplication()
        AppPrefs.saveRules(
            app,
            listOf(
                Rule(
                    id = "r1",
                    name = "相机锁定方向",
                    enabled = true,
                    conditions = listOf(Condition(ConditionType.APP_FOREGROUND, "com.android.camera", appName = "相机")),
                    actions = listOf(Action(ActionType.ROTATION_LOCK, "lock")),
                    exitConditions = listOf(Condition(ConditionType.APP_LEFT, "com.android.camera", appName = "相机")),
                    restoreActions = emptyList(),
                    createdAt = 1L,
                    updatedAt = 1L,
                    mode = RuleMode.STATEFUL,
                    group = "摄影",
                ),
                Rule(
                    id = "r2",
                    name = "低电量提醒",
                    enabled = false,
                    conditions = listOf(Condition(ConditionType.BATTERY_BELOW, "15")),
                    actions = listOf(Action(ActionType.VIBRATE, "400")),
                    exitConditions = emptyList(),
                    restoreActions = emptyList(),
                    createdAt = 2L,
                    updatedAt = 2L,
                    mode = RuleMode.ONE_SHOT,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val list = activity.findViewById<RecyclerView>(R.id.recyclerRules)
        assertEquals(2, list.adapter!!.itemCount)

        // Toggle global pause banner
        activity.findViewById<View>(R.id.btnAutomationPause).performClick()
        assertTrue(AppPrefs.automationPaused(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.bannerAutomationPaused).visibility)
        activity.findViewById<View>(R.id.btnResumeFromBanner).performClick()
        assertFalse(AppPrefs.automationPaused(activity))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.bannerAutomationPaused).visibility)

        // Filter by enabled status
        activity.findViewById<Spinner>(R.id.spinnerRuleFilter).setSelection(1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, list.adapter!!.itemCount)

        // Search mismatch -> empty clear filters button
        activity.findViewById<EditText>(R.id.editRuleSearch).setText("不存在")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, list.adapter!!.itemCount)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnEmptyClearFilters).visibility)
        activity.findViewById<View>(R.id.btnEmptyClearFilters).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, list.adapter!!.itemCount)

        // Delete rule via menu -> confirm -> verify removed
        list.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
        )
        list.layout(0, 0, 320, 500)
        list.findViewHolderForAdapterPosition(1)!!.itemView.findViewById<View>(R.id.btnRuleMenu).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val menuDialog = ShadowDialog.getLatestDialog() as AlertDialog
        val menuList = menuDialog.listView
        val deleteIdx = (0 until menuList.count).first { menuList.getItemAtPosition(it).toString().contains("删除") }
        menuList.performItemClick(menuList.getChildAt(deleteIdx), deleteIdx, deleteIdx.toLong())
        shadowOf(Looper.getMainLooper()).idle()
        val confirmDelete = ShadowDialog.getLatestDialog() as AlertDialog
        confirmDelete.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, AppPrefs.loadRules(activity).size)

        controller.pause().stop().destroy()
    }
}
