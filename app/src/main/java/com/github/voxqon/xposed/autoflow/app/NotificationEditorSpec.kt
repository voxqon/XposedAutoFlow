package com.github.voxqon.xposed.autoflow.app

import com.github.voxqon.xposed.autoflow.model.SignalKey
import org.json.JSONObject

internal data class NotificationEditorSpec(val filter: NotificationFilter, val lifecycle: Set<Lifecycle>) {
    fun encode(): String = JSONObject().put("package", filter.packageName.orEmpty())
        .put("channel", filter.channelId.orEmpty()).put("title", filter.title.orEmpty())
        .put("body", filter.body.orEmpty()).put("operation", filter.operation.name)
        .put("ignoreCase", filter.ignoreCase).put("summary", filter.includeGroupSummary)
        .put("dedupe", filter.suppressSameContentUpdates)
        .put("event", lifecycle.joinToString(",") { it.name }).toString()

    companion object {
        fun parse(raw: String?, id: String): NotificationEditorSpec? = runCatching {
            val json = JSONObject(requireNotNull(raw).also { require(it.length <= 4_096) })
            fun read(key: String) = json.optString(key).takeIf { it.isNotBlank() }
            val pkg = requireNotNull(read("package")).also { require(SignalKey.packageId.matches(it)) }
            val filter = NotificationFilter(id, pkg, read("channel"), read("title"), read("body"),
                NotificationFilter.Operation.valueOf(json.optString("operation", "CONTAINS")),
                json.optBoolean("ignoreCase", true), json.optBoolean("summary", false), json.optBoolean("dedupe", true))
            require(NotificationMatcher.validate(filter).valid)
            NotificationEditorSpec(filter, json.optString("event", "POSTED").split(",").map(Lifecycle::valueOf).toSet())
        }.getOrNull()
    }
}
