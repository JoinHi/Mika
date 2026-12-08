package com.wangzan101.mika.discord

import android.content.Context
import android.util.Log
import com.wangzan101.mika.channel.PendingChannelMessage
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class DiscordAccount(
    val botToken: String,
    val botUserId: String,
    val botUsername: String,
    val botDisplayName: String = "",
    val applicationId: String,
    val ownerUserId: String,
    val ownerUsername: String = "",
    val dmChannelId: String,
    val enabled: Boolean = true,
)

@Serializable
private data class DiscordState(
    /** 每个对话最近一条用户消息:回复时引用它,让回复挂在那条消息下面。 */
    val recentSources: Map<String, String> = emptyMap(),
    val pending: List<PendingChannelMessage> = emptyList(),
    val acknowledgedMessages: List<String> = emptyList(),
)

@Serializable
private data class DiscordUnlockGrant(
    val allowed: Boolean = false,
    val ownerUserId: String = "",
    val dmChannelId: String = "",
)

/** Discord 账号(加密)、收件箱记录(待处理 + 已确认的消息 id)和远程解锁授权。 */
class DiscordStore internal constructor(
    private val dir: File,
    private val cipher: KeyCipher,
) {
    constructor(context: Context) : this(File(context.filesDir, "discord"), KeystoreKeyCipher("mika-discord-account"))

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val accountFile get() = File(dir, "account.enc")
    private val stateFile get() = File(dir, "state.json")
    private val unlockFile get() = File(dir, "unlock.json")

    private val _account = MutableStateFlow(readAccount())
    val account: StateFlow<DiscordAccount?> = _account.asStateFlow()

    private val _unlockAllowed = MutableStateFlow(readUnlock()?.allowed == true)
    val unlockAllowed: StateFlow<Boolean> = _unlockAllowed.asStateFlow()

    private var state = readState()

    @Synchronized fun current(): DiscordAccount? = _account.value

    /** 换了主人或机器人就从空收件箱重新开始;同一账号重新绑定保留未处理的消息。 */
    @Synchronized fun saveAccount(account: DiscordAccount) {
        val previous = _account.value
        if (previous == null || previous.ownerUserId != account.ownerUserId || previous.botUserId != account.botUserId) {
            writeState(DiscordState())
            setUnlockAllowed(false)
        }
        dir.mkdirs()
        val raw = json.encodeToString(DiscordAccount.serializer(), account).encodeToByteArray()
        AtomicFiles.write(accountFile, cipher.encrypt(raw), durable = true)
        _account.value = account
    }

    @Synchronized fun setEnabled(enabled: Boolean) {
        val current = _account.value ?: return
        if (current.enabled != enabled) saveAccount(current.copy(enabled = enabled))
    }

    @Synchronized fun isOwner(userId: String, channelId: String): Boolean {
        val acc = _account.value ?: return false
        return acc.ownerUserId == userId && acc.dmChannelId == channelId
    }

    /** 已绑定、打开着,且是主人的私信对话。 */
    @Synchronized fun accepts(peer: ChannelPeer): Boolean {
        val acc = _account.value ?: return false
        return acc.enabled && peer.channelId == DiscordChannel.ID && isOwner(peer.peerId, peer.threadId)
    }

    @Synchronized fun setUnlockAllowed(allowed: Boolean) {
        dir.mkdirs()
        val acc = _account.value
        val grant = if (allowed && acc != null) {
            DiscordUnlockGrant(allowed = true, ownerUserId = acc.ownerUserId, dmChannelId = acc.dmChannelId)
        } else {
            DiscordUnlockGrant(allowed = false)
        }
        AtomicFiles.write(unlockFile, json.encodeToString(DiscordUnlockGrant.serializer(), grant), durable = true)
        _unlockAllowed.value = grant.allowed
    }

    @Synchronized fun canUnlock(peer: ChannelPeer?): Boolean {
        if (peer == null || !accepts(peer)) return false
        val grant = readUnlock()?.takeIf { it.allowed } ?: return false
        return peer.peerId == grant.ownerUserId && peer.threadId == grant.dmChannelId
    }

    @Synchronized fun hasMessage(messageId: String): Boolean =
        messageId in state.acknowledgedMessages || state.pending.any { it.messageId == messageId }

    @Synchronized fun rememberSource(peer: ChannelPeer, messageId: String) {
        writeState(state.copy(recentSources = state.recentSources + (peerKey(peer) to messageId)))
    }

    @Synchronized fun lastSource(peer: ChannelPeer): String? = state.recentSources[peerKey(peer)]

    @Synchronized fun journal(
        messageId: String,
        peer: ChannelPeer,
        text: String,
        replyToAskId: String? = null,
        noticeOnly: Boolean = false,
        requireMatchingAsk: Boolean? = null,
    ): PendingChannelMessage? {
        if (!accepts(peer) || hasMessage(messageId)) return null
        val entry = PendingChannelMessage(messageId, peer, text, replyToAskId, noticeOnly, requireMatchingAsk)
        writeState(state.copy(pending = state.pending + entry))
        return entry
    }

    @Synchronized fun pending(): List<PendingChannelMessage> = state.pending

    /** 离线补收从这条之后开始:收过(确认过或待处理)的消息里编号最大的;还没收过时为空,不补。 */
    @Synchronized fun catchUpCursor(): String? =
        (state.acknowledgedMessages + state.pending.map { it.messageId })
            .maxWithOrNull(compareBy({ it.length }, { it }))

    @Synchronized fun acknowledge(messageId: String) {
        if (messageId in state.acknowledgedMessages && state.pending.none { it.messageId == messageId }) return
        writeState(
            state.copy(
                pending = state.pending.filterNot { it.messageId == messageId },
                acknowledgedMessages = (state.acknowledgedMessages.filterNot { it == messageId } + messageId)
                    .takeLast(MAX_ACKNOWLEDGED_MESSAGES),
            ),
        )
    }

    @Synchronized fun clear() {
        accountFile.delete()
        stateFile.delete()
        unlockFile.delete()
        state = DiscordState()
        _account.value = null
        _unlockAllowed.value = false
    }

    private fun readAccount(): DiscordAccount? = runCatching {
        if (!accountFile.isFile) return@runCatching null
        json.decodeFromString(DiscordAccount.serializer(), cipher.decrypt(accountFile.readBytes()).decodeToString())
    }.onFailure { Log.w(TAG, "Failed to read discord account", it) }.getOrNull()

    private fun readState(): DiscordState = runCatching {
        if (!stateFile.isFile) DiscordState() else json.decodeFromString(DiscordState.serializer(), stateFile.readText())
    }.getOrElse { DiscordState() }

    private fun writeState(next: DiscordState) {
        dir.mkdirs()
        AtomicFiles.write(stateFile, json.encodeToString(DiscordState.serializer(), next), durable = true)
        state = next
    }

    private fun readUnlock(): DiscordUnlockGrant? = runCatching {
        if (!unlockFile.isFile) return@runCatching null
        json.decodeFromString(DiscordUnlockGrant.serializer(), unlockFile.readText())
    }.getOrNull()

    private fun peerKey(peer: ChannelPeer) = "${peer.peerId}:${peer.threadId}"

    companion object {
        private const val TAG = "DiscordStore"
        internal const val MAX_ACKNOWLEDGED_MESSAGES = 512
    }
}
