package com.wangzan101.mika.calls

import com.wangzan101.mika.core.frontdesk.DeskToolSet
import com.wangzan101.mika.core.frontdesk.DeskTools
import com.wangzan101.mika.core.live.GeminiLiveProtocol
import java.io.IOException
import java.net.SocketTimeoutException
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
import kotlinx.serialization.json.boolean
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gemini Live（BidiGenerateContent）实时通话薄适配器端到端本地 WebSocket 测试。 */
class GeminiCallRealtimeSessionTest {

    @Test fun setupRegistersDeskToolsAndOptionalScreenVisionWithoutNonBlockingFlag() {
        val setup = GeminiCallRealtimeClient.buildSetup(
            VolcRealtimeConfig(
                systemPrompt = "board",
                speaker = "Kore",
                model = "gemini-2.5-flash-native-audio-preview-12-2025",
                agentTools = true,
                screenVisionTool = true,
                protocol = CallVoiceProtocol.GEMINI_LIVE,
            ),
        )
        assertEquals("Kore", setup.voiceName)
        assertFalse(setup.includeNonBlockingBehavior)
        assertTrue(setup.systemInstruction.contains("get_current_screen"))
        val expectedNames = DeskTools.specs(DeskToolSet.User).map { it.getValue("name").jsonPrimitive.content } + DeskTools.GET_CURRENT_SCREEN
        assertEquals(expectedNames, setup.tools.map { it.spec.name })

        // 确认生成的 setup 帧不包含 additionalProperties，且无参数工具 get_current_screen 不带空 parameters
        val wire = Json.parseToJsonElement(GeminiLiveProtocol.buildSetupFrame(setup)).jsonObject
        val decls = wire.getValue("setup").jsonObject.getValue("tools").jsonArray
            .single().jsonObject.getValue("functionDeclarations").jsonArray
        val screenDecl = decls.first { it.jsonObject.getValue("name").jsonPrimitive.content == DeskTools.GET_CURRENT_SCREEN }.jsonObject
        assertFalse(screenDecl.containsKey("parameters"))
        assertFalse(wire.toString().contains("additionalProperties"))
    }

    @Test fun errorMappingClassifiesAuthQuotaTimeoutAndProviderErrors() {
        assertEquals(VolcRealtimeException.Kind.TIMEOUT, GeminiCallRealtimeClient.mapConnectError(SocketTimeoutException("t")).kind)
        assertEquals(VolcRealtimeException.Kind.AUTH, GeminiCallRealtimeClient.mapConnectError(IOException("Gemini Live 连接失败 (status=401): Unauthorized")).kind)
        assertEquals(VolcRealtimeException.Kind.RATE_LIMITED, GeminiCallRealtimeClient.mapConnectError(IOException("Gemini Live 连接失败 (status=429): RESOURCE_EXHAUSTED")).kind)
        assertEquals(VolcRealtimeException.Kind.PROVIDER, GeminiCallRealtimeClient.mapConnectError(IOException("Gemini Live 会话关闭 (1008): unsupported model")).kind)
        assertEquals(VolcRealtimeException.Kind.AUTH, GeminiCallRealtimeClient.mapCloseError(1008, "API key not valid", null).kind)
        assertEquals(VolcRealtimeException.Kind.RATE_LIMITED, GeminiCallRealtimeClient.mapCloseError(1011, "RESOURCE_EXHAUSTED quota", null).kind)
    }

