package com.github.voxqon.xposed.autoflow.engine

import android.content.Context
import android.util.AtomicFile
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.ExecutionStatus
import com.github.voxqon.xposed.autoflow.model.ExecutionStep
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.util.XLog
import org.json.JSONObject
import java.io.File

internal class VolumeArbitrator(private val context: () -> Context?) {
    private data class Claim(val rule: Rule, val percent: Int)
    private data class Stream(
        val original: Int,
        var lastWritten: Int,
        var owner: String,
        val claims: MutableMap<String, Claim> = LinkedHashMap(),
    )

    private val streams = mutableMapOf<ActionType, Stream>()
    private var order = emptyMap<String, Int>()
    private var journal: AtomicFile? = null

    fun useJournal(directory: File) {
        journal = AtomicFile(File(directory, "volume-arbitration.json"))
    }

    fun updateOrder(rules: List<Rule>) {
        order = rules.asSequence().filter { it.mode == RuleMode.STATEFUL && it.volumeArbitration }
            .sortedByDescending { it.priority }.mapIndexed { index, rule -> rule.id to index }.toMap()
    }

    private fun winner(stream: Stream): Claim? =
        stream.claims.values.filter { it.rule.id in order }.minByOrNull { order.getValue(it.rule.id) }

    fun apply(rule: Rule, type: ActionType, percent: Int): ExecutionStep {
        if (rule.id !in order) return step(type, ExecutionStatus.SKIPPED, "规则已停用或修改，未申请音量仲裁")
        val volume = VolumeSetting(context(), type)
        val stream = streams[type] ?: volume.read().let { Stream(it, it, "") }
        val previous = stream.claims.put(rule.id, Claim(rule, percent))
        val winner = checkNotNull(winner(stream))
        if (winner.rule.id != rule.id) {
            return step(type, ExecutionStatus.SKIPPED, "由「${winner.rule.name}」控制，当前规则等待接管")
        }
        try {
            write(type, stream, volume, volume.index(percent))
            val previousOwner = stream.claims[stream.owner]?.rule?.takeIf { it.id != rule.id }?.name
            stream.owner = rule.id
            return step(type, ExecutionStatus.SUCCESS, if (previousOwner != null)
                "「${rule.name}」已从「$previousOwner」接管音量" else "「${rule.name}」正在控制音量，写入已校验")
        } catch (e: Exception) {
            if (previous == null) stream.claims.remove(rule.id) else stream.claims[rule.id] = previous
            throw e
        }
    }

    fun release(rule: Rule): List<ExecutionStep> = streams.toList().mapNotNull { (type, stream) ->
        val removed = stream.claims.remove(rule.id) ?: return@mapNotNull null
        if (stream.owner != rule.id) return@mapNotNull step(type, ExecutionStatus.SKIPPED, "退出的规则未控制音量")
        val next = winner(stream)
        runCatching {
            val volume = VolumeSetting(context(), type)
            if (next == null) {
                val result = restore(type, volume, stream)
                streams.remove(type)
                persist()
                result
            } else {
                write(type, stream, volume, volume.index(next.percent))
                stream.owner = next.rule.id
                step(type, ExecutionStatus.SUCCESS, "「${next.rule.name}」已接替「${removed.rule.name}」控制音量")
            }
        }.getOrElse {
            if (next != null) stream.owner = next.rule.id
            step(type, ExecutionStatus.FAILED, "音量${if (next == null) "恢复" else "接管"}失败：${it.message}")
        }
    }

    private fun restore(type: ActionType, volume: VolumeSetting, stream: Stream): ExecutionStep {
        if (volume.read() != stream.lastWritten) {
            return step(type, ExecutionStatus.SKIPPED, "当前音量已改变，保留当前值")
        }
        volume.write(stream.original)
        return step(type, ExecutionStatus.SUCCESS, "最后一条规则已退出，原音量已恢复")
    }

    private fun write(type: ActionType, stream: Stream, volume: VolumeSetting, index: Int) {
        val previous = streams.put(type, stream)
        val oldIndex = stream.lastWritten
        stream.lastWritten = index
        persist()
        try {
            volume.write(index)
        } catch (e: Exception) {
            stream.lastWritten = oldIndex
            if (previous == null) streams.remove(type)
            persist()
            throw e
        }
    }

    fun recover(): List<ExecutionStep> {
        val file = journal ?: return emptyList()
        val json = runCatching { JSONObject(file.readFully().toString(Charsets.UTF_8)) }.getOrNull()
            ?: return emptyList()
        val results = ActionType.entries.filter { it.isVolumeAction && json.has(it.code) }.map { type ->
            runCatching {
                val value = json.getJSONObject(type.code)
                val stream = Stream(value.getInt("original"), value.getInt("written"), "")
                streams[type] = stream
                restore(type, VolumeSetting(context(), type), stream).also { streams.remove(type) }
            }.getOrElse { step(type, ExecutionStatus.FAILED, "重启音量恢复失败：${it.message}") }
        }
        persist()
        return results
    }

    private fun persist() {
        val file = journal ?: return
        runCatching {
            if (streams.isEmpty()) {
                file.delete()
                return
            }
            val data = JSONObject()
            streams.forEach { (type, stream) ->
                data.put(type.code, JSONObject().put("original", stream.original).put("written", stream.lastWritten))
            }
            val output = file.startWrite()
            try {
                output.write(data.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (e: Exception) {
                file.failWrite(output)
                throw e
            }
        }.onFailure { XLog.w("volume recovery journal unavailable: ${it.message}") }
    }

    private fun step(type: ActionType, status: ExecutionStatus, message: String) =
        ExecutionStep("音量仲裁 · ${type.label}", status, message)
}
