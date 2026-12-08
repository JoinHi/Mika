package com.wangzan101.mika.discord

import android.util.Log
import com.wangzan101.mika.channel.ChannelInbox
import com.wangzan101.mika.channel.ChannelPlaceholders
import com.wangzan101.mika.channel.PendingChannelMessage
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.discord.DiscordApi
import com.wangzan101.mika.core.cap.discord.DiscordMessage
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.core.run.sendOutcomeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Discord 机器人私信渠道:只收主人在私信里发的消息。收件规则(提问编号、停止、图片收不下来)
 * 走共用的 [ChannelInbox],和微信、Telegram 一致。
 */
class DiscordChannel(
    private val api: DiscordApi,
    private val store: DiscordStore,
    private val images: DiscordImages,
    private val imageDownloadLimit: () -> Long,
    private val imageFailureText: () -> String,
    activeAsk: (String) -> Delivery.Ask? = { null },
    reportImageFailure: (suspend (ChannelPeer, Delivery.Notice) -> Unit)? = null,
) : Channel {

    override val id: String = ID
    override val supportsImages: Boolean = true
    override val confirms: Boolean = false
    @Volatile private var sink: ChannelInputSink? = null
    private val placeholders = ChannelPlaceholders<String>()
    private val inbox = ChannelInbox(ID, activeAsk) { peer, notice ->
        reportImageFailure?.invoke(peer, notice) ?: send(peer, notice)
    }

    override fun isAlive(peer: ChannelPeer): Boolean = store.accepts(peer)

    override fun start(sink: ChannelInputSink): AutoCloseable {
        this.sink = sink
        return AutoCloseable { if (this.sink === sink) this.sink = null }
    }

    override fun acknowledge(messageId: String) = store.acknowledge(messageId)

    override suspend fun send(peer: ChannelPeer, delivery: Delivery): SendOutcome {
        if (!store.accepts(peer)) return SendOutcome.Failed
        val account = store.current() ?: return SendOutcome.Failed

        return withContext(Dispatchers.IO) {
            try {
                val replyTo = store.lastSource(peer)
                when (delivery) {
                    is Delivery.Image -> {
                        if (!images.verify(peer, delivery)) {
                            Log.w(TAG, "Skipping unverified outbound Discord image: ${delivery.uri}")
                            return@withContext SendOutcome.Failed
                        }
                        // 本地读图出错:肯定没发出去
                        val bytes = try { images.read(peer, delivery) } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            Log.w(TAG, "Failed to read outbound Discord image", e)
                            return@withContext SendOutcome.Failed
                        }
                        val fileName = delivery.name.ifBlank { delivery.uri.substringAfterLast('/') }.ifBlank { "image.jpg" }
                        api.sendPhoto(account.botToken, peer.threadId, bytes, fileName)
                    }

                    is Delivery.Progress -> {
                        runCatching { api.sendTyping(account.botToken, peer.threadId) }
                        sendText(account, peer, delivery.text, replyTo)
                    }

                    is Delivery.Result -> sendText(account, peer, delivery.text, replyTo)
                    is Delivery.Ask -> sendText(account, peer, delivery.text, replyTo)
                    is Delivery.Notice -> placeholders.sent(delivery, sendText(account, peer, delivery.text, replyTo))
                }
                placeholders.retire(delivery) { api.deleteMessage(account.botToken, peer.threadId, it) }
                SendOutcome.Delivered
            } catch (e: Exception) {
                sendOutcomeOf(e).also { Log.w(TAG, "Discord delivery send $it", e) }
            }
        }
    }

    private suspend fun sendText(account: DiscordAccount, peer: ChannelPeer, text: String, replyTo: String?): String? {
        val body = text.trim()
        if (body.isEmpty()) return null
        return api.sendMessage(account.botToken, peer.threadId, body, replyTo)
    }

    /** 网关收到的一条私信。没开始接收(还没登记到网关)时不处理,也不标记,留给重连后的补发。 */
    suspend fun handleIncoming(message: DiscordMessage) {
        val input = sink ?: return
        if (message.author.bot || message.guildId != null) return
        if (!store.isOwner(message.author.id, message.channelId)) return
        val peer = ChannelPeer(ID, message.author.id, message.channelId)
        if (!store.accepts(peer) || store.hasMessage(message.id)) return

        val body = message.content.trim()
        val text = composePromptText(message)
        val hasImages = message.imageAttachments().isNotEmpty()
        if (isPairingCommand(body)) {
            store.acknowledge(message.id)
            return
        }
        store.rememberSource(peer, message.id)

        val askId = inbox.inputAskId(peer.threadId)
        val pending = (if (inbox.isUnsupported(text, hasImages, otherAttachments = message.attachments.any { !it.isImage() })) {
            store.journal(message.id, peer, inbox.unsupportedText(), noticeOnly = true)
        } else if (!hasImages) {
            store.journal(
                message.id, peer, text,
                replyToAskId = inbox.textReplyTo(askId, text, quotesMessage = message.referencedMessage != null),
                requireMatchingAsk = false,
            )
        } else {
            try {
                val saved = images.saveIncoming(message, peer, imageDownloadLimit())
                if (saved.isEmpty()) throw IOException("No Discord image could be saved")
                if (askId != null && inbox.inputAskId(peer.threadId) != askId) {
                    // 收图期间提问换了:这条不再是那个提问的回答,只确认收下
                    store.acknowledge(message.id)
                    return
                }
                store.journal(
                    message.id, peer, AttachmentLines.composeBytes(text, saved.map { it.workspacePath to it.bytes }),
                    replyToAskId = askId,
                    requireMatchingAsk = askId != null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                store.journal(message.id, peer, imageFailureText(), noticeOnly = true)
            }
        }) ?: return
        dispatch(pending, input)
    }

    /**
     * 重连后补收离线期间漏掉的主人消息:取上次收过的那条之后的私信历史,
     * 走和实时消息同一个入口([handleIncoming]),按消息编号去重。
     */
    suspend fun catchUp() {
        sink ?: return
        val account = store.current()?.takeIf { it.enabled } ?: return
        val after = store.catchUpCursor() ?: return
        for (message in api.messagesAfter(account.botToken, account.dmChannelId, after)) handleIncoming(message)
    }

    /** 连上(或续上)网关后,把上次没确认的消息再交一遍。 */
    suspend fun replayPending() {
        val input = sink ?: return
        for (pending in store.pending()) {
            if (!store.accepts(pending.peer)) {
                store.acknowledge(pending.messageId)
                continue
            }
            dispatch(pending, input)
        }
    }

    private suspend fun dispatch(pending: PendingChannelMessage, input: ChannelInputSink) =
        inbox.dispatch(pending, input, acknowledge = { store.acknowledge(pending.messageId) })

    private fun composePromptText(message: DiscordMessage): String {
        val body = message.content.trim()
        val quoted = message.referencedMessage?.content?.trim()?.takeIf { it.isNotEmpty() } ?: return body
        return if (body.isEmpty()) quoted else "> $quoted\n\n$body"
    }

    private fun isPairingCommand(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.startsWith("!pair ") || lower.startsWith("/pair ")
    }

    companion object {
        const val ID = "discord"
        private const val TAG = "DiscordChannel"
    }
}
