package com.wangzan101.mika.calls

import com.wangzan101.mika.core.frontdesk.DeskToolSet
import com.wangzan101.mika.core.frontdesk.DeskTools
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OpenAI Realtime 常驻虚拟屏看图链路测试：工具注册、帧顺序、大帧队列、错误熔断降级、防旧图清除。 */
class OpenAiScreenVisionTest {

    @Test fun screenVisionToolIsRegisteredOnlyWhenEnabled() {
        val base = OpenAiCallProtocol.configure(
            VolcRealtimeConfig(agentTools = true, protocol = CallVoiceProtocol.OPENAI_REALTIME, screenVisionTool = false),
        )
        val baseSession = Json.parseToJsonElement(base).jsonObject.getValue("session").jsonObject
        val baseNames = baseSession.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(DeskTools.specs(DeskToolSet.User).map { it.getValue("name").jsonPrimitive.content }, baseNames)
        assertFalse(baseSession.getValue("instructions").jsonPrimitive.content.contains("get_current_screen"))

        val withVision = OpenAiCallProtocol.configure(
            VolcRealtimeConfig(agentTools = true, protocol = CallVoiceProtocol.OPENAI_REALTIME, screenVisionTool = true),
        )
        val visionSession = Json.parseToJsonElement(withVision).jsonObject.getValue("session").jsonObject
        val visionNames = visionSession.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(baseNames + DeskTools.GET_CURRENT_SCREEN, visionNames)
        assertTrue(visionSession.getValue("instructions").jsonPrimitive.content.contains("get_current_screen"))
    }

