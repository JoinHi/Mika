package com.wangzan101.mika.telegram

import android.util.Log
import com.wangzan101.mika.channel.ChannelInbox
import com.wangzan101.mika.channel.ChannelPlaceholders
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.telegram.TelegramAccount
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.cap.telegram.TelegramMessage
import com.wangzan101.mika.core.cap.telegram.TelegramUpdate
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.core.run.sendOutcomeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Telegram Bot API channel adapter implementing [Channel]. Enforces strict private-chat
 * owner-only access, supports image send/receive + quoted replies, and delegates routing
 * and task execution to the shared [com.wangzan101.mika.core.run.ChannelGateway].
 */
class TelegramChannel(
    private val store: TelegramStore,
    private val api: TelegramApi,
    private val activeAsk: (String) -> Delivery.Ask? = { null },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    private val imageFiles: TelegramImageFiles? = null,
    private val imageFailureText: () -> String = { "The images could not be received. No task was started. Please resend fewer or smaller images." },
    private val reportImageFailure: (suspend (ChannelPeer, Delivery.Notice) -> Unit)? = null,
) : Channel {
    override val id = ID
    override val confirms = false
    override val supportsImages = true
    @Volatile private var sink: ChannelInputSink? = null
    private val pollLock = Mutex()
    private val placeholders = ChannelPlaceholders<Long>()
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
        if (peer.channelId != id || !isAlive(peer)) return SendOutcome.Failed
        val account = store.account() ?: return SendOutcome.Failed
        if (delivery is Delivery.Image) return sendImage(account, peer, delivery)
        val text = when (delivery) {
            is Delivery.Ask -> delivery.text
            is Delivery.Result -> delivery.text
            is Delivery.Notice -> delivery.text
            is Delivery.Progress -> delivery.text
            is Delivery.Image -> error("handled above")
        }
        return withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val outcome = try {
                if (!store.accepts(peer, account)) return@withContext SendOutcome.Failed
                if (delivery is Delivery.Progress) {
                    runCatching { api.sendChatAction(account.botToken, account.ownerChatId, "typing") }
                }
                val sentId = api.sendMessage(account.botToken, account.ownerChatId, text)
                placeholders.sent(delivery, sentId)
                placeholders.retire(delivery) { api.deleteMessage(account.botToken, account.ownerChatId, it) }
                SendOutcome.Delivered
            } catch (e: Exception) {
                sendOutcomeOf(e)
            }
            log("${delivery::class.simpleName} send $outcome in ${(System.nanoTime() - started) / 1_000_000} ms")
            outcome
        }
    }

    private suspend fun sendImage(account: TelegramAccount, peer: ChannelPeer, delivery: Delivery.Image): SendOutcome =
        withContext(Dispatchers.IO) {
            val files = imageFiles ?: return@withContext SendOutcome.Failed
            val bytes = try {
                if (!store.accepts(peer, account)) return@withContext SendOutcome.Failed
                files.read(delivery)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext SendOutcome.Failed
            }
            if (!store.accepts(peer, account)) return@withContext SendOutcome.Failed
            try {
                api.sendPhoto(account.botToken, account.ownerChatId, bytes, "mika-image.png")
                SendOutcome.Delivered
            } catch (e: Exception) {
                sendOutcomeOf(e)
            }
        }

    suspend fun pollOnce(): List<TelegramUpdate>? = pollLock.withLock {
        val input = sink ?: return@withLock null
        val account = store.account()?.takeIf { store.enabled() } ?: return@withLock null
        store.pending().forEach { pending ->
            if (!current(account, input) || !store.accepts(pending.peer, account)) return@withLock null
            dispatchPending(pending, account, input)
        }
        val updates = api.getUpdatesCancellable(account.botToken, store.offset())
        if (store.account() != account || sink !== input || !store.enabled()) return@withLock null

        var nextOffset = store.offset()
        for (update in updates) {
            if (update.updateId + 1 > nextOffset) nextOffset = update.updateId + 1
            val message = update.message ?: continue
            if (message.chat.type != "private") continue
            val sender = message.from ?: continue
            if (sender.isBot || sender.id != account.ownerUserId) continue

            val messageId = "tg-${message.chat.id}-${message.messageId}"
            val peer = store.messagePeer(account) ?: return@withLock null
            if (store.hasMessage(messageId)) continue
            if (store.account() != account || sink !== input || !store.enabled()) return@withLock null

            val rawText = composePromptText(message)
            val askId = inbox.inputAskId(peer.threadId)
            val unsupported = inbox.isUnsupported(rawText,
                hasImages = directImageOf(message) != null, otherAttachments = message.hasNonImageAttachment())
            val images = if (unsupported) emptyList() else resolveImages(message, peer, account)

            if (unsupported) {
                store.journal(messageId, peer, inbox.unsupportedText(), noticeOnly = true, expectedAccount = account)
            } else if (images.isEmpty()) {
                if (rawText.isBlank()) continue
                // Skip bare `/start` pairing echoes once already paired.
                if (TelegramApi.extractStartPayload(rawText) != null || rawText == "/start") continue
                val replyTo = inbox.textReplyTo(askId, rawText, quotesMessage = message.replyToMessage != null)
                store.journal(
                    messageId, peer, rawText, replyTo,
                    expectedAccount = account,
                    requireMatchingAsk = false,
                    sourceImages = emptyList(),
                )
            } else {
                try {
                    val files = imageFiles ?: throw IOException("Image storage unavailable")
                    files.receive(account.botToken, peer, images) { stored ->
                        if (!current(account, input)) return@receive false
                        if (askId != null && inbox.inputAskId(peer.threadId) != askId) {
                            store.acknowledge(messageId, account)
                            return@receive false
                        }
                        val composed = AttachmentLines.composeBytes(rawText, stored.map { it.path to it.bytes })
                        store.journal(
                            messageId, peer, composed, askId,
                            expectedAccount = account,
                            requireMatchingAsk = askId != null,
                            sourceImages = if (directImageOf(message) == null) emptyList() else stored,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (!current(account, input)) return@withLock null
                    store.journal(messageId, peer, imageFailureText(), noticeOnly = true, expectedAccount = account)
                }
            }
            if (!current(account, input)) return@withLock null
            store.pending().firstOrNull { it.messageId == messageId }?.let { dispatchPending(it, account, input) }
        }
        if (nextOffset > store.offset() && current(account, input)) {
            store.saveOffset(nextOffset, account)
        }
        updates
    }

    private fun composePromptText(message: TelegramMessage): String {
        val body = message.userText()
        val quoted = message.replyToMessage?.userText()?.takeIf { it.isNotBlank() } ?: return body
        return if (body.isBlank()) quoted else "$body\n\n[Quoted: $quoted]"
    }

    private fun resolveImages(
        message: TelegramMessage,
        peer: ChannelPeer,
        account: TelegramAccount,
    ): List<TelegramImageSource> {
        directImageOf(message)?.let { return listOf(it) }
        val replied = message.replyToMessage ?: return emptyList()
        directImageOf(replied)?.let { return listOf(it) }
        val repliedId = "tg-${replied.chat.id}-${replied.messageId}"
        return store.sourceImages(peer, account, repliedId).orEmpty()
    }

    private fun directImageOf(message: TelegramMessage): DownloadTelegramImage? {
        val largest = message.photo?.maxByOrNull { it.width * it.height }
        if (largest != null) return DownloadTelegramImage(largest.fileId, "jpg")
        val doc = message.document ?: return null
        val mime = doc.mimeType.orEmpty().lowercase()
        if (!mime.startsWith("image/")) return null
        val ext = mime.substringAfter("image/").substringBefore(';').ifBlank { "jpg" }
        return DownloadTelegramImage(doc.fileId, if (ext == "jpeg") "jpg" else ext)
    }

    private fun current(account: TelegramAccount, input: ChannelInputSink) =
        store.account() == account && sink === input && store.enabled()

    private suspend fun dispatchPending(pending: PendingTelegramMessage, account: TelegramAccount, input: ChannelInputSink) {
        if (!current(account, input) || !store.accepts(pending.peer, account)) return
        inbox.dispatch(pending, input, acknowledge = { if (current(account, input)) store.acknowledge(pending.messageId, account) })
    }

    companion object {
        const val ID = "telegram"
        private const val TAG = "MikaTelegram"
    }
}
