package com.github.voxqon.xposed.autoflow.model

import java.security.MessageDigest

/** Correlates a local filter without carrying notification text across processes. */
object SignalKey {
    fun filter(configuration: String): String = MessageDigest.getInstance("SHA-256")
        .digest(configuration.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    val ruleId = Regex("[A-Za-z0-9_-]{1,128}")
    val matchKey = Regex("[0-9a-f]{64}")
    val packageId = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
}
