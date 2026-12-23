package com.github.voxqon.xposed.autoflow.app

import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale
import java.util.regex.Pattern

/** Notification text is consumed only by this App-side matcher. Matches contain no title/body. */
internal data class NotificationFilter(
    val ruleId: String,
    val packageName: String? = null,
    val channelId: String? = null,
    val title: String? = null,
    val body: String? = null,
    val operation: Operation = Operation.CONTAINS,
    val ignoreCase: Boolean = true,
    val includeGroupSummary: Boolean = false,
    val suppressSameContentUpdates: Boolean = true,
) {
    enum class Operation { CONTAINS, EXACT, REGEX }
}

internal data class NotificationInput(
    val packageName: String,
    val channelId: String?,
    val title: String?,
    val body: String?,
    val notificationKey: String,
    val lifecycle: Lifecycle = Lifecycle.POSTED,
    val groupSummary: Boolean = false,
    val fromInitialSnapshot: Boolean = false,
)

internal enum class Lifecycle { POSTED, UPDATED, REMOVED }

/** Safe to send across the app/system boundary: it contains only the matched rule and app identity. */
internal data class NotificationMatch(
    val ruleId: String,
    val packageName: String,
    val lifecycle: Lifecycle,
    val occurredAtMillis: Long,
)

internal object NotificationMatcher {
    private const val MAX_FILTER_TEXT = 256
    private const val MAX_NOTIFICATION_TEXT = 4_096
    private const val DEFAULT_MODULE_PACKAGE = "com.github.voxqon.xposed.autoflow"

    data class Validation(val valid: Boolean, val reason: String? = null)

    internal class Compiled internal constructor(
        private val filter: NotificationFilter,
        private val titlePattern: Pattern?,
        private val bodyPattern: Pattern?,
        private val modulePackage: String,
        private val deduper: NotificationUpdateDeduplicator,
    ) {
        fun match(input: NotificationInput, nowMillis: Long): NotificationMatch? {
            if (input.fromInitialSnapshot) {
                if (filter.suppressSameContentUpdates) deduper.remember(filter.ruleId, input, nowMillis)
                return null
            }
            if (input.packageName == modulePackage || input.packageName.length > 255 ||
                input.notificationKey.isBlank() || input.notificationKey.length > 512
            ) return null
            if (!filter.includeGroupSummary && input.groupSummary) return null
            if (!filter.packageName.isNullOrBlank() && input.packageName != filter.packageName) return null
            if (!filter.channelId.isNullOrBlank() && input.channelId != filter.channelId) return null
            if (!matchesText(filter.title, input.title, titlePattern) ||
                !matchesText(filter.body, input.body, bodyPattern)
            ) return null
            if (filter.suppressSameContentUpdates && input.lifecycle != Lifecycle.POSTED &&
                !deduper.shouldEmit(filter.ruleId, input, nowMillis)
            ) return null
            if (filter.suppressSameContentUpdates && input.lifecycle == Lifecycle.POSTED) {
                deduper.remember(filter.ruleId, input, nowMillis)
            }
            return NotificationMatch(filter.ruleId, input.packageName, input.lifecycle, nowMillis)
        }

        private fun matchesText(expected: String?, actual: String?, pattern: Pattern?): Boolean {
            if (expected.isNullOrEmpty()) return true
            if (actual == null || actual.length > MAX_NOTIFICATION_TEXT) return false
            val left = if (filter.ignoreCase) actual.lowercase(Locale.ROOT) else actual
            val right = if (filter.ignoreCase) expected.lowercase(Locale.ROOT) else expected
            return when (filter.operation) {
                NotificationFilter.Operation.CONTAINS -> left.contains(right)
                NotificationFilter.Operation.EXACT -> left == right
                NotificationFilter.Operation.REGEX -> pattern?.matcher(actual)?.find() == true
            }
        }
    }

    fun validate(filter: NotificationFilter): Validation {
        if (filter.ruleId.isBlank() || filter.ruleId.length > 128) return Validation(false, "规则标识无效")
        if ((filter.packageName?.length ?: 0) > 255) return Validation(false, "应用包名过长")
        if ((filter.channelId?.length ?: 0) > MAX_FILTER_TEXT) return Validation(false, "通知渠道筛选过长")
        for ((name, value) in listOf("标题" to filter.title, "正文" to filter.body)) {
            if (value != null && (value.isEmpty() || value.length > MAX_FILTER_TEXT)) {
                return Validation(false, "${name}筛选必须为 1 到 $MAX_FILTER_TEXT 个字符")
            }
            if (value != null && filter.operation == NotificationFilter.Operation.REGEX) {
                safeRegex(value)?.let { return Validation(false, "${name}正则不安全或无效：$it") }
            }
        }
        return Validation(true)
    }

