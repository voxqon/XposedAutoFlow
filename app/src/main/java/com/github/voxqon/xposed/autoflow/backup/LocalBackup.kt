package com.github.voxqon.xposed.autoflow.backup

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.leaves
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID

internal object LocalBackup {
    private fun previous(ctx: Context) = AtomicFile(File(ctx.filesDir, "before-rule-restore.json"))

    fun read(ctx: Context, uri: Uri): BackupData = decode(requireNotNull(ctx.contentResolver.openInputStream(uri)))

    fun readPrevious(ctx: Context): BackupData = decode(previous(ctx).openRead())

    private fun decode(stream: InputStream): BackupData = stream.use { input ->
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            require(bytes.size() + count <= BackupCodec.MAX_BYTES) { "备份文件超过 5 MiB" }
            bytes.write(chunk, 0, count)
        }
        BackupCodec.decode(bytes.toString(Charsets.UTF_8.name()))
    }

    fun write(ctx: Context, uri: Uri, data: BackupData) {
        val bytes = encode(data)
        requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
    }

    fun preserve(ctx: Context, data: BackupData) {
        val bytes = encode(data)
        val file = previous(ctx)
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        // AtomicFile can log rename failures without throwing; verify before changing rule storage.
        check(file.openRead().use { it.readBytes() }.contentEquals(bytes)) { "无法保留替换前备份" }
    }

    private fun encode(data: BackupData): ByteArray = BackupCodec.encodeForStorage(data).toByteArray(Charsets.UTF_8)

    fun merge(local: List<Rule>, incoming: List<Rule>): List<Rule> {
        val used = (local + incoming).map { it.id }.toMutableSet()
        val existing = local.map { it.id }.toSet()
        return local + incoming.map { rule ->
            val id = if (rule.id in existing) generateSequence { UUID.randomUUID().toString() }
                .first(used::add) else rule.id
            rule.copy(id = id, enabled = false, updatedAt = System.currentTimeMillis())
        }
    }

    fun risks(rule: Rule): List<ActionType> = (rule.actions + rule.restoreActions).flatMap(Action::leaves).map { it.type }.distinct()
        .filter { it.highRisk || it in setOf(ActionType.CLOSE_APP, ActionType.KILL_BACKGROUND_APP,
            ActionType.BROADCAST, ActionType.START_SERVICE) }
}
