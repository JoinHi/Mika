package com.wangzan101.mika.calls

import android.util.Log
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.calls.VolcRealtimeProtocol.string
import com.wangzan101.mika.core.assembly.DeskToolIndex
import com.wangzan101.mika.core.frontdesk.DeskPrompt
import com.wangzan101.mika.core.frontdesk.DeskToolSet
import com.wangzan101.mika.core.frontdesk.DeskTools
import com.wangzan101.mika.core.live.GeminiLiveClient
import com.wangzan101.mika.core.live.GeminiLiveProtocol
import com.wangzan101.mika.core.live.GeminiLiveSetup
import com.wangzan101.mika.core.live.LiveRealtimeSession
import com.wangzan101.mika.core.live.LiveSessionEvent
import com.wangzan101.mika.core.live.LiveToolBehavior
import com.wangzan101.mika.core.live.LiveToolSpec
import com.wangzan101.mika.core.model.ToolSpec
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

/**
 * Gemini Live（BidiGenerateContent）实时通话客户端：复用 `core/live` 的 [GeminiLiveClient] 与 [GeminiLiveProtocol]，
 * 产出标准 [CallRealtimeSession]，让现有 `VoiceCallSession` / `VoiceDeskBridge` / 常驻虚拟屏零改动接入 Gemini 实时语音。
 */
