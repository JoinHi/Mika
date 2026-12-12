package com.wangzan101.mika.calls

import com.wangzan101.mika.calls.VolcRealtimeProtocol.string
import com.wangzan101.mika.core.assembly.DeskToolIndex
import com.wangzan101.mika.core.frontdesk.DeskPrompt
import com.wangzan101.mika.core.frontdesk.DeskToolSet
import com.wangzan101.mika.core.frontdesk.DeskTools
import com.wangzan101.mika.voice.model.RetiredVoiceModels
import com.wangzan101.mika.voice.model.VoiceCapability
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** OpenAI GA Realtime WebSocket messages. The phone audio bridge supplies 16 kHz PCM. */
internal object OpenAiCallProtocol {
    const val ENDPOINT = "wss://api.openai.com/v1/realtime"
    const val MODEL = "gpt-realtime-2.1"
    /** 把对方说的话转成文字用的模型(会话里的输入转写)。 */
    const val TRANSCRIBE_MODEL = "gpt-transcribe"
    const val VOICE = "marin"

    /**
     * 朗读(文字进、声音出)用的模型。OpenAI 的 `/v1/audio/speech` 模型(gpt-4o-mini-tts、tts-1 一族)2027-01-06 下线,
     * 官方替代 gpt-realtime-2.1-mini 只走 Realtime:https://developers.openai.com/api/docs/guides/text-to-speech
     */
    const val SPEECH_MODEL = "gpt-realtime-2.1-mini"
    const val SPEECH_RATE = 24000

    /** Realtime 的内置声音;`/audio/speech` 才有的 fable、nova、onyx 不在里面。 */
    val SPEECH_VOICES = listOf("marin", "cedar", "alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse")

    /** `/audio/speech` 才有、Realtime 没有的声音换成默认声音;别的(自定义声音、兼容服务自己的)原样。 */
    fun speechVoice(voice: String): String = voice.trim().let { if (it.isEmpty() || it in SPEECH_ONLY_VOICES) VOICE else it }

    private val SPEECH_ONLY_VOICES = setOf("fable", "nova", "onyx")

    private const val READ_ALOUD = "You are a text-to-speech voice. Read the given text aloud exactly as written, word for word, " +
        "in the language it is written in. Do not answer it, comment on it, translate it or add anything."

    /** 朗读会话:只出声音,24 kHz PCM;语速只能在会话上设(0.25–1.5)。 */
    fun speechSession(voice: String, speed: Float) = buildJsonObject {
        put("type", "session.update")
        putJsonObject("session") {
            put("type", "realtime")
            put("instructions", READ_ALOUD)
            put("output_modalities", JsonArray(listOf(JsonPrimitive("audio"))))
            putJsonObject("audio") {
                putJsonObject("output") {
                    putJsonObject("format") { put("type", "audio/pcm"); put("rate", SPEECH_RATE) }
                    put("voice", voice)
                    put("speed", speed.coerceIn(0.25f, 1.5f))
                }
            }
        }
    }.toString()

    /** 照念 [text] 的一次回复;不进对话(`conversation: none`),同一会话里念下一段不受前一段影响。 */
    fun readAloud(text: String) = buildJsonObject {
        put("type", "response.create")
        putJsonObject("response") {
            put("conversation", "none")
            put("input", JsonArray(emptyList()))
            put("output_modalities", JsonArray(listOf(JsonPrimitive("audio"))))
            put("instructions", "$READ_ALOUD\n\nSay exactly the following text:\n\n$text")
        }
    }.toString()

    /** Compatible servers (e.g. LocalAI) would try to load OpenAI's STT name; let them keep their own. */
    fun transcriptionModel(url: okhttp3.HttpUrl): String? = TRANSCRIBE_MODEL.takeIf { url.host == "api.openai.com" }

