package com.wangzan101.mika.core.model

import kotlinx.coroutines.CancellationException

/**
 * 上游拒了这把密钥:HTTP 状态(429 限流;401/403 无效或被封)和它建议的冷却。
 * [record] 为假时只在这次请求里换下一把没试过的,不在池里记账(不冷却、不标耗尽):这把对别的模型可能还好用。
 */
data class KeyRejection(val status: Int, val retryAfterMs: Long?, val record: Boolean = true)

/**
 * 一次逻辑请求按密钥池轮换:[send] 的结果经 [rejectionOf] 判为「这把密钥被拒」时,要记账的([KeyRejection.record])先交 [rejected]
 * (接线处按状态码记 429 冷却或 401/403 耗尽),再向 [nextKey] 要下一把重发;每把密钥最多试一次,
 * 池里没有别的可用密钥就把最后一次的结果原样交回。预算、取消与网络错误不在这里处理。
 */
suspend fun <T> withKeyRotation(
    nextKey: () -> String?,
    rejected: ((key: String, retryAfterMs: Long?, status: Int) -> Unit)?,
    rejectionOf: (T) -> KeyRejection?,
    send: suspend (String?) -> T,
): T {
    var key = nextKey()
    val attempted = mutableSetOf(key)
    while (true) {
        val result = send(key)
        val rejection = rejectionOf(result) ?: return result
        if (key == null || rejected == null) return result
        if (rejection.record) rejected(key, rejection.retryAfterMs, rejection.status)
        val next = nextKey()
        if (next.isNullOrBlank() || !attempted.add(next)) return result
        key = next
    }
}

/**
 * 对话适配器那条路:先把 HTTP 错误按适配器自己的说法映射成 [ModelError]([mapError]),再交 [keyRejectionOf] 判这把密钥是不是被拒。
 * 被拒且不是冷却(429)的,记账带上游原样的状态码。
 */
internal suspend fun requestWithKeyRotation(
    nextKey: () -> String?,
    rejected: ((String, Long?, Int) -> Unit)?,
    mapError: (status: Int, retryAfter: String?, body: String) -> ModelError,
    send: suspend (String?) -> RawResponse,
): RawResponse = withKeyRotation(nextKey, rejected, { response ->
    if (response.status in 200..299) null
    else keyRejectionOf(mapError(response.status, response.retryAfter, response.body))
        ?.let { if (it.status == 429) it else it.copy(status = response.status) }
}, send)

/**
 * 「这把密钥被拒、该换下一把」的唯一判定,所有轮换入口(对话适配器、图片/朗读/视频/决策/转写、搜索接地)都经这里。
 * 沿 cause 链找 [ModelError]:语音层会把它包一层再抛。
 * - 鉴权失败 [ModelError.Auth](含 Gemini 对失效密钥回的 400 + API_KEY_INVALID)→ 401,池里标耗尽;
 * - 限流 [ModelError.RateLimited]、额度/余额用完 [ModelError.QuotaExceeded]、这个账号在该模型上额度为零
 *   (429 的 [ModelError.ModelNotAvailable])→ 429,池里冷却:限流和额度都按账号算,换一把可能就好,过一阵也可能恢复;
 * - 这个账号没开通或没权限用这个模型(403 的 [ModelError.ModelNotAvailable])→ 这次请求换下一把没试过的(可能是别的账号),
 *   池里不记账:这把对别的模型照样能用;
 * - 各家映射认不出、原样留着状态的 401/403/429([ModelError.Server])照状态记。
 * 模型不存在(404)、请求参数不对(400)、网络和服务端故障都不是这把密钥的问题,不换。
 */
fun keyRejectionOf(error: Throwable): KeyRejection? = generateSequence(error) { it.cause }
    .take(MAX_CAUSE_DEPTH)
    .firstNotNullOfOrNull { cause ->
        when (cause) {
            is ModelError.Auth -> KeyRejection(401, null)
            is ModelError.RateLimited -> KeyRejection(429, cause.retryAfterMs)
            is ModelError.QuotaExceeded -> KeyRejection(429, null)
            is ModelError.ModelNotAvailable -> when (cause.status) {
                429 -> KeyRejection(429, null)
                403 -> KeyRejection(403, null, record = false)
                else -> null
            }
            is ModelError.Server -> cause.status.takeIf { it in REJECTED_KEY_STATUSES }?.let { KeyRejection(it, null) }
            else -> null
        }
    }

private val REJECTED_KEY_STATUSES = setOf(401, 403, 429)
private const val MAX_CAUSE_DEPTH = 8

/**
 * 不经 [RawResponse]、直接把失败抛出来的调用(图片、朗读、决策、视频等)按密钥池轮换:
 * [send] 抛出的异常经 [keyRejectionOf] 判为「这把密钥被拒」时,先交 [rejected] 记账,再向 [nextKey] 要下一把重发;
 * 每把密钥最多试一次,池里没有别的可用密钥就把最后一次的异常原样抛回。别的异常(预算、取消、网络、参数)照常抛。
 * [mayRetry] 为假时(比如流式朗读已经交出了声音)不再换密钥重发,异常原样抛出。
 */
suspend fun <T> withKeyRotationOnFailure(
    nextKey: () -> String?,
    rejected: ((key: String, retryAfterMs: Long?, status: Int) -> Unit)?,
    mayRetry: () -> Boolean = { true },
    send: suspend (String?) -> T,
): T {
    var key = nextKey()
    val attempted = mutableSetOf(key)
    while (true) {
        val failure = try {
            return send(key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        val rejection = keyRejectionOf(failure)
        if (rejection == null || key == null || rejected == null || !mayRetry()) throw failure
        if (rejection.record) rejected(key, rejection.retryAfterMs, rejection.status)
        val next = nextKey()
        if (next.isNullOrBlank() || !attempted.add(next)) throw failure
        key = next
    }
}
