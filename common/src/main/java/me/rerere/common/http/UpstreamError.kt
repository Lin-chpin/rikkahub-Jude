package me.rerere.common.http

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Numeric codes have provider-specific meanings. Never infer MiniMax from a number alone.
private val miniMaxErrors = mapOf(
    "1000" to "服务处理失败，请稍后重试。",
    "1001" to "请求超时，请稍后重试。",
    "1002" to "请求频率超限，请稍后重试。",
    "1004" to "身份验证失败，请检查 API 密钥和账号是否匹配。",
    "1008" to "账户余额不足，请检查账户余额。",
    "1024" to "服务内部错误，请稍后重试。",
    "1026" to "输入内容未通过安全检查，请调整输入。",
    "1027" to "生成内容未通过安全检查，请调整请求。",
    "1033" to "系统或下游服务发生错误，请稍后重试。",
    "1039" to "令牌用量超限，请缩短请求或稍后重试。",
    "1040" to "输入音频未通过安全检查。",
    "1041" to "连接数已达上限，请减少同时连接的任务。",
    "1042" to "不可见或非法字符过多，请检查朗读文本。",
    "1043" to "语音识别相似度检查未通过。",
    "1044" to "克隆提示词相似度检查未通过。",
    "1045" to "同时运行的任务过多，请稍后重试。",
    "1046" to "提示词包含不允许的身份声明，请修改后重试。",
    "2013" to "请求参数有误，请检查模型和参数设置。",
    "20132" to "音色克隆样本或音色 ID 有误。",
    "2014" to "输入内容为空，请补充后重试。",
    "2022" to "模型不存在或当前账号无权使用，请检查模型和权限。",
    "2037" to "音频时长不符合要求。",
    "2038" to "当前账号的语音克隆功能已禁用。",
    "2039" to "克隆音色 ID 已存在，请更换 ID。",
    "2042" to "当前账号无权使用此音色，请检查音色归属。",
    "2043" to "当前模型不支持此音色，请更换音色或模型。",
    "2045" to "请求频率增长过快，请降低请求频率。",
    "2046" to "令牌用量增长过快，请减少请求量。",
    "2047" to "连接数增长过快，请减少并发连接。",
    "2048" to "语音克隆提示音频过长，请缩短音频。",
    "2049" to "API 密钥无效，请检查密钥。",
    "2051" to "克隆音频质量检查未通过，请更换清晰的音频。",
    "2052" to "音色槽位不足，请清理不用的克隆音色。",
    "2053" to "账户积分不足，请检查可用积分。",
    "2054" to "所选音色不存在，请检查音色 ID 或重新选择音色。",
    "2056" to "已超出 M Plan 套餐资源限制，请检查用量。",
    "2057" to "当前密钥不是 M Plan 订阅密钥，请检查密钥类型。",
    "2061" to "当前套餐不支持此模型，请更换模型。",
    "2062" to "M Plan 速率受限或订阅不可用，请检查订阅和用量。",
    "2064" to "服务负载过高，请稍后重试。",
    "2066" to "服务处理超时，请稍后重试。",
    "2067" to "套餐额度已用完，且未开启自动消耗积分。",
    "2068" to "当前套餐等级不支持此模型，请更换模型。",
    "2069" to "模型已下线，请更换模型。",
    "2160" to "语音识别服务暂时不可用，请稍后重试。",
)