    /**
     * 连接地址:用配置里填的 wss 地址(兼容 OpenAI Realtime 事件协议的服务也能接,如阿里云百炼),
     * 地址里没带 `model` 参数时补上配置的模型;服务商已下线的模型换成替代(见 [RetiredVoiceModels])。
     */
    fun url(endpoint: String, model: String): okhttp3.HttpUrl {
        val base = endpoint.trim().ifEmpty { ENDPOINT }
        requireCall(base.startsWith("wss://")) { CallMsg.ENDPOINT_INVALID() }
        val parsed = (("https://" + base.removePrefix("wss://")).toHttpUrlOrNull() ?: throw CallInvalid(CallMsg.ENDPOINT_INVALID()))
        return if (parsed.queryParameter("model") != null) parsed
        else parsed.newBuilder()
            .addQueryParameter("model", RetiredVoiceModels.current(parsed.host, VoiceCapability.REALTIME, model)).build()
    }

    fun configure(config: VolcRealtimeConfig, transcriptionModel: String? = TRANSCRIBE_MODEL) = buildJsonObject {
        put("type", "session.update")
        putJsonObject("session") {
            put("type", "realtime")
            put("instructions", instructions(config))
            val format = buildJsonObject { put("type", "audio/pcm"); put("rate", 24000) }
            putJsonObject("audio") {
                putJsonObject("input") {
                    put("format", format)
                    putJsonObject("transcription") { transcriptionModel?.let { put("model", it) } }
                    putJsonObject("turn_detection") { put("type", "server_vad") }
                }
                putJsonObject("output") { put("format", format); put("voice", config.speaker) }
            }
            val tools = buildList<JsonElement> {
                if (config.enablePhoneDtmf) addAll(VolcRealtimeProtocol.phoneCallTools(config.languageTag))
                if (config.agentTools) {
                    addAll(DeskTools.specs(DeskToolSet.User))
                    if (config.screenVisionTool) add(DeskTools.screenSpec())
                }
            }
            if (tools.isNotEmpty()) put("tools", JsonArray(tools))
        }
    }.toString()

    /** In-app call makes the model the front desk, so the spoken desk prompt leads the instructions. */
    private fun instructions(config: VolcRealtimeConfig): String = if (config.agentTools) {
        listOf(
            DeskPrompt.user(spoken = true, persona = config.deskPersona, toolIndex = DeskToolIndex.text),
            if (config.screenVisionTool) SCREEN_VISION_INSTRUCTIONS else "",
            config.systemPrompt,
        ).filter { it.isNotBlank() }.joinToString("\n\n")
    } else config.systemPrompt

    internal const val SCREEN_VISION_INSTRUCTIONS =
        "During this voice call, app operations stay open on a persistent virtual screen that both you and the user can keep using. " +
            "Decide on every turn whether you need to see the current virtual screen: whenever the user asks what is on the page, " +
            "asks about items, prices, text, layout, task progress on screen, or follows up after scrolling or touching the virtual screen, " +
            "call get_current_screen first instead of guessing or relying on an older page. Never call get_current_screen for unrelated small talk. " +
            "If it reports no_screen_open, no app is open on the virtual screen yet — use dispatch_task if the user wants you to open one. " +
            "If it reports screen_restricted, tell the user plainly that the current page is protected by privacy settings and cannot be viewed."

    fun errorKind(error: JsonObject?): VolcRealtimeException.Kind {
        val code = error?.string("code")
        val type = error?.string("type")
        return when {
            code == "invalid_api_key" || code == "insufficient_permissions" -> VolcRealtimeException.Kind.AUTH
            code == "rate_limit_exceeded" || code == "insufficient_quota" || code == "credit_balance_exhausted" ||
                type == "insufficient_quota" -> VolcRealtimeException.Kind.RATE_LIMITED
            else -> VolcRealtimeException.Kind.PROVIDER
        }
    }

    fun truncate(itemId: String, index: Int, playedMs: Int) = buildJsonObject {
        put("type", "conversation.item.truncate")
        put("item_id", itemId)
        put("content_index", index)
        put("audio_end_ms", playedMs)
    }.toString()

    fun greeting(text: String, noticeId: String? = null) = buildJsonObject {
        put("type", "response.create")
        putJsonObject("response") {
            put("instructions", "Speak this greeting verbatim: " + text)
            put("tool_choice", "none")
            noticeId?.let { putJsonObject("metadata") { put("mika_notice_id", it) } }
        }
    }.toString()

