package com.wangzan101.mika.calls

import com.wangzan101.mika.R
import com.wangzan101.mika.voice.cascade.CallUse
import com.wangzan101.mika.voice.model.CallEngine
import com.wangzan101.mika.voice.model.RealtimeSelectionController
import com.wangzan101.mika.voice.model.VoiceErrorCategory
import com.wangzan101.mika.voice.model.VoiceModelError
import com.wangzan101.mika.voice.model.VoiceModelRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.wangzan101.mika.calls.CallRuntime.Companion.STANDARD_PROFILE_ID

// 电话运行时:语音档案、通话语音选择与试音
fun CallRuntime.activeVoiceProfile(): CallVoiceProfile {
    val config = settings.state.value
    if (standardCalls) {
        val ready = cascade.blocker(CallUse.Phone) == null
        return CallVoiceProfile(id = STANDARD_PROFILE_ID, name = STANDARD_PROFILE_ID, credentialsConfigured = ready, connectionTested = ready)
    }
    if (realtimeController.migrated) {
        val ref = realtimeController.callCurrent()
        if (ref != null) {
            return runCatching { realtimeController.callProfile() }.getOrElse {
                CallVoiceProfile(id = ref.modelId, name = ref.modelId, credentialsConfigured = false, connectionTested = false)
            }
        }
        return CallVoiceProfile(id = config.activeVoiceProfileId, name = app.getString(R.string.calls_voice_default_name), credentialsConfigured = false, connectionTested = false)
    }
    return voiceProfiles.get(config.activeVoiceProfileId) ?: CallVoiceProfile(
        id = config.activeVoiceProfileId,
        name = app.getString(R.string.calls_voice_default_name),
        speaker = config.speaker,
        credentialsConfigured = config.credentialsConfigured,
        connectionTested = config.credentialsConfigured,
    )
}

internal suspend fun CallRuntime.loadVoiceProfiles() {
    if (realtimeController.migrated) {
        syncRealtimeState()
        return
    }
    val migrated = withContext(Dispatchers.IO) {
        try {
            voiceProfiles.migrateLegacy(settings.state.value, settings::readLegacyCredentials)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
    if (!migrated) return
    val config = settings.state.value
    val profile = voiceProfiles.get(config.activeVoiceProfileId)
    val next = config.copy(
        credentialsConfigured = profile?.credentialsConfigured == true,
        audioVerified = profile != null && voiceProfiles.isAudioVerified(profile.id, config.audioMode),
    )
    if (next != config) runCatching { settings.save(next) }
}

/** Mirrors the catalog verification state into [CallSettings] so every gate reads one source. */
internal fun CallRuntime.syncRealtimeState(mode: CallAudioMode = settings.state.value.audioMode) {
    val ref = callVoiceRef()
    runCatching {
        synchronized(settings) {
            settings.mirrorRealtimeState(
                credentialsConfigured = if (standardCalls) cascade.blocker(CallUse.Phone) == null
                else ref?.let { realtimeController.credentialsConfigured(it) } ?: false,
                audioVerified = ref?.let { realtimeController.isAudioVerified(it, mode) } ?: false,
            )
        }
    }
}

/** Legacy connection path uses the plain provider; after migration the catalog creates it. */
internal fun CallRuntime.realtimeProvider(): CallRealtimeProvider =
    if (realtimeController.migrated) realtimeController.callProvider() else ProfileRealtimeProvider()

suspend fun CallRuntime.selectVoiceProfile(id: String): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    if (realtimeController.migrated) {
        val profile = voiceProfiles.get(id) ?: return@onMain fail(CallMsg.VOICE_PROFILE_MISSING())
        val ref = RealtimeSelectionController.legacyProfileRef(id, profile.model)
        realtimeController.select(ref)
        val config = settings.state.value
        settings.save(config.copy(
            credentialsConfigured = realtimeController.credentialsConfigured(ref),
            audioVerified = realtimeController.isAudioVerified(ref, config.audioMode),
            autoAnswer = false,
        ))
        publish()
        return@onMain ok(CallMsg.VOICE_PROFILE_SELECTED(profile.name))
    }
    val profile = voiceProfiles.get(id) ?: return@onMain fail(CallMsg.VOICE_PROFILE_MISSING())
    settings.save(settings.state.value.copy(
        activeVoiceProfileId = profile.id,
        speaker = profile.speaker,
        credentialsConfigured = profile.credentialsConfigured,
        audioVerified = voiceProfiles.isAudioVerified(profile.id, settings.state.value.audioMode),
        autoAnswer = false,
    ))
    publish()
    ok(CallMsg.VOICE_PROFILE_SELECTED(profile.name))
}

/**
 * 迁移后选电话用的实时语音:[ref] 为 null 跟随「语音通话」,否则电话单独用 [ref](可带电话专用音色 [speaker])。
 * 实际用的模型变了就关掉自动接听,要用户在新模型上重新确认;凭据与验证镜像由目录同步。
 */
suspend fun CallRuntime.selectCallVoice(ref: VoiceModelRef?, speaker: String = ""): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    if (!realtimeController.migrated) return@onMain fail(CallMsg.VOICE_NOT_MIGRATED())
    val before = realtimeController.callCurrent()
    try {
        realtimeController.selectForCalls(ref, speaker)
    } catch (_: VoiceModelError) {
        return@onMain fail(CallMsg.VOICE_MODEL_MISSING())
    }
    val now = realtimeController.callCurrent()
    val config = settings.state.value
    settings.save(config.copy(
        credentialsConfigured = now?.let { realtimeController.credentialsConfigured(it) } ?: false,
        audioVerified = now?.let { realtimeController.isAudioVerified(it, config.audioMode) } ?: false,
        autoAnswer = config.autoAnswer && now == before,
    ))
    publish()
    ok(if (now == before) CallMsg.PHONE_VOICE_SAVED() else CallMsg.PHONE_VOICE_CHANGED())
}