class GeminiCallRealtimeClient internal constructor(
    private val liveClient: GeminiLiveClient,
    private val endpoint: String = GeminiLiveProtocol.DEFAULT_ENDPOINT,
) {
    constructor(endpoint: String = GeminiLiveProtocol.DEFAULT_ENDPOINT) : this(GeminiLiveClient(), endpoint)
    internal constructor(http: OkHttpClient, endpoint: String = GeminiLiveProtocol.DEFAULT_ENDPOINT, connectTimeoutMs: Long = 15_000L) :
        this(GeminiLiveClient(http = http, connectTimeoutMs = connectTimeoutMs), endpoint)

    suspend fun connect(
        credentials: VolcRealtimeCredentials,
        config: VolcRealtimeConfig,
    ): CallRealtimeSession {
        if (!credentials.valid || credentials.apiKey.isBlank()) {
            throw VolcRealtimeException(VolcRealtimeException.Kind.AUTH)
        }
        val base = endpoint.trim().ifBlank { GeminiLiveProtocol.DEFAULT_ENDPOINT }
        val setup = buildSetup(config)
        if (BuildConfig.DEBUG) runCatching {
            Log.d(
                "MikaRealtime",
                "connect protocol=GEMINI_LIVE model=${setup.model} voice=${setup.voiceName} " +
                    "tools=${setup.tools.size} screenVision=${config.screenVisionTool}",
            )
        }
        val session = try {
            liveClient.connect(baseUrl = base, apiKey = credentials.apiKey, setup = setup)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) runCatching {
                Log.w("MikaRealtime", "gemini connect failed: ${e.javaClass.simpleName}:${e.message}")
            }
            throw mapConnectError(e)
        }
        return GeminiCallRealtimeSession(session, config)
    }

    internal companion object {
        fun buildSetup(config: VolcRealtimeConfig): GeminiLiveSetup {
            val instructions = if (config.agentTools) {
                listOf(
                    DeskPrompt.user(spoken = true, persona = config.deskPersona, toolIndex = DeskToolIndex.text),
                    if (config.screenVisionTool) OpenAiCallProtocol.SCREEN_VISION_INSTRUCTIONS else "",
                    config.systemPrompt,
                ).filter { it.isNotBlank() }.joinToString("\n\n")
            } else {
                config.systemPrompt
            }
            val rawTools = buildList<JsonObject> {
                if (config.enablePhoneDtmf) {
                    VolcRealtimeProtocol.phoneCallTools(config.languageTag)
                        .filterIsInstance<JsonObject>()
                        .forEach(::add)
                }
                if (config.agentTools) {
                    addAll(DeskTools.specs(DeskToolSet.User))
                    if (config.screenVisionTool) add(DeskTools.screenSpec())
                }
            }
            val tools = rawTools.mapNotNull { spec ->
                val name = spec.string("name") ?: return@mapNotNull null
                val desc = spec.string("description").orEmpty()
                val params = (spec["parameters"] as? JsonObject)?.toString() ?: """{"type":"object","properties":{}}"""
                LiveToolSpec(ToolSpec(name, desc, params), LiveToolBehavior.BLOCKING)
            }
            return GeminiLiveSetup(
                model = config.model.trim().ifBlank { GeminiLiveProtocol.DEFAULT_MODEL },
                systemInstruction = instructions,
                voiceName = config.speaker.trim().ifBlank { GeminiLiveProtocol.DEFAULT_VOICE },
                tools = tools,
                enableSlidingWindow = true,
                enableTranscription = true,
                // 使用阻塞工具返回语义，确保 get_current_screen 截图送达后再回答，且兼容所有 Gemini Live 版本
                includeNonBlockingBehavior = false,
            )
        }

        fun mapConnectError(e: Throwable): VolcRealtimeException {
            if (e is VolcRealtimeException) return e
            if (e is SocketTimeoutException) return VolcRealtimeException(VolcRealtimeException.Kind.TIMEOUT)
            val msg = e.message.orEmpty()
            val status = HTTP_STATUS_RE.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
            return when {
                status == 401 || status == 403 || isAuthMessage(msg) ->
                    VolcRealtimeException(VolcRealtimeException.Kind.AUTH, status?.toLong())
                status == 429 || isQuotaMessage(msg) ->
                    VolcRealtimeException(VolcRealtimeException.Kind.RATE_LIMITED, status?.toLong())
                status != null && status >= 400 ->
                    VolcRealtimeException(VolcRealtimeException.Kind.PROVIDER, status.toLong())
                "会话关闭" in msg || "server error" in msg.lowercase() ->
                    VolcRealtimeException(VolcRealtimeException.Kind.PROVIDER)
                e is IllegalArgumentException ->
                    VolcRealtimeException(VolcRealtimeException.Kind.PROVIDER)
                e is IOException ->
                    VolcRealtimeException(VolcRealtimeException.Kind.NETWORK)
                else ->
                    VolcRealtimeException(VolcRealtimeException.Kind.PROVIDER)
            }
        }

        fun mapCloseError(code: Int, reason: String, error: Throwable?): VolcRealtimeException {
            val combined = "$reason ${error?.message.orEmpty()}"
            return when {
                code == 401 || code == 403 || isAuthMessage(combined) ->
                    VolcRealtimeException(VolcRealtimeException.Kind.AUTH, code.takeIf { it > 0 }?.toLong())
                code == 429 || isQuotaMessage(combined) ->
                    VolcRealtimeException(VolcRealtimeException.Kind.RATE_LIMITED, code.takeIf { it > 0 }?.toLong())
                code in 1002..1015 || code >= 400 ->
                    VolcRealtimeException(VolcRealtimeException.Kind.PROVIDER, code.toLong())
                error is IOException ->
                    VolcRealtimeException(VolcRealtimeException.Kind.NETWORK)
                else ->
                    VolcRealtimeException(VolcRealtimeException.Kind.NETWORK, code.takeIf { it > 0 }?.toLong())
            }
        }

        private fun isAuthMessage(msg: String): Boolean {
            val low = msg.lowercase()
            return "api key" in low || "unauthenticated" in low || "permission_denied" in low || "invalid_api_key" in low
        }

        private fun isQuotaMessage(msg: String): Boolean {
            val low = msg.lowercase()
            return "resource_exhausted" in low || "quota" in low || "rate limit" in low || "too many requests" in low
        }

        private val HTTP_STATUS_RE = Regex("status=(\\d{3})")
    }
}

/**
 * 将 [LiveRealtimeSession]（Gemini Live）薄桥接为 [CallRealtimeSession]：
 * - 原生 16 kHz PCM 上行 / 24 kHz PCM 下行，无需重采样；
 * - 缓存 `callId -> toolName` 以满足 Gemini `toolResponse` 必填 `name` 要求；
 * - `sendToolResultWithImage` 先发 `realtimeInput.video` JPEG 帧再发 `toolResponse`；
 * - 收到 `ToolCalls` 前自动 flush 累积中的用户输入转写，确保 `VoiceCallRequest` 写操作门禁正常放行。
 */