    @Test fun geminiLiveSessionBridgesAudioTranscriptsToolsVisionAndInvalidation() = runBlocking {
        val server = MockWebServer()
        val socket = CompletableDeferred<WebSocket>()
        val messages = Channel<JsonObject>(32)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket.complete(webSocket)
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
            assertEquals("gemini-test-key", request.header("x-goog-api-key"))
            assertTrue(request.url.encodedPath.endsWith(GeminiLiveProtocol.WS_PATH))
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()

        try {
            withTimeout(6_000) {
                val connecting = async(Dispatchers.IO) {
                    GeminiCallRealtimeClient(http, GeminiLiveProtocol.DEFAULT_ENDPOINT).connect(
                        VolcRealtimeCredentials(apiKey = "gemini-test-key"),
                        VolcRealtimeConfig(
                            systemPrompt = "",
                            speaker = "Aoede",
                            model = GeminiLiveProtocol.DEFAULT_MODEL,
                            agentTools = true,
                            screenVisionTool = true,
                            protocol = CallVoiceProtocol.GEMINI_LIVE,
                        ),
                    )
                }
                val peer = socket.await()
                val setupFrame = messages.receive()
                assertTrue(setupFrame.containsKey("setup"))
                peer.send("""{"setupComplete":{}}""")
                val session = connecting.await()

                val observed = Channel<VolcRealtimeEvent>(32)
                val collector = launch { session.events.collect { observed.send(it) } }

                // 1. 音频 16kHz PCM 直传（无需重采样）
                val pcm = ByteArray(640) { (it % 127).toByte() }
                assertTrue(session.sendPcm16(pcm))
                val audioMsg = messages.receive()
                val audioObj = audioMsg.getValue("realtimeInput").jsonObject.getValue("audio").jsonObject
                assertEquals("audio/pcm;rate=16000", audioObj.getValue("mimeType").jsonPrimitive.content)
                assertArrayEquals(pcm, Base64.getDecoder().decode(audioObj.getValue("data").jsonPrimitive.content))

                // 2. 用户边说边来 ToolCalls（无 InputTranscriptCompleted，且可选字段 note 为 null）：必须先 flush final UserTranscript 再发 FunctionCall
                peer.send("""{"serverContent":{"inputTranscription":{"text":"幫我"}}}""")
                peer.send("""{"serverContent":{"inputTranscription":{"text":"幫我打開淘寶"}}}""")
                peer.send("""{"toolCall":{"functionCalls":[{"id":"c1","name":"dispatch_task","args":{"words":"帮我打开淘宝","title":"打开淘宝","note":null}}]}}""")

                assertEquals(VolcRealtimeEvent.UserSpeaking, observed.receive())
                val partial1 = observed.receive() as VolcRealtimeEvent.UserTranscript
                assertEquals("幫我", partial1.text)
                assertFalse(partial1.isFinal)
                val partial2 = observed.receive() as VolcRealtimeEvent.UserTranscript
                assertEquals("幫我打開淘寶", partial2.text)
                assertFalse(partial2.isFinal)
                val flushedFinal = observed.receive() as VolcRealtimeEvent.UserTranscript
                assertEquals("幫我打開淘寶", flushedFinal.text)
                assertTrue(flushedFinal.isFinal && flushedFinal.isCompleteFinal && flushedFinal.isCurrentTurn)
                assertEquals(VolcRealtimeEvent.UserSpeechEnded, observed.receive())
                val dispatchCall = observed.receive() as VolcRealtimeEvent.FunctionCall
                assertEquals("c1", dispatchCall.callId)
                assertEquals(DeskTools.DISPATCH, dispatchCall.name)
                assertFalse("null 可选字段应被剔除", dispatchCall.arguments.containsKey("note"))

                // 回传工具结果时自动补齐 name
                assertTrue(session.sendToolResult("c1", buildJsonObject { put("status", "started"); put("task_id", "t1") }))
                val tr1 = messages.receive().getValue("toolResponse").jsonObject.getValue("functionResponses").jsonArray.single().jsonObject
                assertEquals("c1", tr1.getValue("id").jsonPrimitive.content)
                assertEquals(DeskTools.DISPATCH, tr1.getValue("name").jsonPrimitive.content)

                // 3. 看屏工具：先发 realtimeInput.video JPEG 帧，再发 toolResponse
                assertFalse("未看屏前 invalidate 应为 no-op", session.invalidateScreenImage("screen updated"))
                peer.send("""{"toolCall":{"functionCalls":[{"id":"s1","name":"get_current_screen","args":{}}]}}""")
                val screenCall = observed.receive() as VolcRealtimeEvent.FunctionCall
                assertEquals("s1", screenCall.callId)
                assertEquals(DeskTools.GET_CURRENT_SCREEN, screenCall.name)

                val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4)
                assertTrue(
                    session.sendToolResultWithImage(
                        callId = "s1",
                        result = buildJsonObject { put("status", "ok"); put("surface", "phone"); put("app", "淘宝") },
                        imageJpeg = jpeg,
                        imageCaption = "淘宝",
                    ),
                )
                val videoFrame = messages.receive().getValue("realtimeInput").jsonObject.getValue("video").jsonObject
                assertEquals("image/jpeg", videoFrame.getValue("mimeType").jsonPrimitive.content)
                assertArrayEquals(jpeg, Base64.getDecoder().decode(videoFrame.getValue("data").jsonPrimitive.content))
                val tr2 = messages.receive().getValue("toolResponse").jsonObject.getValue("functionResponses").jsonArray.single().jsonObject
                assertEquals("s1", tr2.getValue("id").jsonPrimitive.content)
                assertEquals(DeskTools.GET_CURRENT_SCREEN, tr2.getValue("name").jsonPrimitive.content)

                // 4. 画面变化静默提示（turnComplete = false），且第二次幂等跳过
                assertTrue(session.invalidateScreenImage("[Screen updated] call get_current_screen again"))
                val ctx = messages.receive().getValue("clientContent").jsonObject
                assertFalse(ctx.getValue("turnComplete").jsonPrimitive.boolean)
                assertFalse(session.invalidateScreenImage("[Screen updated] again"))

                // 5. 模型回复音频 + 字幕 + TurnComplete + 汇报完成回调
                val noticeDone = CompletableDeferred<Boolean>()
                assertTrue(session.sendNotice("淘宝打开好了") { noticeDone.complete(it) })
                val noticeFrame = messages.receive().getValue("clientContent").jsonObject
                assertTrue(noticeFrame.getValue("turnComplete").jsonPrimitive.boolean)
                val audioB64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
                peer.send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$audioB64"}}]},"outputTranscription":{"text":"打开好了"},"turnComplete":true}}""")
                assertEquals(VolcRealtimeEvent.AssistantAudioStarted, observed.receive())
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), (observed.receive() as VolcRealtimeEvent.Audio).pcm)
                assertEquals(VolcRealtimeEvent.AssistantTranscript("打开好了"), observed.receive())
                assertEquals(VolcRealtimeEvent.AssistantAudioEnded, observed.receive())
                assertEquals(VolcRealtimeEvent.AssistantTextEnded, observed.receive())
                assertEquals(true, noticeDone.await())

                session.close()
                collector.join()
            }
        } finally {
            server.shutdown()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
