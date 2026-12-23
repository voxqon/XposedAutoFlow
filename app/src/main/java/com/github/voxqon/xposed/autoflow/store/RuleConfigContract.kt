package com.github.voxqon.xposed.autoflow.store

import android.net.Uri

object RuleConfigContract {
    val URI: Uri = Uri.parse("content://com.github.voxqon.xposed.autoflow.rule-config/snapshot")
    const val IMPORT_LEGACY = "import_legacy"
    const val GET_SETTINGS = "get_settings"
    const val MANUAL_RUN = "manual_run"
    const val RUN_BINDER = "run_binder"
    const val APP_SIGNAL = "app_signal"
    const val CANCEL_RUN = "cancel_run"
    const val RUN_TASK = "run_task"
    const val START_APP_ACTION = "start_app_action"
    const val CANCEL_APP_ACTION = "cancel_app_action"
    const val MSG_CANCEL = 1
    const val MSG_SIGNAL = 2
    const val MSG_TASK = 3
    val HOLIDAYS_URI: Uri = URI.buildUpon().path("holidays").build()
    const val GET_HOLIDAYS = "get_holidays"
    val DIAGNOSTICS_URI: Uri = URI.buildUpon().path("diagnostics").build()
    const val REPORT_DIAGNOSTICS = "report_diagnostics"
    const val MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024
}
