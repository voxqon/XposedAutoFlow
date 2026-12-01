package com.github.voxqon.xposed.autoflow.engine

import android.util.AtomicFile
import com.github.voxqon.xposed.autoflow.model.ChinaHoliday
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.TriggerSchedule
import com.github.voxqon.xposed.autoflow.util.XLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal object TimerSchedule {
    data class Occurrence(val key: Long, val instant: Long, val delayed: Boolean)

    private fun minute(condition: Condition): Int? {
        val parts = condition.param?.split(':')?.takeIf { it.size == 2 } ?: return null
        val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
        val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        return hour * 60 + minute
    }

    private fun allows(condition: Condition, date: LocalDate) = when (condition.param2?.lowercase(java.util.Locale.ROOT)) {
        "wd" -> date.dayOfWeek.value <= 5
        "we" -> date.dayOfWeek.value >= 6
        "workday" -> ChinaHoliday.isWorkday(date)
        "holiday" -> !ChinaHoliday.isWorkday(date)
        else -> true
    }

    private fun times(date: LocalDate, minute: Int, zone: ZoneId): List<Long> {
        val time = date.atTime(minute / 60, minute % 60)
        // A clock change can omit a minute or produce it twice. Both offsets share one plan key.
        return zone.rules.getValidOffsets(time).map { time.toInstant(it).toEpochMilli() }
    }

    fun recent(condition: Condition, wall: Long, catchUpMinutes: Int, notBefore: Long, rule: Rule? = null,
        zone: ZoneId = ZoneId.systemDefault()): Occurrence? {
        val minute = minute(condition) ?: return null
        val today = Instant.ofEpochMilli(wall).atZone(zone).toLocalDate()
        val window = maxOf(59_999L, catchUpMinutes * 60_000L)
        return listOf(today, today.minusDays(1)).asSequence().filter { allows(condition, it) }
            .flatMap { date ->
                times(date, minute, zone).asSequence().filter { time ->
                    time >= notBefore && wall - time in 0..window &&
                        (rule == null || TriggerSchedule.allowsAtMillis(rule.scheduleMode, rule.allowedDaysMask, time, zone))
                }.map { Occurrence(date.toEpochDay() * 1440 + minute, it, wall - it >= 60_000L) }
            }.maxByOrNull { it.instant }
    }

    fun next(condition: Condition, wall: Long, rule: Rule?, zone: ZoneId): Long? {
        val minute = minute(condition) ?: return null
        val today = Instant.ofEpochMilli(wall).atZone(zone).toLocalDate()
        return (0L..32L).asSequence().map(today::plusDays).filter { allows(condition, it) }
            .flatMap { times(it, minute, zone).asSequence().sorted() }
            .firstOrNull {
                it > wall && (rule == null || TriggerSchedule.allowsAtMillis(rule.scheduleMode, rule.allowedDaysMask, it, zone))
            }
    }

    fun nextBoundary(minute: Int, wall: Long, zone: ZoneId): Long? {
        val today = Instant.ofEpochMilli(wall).atZone(zone).toLocalDate()
        return (0L..2L).asSequence().map(today::plusDays).flatMap { date ->
            val time = date.atTime(minute / 60, minute % 60)
            times(date, minute, zone).ifEmpty {
                listOfNotNull(zone.rules.getTransition(time)?.instant?.toEpochMilli())
            }.asSequence().sorted()
        }.firstOrNull { it > wall }
    }
}

internal class TimerHistory {
    private var file: AtomicFile? = null
    private val byRule = mutableMapOf<String, MutableSet<Long>>()

    fun load(directory: File) {
        val source = AtomicFile(File(directory, "timer-occurrences.json"))
        file = source
        if (!source.baseFile.exists()) return
        runCatching {
            val data = JSONObject(source.readFully().toString(Charsets.UTF_8))
            data.keys().forEach { id ->
                val values = data.getJSONArray(id)
                byRule[id] = (0 until values.length()).map(values::getLong).toMutableSet()
            }
        }.onFailure { XLog.w("timer history could not be read: ${it.message}") }
    }

    fun contains(ruleId: String, key: Long) = byRule[ruleId]?.contains(key) == true

    fun consume(ruleId: String, keys: Collection<Long>) {
        if (keys.isEmpty()) return
        val history = byRule.getOrPut(ruleId) { linkedSetOf() }
        if (!history.addAll(keys)) return
        // Keep a year of daily plans even when the clock goes backward.
        val cutoff = history.maxOrNull()!! - 370L * 1440
        history.removeAll { it < cutoff }
        if (byRule.size > 2000) {
            val oldest = byRule.entries.filter { it.key != ruleId }.minByOrNull { it.value.maxOrNull() ?: Long.MIN_VALUE }
            if (oldest != null) byRule.remove(oldest.key)
        }
        persist()
    }

    private fun persist() {
        val target = file ?: return
        runCatching {
            val json = JSONObject()
            byRule.forEach { (id, values) -> json.put(id, JSONArray(values)) }
            val output = target.startWrite()
            try {
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                target.finishWrite(output)
            } catch (e: Exception) {
                target.failWrite(output)
                throw e
            }
        }.onFailure { XLog.w("timer history is memory-only: ${it.message}") }
    }
}