/**
 * Phone calls' own engine and listen/speak models ([com.wangzan101.mika.voice.model.VoiceCatalogStore.setPhoneVoice]);
 * a null [engine] with no models makes phone calls follow the voice settings again, realtime choice included.
 */
suspend fun CallRuntime.selectPhoneVoice(engine: CallEngine?, stt: VoiceModelRef?, tts: VoiceModelRef?, ttsVoice: String = ""): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    if (!realtimeController.migrated) return@onMain fail(CallMsg.VOICE_NOT_MIGRATED())
    val before = standardCalls to callVoiceRef()
    realtimeController.catalog.setPhoneVoice(engine, stt, tts, ttsVoice)
    if (engine == null && stt == null && tts == null) realtimeController.selectForCalls(null)
    syncRealtimeState()
    val changed = (standardCalls to callVoiceRef()) != before
    if (changed) settings.save(settings.state.value.copy(autoAnswer = false))
    publish()
    ok(if (changed) CallMsg.PHONE_VOICE_CHANGED() else CallMsg.PHONE_VOICE_SAVED())
}

suspend fun CallRuntime.saveVoiceProfile(profile: CallVoiceProfile, credentials: VolcRealtimeCredentials? = null): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    if (realtimeController.migrated) {
        val ref = realtimeController.callCurrent() ?: return@onMain fail(CallMsg.PICK_REALTIME_MODEL())
        val model = runCatching { realtimeController.model(ref) }.getOrNull()
            ?: return@onMain fail(CallMsg.VOICE_MODEL_MISSING())
        val binding = model.realtime ?: return@onMain fail(CallMsg.REALTIME_NO_CALL_SUPPORT())
        if (binding.speaker != profile.speaker) {
            realtimeController.catalog.upsertModel(model.copy(realtime = binding.copy(speaker = profile.speaker)))
        }
        publish()
        return@onMain ok(CallMsg.VOICE_PROFILE_SAVED())
    }
    val previous = voiceProfiles.get(profile.id)
    val saved = withContext(Dispatchers.IO) { voiceProfiles.save(profile, credentials) }
    if (settings.state.value.activeVoiceProfileId == saved.id) {
        val serviceChanged = credentials != null || previous != null &&
            (previous.protocol != saved.protocol || previous.endpoint != saved.endpoint || previous.model != saved.model)
        settings.save(settings.state.value.copy(
            speaker = saved.speaker,
            credentialsConfigured = saved.credentialsConfigured,
            audioVerified = voiceProfiles.isAudioVerified(saved.id, settings.state.value.audioMode),
            autoAnswer = if (serviceChanged) false else settings.state.value.autoAnswer,
        ))
    }
    publish()
    ok(CallMsg.VOICE_PROFILE_SAVED())
}

