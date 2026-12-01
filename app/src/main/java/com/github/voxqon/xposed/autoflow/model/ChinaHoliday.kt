package com.github.voxqon.xposed.autoflow.model

import android.content.Context
import android.os.SystemClock
import java.time.LocalDate
import java.util.zip.ZipFile

/** Offline-only calendar, shared by the app and system_server. */
object ChinaHoliday {
    private val lock = Any()
    private var context: Context? = null
    private var moduleApk: String? = null
    private var readLocal: ((Int) -> String?)? = null
    private data class Cached(val data: HolidayData?, val at: Long)
    private val cache = LinkedHashMap<Int, Cached>()
    private var testData: Map<Int, Map<LocalDate, Boolean>>? = null

    fun initialize(ctx: Context, local: ((Int) -> String?)? = null) = synchronized(lock) {
        context = ctx.applicationContext ?: ctx
        readLocal = local
        cache.clear()
    }

    fun setModuleApk(path: String?) = synchronized(lock) { moduleApk = path; cache.clear() }

    fun invalidate() = synchronized(lock) { cache.clear() }

    fun setDataForTest(data: Map<Int, Map<LocalDate, Boolean>>?) = synchronized(lock) {
        testData = data
        cache.clear()
    }

    fun hasData(year: Int): Boolean = synchronized(lock) { days(year) != null }

    fun isWorkday(date: LocalDate): Boolean = synchronized(lock) {
        val off = days(date.year)?.get(date) ?: (if (date.monthValue == 12 && date.dayOfMonth >= 29)
            days(date.year + 1)?.get(date) else null)
        !(off ?: (date.dayOfWeek.value >= 6))
    }

    private fun days(year: Int): Map<LocalDate, Boolean>? {
        testData?.let { return it[year] }
        val now = if (readLocal == null) 0L else SystemClock.elapsedRealtime()
        cache[year]?.takeIf { now - it.at in 0 until 5 * 60_000L }?.let { return it.data?.days }
        val builtIn = bundled(year)
        val localRead = runCatching { readLocal?.invoke(year) }
        val updated = localRead.getOrNull()?.let { runCatching { HolidayData.updated(year, it) }.getOrNull() }
        val previous = cache[year]?.data
        val selected = when {
            updated != null && updated.canReplace(builtIn) -> updated
            localRead.isFailure && previous != null && previous.canReplace(builtIn) -> previous
            else -> builtIn
        }
        if (cache.size >= 12 && year !in cache) cache.remove(cache.keys.first())
        cache[year] = Cached(selected, now)
        return selected?.days
    }

    private fun bundled(year: Int): HolidayData? {
        val entry = "holiday_cn/$year.json"
        return context?.let { ctx -> runCatching { HolidayData.bundled(year, HolidayData.read(ctx.assets.open(entry))) }.getOrNull() }
            ?: moduleApk?.let { path -> runCatching {
                ZipFile(path).use { zip ->
                    HolidayData.bundled(year, HolidayData.read(zip.getInputStream(requireNotNull(zip.getEntry("assets/$entry")))))
                }
            }.getOrNull() }
    }
}
