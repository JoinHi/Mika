package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.CancellationException

/**
 * 按顺序排好的一串模型(主的在前,后面是备援;只有一个也行),给前台(聊天和通话)用:它们不经过 [ModelCaller],
 * 也不像 [GroupPool] 那样有模型组和健康记录。和任务主循环一样处理失败:一时的故障(限流、5xx、网络、流断、流里坏帧)
 * 先在同一个模型上按 [retry] 重试(等多久、限流冷却都走 [ModelRetry],和 [ModelCaller] 同一份),
 * 放弃之后错误可转移的换下一个([FailoverPolicy.canFailover],组里没人可用也换)。
 * [RetryPolicy.taskWaitBudgetMs] 管的是一次调用里花在等重试上的总时间。
 *
 * 换模型时去掉别家模型的思考内容和工具调用私有字段([stripForeignPrivate]);流式里已经吐过字,重试或换模型前先用 onText("") 清空。
 */
class RetryingChatModel(
    private val models: List<ChatModel>,
    private val retry: RetryPolicy = RetryPolicy(),
) : StreamingChatModel {
    init {
        require(models.isNotEmpty()) { "RetryingChatModel requires at least one model" }
    }

    override val capabilities: Capabilities
        get() = models.first().capabilities

    override val name: String
        get() = models.first().name

    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        attempt(system, messages, tools, onText = null)

    override suspend fun completeStreaming(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        onText: (String) -> Unit,
    ): ModelReply = attempt(system, messages, tools, onText)

    private suspend fun attempt(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: ((String) -> Unit)?): ModelReply {
        var last: Throwable? = null
        var waited = 0L
        for ((index, model) in models.withIndex()) {
            // 主模型看原样的上文;换到备援时它读不懂别家的私有字段,原样发过去常被直接拒绝
            val view = if (index == 0) messages else stripForeignPrivate(messages)
            val again = ModelRetry(retry, hasNext = index < models.lastIndex)
            while (true) {
                try {
                    ModelRetry.beforeSend(model.name)
                    return send(model, system, view, tools, onText).also { ModelRetry.succeeded(model.name) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    last = e
                    onText?.invoke("")
                    val wait = (e as? ModelError)?.let { again.waitAfter(it, model.name, waited) }
                    if (wait != null) {
                        waited += wait
                        again.pause(e as ModelError, wait)
                        continue
                    }
                    if (index == models.lastIndex || !canFailover(e)) throw e
                    break
                }
            }
        }
        throw last ?: IllegalStateException("RetryingChatModel has no models")
    }

    private suspend fun send(model: ChatModel, system: String, view: List<Message>, tools: List<ToolSpec>, onText: ((String) -> Unit)?): ModelReply =
        if (onText != null && model is StreamingChatModel) {
            model.completeStreaming(system, view, tools, onText)
        } else {
            model.complete(system, view, tools).also { r ->
                if (onText != null) {
                    r.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                        .takeIf { it.isNotEmpty() }?.let(onText)
                }
            }
        }

    private fun canFailover(e: Throwable): Boolean =
        FailoverPolicy.canFailover(e) ||
            e is ModelError.GroupExhausted ||
            e is ModelError.GroupUnavailable
}
