package com.github.voxqon.xposed.autoflow.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.github.voxqon.xposed.autoflow.model.SignalKey
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class WebhookRequest(
    val address: String,
    val method: String,
    val headers: JSONObject = JSONObject(),
    val body: String = "",
    val timeoutSeconds: Int = 10,
    val retries: Int = 0,
) {
    fun encode() = JSONObject().put("address", address).put("method", method).put("headers", headers)
        .put("body", body).put("timeout", timeoutSeconds).put("retries", retries)

    fun request(ruleName: String, eventType: String? = null, batteryPercent: Int? = null): Request {
        val uri = requireNotNull(address.takeIf { it.length <= 4_096 }?.toHttpUrlOrNull()) { "请输入 HTTPS 地址" }
        require(uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() && uri.fragment == null) {
            "只允许不含用户信息或片段的 HTTPS 地址"
        }
        require(method in setOf("GET", "POST", "PUT") && timeoutSeconds in 1..15 && retries in 0..2)
        require(retries == 0 || method == "GET" || method == "PUT") { "POST 不会自动重试" }
        require(headers.length() <= 16 && body.length <= 16_384) { "请求头或请求体超过上限" }
        val request = Request.Builder().url(uri)
        headers.keys().forEach { key ->
            require(Regex("[A-Za-z0-9_-]{1,80}").matches(key) &&
                key.lowercase() !in setOf("host", "content-length", "transfer-encoding", "connection", "upgrade")) {
                "请求头名称不受支持"
            }
            val value = headers.get(key)
            require(value is String && value.length <= 2_048 && value.all { it in ' '..'~' || it == '\t' }) {
                "请求头值无效"
            }
            request.header(key, value)
        }
        val data = if (method == "GET") null else {
            val json = JSONTokener(body.ifBlank { "{}" })
            val parsed = json.nextValue()
            require((parsed is JSONObject || parsed is JSONArray) && json.nextClean() == '\u0000') {
                "请求体必须是一个 JSON 对象或数组"
            }
            val fields = mapOf("ruleName" to ruleName.take(120), "eventType" to (eventType ?: "unknown"),
                "batteryPercent" to (batteryPercent?.takeIf { it in 0..100 }?.toString() ?: "unknown"))
            val encoded = render(parsed, fields, 0).toString()
            require(encoded.toByteArray().size <= 32_768) { "渲染后的请求体过大" }
            encoded.toRequestBody("application/json; charset=utf-8".toMediaType())
        }
        return request.method(method, data).build()
    }

    private fun render(v: Any, fields: Map<String, String>, depth: Int): Any {
        require(depth <= 12) { "JSON 嵌套过深" }
        return when (v) {
            is JSONObject -> JSONObject().also { out ->
                v.keys().forEach { key -> out.put(key, render(v.get(key), fields, depth + 1)) }
            }
            is JSONArray -> JSONArray().also { out ->
                for (i in 0 until v.length()) out.put(render(v.get(i), fields, depth + 1))
            }
            is String -> TEMPLATE.replace(v) { fields[it.groupValues[1]] ?: it.value }
            else -> v
        }
    }

    companion object {
        private val TEMPLATE = Regex("\\{\\{([A-Za-z]+)\\}\\}")
        fun decode(json: JSONObject) = WebhookRequest(json.getString("address"), json.getString("method"),
            json.getJSONObject("headers"), json.getString("body"), json.getInt("timeout"), json.getInt("retries"))
    }
}

/** The URL (including its path), headers, and body stay together in local protected storage. */
internal class WebhookCredentials(context: Context) {
    private val prefs = context.getSharedPreferences("webhook_private", Context.MODE_PRIVATE)

    fun exists(id: String?) = id != null && SignalKey.ruleId.matches(id) && prefs.contains(id)

    fun load(id: String): WebhookRequest? {
        if (!exists(id)) return null
        val bytes = Base64.decode(prefs.getString(id, null), Base64.NO_WRAP)
        require(bytes.size in 28..90_000)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        return WebhookRequest.decode(JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)))
    }

    fun save(request: WebhookRequest): String {
        request.request("")
        val id = UUID.randomUUID().toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        val data = request.encode().toString().toByteArray(Charsets.UTF_8)
        require(data.size <= 65_536) { "请求配置超过上限" }
        val value = Base64.encodeToString(cipher.iv + cipher.doFinal(data), Base64.NO_WRAP)
        check(prefs.edit().putString(id, value).commit()) { "保存凭据失败" }
        return id
    }

    private fun key(): SecretKey = synchronized(KEY_LOCK) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    companion object {
        private val KEY_LOCK = Any()
        private const val KEY_ALIAS = "xposedautoflow.webhook.v1"
    }
}

internal class WebhookTransport(private val client: OkHttpClient = OkHttpClient()) {
    private val scheduler = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val base = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).cache(null).build()

    fun start(spec: WebhookRequest, ruleName: String, eventType: String? = null, batteryPercent: Int? = null,
              finish: (Boolean, String) -> Unit): () -> Unit {
        val request = spec.request(ruleName, eventType, batteryPercent)
        val done = AtomicBoolean(false)
        val http = base.newBuilder().callTimeout(spec.timeoutSeconds.toLong(), TimeUnit.SECONDS).build()
        val lock = Any()
        var active: Call? = null
        var scheduled: java.util.concurrent.Future<*>? = null
        fun complete(ok: Boolean, reason: String) {
            if (done.compareAndSet(false, true)) finish(ok, reason)
        }
        fun attempt(number: Int) {
            synchronized(lock) {
                if (done.get()) return
                val call = http.newCall(request)
                active = call
                call.enqueue(object : Callback {
                    fun result(ok: Boolean, message: String, transient: Boolean) {
                        if (transient && number < spec.retries) {
                            synchronized(lock) {
                                if (!done.get()) scheduled = scheduler.schedule({ attempt(number + 1) },
                                    (1L shl number) * 400L, TimeUnit.MILLISECONDS)
                            }
                        } else complete(ok, message)
                    }
                    override fun onFailure(call: Call, e: IOException) {
                        if (done.get()) return
                        val timedOut = e is java.io.InterruptedIOException
                        val tlsFailure = e is javax.net.ssl.SSLException
                        result(false, if (timedOut) "HTTP 请求超时" else if (tlsFailure) "HTTPS 校验失败" else "网络不可用",
                            !tlsFailure)
                    }
                    override fun onResponse(call: Call, response: Response) = response.use {
                        result(it.isSuccessful, "HTTP ${it.code}", it.code in 500..599)
                    }
                })
            }
        }
        attempt(0)
        return {
            synchronized(lock) {
                if (done.compareAndSet(false, true)) {
                    scheduled?.cancel(false)
                    active?.cancel()
                }
            }
        }
    }
}
