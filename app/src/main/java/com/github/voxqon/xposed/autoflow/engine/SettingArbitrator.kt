package com.github.voxqon.xposed.autoflow.engine

import android.util.AtomicFile
import com.github.voxqon.xposed.autoflow.model.RecoveryPolicy
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Platform independent arbitration for one observable system setting at a time. */
internal class SettingArbitrator {
    data class Result(val setting: String, val status: Status, val detail: String)
    enum class Status { APPLIED, WAITING, RESTORED, PRESERVED, FAILED }
    data class Owner(val ruleId: String, val ruleName: String, val priority: Int, val value: String)

    private data class Claim(val rule: Rule, val value: String)
    private data class Slot(
        val original: String,
        var confirmed: String,
        var owner: String,
        val claims: LinkedHashMap<String, Claim> = LinkedHashMap(),
        var policy: RecoveryPolicy = RecoveryPolicy.RESTORE,
        var pending: Boolean = false,
    )

    private var order: Map<String, Int> = emptyMap()
    private val slots = LinkedHashMap<String, Slot>()
    private var journal: AtomicFile? = null

    /** Call with app-private/system runtime storage before rules can claim settings. */
    @Synchronized fun useJournal(directory: File) {
        require(directory.isDirectory || directory.mkdirs())
        journal = AtomicFile(File(directory, "setting-arbitration.json"))
        loadJournal()
    }

    /** List order breaks equal priority ties; disabled and non-arbitrated rules cannot own settings. */
    @Synchronized fun updateOrder(rules: List<Rule>) {
        order = rules.withIndex().asSequence()
            .filter { it.value.enabled && it.value.mode == RuleMode.STATEFUL && it.value.settingArbitration }
            .sortedWith(compareByDescending<IndexedValue<Rule>> { it.value.priority.coerceIn(0, 100) }
                .thenBy { it.index })
            .mapIndexed { rank, indexed -> indexed.value.id to rank }.toMap()
    }

    @Synchronized fun apply(
        rule: Rule,
        setting: String,
        desired: String,
        read: () -> String?,
        write: (String) -> Boolean,
    ): Result {
        require(setting.isNotBlank() && setting.length <= 80)
        require(desired.length <= 256)
        if (rule.id !in order) return Result(setting, Status.FAILED, "规则未启用设置仲裁")
        val oldClaim: Claim?
        val slot = slots[setting] ?: read()?.let { Slot(it, it, "") }
            ?: return Result(setting, Status.FAILED, "无法读取原值，未申请控制权")
        oldClaim = slot.claims.put(rule.id, Claim(rule, desired))
        val winner = winner(slot) ?: return Result(setting, Status.FAILED, "没有有效控制者")
        if (winner.rule.id != rule.id) {
            slots[setting] = slot
            persist()
            return Result(setting, Status.WAITING, "等待「${winner.rule.name}」释放后接管")
        }
        val actual = runCatching(read).getOrNull()
        if (actual == null) {
            rollbackClaim(slot, rule.id, oldClaim)
            return Result(setting, Status.FAILED, "写入前无法读取当前值")
        }
        if (slot.owner.isNotEmpty() && actual != slot.confirmed) {
            rollbackClaim(slot, rule.id, oldClaim)
            slots.remove(setting)
            persist()
            return Result(setting, Status.PRESERVED, "检测到手动修改，保留当前值并拒绝接管")
        }
        if (winner.value != actual && !writeChecked(winner.value, read, write)) {
            rollbackClaim(slot, rule.id, oldClaim)
            return Result(setting, Status.FAILED, "写入失败或读回值不匹配")
        }
        slot.confirmed = winner.value
        slot.owner = winner.rule.id
        slot.policy = winner.rule.recoveryPolicy
        slot.pending = false
        slots[setting] = slot
        persist()
        return Result(setting, Status.APPLIED, "「${winner.rule.name}」已取得控制权，写入已校验")
    }

    @Synchronized fun release(rule: Rule, read: (String) -> String?, write: (String, String) -> Boolean): List<Result> {
        val results = ArrayList<Result>()
        slots.toMap().forEach { (setting, slot) ->
            val removed = slot.claims.remove(rule.id) ?: return@forEach
            if (slot.owner != rule.id) {
                results += Result(setting, Status.WAITING, "「${removed.rule.name}」已退出，当前控制者仍有效")
                return@forEach
            }
            val next = winner(slot)
            if (next != null) {
                val actual = runCatching { read(setting) }.getOrNull()
                if (actual == null) {
                    slot.pending = true
                    results += Result(setting, Status.FAILED, "无法读取当前值，接管待重试")
                } else if (actual != slot.confirmed) {
                    slots.remove(setting)
                    persist()
                    results += Result(setting, Status.PRESERVED, "检测到手动修改，已清除仲裁并保留当前值")
                } else if (writeChecked(next.value, { read(setting) }, { value -> write(setting, value) })) {
                    slot.confirmed = next.value
                    slot.owner = next.rule.id
                    slot.policy = next.rule.recoveryPolicy
                    slot.pending = false
                    persist()
                    results += Result(setting, Status.APPLIED, "已由「${next.rule.name}」接管控制")
                } else {
                    slot.pending = true
                    results += Result(setting, Status.FAILED, "接管写入失败，保留候选供重试")
                }
                return@forEach
            }
            val actual = runCatching { read(setting) }.getOrNull()
            when {
                removed.rule.recoveryPolicy == RecoveryPolicy.KEEP_CURRENT -> {
                    slots.remove(setting)
                    persist()
                    results += Result(setting, Status.PRESERVED, "最后控制者退出，按策略保留当前值")
                }
                actual == null -> {
                    slot.pending = true
                    results += Result(setting, Status.FAILED, "无法读取当前值，恢复待重试")
                }
                removed.rule.recoveryPolicy == RecoveryPolicy.PRESERVE_EXTERNAL && actual != slot.confirmed -> {
                    slots.remove(setting)
                    persist()
                    results += Result(setting, Status.PRESERVED, "检测到手动修改，按策略保留当前值")
                }
                writeChecked(slot.original, { read(setting) }, { value -> write(setting, value) }) -> {
                    slots.remove(setting)
                    persist()
                    results += Result(setting, Status.RESTORED, "最后控制者退出，已恢复原值")
                }
                else -> {
                    slot.pending = true
                    results += Result(setting, Status.FAILED, "原值恢复失败，状态保留供重试")
                }
            }
        }
        return results
    }