suspend fun CallRuntime.deleteVoiceProfile(id: String): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    if (realtimeController.migrated) return@onMain fail(CallMsg.DELETE_IN_CATALOG())
    withContext(Dispatchers.IO) { voiceProfiles.delete(id, settings.state.value.activeVoiceProfileId) }
    publish()
    ok(CallMsg.VOICE_PROFILE_DELETED())
}

suspend fun CallRuntime.testVoiceProfile(id: String): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    if (realtimeController.migrated) {
        val legacy = voiceProfiles.get(id) ?: return@onMain fail(CallMsg.VOICE_PROFILE_MISSING())
        val ref = RealtimeSelectionController.legacyProfileRef(id, legacy.model)
        val provider = try {
            realtimeController.provider(ref)
        } catch (e: VoiceModelError) {
            return@onMain fail(CallMsg.VOICE_PROFILE_UNAVAILABLE_CHECK())
        }
        realtimeController.markConnectionTested(ref, false)
        publish()
        val result = try {
            val session = provider.connect(CallVoiceProfile(), VolcRealtimeCredentials(), "连接测试。不要生成语音。")
            session.close()
            realtimeController.markConnectionTested(ref, true)
            if (realtimeController.callCurrent() == ref) publish()
            ok(CallMsg.VOICE_CONNECTED())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            val reason = when ((error as? VoiceModelError)?.category) {
                VoiceErrorCategory.AUTH_FAILED -> CallMsg.VOICE_AUTH_INVALID()
                VoiceErrorCategory.RATE_LIMITED -> CallMsg.VOICE_RATE_LIMITED()
                VoiceErrorCategory.TIMEOUT -> CallMsg.VOICE_TIMEOUT()
                else -> CallMsg.VOICE_CONNECT_FAILED()
            }
            fail(reason)
        }
        return@onMain result
    }
    val profile = voiceProfiles.get(id) ?: return@onMain fail(CallMsg.VOICE_PROFILE_MISSING())
    val credentials = voiceProfiles.credentials(id) ?: return@onMain fail(CallMsg.CONFIGURE_CREDENTIALS_FIRST())
    voiceProfiles.markConnectionTested(id, false)
    publish()
    try {
        val session = realtimeProvider().connect(profile, credentials, "连接测试。不要生成语音。")
        session.close()
        voiceProfiles.markConnectionTested(id, true)
        if (settings.state.value.activeVoiceProfileId == id) publish()
        ok(CallMsg.VOICE_CONNECTED())
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        val reason = when ((error as? VolcRealtimeException)?.kind) {
            VolcRealtimeException.Kind.AUTH -> CallMsg.VOICE_AUTH_INVALID()
            VolcRealtimeException.Kind.RATE_LIMITED -> CallMsg.VOICE_RATE_LIMITED()
            VolcRealtimeException.Kind.TIMEOUT -> CallMsg.VOICE_TIMEOUT()
            else -> CallMsg.VOICE_CONNECT_FAILED()
        }
        fail(reason)
    }
}

suspend fun CallRuntime.setAudioVerified(verified: Boolean): CallActionResult = onMain {
    if (work != null || lockedDial != null) return@onMain fail(CallMsg.END_CALL_FIRST())
    val config = settings.state.value
    if (realtimeController.migrated) {
        val ref = callVoiceRef() ?: return@onMain fail(if (standardCalls) CallMsg.PICK_LISTEN_MODEL() else CallMsg.PICK_REALTIME_MODEL())
        realtimeController.markAudioVerified(ref, config.audioMode, verified)
        settings.save(config.copy(audioVerified = verified, autoAnswer = verified && config.autoAnswer))
        publish()
        return@onMain ok(if (verified) CallMsg.AUDIO_VERIFIED() else CallMsg.AUDIO_VERIFY_CANCELED())
    }
    val id = config.activeVoiceProfileId
    withContext(Dispatchers.IO) { voiceProfiles.markAudioVerified(id, config.audioMode, verified) }
    settings.save(config.copy(audioVerified = verified, autoAnswer = verified && config.autoAnswer))
    publish()
    ok(if (verified) CallMsg.AUDIO_VERIFIED() else CallMsg.AUDIO_VERIFY_CANCELED())
}