    fun compile(
        filter: NotificationFilter,
        modulePackage: String = DEFAULT_MODULE_PACKAGE,
        deduper: NotificationUpdateDeduplicator = NotificationUpdateDeduplicator(),
    ): Compiled {
        val validation = validate(filter)
        require(validation.valid) { validation.reason ?: "通知筛选无效" }
        val flags = if (filter.ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
        val titlePattern = filter.title?.takeIf { filter.operation == NotificationFilter.Operation.REGEX }
            ?.let { Pattern.compile(it, flags) }
        val bodyPattern = filter.body?.takeIf { filter.operation == NotificationFilter.Operation.REGEX }
            ?.let { Pattern.compile(it, flags) }
        return Compiled(filter, titlePattern, bodyPattern, modulePackage, deduper)
    }

    /**
     * Java's regex engine is backtracking. Keep the supported subset predictable: no groups,
     * alternation, lookaround, or backreferences, and at most one variable repetition.
     */
    private fun safeRegex(pattern: String): String? {
        if (pattern.length > MAX_FILTER_TEXT) return "最多 $MAX_FILTER_TEXT 个字符"
        if ('(' in pattern || ')' in pattern || '|' in pattern) return "不支持分组或 alternation"
        var inClass = false
        var escaped = false
        var variable = 0
        var previousWasQuantifier = false
        var index = 0
        while (index < pattern.length) {
            val ch = pattern[index]
            if (escaped) {
                if (ch.isDigit() || ch == 'k') return "不支持反向引用"
                escaped = false
                previousWasQuantifier = false
                index++
                continue
            }
            when {
                ch == '\\' -> escaped = true
                ch == '[' && !inClass -> inClass = true
                ch == ']' && inClass -> inClass = false
                !inClass && ch in "*+?" -> {
                    if (previousWasQuantifier) return "连续量词无效"
                    variable++
                    previousWasQuantifier = true
                }
                !inClass && ch == '{' -> {
                    val close = pattern.indexOf('}', index + 1)
                    if (close < 0) return "重复范围缺少右花括号"
                    val bounds = pattern.substring(index + 1, close).split(',')
                    val upper = bounds.lastOrNull()?.toIntOrNull()
                    if (bounds.size !in 1..2 || bounds.any { it.isEmpty() || it.toIntOrNull() == null } ||
                        upper == null || upper > MAX_NOTIFICATION_TEXT
                    ) return "重复范围必须是有限且不超过 $MAX_NOTIFICATION_TEXT 的整数"
                    if (previousWasQuantifier) return "连续量词无效"
                    if (bounds.size == 2 && bounds.first().toInt() != upper) variable++
                    previousWasQuantifier = true
                    index = close
                }
                else -> previousWasQuantifier = false
            }
            if (variable > 1) return "最多支持一个可变重复量词（如 *、+、? 或范围重复）"
            index++
        }
        if (escaped || inClass) return "转义或字符集未闭合"
        return runCatching { Pattern.compile(pattern) }.exceptionOrNull()?.message
    }
}

/** Bounded in-memory dedupe; hashes content instead of retaining notification text. */
internal class NotificationUpdateDeduplicator(
    private val maxEntries: Int = 2_000,
    private val ttlMillis: Long = 10 * 60 * 1_000L,
) {
    private data class Entry(val fingerprint: String, val updatedAt: Long)
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
    }

    @Synchronized
    fun shouldEmit(ruleId: String, input: NotificationInput, nowMillis: Long): Boolean {
        prune(nowMillis)
        val key = key(ruleId, input) + if (input.lifecycle == Lifecycle.REMOVED) "\u0000removed" else ""
        val fingerprint = fingerprint(input)
        val previous = entries[key]
        entries[key] = Entry(fingerprint, nowMillis)
        return previous == null || previous.fingerprint != fingerprint
    }

    @Synchronized
    fun remember(ruleId: String, input: NotificationInput, nowMillis: Long) {
        prune(nowMillis)
        val key = key(ruleId, input)
        entries.remove("$key\u0000removed")
        entries[key] = Entry(fingerprint(input), nowMillis)
    }

    private fun key(ruleId: String, input: NotificationInput) =
        "$ruleId\u0000${input.packageName}\u0000${input.notificationKey}"

    private fun prune(nowMillis: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMillis - iterator.next().value.updatedAt > ttlMillis) iterator.remove()
        }
    }

    private fun fingerprint(input: NotificationInput): String {
        val content = listOf(input.channelId.orEmpty(), input.title.orEmpty(), input.body.orEmpty())
            .joinToString("\u0000").take(3 * 4_096)
        return MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(Locale.ROOT, it) }
    }
}