    @Synchronized fun owners(): Map<String, Owner> = slots.mapNotNull { (setting, slot) ->
        slot.claims[slot.owner]?.let { setting to Owner(it.rule.id, it.rule.name, it.rule.priority, it.value) }
    }.toMap()

    /** Retry failed final restores using the persisted recovery policy and confirmed value. */
    @Synchronized fun retryPending(read: (String) -> String?, write: (String, String) -> Boolean): List<Result> {
        val results = mutableListOf<Result>()
        slots.toMap().forEach { (setting, slot) ->
            if (!slot.pending) return@forEach
            val next = winner(slot)
            if (next != null) {
                val actual = runCatching { read(setting) }.getOrNull()
                if (actual == null) {
                    results += Result(setting, Status.FAILED, "无法读取当前值，接管仍待重试")
                } else if (actual == slot.confirmed) {
                    if (writeChecked(next.value, { read(setting) }, { value -> write(setting, value) })) {
                        slot.confirmed = next.value
                        slot.owner = next.rule.id
                        slot.policy = next.rule.recoveryPolicy
                        slot.pending = false
                        results += Result(setting, Status.APPLIED, "已重试并由「${next.rule.name}」接管")
                    } else results += Result(setting, Status.FAILED, "控制权接管仍失败")
                } else {
                    slots.remove(setting)
                    results += Result(setting, Status.PRESERVED, "检测到手动修改，清除仲裁")
                }
                return@forEach
            }
            val actual = runCatching { read(setting) }.getOrNull()
            if (actual == null) {
                results += Result(setting, Status.FAILED, "无法读取当前值，恢复仍待重试")
            } else if (slot.policy == RecoveryPolicy.KEEP_CURRENT ||
                (slot.policy == RecoveryPolicy.PRESERVE_EXTERNAL && actual != slot.confirmed)) {
                slots.remove(setting)
                results += Result(setting, Status.PRESERVED, "按恢复策略保留当前值")
            } else if (slot.policy == RecoveryPolicy.RESTORE || actual == slot.confirmed) {
                if (writeChecked(slot.original, { read(setting) }, { value -> write(setting, value) })) {
                    slots.remove(setting)
                    results += Result(setting, Status.RESTORED, "已重试并恢复原值")
                } else results += Result(setting, Status.FAILED, "原值恢复仍失败，保留重试状态")
            } else {
                slots.remove(setting)
                results += Result(setting, Status.PRESERVED, "检测到外部修改，保留当前值")
            }
        }
        if (results.isNotEmpty()) persist()
        return results
    }

    /** Startup recovery has no live rule claims; it only restores values that still match our last write. */
    @Synchronized fun recover(read: (String) -> String?, write: (String, String) -> Boolean): List<Result> {
        loadJournal()
        order = emptyMap()
        slots.values.forEach { it.claims.clear(); it.pending = true }
        return retryPending(read, write)
    }

    private fun winner(slot: Slot): Claim? = slot.claims.values
        .filter { it.rule.id in order }
        .minByOrNull { order.getValue(it.rule.id) }

    private fun rollbackClaim(slot: Slot, id: String, old: Claim?) {
        if (old == null) slot.claims.remove(id) else slot.claims[id] = old
    }

    private fun writeChecked(value: String, read: () -> String?, write: (String) -> Boolean): Boolean =
        runCatching { write(value) && read() == value }.getOrDefault(false)

    private fun loadJournal() {
        val file = journal ?: return
        slots.clear()
        runCatching {
            val root = JSONObject(file.readFully().toString(Charsets.UTF_8))
            val array = root.optJSONArray("settings") ?: return@runCatching
            require(array.length() <= MAX_JOURNAL_SETTINGS)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val key = item.getString("key")
                val original = item.getString("original")
                val confirmed = item.getString("confirmed")
                val owner = item.optString("owner")
                val policy = RecoveryPolicy.valueOf(item.optString("policy", RecoveryPolicy.RESTORE.name))
                require(key.isNotBlank() && key.length <= 80 && original.length <= 256 && confirmed.length <= 256 && owner.length <= 128)
                slots[key] = Slot(original, confirmed, owner, policy = policy)
            }
        }.onFailure { slots.clear() }
    }

    private fun persist() {
        val file = journal ?: return
        runCatching {
            if (slots.isEmpty()) { file.delete(); return }
            require(slots.size <= MAX_JOURNAL_SETTINGS)
            val json = JSONObject().put("version", 1).put("settings", JSONArray().apply {
                slots.forEach { (key, slot) -> put(JSONObject().put("key", key)
                    .put("original", slot.original).put("confirmed", slot.confirmed)
                    .put("owner", slot.owner).put("policy", slot.policy.name)) }
            }).toString()
            val output = file.startWrite()
            try { output.write(json.toByteArray(Charsets.UTF_8)); file.finishWrite(output) }
            catch (t: Throwable) { file.failWrite(output); throw t }
        }
    }

    private companion object { const val MAX_JOURNAL_SETTINGS = 32 }
}