    @Test fun sendToolResultWithImageFollowsStrictOrderHandlesLargePayloadAndInvalidatesStaleFrame() = runBlocking {
        openAiFixture { peer, messages, session, observed ->
            // 1. 还没给过屏幕上下文时 invalidateScreenImage 必须静默无操作
            assertFalse(session.invalidateScreenImage("screen updated"))

            // 2. 首次看屏：大于旧 32KB 队列上限的 48KB 原始 JPEG（base64 ~64KB）也必须顺利发出且不触发 BACKPRESSURE
            val largeJpeg = ByteArray(48 * 1024) { (it % 251).toByte() }
            peer.send("""{"type":"response.done","response":{"id":"r1","status":"completed","output":[{"type":"function_call","name":"get_current_screen","call_id":"c1","arguments":"{}"}]}}""")
            val call1 = observed.receive() as VolcRealtimeEvent.FunctionCall
            assertEquals(DeskTools.GET_CURRENT_SCREEN, call1.name)
            assertEquals("c1", call1.callId)

            assertTrue(
                session.sendToolResultWithImage(
                    callId = "c1",
                    result = buildJsonObject { put("status", "ok"); put("surface", "phone"); put("app", "淘宝") },
                    imageJpeg = largeJpeg,
                    imageCaption = "Current virtual screen (淘宝).",
                ),
            )
            // 严格顺序：function_call_output -> user input_image -> response.create
            val m1 = messages.receive()
            assertEquals("conversation.item.create", m1.getValue("type").jsonPrimitive.content)
            assertEquals("function_call_output", m1.getValue("item").jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals("c1", m1.getValue("item").jsonObject.getValue("call_id").jsonPrimitive.content)

            val m2 = messages.receive()
            assertEquals("conversation.item.create", m2.getValue("type").jsonPrimitive.content)
            val imgItem1 = m2.getValue("item").jsonObject
            assertEquals("mika_scr_1", imgItem1.getValue("id").jsonPrimitive.content)
            assertEquals("user", imgItem1.getValue("role").jsonPrimitive.content)
            val parts = imgItem1.getValue("content").jsonArray
            assertEquals("input_text", parts[0].jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals("input_image", parts[1].jsonObject.getValue("type").jsonPrimitive.content)
            val url = parts[1].jsonObject.getValue("image_url").jsonPrimitive.content
            assertTrue(url.startsWith("data:image/jpeg;base64,"))
            assertEquals(Base64.getEncoder().encodeToString(largeJpeg), url.removePrefix("data:image/jpeg;base64,"))

            val m3 = messages.receive()
            assertEquals("response.create", m3.getValue("type").jsonPrimitive.content)
            peer.send("""{"type":"conversation.item.created","item":{"id":"mika_scr_1"}}""")

            // 3. 第二次看屏：必须先删旧图 mika_scr_1 -> function_call_output -> mika_scr_2 -> response.create
            peer.send("""{"type":"response.done","response":{"id":"r2","status":"completed","output":[{"type":"function_call","name":"get_current_screen","call_id":"c2","arguments":"{}"}]}}""")
            assertEquals("c2", (observed.receive() as VolcRealtimeEvent.FunctionCall).callId)
            val smallJpeg = byteArrayOf(1, 2, 3, 4)
            assertTrue(
                session.sendToolResultWithImage(
                    callId = "c2",
                    result = buildJsonObject { put("status", "ok"); put("surface", "phone"); put("app", "淘宝") },
                    imageJpeg = smallJpeg,
                    imageCaption = "Updated screenshot.",
                ),
            )
            val del = messages.receive()
            assertEquals("conversation.item.delete", del.getValue("type").jsonPrimitive.content)
            assertEquals("mika_scr_1", del.getValue("item_id").jsonPrimitive.content)
            assertEquals("function_call_output", messages.receive().getValue("item").jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals("mika_scr_2", messages.receive().getValue("item").jsonObject.getValue("id").jsonPrimitive.content)
            assertEquals("response.create", messages.receive().getValue("type").jsonPrimitive.content)

            // 4. 画面变化防旧图：删 mika_scr_2 + 静默 systemNote（不发 response.create），第二次调用幂等跳过
            assertTrue(session.invalidateScreenImage("[Screen updated] call get_current_screen again"))
            val invDel = messages.receive()
            assertEquals("conversation.item.delete", invDel.getValue("type").jsonPrimitive.content)
            assertEquals("mika_scr_2", invDel.getValue("item_id").jsonPrimitive.content)
            val invNote = messages.receive()
            assertEquals("conversation.item.create", invNote.getValue("type").jsonPrimitive.content)
            assertEquals("system", invNote.getValue("item").jsonObject.getValue("role").jsonPrimitive.content)
            assertTrue("静默提示不能触发 response.create", messages.tryReceive().isFailure)
            assertFalse("重复清除应为空操作", session.invalidateScreenImage("[Screen updated] again"))
        }
    }

    @Test fun unsupportedImageErrorDegradesGracefullyWithoutClosingSession() = runBlocking {
        openAiFixture { peer, messages, session, observed ->
            peer.send("""{"type":"response.done","response":{"id":"r1","status":"completed","output":[{"type":"function_call","name":"get_current_screen","call_id":"c1","arguments":"{}"}]}}""")
            assertEquals("c1", (observed.receive() as VolcRealtimeEvent.FunctionCall).callId)
            assertTrue(
                session.sendToolResultWithImage(
                    callId = "c1",
                    result = buildJsonObject { put("status", "ok"); put("surface", "phone"); put("visible_text", "商品列表") },
                    imageJpeg = byteArrayOf(9, 8, 7),
                    imageCaption = "Screen.",
                ),
            )
            assertEquals("function_call_output", messages.receive().getValue("item").jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals("mika_scr_1", messages.receive().getValue("item").jsonObject.getValue("id").jsonPrimitive.content)
            assertEquals("response.create", messages.receive().getValue("type").jsonPrimitive.content)

            // 兼容端点拒收 input_image：不应断开会话，后续调用自动退化为纯文本摘要
            peer.send("""{"type":"error","error":{"type":"invalid_request_error","code":"invalid_value","message":"Unsupported content type: input_image"}}""")

            peer.send("""{"type":"response.done","response":{"id":"r2","status":"completed","output":[{"type":"function_call","name":"get_current_screen","call_id":"c2","arguments":"{}"}]}}""")
            val call2 = observed.receive() as VolcRealtimeEvent.FunctionCall
            assertEquals("c2", call2.callId)
            assertTrue(
                session.sendToolResultWithImage(
                    callId = "c2",
                    result = buildJsonObject { put("status", "ok"); put("surface", "phone"); put("visible_text", "详情页") },
                    imageJpeg = byteArrayOf(5, 4, 3),
                    imageCaption = "Should be skipped.",
                ),
            )
            val next1 = messages.receive()
            assertEquals("function_call_output", next1.getValue("item").jsonObject.getValue("type").jsonPrimitive.content)
            val next2 = messages.receive()
            assertEquals("降级后直接发 response.create，不再发 input_image", "response.create", next2.getValue("type").jsonPrimitive.content)
        }
    }

    private suspend fun openAiFixture(
        block: suspend (
            peer: WebSocket,
            messages: Channel<JsonObject>,
            session: VolcRealtimeSession,
            observed: Channel<VolcRealtimeEvent>,
        ) -> Unit,
    ) {
        val server = MockWebServer()
        val socket = CompletableDeferred<WebSocket>()
        val messages = Channel<JsonObject>(32)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket.complete(webSocket)
                webSocket.send("""{"type":"session.created"}""")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.trySend(Json.parseToJsonElement(text).jsonObject)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }))
        server.start()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath + "?" + request.url.encodedQuery)).build())
        }.build()
        try {
            withTimeout(6_000) {
                val connecting = async(Dispatchers.IO) {
                    VolcRealtimeClient(http, OpenAiCallProtocol.ENDPOINT).connect(
                        VolcRealtimeCredentials(apiKey = "test-only"),
                        VolcRealtimeConfig(
                            systemPrompt = "hi",
                            speaker = "marin",
                            model = "gpt-realtime",
                            agentTools = true,
                            protocol = CallVoiceProtocol.OPENAI_REALTIME,
                            screenVisionTool = true,
                        ),
                    )
                }
                val peer = socket.await()
                assertEquals("session.update", messages.receive().getValue("type").jsonPrimitive.content)
                peer.send("""{"type":"session.updated"}""")
                val session = connecting.await()
                val observed = Channel<VolcRealtimeEvent>(32)
                val collector = launch { session.events.collect { observed.send(it) } }
                try {
                    block(peer, messages, session, observed)
                } finally {
                    session.close()
                    session.awaitClosed()
                    collector.join()
                }
            }
        } finally {
            server.shutdown()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
