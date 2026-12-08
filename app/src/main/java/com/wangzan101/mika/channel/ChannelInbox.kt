package com.wangzan101.mika.channel

import com.wangzan101.mika.R
import com.wangzan101.mika.core.run.ChannelCommands
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.i18n.tr
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 渠道收件箱里一条记下了、还没确认的消息。各渠道的存档共用这一种记录。 */
@Serializable
data class PendingChannelMessage(
    val messageId: String,
    val peer: ChannelPeer,
    val text: String,
    val replyToAskId: String? = null,
    /**
     * 只回一条提示([text] 就是提示),不起任务:图片没收下来、消息类型不支持([ChannelInbox.isUnsupported])。
     * 不能让任务带着缺了的附件开跑。存档里沿用旧字段名。
     */
    @SerialName("imageFailure") val noticeOnly: Boolean = false,
    /** Null identifies journal records written before image replies were marked explicitly. */
    val requireMatchingAsk: Boolean? = null,
)

/**
 * 远程渠道收消息的通用规则,微信、Telegram、Discord 都按这里走:
 * - 任务正在等用户回答时,新消息带上那个提问的编号,网关才会把它当作回答而不是新任务;
 * - 没引用回复的纯「停止」不带编号,让它停掉整条线;
 * - 带图的消息在收图前后提问换了,就只确认收下,不当回答;
 * - 图片收不下来、消息类型不支持([isUnsupported])的消息只回一条 [Delivery.Notice] 再确认,不起任务。
 *
 * 各渠道只在确认了是已绑定的主人之后才把消息交到这里,别人的消息照旧在渠道里忽略。
 */
class ChannelInbox(
    private val channelId: String,
    private val activeAsk: (String) -> Delivery.Ask?,
    private val reportNotice: suspend (ChannelPeer, Delivery.Notice) -> Unit,
) {
    /** 这条线上正在等用户输入的提问编号;确认类提问不算(远程渠道不做确认)。 */
    fun inputAskId(threadId: String): String? =
        activeAsk(threadId)?.takeIf { it.kind == Delivery.Ask.Kind.Input }?.askId

    /** 纯文字消息该带的提问编号。[quotesMessage]:用户是不是引用回复了某条消息。 */
    fun textReplyTo(askId: String?, text: String, quotesMessage: Boolean): String? =
        askId.takeUnless { !quotesMessage && ChannelCommands.isStop(text) }

    /**
     * Mika 收不了的消息:带了文件、语音、视频这类不是图片的附件,或者既没字也没图(贴纸、位置……)。
     * [text] 是渠道拼好的提示词正文(含引用);[hasImages] 带不带图片;[otherAttachments] 带不带别的附件。
     */
    fun isUnsupported(text: String, hasImages: Boolean, otherAttachments: Boolean): Boolean =
        otherAttachments || (text.isBlank() && !hasImages)

    /** 不支持的消息回给主人的那句话,按 App 当前语言。 */
    fun unsupportedText(): String = tr(R.string.channel_unsupported_message)

    suspend fun dispatch(
        pending: PendingChannelMessage,
        sink: ChannelInputSink,
        acknowledge: () -> Unit,
        requireMatchingAsk: Boolean = pending.requireMatchingAsk ?: false,
    ) {
        if (pending.noticeOnly) {
            val notice = Delivery.Notice(
                "$channelId:notice:${pending.peer.threadId}:${pending.messageId}",
                pending.peer.threadId,
                pending.text,
            )
            reportNotice(pending.peer, notice)
            acknowledge()
        } else {
            sink.receive(ChannelInput.Text(pending.peer, pending.messageId, pending.text, pending.replyToAskId, requireMatchingAsk))
        }
    }
}
