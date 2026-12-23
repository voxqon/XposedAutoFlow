package com.github.voxqon.xposed.autoflow.engine

import android.provider.Settings
import com.github.voxqon.xposed.autoflow.engine.ScreenSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class ScreenSettingsTest {
    @Test
    fun brightnessConversionClampsToTheAndroidRange() {
        assertEquals(0, ScreenSettings.toRaw(0))
        assertEquals(255, ScreenSettings.toRaw(100))
        assertEquals(100, ScreenSettings.toPercent(255))
        assertEquals(50, ScreenSettings.toPercent(128))
        assertEquals(0, ScreenSettings.toPercent(-1))
        assertEquals(100, ScreenSettings.toPercent(300))
    }

    @Test
    fun settingCallsReportOnlyValuesConfirmedByReadBack() {
        val context = RuntimeEnvironment.getApplication()
        val resolver = context.contentResolver
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)

        val brightness = ScreenSettings.setBrightnessPercent(context, 20)
        assertTrue(brightness.applied)
        assertEquals(20, brightness.actual)
        assertFalse(ScreenSettings.read(context).automaticBrightness!!)

        val mode = ScreenSettings.setAutomaticBrightness(context, true)
        assertTrue(mode.applied)
        assertEquals(true, mode.actual)

        val timeout = ScreenSettings.setScreenOffTimeout(context, 30_000)
        assertTrue(timeout.applied)
        assertEquals(30_000L, timeout.actual)
    }

    @Test
    fun timeoutAndAwakeLeaseAreBounded() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(runCatching { ScreenSettings.setScreenOffTimeout(context, 1) }.isFailure)
        assertTrue(runCatching { ScreenSettings.acquireAwakeLease(context, "run-1", 0) }.isFailure)
        ScreenSettings.releaseAllAwakeLeases()
    }
}
