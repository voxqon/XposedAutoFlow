package com.github.voxqon.xposed.autoflow.app

import com.github.voxqon.xposed.autoflow.model.ChinaHoliday
import com.github.voxqon.xposed.autoflow.model.HolidayData
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HolidayUpdatesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val next = LocalDate.parse("2026-11-06")

    @After fun clear() { ChinaHoliday.initialize(app) }

    private fun asset(year: Int) = HolidayData.read(app.assets.open("holiday_cn/$year.json"))

    private fun changed(year: Int): String = JSONObject(asset(year)).apply {
        val first = getJSONArray("days").getJSONObject(0)
        // Keep the original coverage, but change a date within an already multi-day holiday.
        val days = getJSONArray("days")
        val change = (1 until days.length()).map(days::getJSONObject).first {
            it.getString("name") == "春节" && it.getBoolean("isOffDay")
        }
        assertNotEquals(change.getString("date"), first.getString("date"))
        change.put("isOffDay", false)
    }.toString()

    @Test fun bundledYearsRemainValidAndUncoveredYearsUseOrdinaryWeekends() {
        HolidayUpdates.initialize(app)
        for (year in 2025..2027) assertTrue("$year missing", ChinaHoliday.hasData(year))
        assertFalse(ChinaHoliday.hasData(2070))
        assertTrue(ChinaHoliday.isWorkday(LocalDate.of(2070, 1, 1).with(java.time.DayOfWeek.MONDAY)))
    }

    @Test fun verifiedNewerUpdateSurvivesReinitializeAndInvalidPayloadCannotOverwrite() {
        val raw = changed(2026)
        val bundled = HolidayData.bundled(2026, asset(2026))
        val updated = HolidayData.parse(2026, raw, next)
        val changed = bundled.days.keys.single { bundled.days[it] != updated.days[it] }
        HolidayUpdates.initialize(app)
        assertFalse(ChinaHoliday.isWorkday(changed))
        assertFalse(HolidayUpdates.save(app, 2026, raw, next.minusDays(1)))
        assertTrue(HolidayUpdates.save(app, 2026, raw, next))
        assertFalse(ChinaHoliday.isWorkday(changed))
        ChinaHoliday.invalidate()
        assertTrue(ChinaHoliday.isWorkday(changed))
        assertThrows(IllegalArgumentException::class.java) {
            HolidayUpdates.save(app, 2026, JSONObject(raw).put("days", org.json.JSONArray()).toString(), next.plusDays(1))
        }
        assertFalse(HolidayUpdates.save(app, 2026, asset(2026), next.minusDays(2)))
        HolidayUpdates.initialize(app)
        assertTrue(ChinaHoliday.isWorkday(changed))
        assertEquals(updated, HolidayData.updated(2026, requireNotNull(HolidayUpdates.read(app, 2026))))
        assertFalse(updated.canReplace(bundled.copy(release = null)))
    }

    @Test fun crossYearNewYearDayUsesTheNextNoticeWhenTheCurrentYearHasNoEntry() {
        val date = LocalDate.parse("2027-12-31")
        ChinaHoliday.setDataForTest(mapOf(2028 to mapOf(date to true)))
        try { assertFalse(ChinaHoliday.isWorkday(date)) } finally { ChinaHoliday.setDataForTest(null) }
    }

    @Test fun automaticChecksWaitAndBackOff() {
        val day = 86_400_000L
        val first = 100 * day
        assertTrue(HolidayUpdates.due(first, 0, 0, false))
        assertFalse(HolidayUpdates.due(first + day, first, 0, true))
        assertTrue(HolidayUpdates.due(first + 7 * day, first, 0, true))
        assertFalse(HolidayUpdates.due(first + 7 * day, first, 0, false))
        assertTrue(HolidayUpdates.due(first + 30 * day, first, 0, false))
        assertFalse(HolidayUpdates.due(first + 4 * day, first, 4, true))
        assertTrue(HolidayUpdates.due(first + 8 * day, first, 4, true))
    }

    @Test fun failedNetworkLeavesValidCalendarAndSuppressesNextAutomaticRequest() {
        assertTrue(HolidayUpdates.save(app, 2026, changed(2026), next))
        val before = HolidayUpdates.read(app, 2026)
        var requests = 0
        fun check(manual: Boolean) {
            val done = java.util.concurrent.CountDownLatch(1)
            HolidayUpdates.submitCheck(app, manual, {
                requests++
                throw java.io.IOException("test failure")
            }) { done.countDown() }
            val end = System.nanoTime() + 3_000_000_000L
            while (done.count != 0L && System.nanoTime() < end) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(0L, done.count)
        }
        check(true)
        check(false)
        assertEquals(1, requests)
        assertEquals(before, HolidayUpdates.read(app, 2026))
    }
}