internal class GeminiCallRealtimeSession(
    private val live: LiveRealtimeSession,
    private val config: VolcRealtimeConfig,
) : CallRealtimeSession {
    private val lock = Any()
    private val closedByClient = AtomicBoolean(false)
    private val collecting = AtomicBoolean(false)
    private val callNames = LinkedHashMap<String, String>()
    private val pendingNotices = ArrayDeque<(Boolean) -> Unit>()
    @Volatile private var muted = false
    @Volatile private var screenContextServed = false

    override val inputSampleRate: Int = GeminiLiveProtocol.INPUT_SAMPLE_RATE
    override val outputSampleRate: Int = GeminiLiveProtocol.OUTPUT_SAMPLE_RATE
    override val playbackBufferBytes: Int = VolcRealtimeProtocol.OPENAI_MAX_PENDING_BYTES

    override val events: Flow<VolcRealtimeEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "Realtime events have one consumer" }
        val userBuffer = StringBuilder()
        var userFinalizedInTurn = false
        var assistantSpeaking = false
        var assistantHasText = false

        suspend fun flushUserTranscript() {
            val full = userBuffer.toString().trim()
            userBuffer.setLength(0)
            if (full.isEmpty()) return
            userFinalizedInTurn = true
            emit(
                VolcRealtimeEvent.UserTranscript(
                    text = full.take(MAX_TRANSCRIPT_CHARS),
                    isFinal = true,
                    isCompleteFinal = full.length <= MAX_TRANSCRIPT_CHARS,
                    isCurrentTurn = true,
                    hasUnresolvedPriorTurn = false,
                ),
            )
            emit(VolcRealtimeEvent.UserSpeechEnded)
        }

        try {
            live.events.collect { event ->
                when (event) {
                    LiveSessionEvent.SetupComplete,
                    is LiveSessionEvent.SessionResumptionUpdate,
                    is LiveSessionEvent.GoAway,
                    is LiveSessionEvent.UsageReport,
                    -> Unit

                    is LiveSessionEvent.InputTranscriptDelta -> {
                        val incoming = event.text
                        if (incoming.isEmpty()) return@collect
                        if (userBuffer.isEmpty()) {
                            userFinalizedInTurn = false
                            emit(VolcRealtimeEvent.UserSpeaking)
                        }
                        val prev = userBuffer.toString().trim()
                        if (prev.length >= 2 && incoming.trimStart().startsWith(prev)) {
                            userBuffer.setLength(0)
                            userBuffer.append(incoming.trimStart().take(MAX_TRANSCRIPT_CHARS))
                        } else if (userBuffer.length < MAX_TRANSCRIPT_CHARS) {
                            userBuffer.append(incoming.take(MAX_TRANSCRIPT_CHARS - userBuffer.length))
                        }
                        val snapshot = userBuffer.toString().trim()
                        if (snapshot.isNotEmpty()) {
                            emit(VolcRealtimeEvent.UserTranscript(snapshot, isFinal = false))
                        }
                    }

                    is LiveSessionEvent.InputTranscriptCompleted -> {
                        val buffered = userBuffer.toString().trim()
                        val incoming = event.text.trim()
                        val finalText = when {
                            incoming.isEmpty() -> buffered
                            buffered.isEmpty() -> incoming
                            buffered.length >= 2 && incoming.startsWith(buffered) -> incoming
                            else -> "$buffered$incoming"
                        }
                        if (userBuffer.isEmpty() && finalText.isNotEmpty()) {
                            emit(VolcRealtimeEvent.UserSpeaking)
                        }
                        userBuffer.setLength(0)
                        if (finalText.isNotEmpty()) {
                            userFinalizedInTurn = true
                            emit(
                                VolcRealtimeEvent.UserTranscript(
                                    text = finalText.take(MAX_TRANSCRIPT_CHARS),
                                    isFinal = true,
                                    isCompleteFinal = finalText.length <= MAX_TRANSCRIPT_CHARS,
                                    isCurrentTurn = true,
                                    hasUnresolvedPriorTurn = false,
                                ),
                            )
                            emit(VolcRealtimeEvent.UserSpeechEnded)
                        } else {
                            emit(VolcRealtimeEvent.UserSpeechEnded)
                            emit(VolcRealtimeEvent.UserTranscriptionEmpty)
                        }
                    }

                    is LiveSessionEvent.AudioDelta -> {
                        flushUserTranscript()
                        val pcm = event.pcm24kLe
                        if (pcm.isEmpty()) return@collect
                        if (!assistantSpeaking) {
                            assistantSpeaking = true
                            emit(VolcRealtimeEvent.AssistantAudioStarted)
                        }
                        for (i in pcm.indices step VolcRealtimeProtocol.MAX_OUTPUT_BYTES) {
                            val end = minOf(pcm.size, i + VolcRealtimeProtocol.MAX_OUTPUT_BYTES)
                            val chunk = if (i == 0 && end == pcm.size) pcm else pcm.copyOfRange(i, end)
                            emit(VolcRealtimeEvent.Audio(chunk))
                        }
                    }

                    is LiveSessionEvent.OutputTranscriptDelta -> {
                        flushUserTranscript()
                        if (event.text.isEmpty()) return@collect
                        assistantHasText = true
                        emit(VolcRealtimeEvent.AssistantTranscript(event.text))
                    }

                    LiveSessionEvent.Interrupted -> {
                        drainNotices(spoken = false)
                        if (assistantSpeaking) {
                            assistantSpeaking = false
                            emit(VolcRealtimeEvent.AssistantAudioEnded)
                        }
                        if (assistantHasText) {
                            assistantHasText = false
                            emit(VolcRealtimeEvent.AssistantTextEnded)
                        }
                        emit(VolcRealtimeEvent.UserSpeaking)
                        emit(VolcRealtimeEvent.AssistantInterrupted)
                    }

                    LiveSessionEvent.TurnComplete -> {
                        flushUserTranscript()
                        userFinalizedInTurn = false
                        finishOldestNotice(spoken = assistantSpeaking || assistantHasText)
                        if (assistantSpeaking) {
                            assistantSpeaking = false
                            emit(VolcRealtimeEvent.AssistantAudioEnded)
                        }
                        if (assistantHasText) {
                            assistantHasText = false
                            emit(VolcRealtimeEvent.AssistantTextEnded)
                        }
                    }

                    is LiveSessionEvent.ToolCalls -> {
                        // 先把本轮已累积的用户转写落为 final，避免 dispatch_task 等写工具早于 InputTranscriptCompleted 到达而被门禁拦截
                        val hadBuffered = userBuffer.isNotEmpty()
                        flushUserTranscript()
                        if (!hadBuffered && !userFinalizedInTurn) {
                            emit(VolcRealtimeEvent.UserSpeaking)
                        }
                        for (call in event.calls) {
                            // 兼容 Gemini 对可选字符串字段返回 null 的情况
                            val cleanArgs = JsonObject(call.args.filterValues { it !is JsonNull })
                            val error = validateToolCall(call.name, cleanArgs)
                            if (BuildConfig.DEBUG) runCatching {
                                Log.d("MikaRealtime", "gemini toolCall id=${call.id} name=${call.name} keys=${cleanArgs.keys} err=$error")
                            }
                            if (error != null) {
                                live.sendToolResponse(
                                    id = call.id,
                                    name = call.name,
                                    output = buildJsonObject { put("ok", false); put("error", error) },
                                )
                            } else {
                                synchronized(lock) { callNames[call.id] = call.name }
                                emit(VolcRealtimeEvent.FunctionCall(call.id, call.name, cleanArgs))
                            }
                        }
                    }

                    is LiveSessionEvent.ToolCallCancelled -> {
                        synchronized(lock) { event.ids.forEach(callNames::remove) }
                    }

                    is LiveSessionEvent.Closed -> {
                        drainNotices(spoken = false)
                        if (closedByClient.get() || event.code == 1000) {
                            emit(VolcRealtimeEvent.Closed)
                        } else {
                            if (BuildConfig.DEBUG) runCatching {
                                Log.w("MikaRealtime", "gemini closed code=${event.code} reason=${event.reason.take(240)}")
                            }
                            emit(VolcRealtimeEvent.Failed(GeminiCallRealtimeClient.mapCloseError(event.code, event.reason, event.error)))
                        }
                    }
                }
            }
        } finally {
            drainNotices(spoken = false)
        }
    }

    override fun sendPcm16(bytes: ByteArray, byteCount: Int): Boolean {
        if (closedByClient.get() || muted || byteCount !in 2..VolcRealtimeProtocol.MAX_INPUT_BYTES ||
            byteCount > bytes.size || byteCount % 2 != 0
        ) return false
        return live.sendAudioPcm16(bytes, byteCount)
    }

    override fun setMuted(muted: Boolean): Boolean {
        if (closedByClient.get()) return false
        val wasMuted = this.muted
        this.muted = muted
        if (muted && !wasMuted) {
            live.sendAudioStreamEnd()
        }
        return true
    }

    override fun sendGreeting(text: String): Boolean {
        if (closedByClient.get() || text.isBlank() || text.length > 1024) return false
        return live.sendUserText("Greet the user concisely in the same language, saying: $text", turnComplete = true)
    }

    override fun sendNotice(text: String, ended: (spoken: Boolean) -> Unit): Boolean {
        if (closedByClient.get() || text.isBlank() || text.length > VolcRealtimeProtocol.MAX_TOOL_RESULT_CHARS) return false
        val ok = live.sendContextUpdate("[Task update — tell the user briefly]: $text", triggerResponse = true)
        if (ok) synchronized(lock) { pendingNotices.addLast(ended) }
        return ok
    }

    override fun sendCue(text: String, ended: (spoken: Boolean) -> Unit): Boolean {
        if (closedByClient.get() || text.isBlank() || text.length > VolcRealtimeProtocol.MAX_TOOL_RESULT_CHARS) return false
        val ok = live.sendContextUpdate(text, triggerResponse = true)
        if (ok) synchronized(lock) { pendingNotices.addLast(ended) }
        return ok
    }

    override fun sendContext(text: String): Boolean {
        if (closedByClient.get() || text.isBlank() || text.length > VolcRealtimeProtocol.MAX_TOOL_RESULT_CHARS) return false
        return live.sendContextUpdate(text, triggerResponse = false)
    }

    override fun sendToolResult(callId: String, result: JsonObject): Boolean =
        sendToolResultWithImage(callId, result, imageJpeg = null, imageCaption = "")

    override fun sendToolResultWithImage(
        callId: String,
        result: JsonObject,
        imageJpeg: ByteArray?,
        imageCaption: String,
    ): Boolean {
        if (closedByClient.get() || !(config.enablePhoneDtmf || config.agentTools) ||
            result.toString().length > VolcRealtimeProtocol.MAX_TOOL_RESULT_CHARS
        ) return false
        val name = synchronized(lock) { callNames.remove(callId) } ?: return false
        if (imageJpeg != null && imageJpeg.isNotEmpty()) {
            live.sendVideoJpeg(imageJpeg)
            screenContextServed = true
        }
        if ((result["status"] as? JsonPrimitive)?.content == "ok" && result.containsKey("surface")) {
            screenContextServed = true
        }
        return live.sendToolResponse(id = callId, name = name, output = result)
    }

    override fun invalidateScreenImage(noticeText: String?): Boolean {
        if (closedByClient.get() || !screenContextServed) return false
        screenContextServed = false
        val note = noticeText?.trim().orEmpty()
        if (note.isEmpty() || note.length > VolcRealtimeProtocol.MAX_TOOL_RESULT_CHARS) return false
        return live.sendContextUpdate(note, triggerResponse = false)
    }

    override fun close() {
        if (closedByClient.compareAndSet(false, true)) {
            drainNotices(spoken = false)
            live.close()
        }
    }

    private fun validateToolCall(name: String, arguments: JsonObject): String? = when {
        name == VolcRealtimeProtocol.DTMF_FUNCTION && config.enablePhoneDtmf ->
            if (!VolcRealtimeProtocol.validDtmfArguments(arguments)) "invalid_arguments" else null
        name in VolcRealtimeProtocol.phoneDeskToolNames && config.enablePhoneDtmf ->
            if (!VolcRealtimeProtocol.validDeskArguments(name, arguments)) "invalid_arguments" else null
        name in VolcRealtimeProtocol.deskToolNames && config.agentTools ->
            if (!VolcRealtimeProtocol.validDeskArguments(name, arguments)) "invalid_arguments" else null
        name == DeskTools.GET_CURRENT_SCREEN && config.agentTools && config.screenVisionTool ->
            if (!VolcRealtimeProtocol.validDeskArguments(name, arguments)) "invalid_arguments" else null
        else -> "unsupported_tool"
    }

    private fun finishOldestNotice(spoken: Boolean) {
        val cb = synchronized(lock) { if (pendingNotices.isEmpty()) null else pendingNotices.removeFirst() }
        cb?.invoke(spoken)
    }

    private fun drainNotices(spoken: Boolean) {
        val all = synchronized(lock) {
            if (pendingNotices.isEmpty()) emptyList()
            else pendingNotices.toList().also { pendingNotices.clear() }
        }
        all.forEach { it(spoken) }
    }

    private companion object {
        const val MAX_TRANSCRIPT_CHARS = 16_384
    }
}
