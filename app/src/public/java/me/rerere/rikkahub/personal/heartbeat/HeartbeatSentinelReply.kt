package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal fun sentinelNoBodyReceipt(
    explicitPass: Boolean,
    finalResponseRequestedTool: Boolean,
): String = when {
    explicitPass -> "模型主动跳过本轮回复。截图和工具执行结果见随附卡片。"
    finalResponseRequestedTool -> "模型未生成正文：最终回复仍请求了工具，已达到工具步数上限。执行结果见随附卡片。"
    else -> "模型未生成正文。截图和工具执行结果见随附卡片。"
}

internal suspend fun preserveSentinelReplyOnFailure(
    messages: List<UIMessage>,
    screenshot: UIMessagePart.Image?,
    error: Throwable,
    deliver: suspend (UIMessage) -> Unit,
): Nothing {
    if (error is CancellationException && error !is TimeoutCancellationException) throw error
    if (error !is Exception) throw error
    val receipt = sentinelFailureReply(messages, screenshot, error)
    if (receipt != null) {
        try {
            // An expired generation timeout must not discard completed tools. Delivery still
            // checks the current assistant, permissions and user activity, and is time bounded.
            withContext(NonCancellable) {
                withTimeout(5_000L) { deliver(receipt) }
            }
        } catch (deliveryError: Exception) {
            error.addSuppressed(deliveryError)
        }
    }
    // Keep failure diagnostics and backoff even when the execution receipt was delivered.
    throw error
}

internal fun sentinelReplyEvidence(
    messages: List<UIMessage>,
    screenshot: UIMessagePart.Image?,
): List<UIMessagePart> = buildList {
    messages.asSequence()
        .filter { it.role == MessageRole.ASSISTANT }
        .forEach { message ->
            val turnSignature = message.turnThoughtSignature()
            message.parts.asSequence()
                .filterIsInstance<UIMessagePart.Tool>()
                .filter { it.toolName == SentinelRun.NAME && it.isExecuted }
                .forEach { tool ->
                    add(tool.withTurnThoughtSignature(turnSignature))
                }
        }
    screenshot?.let { add(it) }
}

private fun UIMessage.turnThoughtSignature(): JsonElement? =
    parts.asSequence()
        .filterIsInstance<UIMessagePart.Tool>()
        .mapNotNull { it.metadata?.get("thoughtSignature")?.takeUnless { sig -> sig is JsonNull } }
        .firstOrNull()
        ?: parts.asSequence()
            .mapNotNull { it.metadata?.get("thoughtSignature")?.takeUnless { sig -> sig is JsonNull } }
            .firstOrNull()

private fun UIMessagePart.Tool.withTurnThoughtSignature(turnSignature: JsonElement?): UIMessagePart.Tool {
    val existing = metadata?.get("thoughtSignature")?.takeUnless { it is JsonNull }
    if (existing != null || turnSignature == null) return this
    return copy(
        metadata = buildJsonObject {
            metadata?.forEach { (key, value) -> put(key, value) }
            put("thoughtSignature", turnSignature)
        },
    )
}

/** A completed observation survives failure of the subsequent model request. */
internal fun sentinelFailureReply(
    messages: List<UIMessage>,
    screenshot: UIMessagePart.Image?,
    error: Throwable,
): UIMessage? {
    val evidence = sentinelReplyEvidence(messages, screenshot)
    val tool = evidence.filterIsInstance<UIMessagePart.Tool>().lastOrNull() ?: return null
    val result = tool.output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull {
        runCatching { Json.parseToJsonElement(it.text).jsonObject }.getOrNull()
    }
    val status = result?.get("status")?.jsonPrimitive?.contentOrNull ?: "结果见工具卡片"
    val captured = result?.get("screenshot_captured")?.jsonPrimitive?.booleanOrNull == true
    val recognized = result?.get("vision_completed")?.jsonPrimitive?.booleanOrNull == true
    val reason = when (HeartbeatFailureClassifier.classify(error)) {
        HeartbeatRunReason.RATE_LIMITED -> "回复模型服务限流（请求过于频繁）"
        HeartbeatRunReason.REQUEST_REJECTED -> "回复模型服务拒绝了本次请求，请检查参数与模型设置"
        HeartbeatRunReason.AUTHENTICATION_FAILED -> "回复模型服务鉴权失败"
        HeartbeatRunReason.PAYMENT_REQUIRED -> "回复模型服务报告账户额度或付款问题"
        HeartbeatRunReason.ACCESS_DENIED -> "回复模型服务拒绝访问，请检查账号及服务权限"
        HeartbeatRunReason.RESOURCE_NOT_FOUND -> "回复模型服务未找到请求地址、模型或资源"
        HeartbeatRunReason.SERVICE_REQUEST_TIMEOUT -> "回复模型服务报告请求超时"
        HeartbeatRunReason.REQUEST_TOO_LARGE -> "回复模型服务拒绝了过大的请求，请减少输入内容"
        HeartbeatRunReason.SERVER_ERROR -> "回复模型服务返回错误，具体内部原因无法确认"
        HeartbeatRunReason.HTTP_ERROR -> "回复模型接口返回 HTTP ${HeartbeatFailureClassifier.httpStatusCode(error)}，具体原因无法从状态码确认"
        HeartbeatRunReason.REQUEST_TIMEOUT -> "回复模型请求超时，具体阶段无法确认"
        HeartbeatRunReason.NETWORK_TIMEOUT -> "回复模型请求超时"
        HeartbeatRunReason.NETWORK_UNAVAILABLE -> "回复模型网络连接失败"
        HeartbeatRunReason.NETWORK_TRANSPORT_FAILURE -> "回复模型连接中断，具体阶段无法确认"
        HeartbeatRunReason.SECURE_CONNECTION_FAILURE -> "回复模型安全连接失败"
        HeartbeatRunReason.CONTENT_POLICY_REJECTED -> "回复模型服务按内容策略拒绝了本次请求"
        else -> "回复生成失败"
    }
    val receipt = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(buildString {
            appendLine("哨兵执行记录（系统回执）")
            appendLine("截图：${if (captured) "成功" else "未完成（$status）"}。")
            if (captured && screenshot == null) appendLine("截图附件未能保存。")
            appendLine("识图：${if (recognized) "成功" else "未完成（$status）"}。")
            append("后续回复：续轮失败。$reason。未取得完整的 AI 回复。实际工具结果见随附卡片。")
        })) + evidence,
        annotations = listOfNotNull(heartbeatToolCalls(messages)),
    )
    return receipt.copy(finishedAt = receipt.createdAt)
}
