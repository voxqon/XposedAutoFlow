package com.github.voxqon.xposed.autoflow.engine

/** A bounded in-memory ring for recent rule evaluation decisions. */
internal class BoundedDecisionTrace(
    private val perRuleLimit: Int = 20,
    private val totalLimit: Int = 1_000,
    private val dedupeWindowMs: Long = 1_000,
) {
    data class Entry(
        val ruleId: String,
        val atElapsedMs: Long,
        val atWallMs: Long,
        val version: Long,
        val event: String,
        val source: String,
        val conditions: List<Boolean?>,
        val outcome: String,
        val reason: String,
        val priority: Int? = null,
        val owner: String? = null,
        val steps: List<Step> = emptyList(),
    ) {
        data class Step(val name: String, val status: String, val durationMs: Long = 0, val detail: String = "")
    }

    private val entries = ArrayDeque<Entry>()
    private val ruleCounts = HashMap<String, Int>()

    init {
        require(perRuleLimit > 0 && totalLimit >= perRuleLimit && dedupeWindowMs >= 0)
    }

    @Synchronized
    fun append(entry: Entry): Boolean {
        require(entry.ruleId.length in 1..128)
        require(entry.event.length <= 80 && entry.source.length <= 80 && entry.outcome.length <= 80)
        require(entry.reason.length <= 500 && entry.conditions.size <= 64 && entry.steps.size <= 100)
        require(entry.steps.all { it.name.length <= 256 && it.status.length <= 40 && it.detail.length <= 500 })
        val previous = entries.lastOrNull { it.ruleId == entry.ruleId }
        if (previous != null && sameDecision(previous, entry) &&
            entry.atElapsedMs >= previous.atElapsedMs && entry.atElapsedMs - previous.atElapsedMs <= dedupeWindowMs) {
            return false
        }
        entries.addLast(entry.copy(conditions = entry.conditions.toList(), steps = entry.steps.toList()))
        ruleCounts[entry.ruleId] = (ruleCounts[entry.ruleId] ?: 0) + 1
        trimRule(entry.ruleId)
        while (entries.size > totalLimit) removeFirst()
        return true
    }

    @Synchronized fun forRule(ruleId: String): List<Entry> = entries.filter { it.ruleId == ruleId }
    @Synchronized fun snapshot(): List<Entry> = entries.toList()
    @Synchronized fun clearRule(ruleId: String) {
        entries.removeAll { it.ruleId == ruleId }
        ruleCounts.remove(ruleId)
    }
    @Synchronized fun clear() { entries.clear(); ruleCounts.clear() }

    private fun trimRule(ruleId: String) {
        while ((ruleCounts[ruleId] ?: 0) > perRuleLimit) {
            val oldest = entries.firstOrNull { it.ruleId == ruleId } ?: break
            entries.remove(oldest)
            ruleCounts[ruleId] = (ruleCounts[ruleId] ?: 1) - 1
        }
    }

    private fun removeFirst() {
        val removed = entries.removeFirst()
        val next = (ruleCounts[removed.ruleId] ?: 1) - 1
        if (next <= 0) ruleCounts.remove(removed.ruleId) else ruleCounts[removed.ruleId] = next
    }

    private fun sameDecision(a: Entry, b: Entry): Boolean = a.version == b.version && a.event == b.event &&
        a.source == b.source && a.conditions == b.conditions && a.outcome == b.outcome && a.reason == b.reason &&
        a.priority == b.priority && a.owner == b.owner && a.steps == b.steps
}
