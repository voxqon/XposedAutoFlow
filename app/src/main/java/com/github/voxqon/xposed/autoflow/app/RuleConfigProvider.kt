package com.github.voxqon.xposed.autoflow.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import java.io.FileNotFoundException

/** Read-only private configuration bridge; legacy data is accepted only before local writes. */
class RuleConfigProvider : ContentProvider() {
    @Volatile private var runBridge: android.os.Messenger? = null
    override fun onCreate() = true

    private fun enforceCaller() {
        val uid = Binder.getCallingUid()
        if (uid != Process.SYSTEM_UID && uid != Process.myUid()) {
            throw SecurityException("Rule configuration is private")
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        enforceCaller()
        if (uri != RuleConfigContract.URI || mode != "r") throw FileNotFoundException("Read-only configuration")
        val json = AppPrefs.configurationSnapshot(requireNotNull(context))
        // A pipe also handles rule sets that exceed Binder's transaction size.
        return openPipeHelper(uri, "application/json", null, json) { output, _, _, _, data ->
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use {
                    it.write(requireNotNull(data).toByteArray(Charsets.UTF_8))
                }
            }.onFailure { android.util.Log.w("AutoTaskLite", "Configuration reader disconnected", it) }
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceCaller()
        if (method == RuleConfigContract.MANUAL_RUN) {
            if (Binder.getCallingUid() != Process.myUid()) throw SecurityException("Only the module can request a manual run")
            val id = requireNotNull(arg).also { require(Regex("[A-Za-z0-9_-]{1,128}").matches(it)) }
            require(extras == null || extras.isEmpty)
            val ctx = requireNotNull(context)
            val message = if (AppPrefs.automationPaused(ctx)) "自动化已暂停"
            else runCatching {
                val engine = checkNotNull(runBridge) { "规则引擎尚未连接，请稍后重试" }
                val token = Binder.clearCallingIdentity()
                try {
                    engine.send(android.os.Message.obtain().apply {
                        data = Bundle().apply { putString("id", id) }
                    })
                } finally { Binder.restoreCallingIdentity(token) }
                "已提交，结果见执行日志"
            }.getOrElse { it.message ?: "无法联系规则引擎" }
            return Bundle().apply { putString("message", message) }
        }
        if (method == RuleConfigContract.REPORT_DIAGNOSTICS) {
            if (Binder.getCallingUid() != Process.SYSTEM_UID) throw SecurityException("Only the engine can report runtime data")
            val json = requireNotNull(extras?.getString("json"))
            require(json.length <= 160_000)
            DiagnosticsUi.receive(json)
            return Bundle.EMPTY
        }
        if (method == RuleConfigContract.GET_SETTINGS) {
            val ctx = requireNotNull(context)
            if (Binder.getCallingUid() == Process.SYSTEM_UID) {
                extras?.getBinder(RuleConfigContract.RUN_BINDER)?.let { runBridge = android.os.Messenger(it) }
            }
            return Bundle().apply {
                putBoolean("floatingBottomBar", AppPrefs.floatingBottomBar(ctx))
                putBoolean("notifyExecution", AppPrefs.notifyExecution(ctx))
                putBoolean("automationPaused", AppPrefs.automationPaused(ctx))
                putLong("pauseChangedAt", AppPrefs.pauseChangedAt(ctx))
            }
        }
        if (method == RuleConfigContract.GET_HOLIDAYS) {
            val year = requireNotNull(arg?.toIntOrNull()).also { require(it in 2000..2199) }
            return Bundle().apply { putString("data", HolidayUpdates.read(requireNotNull(context), year)) }
        }
        require(method == RuleConfigContract.IMPORT_LEGACY)
        val imported = AppPrefs.importLegacy(requireNotNull(context), extras?.getString("rules"))
        return Bundle().apply { putBoolean("imported", imported) }
    }

    override fun getType(uri: Uri): String {
        enforceCaller()
        require(uri == RuleConfigContract.URI)
        return "application/json"
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        enforceCaller()
        return null
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        enforceCaller()
        throw UnsupportedOperationException("Read-only configuration")
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        enforceCaller()
        throw UnsupportedOperationException("Read-only configuration")
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        enforceCaller()
        throw UnsupportedOperationException("Read-only configuration")
    }
}
