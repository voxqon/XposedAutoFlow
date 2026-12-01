package com.github.voxqon.xposed.autoflow.model

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.LocalDate

/** A full holiday-cn release document, not a partial calendar or HTTP cache timestamp. */
internal data class HolidayData(val release: LocalDate?, val days: Map<LocalDate, Boolean>) {
    fun canReplace(older: HolidayData?): Boolean = older == null ||
        (release != null && older.release != null && release.isAfter(older.release) &&
            days.keys.containsAll(older.days.keys))

    companion object {
        const val MAX_BYTES = 64 * 1024
        // These three bundled files were compared to this upstream release (papers and date/flag sets).
        // Update the per-year baseline only after verifying replacement assets against their release.
        private val bundledFingerprints = mapOf(
            2025 to "33e3023d3af27e158d31196a3cc5096aa089ecd5cd33280fb0b92cd9c9d180c9",
            2026 to "0dcfd8004351e132ce15e8444de4df123265b3f490f7e2f8346631122cb5b709",
            2027 to "1dec7120abb4c328cc88bf596ac5ef448b5d674c1840fa244b2da4a303c1bb9d",
        )
        private val officialPaper = Regex("https://www[.]gov[.]cn/(?:zhengce/|zhengceku/)[A-Za-z0-9/_-]+[.]htm")
        private val festivals = setOf("元旦", "春节", "清明节", "劳动节", "端午节", "中秋节", "国庆节")

        fun bundled(year: Int, json: String): HolidayData {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(json.removePrefix("\uFEFF").replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            val release = if (bundledFingerprints[year] == digest) LocalDate.parse("2026-11-05") else null
            return parse(year, json, release)
        }

        fun updated(year: Int, envelope: String): HolidayData {
            val obj = JSONObject(envelope)
            val release = LocalDate.parse(obj.getString("release"))
            return parse(year, obj.getJSONObject("data").toString(), release)
        }

        fun parse(year: Int, json: String, release: LocalDate?): HolidayData {
            require(year in 2000..2199)
            val root = JSONObject(json)
            val rawYear = root.get("year")
            require(rawYear is Number && rawYear.toDouble() == year.toDouble())
            val papers = root.getJSONArray("papers")
            require(papers.length() in 1..16 && (0 until papers.length()).all {
                officialPaper.matches(papers.getString(it))
            })
            val days = root.getJSONArray("days")
            require(days.length() in 7..90)
            val result = LinkedHashMap<LocalDate, Boolean>()
            val covered = HashSet<String>()
            for (i in 0 until days.length()) {
                val day = days.getJSONObject(i)
                val name = day.get("name") as? String ?: error("Invalid holiday name")
                require(name.isNotBlank() && name.length <= 80)
                val date = LocalDate.parse(day.getString("date"))
                // holiday-cn groups by notice year; New Year's Day may include the preceding Dec 31.
                require(date.year == year || (date.year == year - 1 && date.monthValue == 12 &&
                    date.dayOfMonth >= 29 && name == "元旦"))
                val off = day.get("isOffDay") as? Boolean ?: error("Invalid rest-day flag")
                require(result.put(date, off) == null)
                if (off && date.year == year) covered += name.split('、', '，', ',').map(String::trim)
            }
            require(covered.containsAll(festivals)) { "Missing annual holiday coverage" }
            return HolidayData(release, result)
        }

        fun read(input: InputStream): String = input.use {
            val bytes = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val count = it.read(chunk)
                if (count < 0) break
                require(bytes.size() + count <= MAX_BYTES) { "Holiday document exceeds size limit" }
                bytes.write(chunk, 0, count)
            }
            bytes.toString(Charsets.UTF_8.name())
        }
    }
}
