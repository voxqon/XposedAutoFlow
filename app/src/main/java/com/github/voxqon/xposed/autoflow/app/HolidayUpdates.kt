package com.github.voxqon.xposed.autoflow.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import com.github.voxqon.xposed.autoflow.model.ChinaHoliday
import com.github.voxqon.xposed.autoflow.model.HolidayData
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.time.LocalDate
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

internal object HolidayUpdates {
    private val worker = Executors.newSingleThreadExecutor()
    private const val DAY = 86_400_000L
    private const val API = "https://api.github.com/repos/NateScarlet/holiday-cn/releases/latest"
    private const val SOURCE = "https://raw.githubusercontent.com/NateScarlet/holiday-cn"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("holiday_updates", Context.MODE_PRIVATE)
    private fun file(ctx: Context, year: Int) = AtomicFile(File(ctx.filesDir, "holiday-cn-$year.json"))

    @Synchronized fun read(ctx: Context, year: Int): String? = try {
        HolidayData.read(file(ctx, year).openRead())
    } catch (_: java.io.FileNotFoundException) { null }

    @Synchronized internal fun save(ctx: Context, year: Int, raw: String, release: LocalDate): Boolean {
        val candidate = HolidayData.parse(year, raw, release)
        val path = "holiday_cn/$year.json"
        val bundled = try { HolidayData.bundled(year, HolidayData.read(ctx.assets.open(path))) }
            catch (_: java.io.FileNotFoundException) { null }
        val local = read(ctx, year)?.let { runCatching { HolidayData.updated(year, it) }.getOrNull() }
        if (!candidate.canReplace(bundled) || !candidate.canReplace(local)) return false
        val bytes = JSONObject().put("release", release.toString()).put("data", JSONObject(raw))
            .toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= HolidayData.MAX_BYTES)
        val target = file(ctx, year)
        val stream = target.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        check(read(ctx, year)?.toByteArray(Charsets.UTF_8)?.contentEquals(bytes) == true) { "Holiday update was not committed" }
        return true
    }

    internal fun due(now: Long, last: Long, failures: Int, missing: Boolean): Boolean {
        val interval = if (failures > 0) DAY shl (failures - 1).coerceIn(0, 3)
            else if (missing) 7 * DAY else 30 * DAY
        return last <= 0 || now < last || now - last >= interval
    }

    fun initialize(ctx: Context) = ChinaHoliday.initialize(ctx) { read(ctx, it) }

    fun status(ctx: Context, show: (String) -> Unit) = worker.execute {
        initialize(ctx.applicationContext)
        val year = LocalDate.now().year
        val bundledYears = ctx.assets.list("holiday_cn").orEmpty().mapNotNull { it.removeSuffix(".json").toIntOrNull() }
        val localYears = ctx.filesDir.list().orEmpty().mapNotNull {
            Regex("holiday-cn-([0-9]{4})\\.json").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val covered = (bundledYears + localYears).distinct().sorted().filter(ChinaHoliday::hasData)
        val state = prefs(ctx)
        val whenChecked = state.getLong("last", 0L).takeIf { it > 0 }
            ?.let { java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "尚未检查"
        val result = buildString {
            appendLine("已覆盖年份：${covered.joinToString("、").ifEmpty { "无" }}")
            if (year !in covered) appendLine("$year 年无法定安排数据，按普通周末判断。")
            if (year + 1 !in covered) appendLine("${year + 1} 年暂无数据，可能尚未发布。")
            appendLine("上次检查：$whenChecked")
            append(state.getString("result", "等待首次检查"))
        }
        Handler(Looper.getMainLooper()).post { show(result) }
    }

    fun check(ctx: Context, manual: Boolean = false, finished: () -> Unit = {}) =
        submitCheck(ctx, manual, ::fetch, finished)

    internal fun submitCheck(ctx: Context, manual: Boolean, request: (String) -> String?, finished: () -> Unit) = worker.execute {
        val app = ctx.applicationContext
        initialize(app)
        val prefs = prefs(app)
        val now = System.currentTimeMillis()
        val year = LocalDate.now().year
        val missing = !ChinaHoliday.hasData(year) || !ChinaHoliday.hasData(year + 1)
        val failures = prefs.getInt("failures", 0)
        if (manual || due(now, prefs.getLong("last", 0L), failures, missing)) {
            var changed = false
            var failed = false
            val results = mutableListOf<String>()
            runCatching {
                val latest = JSONObject(requireNotNull(request(API)))
                require(!latest.getBoolean("draft") && !latest.getBoolean("prerelease"))
                val tag = latest.getString("tag_name")
                require(Regex("20[0-9]{2}\\.[0-9]{2}\\.[0-9]{2}").matches(tag))
                val release = LocalDate.parse(tag.replace('.', '-'))
                for (target in year..year + 1) {
                    results += "$target 年：" + runCatching {
                        val raw = request("$SOURCE/$tag/$target.json")
                        when {
                            raw == null -> "上游发行版暂无数据"
                            save(app, target, raw, release) -> { changed = true; "已更新" }
                            else -> "版本未更新或覆盖不足，保留已有数据"
                        }
                    }.getOrElse { failed = true; "获取或校验失败，保留已有数据" }
                }
            }.onFailure { failed = true; results += "无法检查上游发行版，保留已有数据" }
            prefs.edit().putLong("last", now).putInt("failures", if (failed) (failures + 1).coerceAtMost(4) else 0)
                .putString("result", results.joinToString("\n")).apply()
            if (changed) {
                ChinaHoliday.invalidate()
                runCatching { app.contentResolver.notifyChange(RuleConfigContract.HOLIDAYS_URI, null) }
            }
        }
        Handler(Looper.getMainLooper()).post { finished() }
    }

    private fun fetch(url: String): String? {
        val connection = URL(url).openConnection() as HttpsURLConnection
        connection.connectTimeout = 7_000
        connection.readTimeout = 7_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent", "XposedAutoFlow")
        return try {
            when (connection.responseCode) {
                200 -> HolidayData.read(connection.inputStream)
                404 -> null
                else -> error("Holiday source request failed")
            }
        } finally { connection.disconnect() }
    }
}
