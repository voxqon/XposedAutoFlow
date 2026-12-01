package com.github.voxqon.xposed.autoflow.app

import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.google.android.material.slider.Slider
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
class EditorFlowAndValidationTest {

    @Test
    fun oneShotVsStatefulVisibilityAndTimeRangeWarningAreAccurate() {
        val controller = Robolectric.buildActivity(EditorActivity::class.java).setup()
        val activity = controller.get()

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cardOneShotExitNotice).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cardExitConditions).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cardRestoreActions).visibility)

        activity.findViewById<View>(R.id.btnSwitchToStateful).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(RuleMode.STATEFUL.ordinal, activity.findViewById<Spinner>(R.id.spinnerRuleMode).selectedItemPosition)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cardOneShotExitNotice).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cardExitConditions).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cardRestoreActions).visibility)

        activity.findViewById<View>(R.id.btnAddCondition).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.selectCondition(ConditionType.TIME_RANGE)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val warning = activity.findViewById<TextView>(R.id.textSummaryWarning)
        assertEquals(View.VISIBLE, warning.visibility)
        assertTrue(warning.text.contains("不会在时段结束时自动退出"))
        controller.pause().stop().destroy()
    }

    @Test
    fun volumeSliderPresetsAndInlineActionReorderingPersistCorrectly() {
        val controller = Robolectric.buildActivity(EditorActivity::class.java).setup()
        val activity = controller.get()

        // Add media volume action via slider/text sync
        activity.findViewById<View>(R.id.btnAddAction).performClick()
        val volumeDialog = ShadowDialog.getLatestDialog() as AlertDialog
        volumeDialog.findViewById<Spinner>(R.id.dialogSpinner)!!.setSelection(ActionType.MEDIA_VOLUME.ordinal)
        shadowOf(Looper.getMainLooper()).idle()
        val slider = volumeDialog.findViewById<Slider>(R.id.dialogQuickSlider)!!
        assertEquals(View.VISIBLE, slider.visibility)
        volumeDialog.findViewById<EditText>(R.id.dialogParam1)!!.setText("45")
        assertEquals(45f, slider.value, 0.01f)
        volumeDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

        // Add vibrate action
        activity.findViewById<View>(R.id.btnAddAction).performClick()
        val vibDialog = ShadowDialog.getLatestDialog() as AlertDialog
        vibDialog.findViewById<Spinner>(R.id.dialogSpinner)!!.setSelection(ActionType.VIBRATE.ordinal)
        shadowOf(Looper.getMainLooper()).idle()
        vibDialog.findViewById<EditText>(R.id.dialogParam1)!!.setText("300")
        vibDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

        // Move second action up using inline button
        val boxActions = activity.findViewById<LinearLayout>(R.id.boxActions)
        assertEquals(2, boxActions.childCount)
        boxActions.getChildAt(1).findViewById<View>(R.id.btnMoveUp).performClick()

        // Add condition and save
        activity.findViewById<View>(R.id.btnAddCondition).performClick()
        val condDialog = ShadowDialog.getLatestDialog() as AlertDialog
        condDialog.selectCondition(ConditionType.SCREEN_ON)
        condDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        activity.findViewById<View>(R.id.btnSave).performClick()

        val saved = AppPrefs.loadRules(activity).single()
        assertEquals(listOf(ActionType.VIBRATE, ActionType.MEDIA_VOLUME), saved.actions.map { it.type })
        assertEquals("45", saved.actions[1].param)
        controller.pause().stop().destroy()
    }

    @Test
    fun branchActionAndGroupSelectionSaveAndUnsavedBackPromptsConfirmation() {
        val app = RuntimeEnvironment.getApplication()
        AppPrefs.editRuleSet(app) { _, groups -> groups.add("出行") }

        val controller = Robolectric.buildActivity(EditorActivity::class.java).setup()
        val activity = controller.get()

        // Unmodified back closes immediately without dialog
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()

        // Now modify rule and test unsaved back prompt + branch dialog + group persistence
        val c2 = Robolectric.buildActivity(EditorActivity::class.java).setup()
        val a2 = c2.get()
        a2.findViewById<EditText>(R.id.editRuleName).setText("分支规则")
        a2.findViewById<Spinner>(R.id.spinnerRuleGroup).setSelection(1)

        a2.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        val unsavedDialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(unsavedDialog.isShowing)
        unsavedDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertFalse(a2.isFinishing)

        // Add condition
        a2.findViewById<View>(R.id.btnAddCondition).performClick()
        val cond = ShadowDialog.getLatestDialog() as AlertDialog
        cond.selectCondition(ConditionType.SCREEN_ON)
        cond.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

        // Add IF_ELSE branch action
        a2.findViewById<View>(R.id.btnAddAction).performClick()
        val act = ShadowDialog.getLatestDialog() as AlertDialog
        act.findViewById<Spinner>(R.id.dialogSpinner)!!.setSelection(ActionType.IF_ELSE.ordinal)
        shadowOf(Looper.getMainLooper()).idle()
        act.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val branchDialog = ShadowDialog.getLatestDialog() as AlertDialog
        branchDialog.findViewById<View>(R.id.btnBranchCondition)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val branchCond = ShadowDialog.getLatestDialog() as AlertDialog
        branchCond.selectCondition(ConditionType.CHARGER_CONNECTED)
        branchCond.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        branchDialog.findViewById<View>(R.id.btnAddBranchTrue)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val branchTrueAct = ShadowDialog.getLatestDialog() as AlertDialog
        branchTrueAct.findViewById<Spinner>(R.id.dialogSpinner)!!.setSelection(ActionType.WIFI.ordinal)
        shadowOf(Looper.getMainLooper()).idle()
        branchTrueAct.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        branchDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val rowSub = a2.findViewById<LinearLayout>(R.id.boxActions).getChildAt(0)
            .findViewById<TextView>(R.id.textItemSubDetail)
        assertEquals(View.VISIBLE, rowSub.visibility)
        assertTrue(rowSub.text.contains("如果满足"))

        a2.findViewById<View>(R.id.btnSave).performClick()
        val saved = AppPrefs.loadRules(a2).single()
        assertEquals("出行", saved.group)
        assertEquals(ActionType.IF_ELSE, saved.actions.single().type)
        assertEquals(ConditionType.CHARGER_CONNECTED, saved.actions.single().branch!!.condition.type)
        c2.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-night")
    fun landscapeNightWithLargeFontRendersExistingRuleCleanly() {
        RuntimeEnvironment.setFontScale(1.5f)
        val app = RuntimeEnvironment.getApplication()
        AppPrefs.saveRules(
            app,
            listOf(
                Rule(
                    id = "r1",
                    name = "长字体横屏规则",
                    enabled = true,
                    conditions = listOf(Condition(ConditionType.SCREEN_ON)),
                    actions = listOf(Action(ActionType.WIFI, "on")),
                    exitConditions = listOf(Condition(ConditionType.SCREEN_OFF)),
                    restoreActions = emptyList(),
                    createdAt = 1L,
                    updatedAt = 1L,
                    cooldownSeconds = 120L,
                    mode = RuleMode.STATEFUL,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(
            EditorActivity::class.java,
            Intent(app, EditorActivity::class.java).putExtra("rule_id", "r1"),
        ).setup()
        val activity = controller.get()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.boxAdvancedOptions).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.textSummaryTrigger).text.contains("亮屏"))
        controller.pause().stop().destroy()
    }
}
