package com.wangzan101.mika.voicecall

import com.wangzan101.mika.calls.CallRealtimeSession
import com.wangzan101.mika.calls.VolcRealtimeProtocol
import com.wangzan101.mika.core.frontdesk.DeskReport
import com.wangzan101.mika.core.frontdesk.DeskSurface
import com.wangzan101.mika.core.frontdesk.DeskToolExecutor
import com.wangzan101.mika.core.frontdesk.DeskTools
import com.wangzan101.mika.core.frontdesk.FrontDesk
import com.wangzan101.mika.task.StageSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 应用内语音通话和前台之间的一层:
 * - 通话里模型调的前台工具交给 [executor],派单马上回结果,任务在后台跑,通话不等;
 * - 前台的汇报按 [copy] 变成一句话,交给此刻的通话会话 [session] 排在当前这句后面说;会话已经不在时返回 false,
 *   被插话打断时抛取消,两种都由前台改交给 sink(写回会话、发通知)。说出去的话交给 [onSpoken](回声窗口用)。
 *
 * 用户插话只打断通话里正在说的话,不碰后台任务。
 */
class VoiceDeskBridge(
    private val desk: FrontDesk,
    private val executor: DeskToolExecutor,
    private val session: () -> CallRealtimeSession?,
    private val copy: (DeskReport) -> String,
    private val onSpoken: (String) -> Unit = {},
    /** 读取当前常驻虚拟屏快照（仅只读看屏工具 [DeskTools.GET_CURRENT_SCREEN] 使用）。 */
    private val readScreen: (suspend () -> StageSnapshot)? = null,
) : DeskSurface {
    /** 接到前台上;关掉返回的句柄后汇报都交给 sink。 */
    fun attach(): AutoCloseable = desk.attach(this)

    /**
     * 跟着通话状态接前台,不看通话页藏没藏:没结束就接着;失败时松开(汇报交给聊天页或兜底),用户重试连上了再接;
     * 落到 Ended 就松开并返回,聊天页据此把前台接回去。被取消时也松开。
     */
    suspend fun attachWhileLive(state: StateFlow<VoiceCallState>) {
        var handle: AutoCloseable? = null
        try {
            state.takeWhile { it !is VoiceCallState.Ended }.collect {
                if (it is VoiceCallState.Failed) {
                    handle?.close()
                    handle = null
                } else if (handle == null) {
                    handle = attach()
                }
            }
        } finally {
            handle?.close()
        }
    }

    /** 执行一次工具调用并把结果回给通话会话;返回结果本身。 */
    suspend fun onFunctionCall(callId: String, name: String, args: JsonObject): JsonObject {
        if (name == DeskTools.GET_CURRENT_SCREEN) {
            val snapshot = runCatching { readScreen?.invoke() }.getOrNull() ?: StageSnapshot.NoScreen
            val (result, jpeg, caption) = stageSnapshotToolPayload(snapshot)
            session()?.sendToolResultWithImage(callId, result, jpeg, caption)
            return result
        }
        val result = execute(name, args)
        session()?.sendToolResult(callId, result)
        return result
    }

    /**
     * 执行一次前台工具调用。用户原话 words 超过一句话的上限直接拒绝,绝不截断(截了就不是原话了);
     * 其余字段(note、title、task_id)按工具参数上限截断。
     */
    suspend fun execute(name: String, args: JsonObject): JsonObject {
        val words = (args["words"] as? JsonPrimitive)?.content
        if (words != null && words.length > VolcRealtimeProtocol.MAX_UTTERANCE_CHARS) return WORDS_TOO_LONG
        val bounded = JsonObject(
            args.mapValues { (key, value) ->
                if (key == "words" || value !is JsonPrimitive || !value.isString) value
                else JsonPrimitive(value.content.take(VolcRealtimeProtocol.MAX_FUNCTION_ARGUMENT_CHARS))
            },
        )
        return executor.execute(name, bounded)
    }

    /** 会话不能直接接打字时,把打的字原样派成一件任务(标题取前几个字)。 */
    suspend fun dispatchTyped(text: String): JsonObject = execute(
        DeskTools.DISPATCH,
        buildJsonObject { put("words", text) },
    )

    /**
     * 交给通话说,等这句说完才返回(前台据此一条一条送)。说到一半被插话打断、或没轮到说通话就断了,
     * 按前台的约定抛 [CancellationException]:这条改由前台交给 sink 写回会话,不再念第二遍。
     */
    override suspend fun deliver(report: DeskReport): Boolean {
        val live = session() ?: return false
        val text = copy(report).ifBlank { return true }
        val end = CompletableDeferred<Boolean>()
        if (!live.sendNotice(text) { end.complete(it) }) return false
        onSpoken(text)
        if (!end.await()) throw CancellationException("notice cut off")
        return true
    }

    private companion object {
        val WORDS_TOO_LONG = buildJsonObject { put("status", "rejected"); put("reason", "words_too_long") }
    }
}

/** 将常驻舞台快照编为 `get_current_screen` 工具回执与附带 `input_image` 说明（控制总长度远低于 2048 字符上限）。 */
internal fun stageSnapshotToolPayload(snapshot: StageSnapshot): Triple<JsonObject, ByteArray?, String> = when (snapshot) {
    StageSnapshot.NoScreen -> Triple(
        buildJsonObject {
            put("status", "no_screen_open")
            put("hint", "No app is currently open on the persistent virtual screen. Use dispatch_task if the user wants to open an app.")
        },
        null,
        "",
    )
    is StageSnapshot.Restricted -> Triple(
        buildJsonObject {
            put("status", "screen_restricted")
            put("reason", snapshot.reason)
            put("hint", "The current page is protected by privacy settings and cannot be viewed. Tell the user plainly.")
        },
        null,
        "",
    )
    is StageSnapshot.Ready -> {
        val label = snapshot.appName?.takeIf { it.isNotBlank() } ?: snapshot.packageName.orEmpty()
        val payload = buildJsonObject {
            put("status", "ok")
            put("surface", snapshot.kind.name.lowercase())
            if (label.isNotBlank()) put("app", label.take(80))
            snapshot.packageName?.takeIf { it.isNotBlank() }?.let { put("package", it.take(120)) }
            if (snapshot.taskProgress.isNotEmpty()) {
                put("task_progress", JsonArray(snapshot.taskProgress.take(2).map { JsonPrimitive(it.take(160)) }))
            }
            if (snapshot.visibleText.isNotBlank()) {
                put("visible_text", snapshot.visibleText.take(600))
            }
            put("image_attached", snapshot.jpeg != null)
            if (snapshot.blackFrame) {
                put("note", "The screen frame is black (protected or uncapturable window); rely on visible_text or ask the user to check on the virtual screen.")
            }
        }
        val caption = if (label.isNotBlank()) {
            "Current virtual screen screenshot ($label). Use this latest screenshot together with the tool result to answer the user."
        } else {
            "Current virtual screen screenshot. Use this latest screenshot together with the tool result to answer the user."
        }
        Triple(payload, snapshot.jpeg, caption)
    }
}
