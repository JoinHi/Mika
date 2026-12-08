package com.wangzan101.mika.voice.model

import java.net.URI
import java.time.LocalDate

/**
 * 服务商已宣布下线的语音模型,两类:
 * - [table]:旧 id → 同一接口上的官方替代 id,按请求的主机和能力分开。语音目录加载时把存着的旧 id 一次换掉
 *   ([VoiceCatalogStore.retireModels]);发请求前再按这张表换一遍(转写、实时通话),兜住还没进目录的旧配置。
 * - [shutdowns]:同一接口上没有替代、到期整条停掉的模型。到期前照常用;到期后目录里去掉这项能力,
 *   选着它的退回内置(朗读退回系统朗读),并记下名字给语音模型页提示一次;预设和聊天账号派生也不再提供。
 * 以后再有模型下线往这两张表里续加。
 */
object RetiredVoiceModels {
    data class Retirement(val host: String, val capability: VoiceCapability, val from: String, val to: String)

    /** [host] 上做 [capability] 的 [ids] 从 [date] 起停用,同一接口没有替代。 */
    data class Shutdown(val host: String, val capability: VoiceCapability, val ids: Set<String>, val date: LocalDate)

    const val OPENAI_HOST = "api.openai.com"

    /** 来源:https://platform.openai.com/docs/deprecations */
    val table: List<Retirement> = buildList {
        // 2027-02-26 下线;gpt-live-transcribe 是独立的实时转写会话,Mika 的整段上传走 gpt-transcribe
        listOf("gpt-4o-transcribe", "gpt-4o-mini-transcribe", "gpt-4o-mini-transcribe-2025-12-15", "whisper-1").forEach {
            add(Retirement(OPENAI_HOST, VoiceCapability.STT, it, "gpt-transcribe"))
        }
        // 2027-01-20 下线
        listOf("gpt-realtime", "gpt-realtime-2025-08-28").forEach {
            add(Retirement(OPENAI_HOST, VoiceCapability.REALTIME, it, "gpt-realtime-2.1"))
        }
        listOf("gpt-realtime-mini", "gpt-realtime-mini-2025-12-15", "gpt-realtime-mini-2025-10-06").forEach {
            add(Retirement(OPENAI_HOST, VoiceCapability.REALTIME, it, "gpt-realtime-2.1-mini"))
        }
    }

    /** 来源:https://platform.openai.com/docs/deprecations */
    val shutdowns: List<Shutdown> = listOf(
        // /v1/audio/speech 整条下线;官方替代 gpt-realtime-2.1-mini 不走这个接口
        Shutdown(OPENAI_HOST, VoiceCapability.TTS,
            setOf("gpt-4o-mini-tts", "gpt-4o-mini-tts-2025-03-20", "gpt-4o-mini-tts-2025-12-15", "tts-1", "tts-1-hd"),
            LocalDate.of(2027, 1, 6)),
    )

    /** [id] 在 [host] 上做 [capability] 到 [today] 是否已停用(无替代)。 */
    fun shutDown(host: String?, capability: VoiceCapability, id: String, today: LocalDate = LocalDate.now()): Boolean {
        if (host == null) return false
        return shutdowns.any {
            it.capability == capability && id in it.ids && it.host.equals(host, ignoreCase = true) && !today.isBefore(it.date)
        }
    }

    /** [ids] 里到 [today] 还能在 [host] 上做 [capability] 的那些;预设和派生用它跳过已停用的。 */
    fun available(host: String, capability: VoiceCapability, ids: List<String>, today: LocalDate = LocalDate.now()): List<String> =
        ids.filterNot { shutDown(host, capability, it, today) }

    /** [id] 在 [host] 上做 [capability] 已下线时的替代 id;不在表里返回 null。 */
    fun replacement(host: String?, capability: VoiceCapability, id: String): String? {
        if (host == null) return null
        return table.firstOrNull { it.capability == capability && it.from == id && it.host.equals(host, ignoreCase = true) }?.to
    }

    /** 表里有没有这个 id(不看主机);用来省掉不相干模型的主机查询。 */
    fun listed(capability: VoiceCapability, id: String): Boolean =
        table.any { it.capability == capability && it.from == id } || shutdowns.any { it.capability == capability && id in it.ids }

    /** 下线了换成替代 id,否则原样。 */
    fun current(host: String?, capability: VoiceCapability, id: String): String = replacement(host, capability, id) ?: id

    /** 接口地址(https / wss 都行)的主机;解析不了返回 null。 */
    fun hostOf(url: String): String? = runCatching { URI(url.trim()).host }.getOrNull()
}
