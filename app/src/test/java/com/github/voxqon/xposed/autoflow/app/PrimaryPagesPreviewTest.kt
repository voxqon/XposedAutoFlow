package com.github.voxqon.xposed.autoflow.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import com.github.voxqon.xposed.autoflow.R
import com.github.voxqon.xposed.autoflow.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.appcompat.app.AppCompatDelegate
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PrimaryPagesPreviewTest {
    @Test
    fun rendersPrimaryPagesAndAnEditableTemplate() {
        val app = RuntimeEnvironment.getApplication()
        val rule = RuleTemplates.draft(6)!!.copy(
            id = "preview-scanner", conditions = listOf(Condition(ConditionType.APP_FOREGROUND, "com.example.scanner")),
            exitConditions = listOf(Condition(ConditionType.APP_LEFT, "com.example.scanner")),
        )
        AppPrefs.saveRules(app, listOf(rule))
        AppPrefs.editTasks(app) { it.add(AutomationTask("preview-drive", "驾车模式", listOf(
            Action(ActionType.LOCATION, "on"), Action(ActionType.HOTSPOT, "on"),
            Action(ActionType.MEDIA_VOLUME, "45"),
        ), 1L)) }
        val output = File("build/reports/page-previews").apply { mkdirs() }
        render(MainActivity::class.java, "01-rules", output, R.id.btnNewRule)
        render(TasksActivity::class.java, "02-tasks", output, R.id.newTask)
        render(ExecutionLogsActivity::class.java, "03-logs", output, R.id.bottomNav)
        render(SettingsActivity::class.java, "04-settings", output, R.id.bottomNav)
        render(EditorActivity::class.java, "05-editor", output, R.id.btnSave,
            Intent(app, EditorActivity::class.java).putExtra("rule_id", rule.id))
    }

    @Test
    fun primaryControlsRemainReachableAcrossWidthAndFontChanges() {
        val app = RuntimeEnvironment.getApplication()
        val output = File("build/reports/page-previews").apply { mkdirs() }
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        val originalScale = RuntimeEnvironment.getFontScale()
        data class Viewport(val width: Int, val height: Int, val scale: Float, val night: Boolean, val floating: Boolean)
        val samples = listOf(
            Viewport(320, 568, 2f, true, false),
            Viewport(411, 820, 1.3f, false, true),
            Viewport(600, 420, 1f, true, true),
        )
        try {
            samples.forEach { (width, height, scale, night, floating) ->
                RuntimeEnvironment.setQualifiers("zh-rCN-w${width}dp-h${height}dp-mdpi")
                RuntimeEnvironment.setFontScale(scale)
                AppPrefs.setNightMode(app, if (night) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO)
                AppPrefs.setFloatingBottomBar(app, floating)
                AppPrefs.saveRules(app, List(100) { index ->
                    RuleTemplates.draft(6)!!.copy(id = "preview-$index",
                        name = "非常长的规则名称，用于核对列表换行和开关点击区域 ${index + 1}")
                })
                render(MainActivity::class.java, "rules-$width", output, R.id.btnNewRule, width = width, height = height)
                render(EditorActivity::class.java, "editor-$width", output, R.id.btnSave,
                    Intent(app, EditorActivity::class.java).putExtra("rule_id", "preview-0"), width, height)
            }
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            RuntimeEnvironment.setFontScale(originalScale)
            AppPrefs.setNightMode(app, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
    }

    private fun <T : Activity> render(type: Class<T>, file: String, output: File, primary: Int,
                                      intent: Intent? = null, width: Int = 360, height: Int = 800) {
        val controller = if (intent == null) Robolectric.buildActivity(type) else Robolectric.buildActivity(type, intent)
        val activity = controller.setup().get()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val root = activity.findViewById<View>(android.R.id.content)
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            val action = activity.findViewById<View>(primary)
            assertEquals(View.VISIBLE, action.visibility)
            assertTrue("$file primary control must fit", action.width > 0 && action.height > 0)
            val actionPos = IntArray(2).also(action::getLocationInWindow)
            val rootPos = IntArray(2).also(root::getLocationInWindow)
            assertTrue("$file primary control clipped",
                actionPos[0] >= rootPos[0] && actionPos[0] + action.width <= rootPos[0] + width &&
                    actionPos[1] >= rootPos[1] && actionPos[1] + action.height <= rootPos[1] + height)
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            File(output, "$file.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