    /** 给模型的一条提示:作为 system 文字项进对话(不是对方说的话);要模型接着说就再发 [respond]。 */
    fun systemNote(text: String) = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "message")
            put("role", "system")
            put("content", JsonArray(listOf(buildJsonObject {
                put("type", "input_text")
                put("text", text)
            })))
        }
    }.toString()

    /** 请模型按现有上下文回一段话(不带 instructions,不是照念)。 */
    fun respond(noticeId: String? = null) = buildJsonObject {
        put("type", "response.create")
        noticeId?.let { id -> putJsonObject("response") { putJsonObject("metadata") { put("mika_notice_id", id) } } }
    }.toString()

    fun toolResult(id: String, result: JsonObject) = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", id)
            put("output", result.toString())
        }
    }.toString()

    /**
     * OpenAI GA Realtime 视觉帧：图片只能经 `role: "user"` 的 `conversation.item.create` 发送，
     * 携带 `input_image`（Base64 Data URI）和短说明，并指定短 `itemId` 以便下次更新前用 [deleteItem] 精确删除。
     */
    fun userImageItem(itemId: String, text: String, jpegBase64: String) = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("id", itemId)
            put("type", "message")
            put("role", "user")
            put("content", JsonArray(buildList {
                if (text.isNotBlank()) add(buildJsonObject {
                    put("type", "input_text")
                    put("text", text)
                })
                add(buildJsonObject {
                    put("type", "input_image")
                    put("image_url", "data:image/jpeg;base64,$jpegBase64")
                })
            }))
        }
    }.toString()

    /** 从当前 OpenAI 会话上下文删除指定条目（发新截图前删旧图、或画面变更时清旧图防幻觉）。 */
    fun deleteItem(itemId: String) = buildJsonObject {
        put("type", "conversation.item.delete")
        put("item_id", itemId)
    }.toString()

    /**
     * 判断 OpenAI 兼容端点是否拒收了 `input_image` 条目：此类错误不致命，应在本会话内熔断降级为纯文本摘要，
     * 绝不把整通通话断开。认证与限流错误仍按致命错误处理。
     */
    fun isImageUnsupportedError(error: JsonObject?, pendingImageItemId: String?): Boolean {
        if (error == null) return false
        val code = error.string("code")?.lowercase().orEmpty()
        val type = error.string("type")?.lowercase().orEmpty()
        if (code in setOf("invalid_api_key", "insufficient_permissions", "rate_limit_exceeded", "insufficient_quota", "credit_balance_exhausted") ||
            type == "insufficient_quota"
        ) return false
        val msg = error.string("message")?.lowercase().orEmpty()
        val param = error.string("param")?.lowercase().orEmpty()
        if ("input_image" in msg || "image_url" in msg || "input_image" in param || "image_url" in param) return true
        if (pendingImageItemId != null) {
            if (pendingImageItemId.lowercase() in msg) return true
            if ("image" in msg || "modality" in msg || "content_type" in code || "unsupported" in code ||
                ("content" in param && ("invalid" in code || "unsupported" in msg || "not supported" in msg))
            ) return true
        }
        return false
    }
}

/** Stateful linear interpolation, three output samples per two input samples. */
internal class CallPcm16To24 {
    private var previous = 0
    private var first: Int? = null

    fun convert(bytes: ByteArray, count: Int): ByteArray {
        val pairs = (count / 2 + if (first == null) 0 else 1) / 2
        val output = ByteArray(pairs * 6)
        var offset = 0
        fun write(value: Int) {
            output[offset++] = value.toByte()
            output[offset++] = (value shr 8).toByte()
        }
        for (i in 0 until count step 2) {
            val sample = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
            val a = first
            if (a == null) first = sample else {
                write((previous * 2 + a) / 3)
                write(a)
                write((a + 2 * sample) / 3)
                previous = sample
                first = null
            }
        }
        return output
    }
}
