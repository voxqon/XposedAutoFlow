package com.github.voxqon.xposed.autoflow.app

import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.ExecutionLog
import com.github.voxqon.xposed.autoflow.model.ExecutionStatus
import com.github.voxqon.xposed.autoflow.model.ExecutionStep
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.store.ExecutionLogStore
import com.google.android.material.chip.Chip
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class ExecutionLogsAndDiagnosticsTest {

    @Test
    fun statusChipsFilterLogsShowDetailsAndEmptyFilterOffersClear() {
        val app = RuntimeEnvironment.getApplication()
        val store = ExecutionLogStore.get(app)
        store.append(
            ExecutionLog(
                ruleId = "r1",
                ruleName = "成功规则",
                phase = "触发执行",
                reason = "screen_on",
                steps = listOf(ExecutionStep("开启 Wi-Fi", ExecutionStatus.SUCCESS, "已完成")),
            ),
        )
        store.append(
            ExecutionLog(
                ruleId = "r2",
                ruleName = "失败规则",
                phase = "触发执行",
                reason = "shell",
                steps = listOf(ExecutionStep("执行 Shell", ExecutionStatus.FAILED, "权限拒绝")),
            ),
        )

        val controller = Robolectric.buildActivity(ExecutionLogsActivity::class.java).setup()
        val activity = controller.get()
        val list = activity.findViewById<RecyclerView>(R.id.recyclerLogs)
        fun waitForCount(expected: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (list.adapter?.itemCount != expected && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(expected, list.adapter!!.itemCount)
        }
        waitForCount(2)

        // Filter by FAILED
        activity.findViewById<Chip>(R.id.chipStatusFailed).performClick()
        waitForCount(1)

        // Click filtered item -> opens structured detail dialog
        list.measure(
            View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        list.layout(0, 0, 360, 400)
        list.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val detail = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("权限拒绝", (detail.findViewById<LinearLayout>(R.id.boxLogSteps)!!.getChildAt(0) as LinearLayout).let {
            (it.getChildAt(1) as TextView).text.toString()
        })
        detail.dismiss()

        // Filter by SKIPPED -> 0 matches, clear button appears and resets filter
        activity.findViewById<Chip>(R.id.chipStatusSkipped).performClick()
        waitForCount(0)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.layoutLogsEmpty).visibility)
        val clearBtn = activity.findViewById<View>(R.id.btnLogsEmptyAction)
        assertEquals(View.VISIBLE, clearBtn.visibility)
        clearBtn.performClick()
        waitForCount(2)

        controller.pause().stop().destroy()
    }

    @Test
    fun disabledLoggingShowsDisabledStateInsteadOfGenericEmpty() {
        val app = RuntimeEnvironment.getApplication()
        ExecutionLogStore.get(app).setLimit(0)
        val controller = Robolectric.buildActivity(ExecutionLogsActivity::class.java).setup()
        val activity = controller.get()
        val emptyTitle = activity.findViewById<TextView>(R.id.textLogsEmpty)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (activity.findViewById<View>(R.id.layoutLogsEmpty).visibility != View.VISIBLE && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(activity.getString(R.string.logs_disabled), emptyTitle.text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnLogsEmptyAction).visibility)
        controller.pause().stop().destroy()
    }

    @Test
    fun diagnosticsReportUnknownWhenMissingOrStaleAndExactPhaseWhenFresh() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val rule = Rule(
            id = "diag-1",
            name = "诊断规则",
            enabled = true,
            conditions = listOf(Condition(ConditionType.SCREEN_ON)),
            actions = listOf(Action(ActionType.WIFI, "on")),
            exitConditions = listOf(Condition(ConditionType.SCREEN_OFF)),
            restoreActions = emptyList(),
            createdAt = 10L,
            updatedAt = 20L,
        )

        // Fresh snapshot
        val payload = JSONObject()
            .put("elapsed", SystemClock.elapsedRealtime())
            .put("wall", System.currentTimeMillis())
            .put("location", true)
            .put(
                "rules",
                JSONArray().put(
                    JSONObject()
                        .put("id", "diag-1")
                        .put("updated", 20L)
                        .put("phase", "exit")
                        .put("date", true)
                        .put("cooldown", 0L)
                        .put("matched", false)
                        .put("conditions", JSONArray().put(true)),
                ),
            )
        DiagnosticsUi.receive(payload.toString())
        assertTrue(DiagnosticsUi.isEngineFresh())
        assertEquals("等待退出", DiagnosticsUi.rulePhaseLabel(rule))

        DiagnosticsUi.rule(activity, rule)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.findViewById<TextView>(R.id.diagHeadlineBadge)!!.text.contains("等待退出"))
        dialog.dismiss()

        // Stale snapshot must become unknown
        DiagnosticsUi.receive(payload.put("elapsed", -1_000_000L).toString())
        assertEquals(null, DiagnosticsUi.rulePhaseLabel(rule))
        controller.pause().stop().destroy()
    }
}