private fun explanation(code: String): String? = when (code) {
    "payment_issue", "payment_required", "insufficient_quota", "billing_hard_limit_reached",
    "quota_exceeded", "arrearage", "insufficient_balance" -> "接口报告账户额度或付款状态不可用，请检查余额和用量。"
    "rate_limit_exceeded", "rate_limited", "rate_limit_error", "too_many_requests", "throttling",
    "throttling.ratequota", "too_many_concurrent_requests", "resource_exhausted" ->
        "服务触发限流，限制了请求频率或额度，请检查用量或稍后重试。"
    "invalid_api_key", "invalidapikey", "api_key_invalid", "authentication_error", "auth_error",
    "unauthorized", "unauthenticated", "missing_api_key", "invalid_grant", "invalid_token", "token_expired" ->
        "接口身份验证失败，请检查 API 密钥或账号登录状态。"
    "permission_denied", "access_denied", "accessdenied", "permission_error", "forbidden",
    "missing_permissions", "api_key_service_blocked" -> "接口拒绝了访问，请检查账号及模型权限。"
    "model_not_found", "unknown_model", "modelnotfound", "model_unavailable" -> "所选模型不存在或不可用，请检查模型配置。"
    "voice_not_found", "voice_does_not_exist", "invalid_voice_id" -> "所选音色不存在，请检查音色 ID 或重新选择音色。"
    "not_found", "not_found_error", "resource_not_found" -> "请求资源未找到，请检查服务地址和资源配置。"
    "unsupported_parameter", "invalid_parameter", "invalidparameter", "invalid_argument", "invalid_request_error",
    "bad_request", "invalid_request", "out_of_range", "invalid_value" -> "接口拒绝了请求参数，请检查模型参数和自定义请求体。"
    "context_length_exceeded", "payload_too_large", "request_too_large", "string_above_max_length",
    "context_window_exceeded", "input_too_long" -> "请求内容超过了模型或服务限制，请减少上下文或附件后重试。"
    "blocklist", "safety", "prohibited_content", "spii", "model_armor", "image_safety", "content_filter",
    "content_policy_violation", "datainspectionfailed", "moderation_blocked" -> "上游模型按其内容策略拒绝了请求。"
    "deadline_exceeded", "request_timeout", "timeout" -> "服务处理请求超时，请稍后重试。"
    "unavailable", "server_error", "internal", "api_error", "internal_error", "overloaded_error",
    "service_unavailable", "serviceunavailable", "internalerror" -> "接口报告服务端错误，请稍后重试。"
    "failed_precondition" -> "请求的前置条件未满足，请检查服务配置。"
    "already_exists" -> "请求创建的资源已存在。"
    "aborted", "cancelled" -> "服务报告请求已中止。"
    "data_loss" -> "服务报告数据丢失或损坏。"
    "unimplemented" -> "服务暂不支持该操作。"
    else -> null
}

private val numericCode = Regex("[0-9]{1,10}")

fun safeUpstreamCode(value: String?): String? {
    val code = value?.takeIf { it.length <= 64 }?.trim()?.lowercase() ?: return null
    return code.takeIf { explanation(it) != null || (numericCode.matches(it) && it.any { c -> c != '0' }) }
}

private fun httpExplanation(status: Int?): String? = when (status) {
    400 -> "服务拒绝了请求，请检查请求参数。"
    401 -> "身份验证失败，请检查 API 密钥或登录状态。"
    402 -> "请检查账户付款状态和可用额度。"
    403 -> "服务拒绝了访问，请检查账号权限。"
    404 -> "服务未找到请求的资源。"
    408 -> "请求超时，请稍后重试。"
    413 -> "请求内容过大，请缩短后重试。"
    429 -> "服务限制了请求频率或额度，请检查用量或稍后重试。"
    in 500..599 -> "服务端发生错误，请稍后重试。"
    else -> null
}

fun upstreamErrorMessage(
    code: String?,
    type: String? = null,
    miniMax: Boolean = false,
    httpStatus: Int? = null,
): String? {
    val id = safeUpstreamCode(code) ?: safeUpstreamCode(type) ?: return null
    val reason = (if (miniMax) miniMaxErrors[id] else null) ?: explanation(id)
        ?: safeUpstreamCode(type)?.let(::explanation)
        ?: httpExplanation(httpStatus)
        ?: "上游服务拒绝了请求，暂未识别具体原因。"
    val label = if (miniMax) "MiniMax 错误码" else "错误码"
    val http = httpStatus?.takeIf { it in 400..599 }?.let { "，HTTP $it" }.orEmpty()
    return "$reason（$label $id$http）"
}

internal fun JsonObject.errorCode(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    val value = (get(key) as? JsonPrimitive)?.contentOrNull
    if (key == "status" && value?.toLongOrNull() != null) null else safeUpstreamCode(value)
}

fun extractUpstreamCode(body: String?): String? {
    val details = parseSseHttpErrorDetails(body)
    // Single-code consumers need the semantic status more than a generic numeric code.
    return details.code?.takeIf { explanation(it) != null }
        ?: details.type?.takeIf { explanation(it) != null }
        ?: details.code ?: details.type
}
