package dev.jev.wechatmood.analysis

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import dev.jev.wechatmood.core.ApiSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class JevHttpClientTest {
    private fun withServer(code: Int, body: String, block: (ApiSettings) -> Unit) {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(code).setBody(body).setHeader("Location", "/redirected"))
            server.start()
            block(ApiSettings.fromInput(server.url("/jev").toString(), "fake-private-key", "custom", "custom-jev"))
            val exchange = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("POST", exchange.method)
            assertEquals("Bearer fake-private-key", exchange.getHeader("Authorization"))
            val request = JSONObject(exchange.body.readUtf8())
            assertEquals("custom-jev", request.getString("model"))
            assertTrue(request.has("state"))
            assertTrue(request.has("questions"))
            assertEquals(1, server.requestCount)
        }
    }

    private val payload get() = JSONObject().put("model", "custom-jev").put("state", "sample").put("questions", JSONObject())

    @Test fun `compatible answer preserves all probability and confidence fields`() {
        val body = """{"answers":{"emotion":{"type":"choice","choice":"happy","probabilities":{"happy":1.0},"confidence":1.0}}}"""
        withServer(200, body) { settings ->
            assertEquals(body, JevHttpClient().exchange(payload, settings))
        }
    }

    @Test fun `Vercel verification error explains the required account action`() {
        withServer(403, """{"error":{"type":"customer_verification_required","message":"private body fake-private-key"}}""") { settings ->
            val error = assertThrows(IllegalStateException::class.java) { JevHttpClient().exchange(payload, settings) }
            assertTrue(error.message!!.contains("绑定信用卡"))
            assertFalse(error.message!!.contains("fake-private-key"))
        }
    }

    @Test fun `quota authentication rate limit and model errors are actionable without echoing response`() {
        for ((code, expected) in mapOf(401 to "密钥", 402 to "额度", 429 to "频繁", 404 to "接口地址或模型", 500 to "暂不可用")) {
            withServer(code, "private body fake-private-key") { settings ->
                val error = assertThrows(IllegalStateException::class.java) { JevHttpClient().exchange(payload, settings) }
                assertTrue(error.message!!.contains(expected))
                assertTrue(error.message!!.contains("HTTP $code"))
                assertFalse(error.message!!.contains("fake-private-key"))
            }
        }
    }

    @Test fun `redirect is rejected instead of forwarding a paid analysis`() {
        withServer(302, "redirect") { settings ->
            val error = assertThrows(IllegalStateException::class.java) { JevHttpClient().exchange(payload, settings) }
            assertTrue(error.message!!.contains("重定向"))
        }
    }

    @Test fun `error envelope in HTTP 200 is not a successful model call`() {
        withServer(200, """{"error":{"code":402,"message":"fake-private-key"}}""") { settings ->
            val error = assertThrows(IllegalStateException::class.java) { JevHttpClient().exchange(payload, settings) }
            assertTrue(error.message!!.contains("额度"))
        }
    }

    @Test fun `Gemini Decision encodes input array with image, uses Google key header, and records zero-output usage`() {
        val body = """{"answers":{"emotion":{"type":"choice","choice":"happy","probabilities":{"happy":0.95,"calm":0.05},"confidence":0.95}},"usage":{"total_input_tokens":324,"total_output_tokens":0,"total_tokens":324}}"""
        val recorded = mutableListOf<dev.jev.wechatmood.usage.TokenUsage>()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            server.start()
            val settings = ApiSettings.fromInput(server.url("/v1beta/decisions").toString(), "gm-secret-key", "gemini_decision")
            val mediaPayload = JSONObject()
                .put("model", "gemini-decision-1")
                .put("state", JSONObject().put("message", "[表情包]").put("message_source", "sticker"))
                .put("questions", JSONObject().put("emotion", JSONObject().put("type", "choice")))
                .put(JevHttpClient.MEDIA_IMAGE_KEY, "data:image/jpeg;base64,AAAA")
            val client = JevHttpClient(recordUsage = { _, usage -> recorded += usage })
            assertEquals(body, client.exchange(mediaPayload, settings))

            val exchange = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("gm-secret-key", exchange.getHeader("x-goog-api-key"))
            assertNull(exchange.getHeader("Authorization"))
            val sent = JSONObject(exchange.body.readUtf8())
            assertEquals("gemini-decision-1", sent.getString("model"))
            assertFalse(sent.has("state"))
            assertFalse(sent.has(JevHttpClient.MEDIA_IMAGE_KEY))
            val input = sent.getJSONArray("input")
            assertEquals(2, input.length())
            assertEquals("text", input.getJSONObject(0).getString("type"))
            assertTrue(input.getJSONObject(0).getString("text").contains("sticker"))
            val imageBlock = input.getJSONObject(1)
            assertEquals("image", imageBlock.getString("type"))
            assertEquals("AAAA", imageBlock.getString("data"))
            assertEquals("image/jpeg", imageBlock.getString("mime_type"))
            assertEquals("low", imageBlock.getString("resolution"))
            assertEquals(listOf(dev.jev.wechatmood.usage.TokenUsage(324L, 0L, null, 324L)), recorded)
        }
    }

    @Test fun `Gemini Decision safety block error is mapped without leaking response body`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"error":{"code":"safety","message":"blocked secret-gm-key"}}"""))
            server.start()
            val settings = ApiSettings.fromInput(server.url("/v1beta/decisions").toString(), "secret-gm-key", "gemini_decision")
            val error = assertThrows(IllegalStateException::class.java) { JevHttpClient().exchange(payload, settings) }
            assertTrue(error.message!!.contains("安全过滤"))
            assertFalse(error.message!!.contains("secret-gm-key"))
        }
    }

    @Test fun `System One transport strips internal media image field`() {
        val body = """{"answers":{"emotion":{"type":"choice","choice":"calm","probabilities":{"calm":1.0},"confidence":1.0}}}"""
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            server.start()
            val settings = ApiSettings.fromInput(server.url("/jev").toString(), "fake-key", "custom", "custom-jev")
            val mediaPayload = payload.put(JevHttpClient.MEDIA_IMAGE_KEY, "data:image/jpeg;base64,AAAA")
            assertEquals(body, JevHttpClient().exchange(mediaPayload, settings))
            val sent = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
            assertTrue(sent.has("state"))
            assertFalse(sent.has(JevHttpClient.MEDIA_IMAGE_KEY))
        }
    }
}
