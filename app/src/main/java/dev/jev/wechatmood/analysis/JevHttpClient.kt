package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.ApiSettings
import dev.jev.wechatmood.core.HttpClients
import dev.jev.wechatmood.usage.TokenUsage
import dev.jev.wechatmood.usage.UsageScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

/** Shared by the Android app and opt-in live verification. Never reports raw service bodies. */
class JevHttpClient(private val client: Call.Factory = HttpClients.shared.newBuilder()
    .connectTimeout(10, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
    .readTimeout(25, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build(),
    private val recordUsage: (String, TokenUsage) -> Unit = UsageScope.app("模型检测").recorder()) {

    suspend fun exchangeSuspending(payload: JSONObject, settings: ApiSettings): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request(payload, settings))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(networkFailure())
            }
            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) { response.close(); return }
                continuation.resumeWith(runCatching {
                    try { response.use { readResponse(it, settings.model) } } catch (_: IOException) { throw networkFailure() }
                })
            }
        })
    }

    fun exchange(payload: JSONObject, settings: ApiSettings): String {
        try {
            return client.newCall(request(payload, settings)).execute().use { readResponse(it, settings.model) }
        } catch (_: IOException) {
            throw networkFailure()
        }
    }

    private fun request(payload: JSONObject, settings: ApiSettings): Request {
        check(settings.isConfigured) { "请先填写并保存 API Key" }
        val wirePayload = encodePayload(payload, settings)
        val builder = Request.Builder().url(settings.endpoint)
        if (settings.usesGoogleApiKeyHeader) {
            builder.header("x-goog-api-key", settings.apiKey)
        } else {
            builder.header("Authorization", "Bearer ${settings.apiKey}")
        }
        return builder.post(wirePayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    private fun readResponse(response: Response, model: String): String {
        val body = response.body?.string().orEmpty()
        val json = runCatching { JSONObject(body) }.getOrNull()
        val usage = json?.optJSONObject("usage")
        if (response.isSuccessful || usage != null) recordUsage(model, TokenUsage().update(usage))
        if (!response.isSuccessful || json?.has("error") == true) {
            val error = json?.optJSONObject("error")
            val errorCodeText = error?.opt("code")?.toString()?.lowercase().orEmpty()
            val errorStatus = error?.optString("status").orEmpty()
            val errorMessage = error?.optString("message").orEmpty()
            val code = if (response.isSuccessful) error?.optInt("code", response.code) ?: response.code else response.code
            val reason = when {
                error?.optString("type") == "customer_verification_required" ->
                    "Vercel 账户尚未验证，请到 AI Gateway 控制台绑定信用卡后重试"
                errorCodeText in SAFETY_ERROR_CODES ->
                    "输入内容触发安全过滤，模型未返回判断"
                (code == 400 || errorStatus == "INVALID_ARGUMENT") &&
                    errorMessage.contains("api key", ignoreCase = true) ->
                    "API Key 无效，请检查所选渠道与密钥是否对应"
                code == 401 -> "API Key 无效，请检查所选渠道与密钥是否对应"
                code == 403 -> "账户或模型尚未授权，请到所选渠道控制台检查"
                code == 402 -> "模型账户额度不足，请到所选渠道充值或检查额度"
                code == 429 -> "请求过于频繁，请稍后重试"
                code == 400 || code == 404 || code == 422 -> "接口地址或模型不受支持，请检查渠道和配置"
                code in 300..399 -> "接口发生重定向，请填写最终的 Jev 接口地址"
                else -> "模型服务暂不可用，请稍后重试"
            }
            throw IllegalStateException("$reason（HTTP ${response.code}）")
        }
        return body
    }

    private fun networkFailure() = IllegalStateException("连接超时或网络不可用，请稍后重试")

    companion object {
        const val MEDIA_IMAGE_KEY = "_media_image"
        private val SAFETY_ERROR_CODES = setOf("safety", "prohibited_content", "blocklist", "image_safety", "content_blocked")

        internal fun encodePayload(payload: JSONObject, settings: ApiSettings): JSONObject {
            val imageDataUrl = payload.optString(MEDIA_IMAGE_KEY, "").takeIf { it.isNotBlank() }
            if (!settings.usesGeminiDecisions) {
                if (!payload.has(MEDIA_IMAGE_KEY)) return payload
                return JSONObject(payload.toString()).apply { remove(MEDIA_IMAGE_KEY) }
            }
            val model = payload.optString("model").ifBlank { settings.model }
            val questions = payload.optJSONObject("questions") ?: JSONObject()
            val state = payload.opt("state")
            val stateText = when (state) {
                null, JSONObject.NULL -> ""
                is String -> state
                else -> state.toString()
            }
            val out = JSONObject().put("model", model).put("questions", questions)
            val parsedImage = imageDataUrl?.let(::parseImageDataUrl)
            if (parsedImage != null) {
                val (mimeType, base64Data) = parsedImage
                out.put("input", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", stateText))
                    .put(JSONObject()
                        .put("type", "image")
                        .put("data", base64Data)
                        .put("mime_type", mimeType)
                        .put("resolution", "low")))
            } else {
                out.put("input", stateText)
            }
            return out
        }

        private fun parseImageDataUrl(dataUrl: String): Pair<String, String>? {
            val trimmed = dataUrl.trim()
            if (!trimmed.startsWith("data:")) return null
            val comma = trimmed.indexOf(',')
            if (comma <= 5 || comma >= trimmed.lastIndex) return null
            val header = trimmed.substring(5, comma)
            if (!header.endsWith(";base64", ignoreCase = true)) return null
            val mimeType = header.substringBefore(';').trim().ifBlank { "image/jpeg" }
            val base64 = trimmed.substring(comma + 1).trim()
            return if (base64.isNotEmpty()) mimeType to base64 else null
        }
    }
}
