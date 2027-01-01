package me.rerere.ai.ui

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeMetadata
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

// Keep both values from the same stream. Grouped usage can also include earlier tool steps.
@Serializable
data class StreamOutputTiming(val tokens: Int, val durationMillis: Long) {
    fun tokensPerSecond(): Double? = if (tokens > 0 && durationMillis > 0) {
        tokens * 1000.0 / durationMillis
    } else null
}

// 公共消息抽象, 具体的Provider实现会转换为API接口需要的DTO
@Serializable
data class UIMessage(
    val id: Uuid = Uuid.random(),
    val role: MessageRole,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: LocalDateTime = Clock.System.now()
        .toLocalDateTime(TimeZone.currentSystemDefault()),
    val finishedAt: LocalDateTime? = null,
    val modelId: Uuid? = null,
    val usage: TokenUsage? = null,
    val translation: String? = null,
    val voiceCallTranslations: Map<String, String> = emptyMap(),
    val quote: MessageQuote? = null,
    val interruptedBy: String? = null,
    val imageChoices: List<MessageQuote> = emptyList(),
    val outputTiming: StreamOutputTiming? = null,
) {
    private fun appendChunk(chunk: MessageChunk): UIMessage {
        val choice = chunk.choices.getOrNull(0)
        val message = choice?.delta ?: choice?.message
        return message?.let { delta ->
            // Handle Parts
            var newParts = delta.parts.fold(parts) { acc, deltaPart ->
                when (deltaPart) {
                    is UIMessagePart.Text -> {
                        // Skip empty text deltas
                        if (deltaPart.text.isEmpty() && deltaPart.metadata == null) {
                            acc
                        } else {
                            val lastPart = acc.lastOrNull()
                            if (lastPart is UIMessagePart.Text && lastPart.metadata?.get("thoughtSignature") == null) {
                                // Append to the last Text part
                                acc.dropLast(1) + lastPart.copy(
                                    text = lastPart.text + deltaPart.text,
                                    metadata = mergeMetadata(lastPart.metadata, deltaPart.metadata),
                                )
                            } else {
                                // Create new Text part
                                acc + deltaPart
                            }
                        }
                    }

                    is UIMessagePart.Image -> {
                        val lastPart = acc.lastOrNull()
                        if (lastPart is UIMessagePart.Image) {
                            // Append to the last Image part (for streaming base64)
                            acc.dropLast(1) + lastPart.copy(
                                url = lastPart.url + deltaPart.url,
                                metadata = deltaPart.metadata ?: lastPart.metadata
                            )
                        } else {
                            // Create new Image part
                            acc + UIMessagePart.Image(
                                url = "data:image/png;base64,${deltaPart.url}",
                                metadata = deltaPart.metadata,
                            )
                        }
                    }

                    is UIMessagePart.Reasoning -> {
                        // Skip empty reasoning deltas
                        if (deltaPart.reasoning.isEmpty() && deltaPart.metadata == null) {
                            acc
                        } else {
                            val deltaId = deltaPart.metadata
                                ?.get("reasoning_id")
                                ?.jsonPrimitive
                                ?.contentOrNull
                            val deltaChannel = deltaPart.metadata
                                ?.get("reasoning_channel")
                                ?.jsonPrimitive
                                ?.contentOrNull
                            val isSnapshot = deltaPart.metadata
                                ?.get("reasoning_snapshot")
                                ?.jsonPrimitive
                                ?.booleanOrNull == true
                            val hasRawReasoning = deltaChannel == "summary" && acc.any {
                                it is UIMessagePart.Reasoning &&
                                    it.metadata?.get("reasoning_id")?.jsonPrimitive?.contentOrNull == deltaId &&
                                    it.metadata?.get("reasoning_channel")?.jsonPrimitive?.contentOrNull == "text"
                            }
                            if (hasRawReasoning) {
                                acc
                            } else {
                                val snapshotIndex = if (isSnapshot) {
                                    acc.indexOfLast {
                                        it is UIMessagePart.Reasoning &&
                                            (deltaId == null || it.metadata?.get("reasoning_id")
                                                ?.jsonPrimitive?.contentOrNull == deltaId) &&
                                            (deltaChannel == null || it.metadata?.get("reasoning_channel")
                                                ?.jsonPrimitive?.contentOrNull in listOf(null, deltaChannel))
                                    }
                                } else {
                                    -1
                                }
                                if (snapshotIndex >= 0) {
                                    val previous = acc[snapshotIndex] as UIMessagePart.Reasoning
                                    acc.toMutableList().also {
                                        it[snapshotIndex] = previous.copy(
                                            reasoning = deltaPart.reasoning,
                                            finishedAt = null,
                                            metadata = mergeMetadata(previous.metadata, deltaPart.metadata),
                                        )
                                    }
                                } else {
                                    val parts = if (deltaChannel == "text" && deltaId != null) {
                                        acc.filterNot {
                                            it is UIMessagePart.Reasoning &&
                                                it.metadata?.get("reasoning_id")?.jsonPrimitive?.contentOrNull == deltaId &&
                                                it.metadata?.get("reasoning_channel")?.jsonPrimitive?.contentOrNull == "summary"
                                        }
                                    } else {
                                        acc
                                    }
                                    val lastPart = parts.lastOrNull()
                                    val sameReasoning = lastPart is UIMessagePart.Reasoning &&
                                        lastPart.metadata?.get("thoughtSignature") == null &&
                                        (deltaId == null || lastPart.metadata?.get("reasoning_id")
                                            ?.jsonPrimitive?.contentOrNull.let { it == null || it == deltaId }) &&
                                        (deltaChannel == null || lastPart.metadata?.get("reasoning_channel")
                                            ?.jsonPrimitive?.contentOrNull.let { it == null || it == deltaChannel })
                                    if (sameReasoning) {
                                        // Append to the last Reasoning part
                                        parts.dropLast(1) + UIMessagePart.Reasoning(
                                            reasoning = lastPart.reasoning + deltaPart.reasoning,
                                            createdAt = lastPart.createdAt,
                                            finishedAt = null,
                                            metadata = mergeMetadata(lastPart.metadata, deltaPart.metadata),
                                        )
                                    } else {
                                        // Create a new part when the stream changes from summary to raw text.
                                        parts + deltaPart
                                    }
                                }
                            }
                        }
                    }

                    is UIMessagePart.Tool -> {
                        if (deltaPart.toolCallId.isBlank()) {
                            // No ID yet - append to the last Tool if it also has no ID
                            val lastTool = acc.lastOrNull { it is UIMessagePart.Tool } as? UIMessagePart.Tool
                            if (lastTool != null) {
                                acc.map { part ->
                                    if (part === lastTool) part.merge(deltaPart) else part
                                }
                            } else {
                                acc + deltaPart.copy()
                            }
                        } else {
                            // Has ID - find and update by ID, or insert new
                            val existsPart = acc.find {
                                it is UIMessagePart.Tool && it.toolCallId == deltaPart.toolCallId
                            } as? UIMessagePart.Tool
                            if (existsPart == null) {
                                acc + deltaPart.copy()
                            } else {
                                acc.map { part ->
                                    if (part is UIMessagePart.Tool && part.toolCallId == deltaPart.toolCallId) {
                                        part.merge(deltaPart)
                                    } else part
                                }
                            }
                        }
                    }

                    else -> {
                        println("delta part append not supported: $deltaPart")
                        acc
                    }
                }
            }
            // Handle Reasoning End
            if (parts.filterIsInstance<UIMessagePart.Reasoning>()
                    .isNotEmpty() && delta.parts.filterIsInstance<UIMessagePart.Reasoning>()
                    .isEmpty()
            ) {
                newParts = newParts.map { part ->
                    if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                        part.copy(finishedAt = Clock.System.now())
                    } else part
                }
            }
            // Handle annotations
            val newAnnotations = delta.annotations.ifEmpty {
                annotations
            }
            copy(
                parts = newParts,
                annotations = newAnnotations,
            )
        } ?: this
    }

    fun summaryAsText(): String {
        return "[${role.name}]: " + parts.joinToString(separator = "\n") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                else -> ""
            }
        }
    }

    fun toText() = parts.joinToString(separator = "\n") { part ->
        when (part) {
            is UIMessagePart.Text -> part.text
            else -> ""
        }
    }

    fun getTools() = parts.filterIsInstance<UIMessagePart.Tool>()

    fun isValidToUpload() = parts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            else -> true
        }
    }

    inline fun <reified P : UIMessagePart> hasPart(): Boolean {
        return parts.any {
            it is P
        }
    }

    fun hasBase64Part(): Boolean = parts.any {
        it is UIMessagePart.Image && it.url.startsWith("data:")
    }

    operator fun plus(chunk: MessageChunk): UIMessage {
        return this.appendChunk(chunk)
    }

    companion object {
        fun system(prompt: String) = UIMessage(
            role = MessageRole.SYSTEM,
            parts = listOf(UIMessagePart.Text(prompt))
        )

        fun user(prompt: String) = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(prompt))
        )

        fun assistant(prompt: String) = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(prompt))
        )
    }
}

/**
 * 处理MessageChunk合并
 *
 * @receiver 已有消息列表
 * @param chunk 消息chunk
 * @param model 模型, 可以不传，如果传了，会把模型id写入到消息，标记是哪个模型输出的消息
 * @return 新消息列表
 */
fun List<UIMessage>.handleMessageChunk(chunk: MessageChunk, model: Model? = null): List<UIMessage> {
    require(this.isNotEmpty()) {
        "messages must not be empty"
    }
    val choice = chunk.choices.getOrNull(0) ?: return this
    val reason = abnormalFinishReason(choice.finishReason)
    val role = (choice.delta ?: choice.message)?.role
        ?: if (reason != null) MessageRole.ASSISTANT else return this
    val append = last().role == role
    val base = if (append) last() else UIMessage(modelId = model?.id, role = role, parts = emptyList())
    val merged = base + chunk
    val result = if (reason != null && role == MessageRole.ASSISTANT) merged.copy(interruptedBy = reason) else merged
    return if (append) dropLast(1) + result else this + result
}

/**
 * 判断这个消息是否有有任何用户**可输入内容**
 *
 * 例如: 文本，图片, 文档
 */
fun List<UIMessagePart>.isEmptyInputMessage(): Boolean {
    if (this.isEmpty()) return true
    return this.all { message ->
        when (message) {
            is UIMessagePart.Text -> message.text.isBlank()
            is UIMessagePart.Image -> message.url.isBlank()
            is UIMessagePart.Document -> message.url.isBlank()
            is UIMessagePart.Video -> message.url.isBlank()
            is UIMessagePart.Audio -> message.url.isBlank()
            else -> true
        }
    }
}

/**
 * 判断这个消息在UI上是否显示任何内容
 */
fun List<UIMessagePart>.isEmptyUIMessage(): Boolean {
    if (this.isEmpty()) return true
    return this.all { message ->
        when (message) {
            is UIMessagePart.Text -> message.text.isBlank()
            is UIMessagePart.Image -> message.url.isBlank()
            is UIMessagePart.Document -> message.url.isBlank()
            is UIMessagePart.Reasoning -> message.reasoning.isBlank()
            is UIMessagePart.Video -> message.url.isBlank()
            is UIMessagePart.Audio -> message.url.isBlank()
            else -> true
        }
    }
}

fun List<UIMessage>.limitContext(size: Int): List<UIMessage> {
    if (size <= 0 || this.size <= size) return this

    val startIndex = alignContextStart(this.size - size)
    return this.subList(startIndex, this.size)
}

fun List<UIMessage>.limitContextBySteps(limit: Int): List<UIMessage> {
    if (limit <= 0 || size <= limit) return this

    val target = (limit * 0.5f).roundToInt().coerceIn(1, limit)
    val stride = (limit - target).coerceAtLeast(1)
    val startIndex = (((size - limit) / stride + 1) * stride).coerceAtMost(size - 1)
    val alignedStart = alignContextStart(startIndex)
    // Only scan [0, alignedStart] (<= startIndex) so appending messages within a stride never shifts the cut index.
    val userTurnStart = findValidUserTurnStart(alignedStart)

    return subList(userTurnStart ?: alignedStart, size)
}

private fun List<UIMessage>.alignContextStart(startIndex: Int): Int {
    if (isEmpty()) return 0
    var adjustedStartIndex = startIndex.coerceIn(0, lastIndex)

    // 循环往前查找，直到满足所有依赖条件
    var needsAdjustment = true
    val visitedIndices = mutableSetOf<Int>()

    while (needsAdjustment && adjustedStartIndex > 0) {
        needsAdjustment = false

        // 防止无限循环
        if (!visitedIndices.add(adjustedStartIndex)) break

        val currentMessage = this[adjustedStartIndex]

        // 如果当前消息包含已执行的tool（有output）或tool结果，往前查找对应的tool call
        if (currentMessage.hasExecutedToolOrResult()) {
            val executedIds = currentMessage.executedToolCallIds()
            for (i in adjustedStartIndex - 1 downTo 0) {
                val candidate = this[i]
                if (candidate.hasMatchingUnexecutedTool(executedIds)) {
                    adjustedStartIndex = i
                    needsAdjustment = true
                    break
                }
                if (candidate.isRealUserMessage()) {
                    break
                }
            }
        }

        // 如果当前消息包含未执行的tool call，往前查找对应的用户消息
        if (!needsAdjustment && currentMessage.hasUnexecutedTool()) {
            for (i in adjustedStartIndex - 1 downTo 0) {
                if (this[i].isRealUserMessage()) {
                    adjustedStartIndex = i
                    needsAdjustment = true
                    break
                }
            }
        }
    }

    return adjustedStartIndex
}

private fun List<UIMessage>.findValidUserTurnStart(maxIndex: Int): Int? {
    for (index in maxIndex.coerceAtMost(lastIndex) downTo 0) {
        if (this[index].isRealUserMessage() && !isPrecededByDanglingToolState(index)) {
            return index
        }
    }
    return null
}

@Suppress("DEPRECATION")
private fun List<UIMessage>.isPrecededByDanglingToolState(candidateIndex: Int): Boolean {
    if (candidateIndex <= 0) return false

    var scanStart = 0
    for (i in candidateIndex - 1 downTo 0) {
        if (this[i].isRealUserMessage()) {
            scanStart = i
            break
        }
    }

    val openToolIds = mutableSetOf<String>()
    var openAnonymousToolCount = 0

    for (i in scanStart until candidateIndex) {
        for (part in this[i].parts) {
            when (part) {
                is UIMessagePart.Tool -> {
                    if (!part.isExecuted) {
                        if (part.toolCallId.isNotBlank()) {
                            openToolIds.add(part.toolCallId)
                        } else {
                            openAnonymousToolCount++
                        }
                    } else {
                        if (part.toolCallId.isNotBlank()) {
                            openToolIds.remove(part.toolCallId)
                        } else if (openAnonymousToolCount > 0) {
                            openAnonymousToolCount--
                        }
                    }
                }

                is UIMessagePart.ToolCall -> {
                    if (part.toolCallId.isNotBlank()) {
                        openToolIds.add(part.toolCallId)
                    } else {
                        openAnonymousToolCount++
                    }
                }

                is UIMessagePart.ToolResult -> {
                    if (part.toolCallId.isNotBlank()) {
                        openToolIds.remove(part.toolCallId)
                    } else if (openAnonymousToolCount > 0) {
                        openAnonymousToolCount--
                    }
                }

                else -> Unit
            }
        }
    }

    return openToolIds.isNotEmpty() || openAnonymousToolCount > 0
}

@Suppress("DEPRECATION")
private fun UIMessage.hasExecutedToolOrResult(): Boolean =
    role == MessageRole.TOOL ||
        parts.any { it is UIMessagePart.ToolResult } ||
        getTools().any { it.isExecuted }

@Suppress("DEPRECATION")
private fun UIMessage.executedToolCallIds(): Set<String> = buildSet {
    for (part in parts) {
        when (part) {
            is UIMessagePart.Tool -> if (part.isExecuted && part.toolCallId.isNotBlank()) add(part.toolCallId)
            is UIMessagePart.ToolResult -> if (part.toolCallId.isNotBlank()) add(part.toolCallId)
            else -> Unit
        }
    }
}

@Suppress("DEPRECATION")
private fun UIMessage.hasUnexecutedTool(): Boolean =
    parts.any { (it is UIMessagePart.Tool && !it.isExecuted) || it is UIMessagePart.ToolCall }

@Suppress("DEPRECATION")
private fun UIMessage.hasMatchingUnexecutedTool(executedIds: Set<String>): Boolean =
    parts.any { part ->
        when (part) {
            is UIMessagePart.Tool -> !part.isExecuted &&
                (executedIds.isEmpty() || part.toolCallId.isBlank() || part.toolCallId in executedIds)
            is UIMessagePart.ToolCall ->
                executedIds.isEmpty() || part.toolCallId.isBlank() || part.toolCallId in executedIds
            else -> false
        }
    }

@Suppress("DEPRECATION")
private fun UIMessage.isToolResultOnlyWrapper(): Boolean {
    if (role != MessageRole.USER) return false
    val hasToolParts = parts.any {
        it is UIMessagePart.ToolResult || it is UIMessagePart.Tool
    }
    return hasToolParts && parts.isEmptyInputMessage()
}

private fun UIMessage.isRealUserMessage(): Boolean =
    role == MessageRole.USER && !isToolResultOnlyWrapper()

@Serializable
sealed class ToolApprovalState {
    @Serializable
    @SerialName("auto")
    data object Auto : ToolApprovalState()

    @Serializable
    @SerialName("pending")
    data object Pending : ToolApprovalState()

    @Serializable
    @SerialName("approved")
    data object Approved : ToolApprovalState()

    @Serializable
    @SerialName("denied")
    data class Denied(val reason: String = "") : ToolApprovalState()

    @Serializable
    @SerialName("answered")
    data class Answered(val answer: String) : ToolApprovalState()
}

fun ToolApprovalState.canResumeToolExecution(): Boolean {
    return when (this) {
        ToolApprovalState.Approved -> true
        is ToolApprovalState.Denied -> true
        is ToolApprovalState.Answered -> true
        ToolApprovalState.Auto,
        ToolApprovalState.Pending,
            -> false
    }
}

@Serializable
sealed class UIMessagePart {
    abstract val metadata: JsonObject?

    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("image")
    data class Image(
        val url: String,
        override var metadata: JsonObject? = null,
        @Transient val historicalThumbnailBase64: String? = null,
    ) : UIMessagePart() {
        val openAIImageCallId: String?
            get() = (metadata?.get("openai_image_call_id") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }

    @Serializable
    @SerialName("video")
    data class Video(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("audio")
    data class Audio(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("document")
    data class Document(
        val url: String,
        val fileName: String,
        val mime: String = "text/*",
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(
        val reasoning: String,
        val createdAt: Instant = Clock.System.now(),
        val finishedAt: Instant? = Clock.System.now(),
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Deprecated("Deprecated")
    @Serializable
    @SerialName("search")
    data object Search : UIMessagePart() {
        override var metadata: JsonObject? = null
    }

    @Deprecated("Use UIMessagePart.Tool instead")
    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val toolCallId: String,
        val toolName: String,
        val arguments: String,
        val approvalState: ToolApprovalState = ToolApprovalState.Auto,
        override var metadata: JsonObject? = null
    ) : UIMessagePart() {
        fun merge(other: ToolCall): ToolCall {
            return ToolCall(
                toolCallId = toolCallId,
                toolName = toolName + other.toolName,
                arguments = arguments + other.arguments,
                approvalState = approvalState,
                metadata = mergeMetadata(metadata, other.metadata),
            )
        }
    }

    @Deprecated("Use UIMessagePart.Tool instead")
    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: JsonElement,
        val arguments: JsonElement,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("tool")
    data class Tool(
        val toolCallId: String,
        val toolName: String,
        val input: String,
        val output: List<UIMessagePart> = emptyList(),
        val approvalState: ToolApprovalState = ToolApprovalState.Auto,
        override var metadata: JsonObject? = null
    ) : UIMessagePart() {
        /** Whether the tool has been executed (has output) */
        val isExecuted: Boolean get() = output.isNotEmpty()

        /** Whether the tool is pending user approval */
        val isPending: Boolean get() = approvalState is ToolApprovalState.Pending

        /** Whether generation can resume and handle this tool immediately */
        val canResumeExecution: Boolean get() = !isExecuted && approvalState.canResumeToolExecution()

        /** Parse input string as JsonElement */
        fun inputAsJson(): JsonElement = runCatching {
            json.parseToJsonElement(input.ifBlank { "{}" })
        }.getOrElse { JsonObject(emptyMap()) }

        fun merge(other: Tool): Tool {
            return Tool(
                toolCallId = toolCallId,
                toolName = toolName + other.toolName,
                input = input + other.input,
                output = output + other.output,
                approvalState = approvalState,
                metadata = mergeMetadata(metadata, other.metadata),
            )
        }
    }
}

/**
 * Sort message parts by type priority:
 * - Reasoning (-1): shown first
 * - Text, Tool, ToolCall, ToolResult, Search (0): middle
 * - Image, Video, Audio, Document (1): shown last
 *
 * WARNING: This function is intended for migration only.
 * Do not use for new messages as it may break the semantic order
 * when a message contains multiple Reasoning/Text parts.
 */
@Deprecated(
    message = "Only use for migration. May break semantic order for messages with multiple Reasoning/Text parts.",
    level = DeprecationLevel.WARNING
)
fun List<UIMessagePart>.toSortedMessageParts(): List<UIMessagePart> {
    // Skip sorting if multiple Reasoning or Text parts exist to preserve semantic order
    val reasoningCount = count { it is UIMessagePart.Reasoning }
    val textCount = count { it is UIMessagePart.Text }
    if (reasoningCount > 1 || textCount > 1) {
        return this
    }
    return sortedBy { part ->
        when (part) {
            is UIMessagePart.Reasoning -> -1
            is UIMessagePart.Text -> 0
            is UIMessagePart.Tool -> 0
            is UIMessagePart.ToolCall -> 0
            is UIMessagePart.ToolResult -> 0
            is UIMessagePart.Search -> 0
            is UIMessagePart.Image -> 1
            is UIMessagePart.Video -> 1
            is UIMessagePart.Audio -> 1
            is UIMessagePart.Document -> 1
        }
    }
}

fun UIMessage.finishReasoning(): UIMessage {
    return copy(
        parts = parts.map { part ->
            when (part) {
                is UIMessagePart.Reasoning -> {
                    if (part.finishedAt == null) {
                        part.copy(
                            finishedAt = Clock.System.now()
                        )
                    } else {
                        part
                    }
                }

                else -> part
            }
        }
    )
}

fun UIMessage.finishPendingTools(
    transform: (UIMessagePart.Tool) -> UIMessagePart.Tool
): UIMessage {
    val updatedParts = parts.map { part ->
        if (part is UIMessagePart.Tool && !part.isExecuted) {
            transform(part)
        } else {
            part
        }
    }

    if (updatedParts == parts) {
        return this
    }

    return copy(
        parts = updatedParts,
        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    ).finishReasoning()
}

/**
 * Migrate legacy ToolCall parts to new Tool type within a single message.
 * This converts ToolCall parts to Tool parts with empty output.
 */
@Suppress("DEPRECATION")
private fun UIMessage.migrateToolParts(): UIMessage {
    val toolCalls = parts.filterIsInstance<UIMessagePart.ToolCall>()
    if (toolCalls.isEmpty()) {
        // Even if no ToolCall migration needed, ensure parts are sorted
        val sortedParts = parts.toSortedMessageParts()
        return if (sortedParts != parts) copy(parts = sortedParts) else this
    }

    val migratedParts = parts.map { part ->
        if (part is UIMessagePart.ToolCall) {
            UIMessagePart.Tool(
                toolCallId = part.toolCallId,
                toolName = part.toolName,
                input = part.arguments,
                output = emptyList(),
                approvalState = part.approvalState,
                metadata = part.metadata
            )
        } else {
            part
        }
    }
    return copy(parts = migratedParts.toSortedMessageParts())
}

/**
 * Migrate TOOL role messages into previous ASSISTANT messages by
 * merging ToolResult parts into corresponding Tool parts.
 * Returns the migrated list with TOOL messages removed.
 */
@Suppress("DEPRECATION")
fun List<UIMessage>.migrateToolMessages(): List<UIMessage> {
    val result = mutableListOf<UIMessage>()
    var i = 0

    while (i < size) {
        val message = this[i]

        // If this is a TOOL role message, merge its results into previous ASSISTANT message
        if (message.role == MessageRole.TOOL) {
            val toolResults = message.parts.filterIsInstance<UIMessagePart.ToolResult>()
            if (result.isNotEmpty() && result.last().role == MessageRole.ASSISTANT) {
                // Find the last ASSISTANT message and update its Tool parts with results
                val lastAssistant = result.removeAt(result.lastIndex)
                val updatedParts = lastAssistant.parts.map { part ->
                    if (part is UIMessagePart.Tool && !part.isExecuted) {
                        val matchingResult = toolResults.find { result -> result.toolCallId == part.toolCallId }
                        if (matchingResult != null) {
                            part.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(matchingResult.content)
                                    )
                                )
                            )
                        } else {
                            part
                        }
                    } else if (part is UIMessagePart.ToolCall) {
                        // Also handle legacy ToolCall parts
                        val matchingResult = toolResults.find { result -> result.toolCallId == part.toolCallId }
                        if (matchingResult != null) {
                            UIMessagePart.Tool(
                                toolCallId = part.toolCallId,
                                toolName = part.toolName,
                                input = part.arguments,
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(matchingResult.content)
                                    )
                                ),
                                approvalState = part.approvalState,
                                metadata = part.metadata
                            )
                        } else {
                            UIMessagePart.Tool(
                                toolCallId = part.toolCallId,
                                toolName = part.toolName,
                                input = part.arguments,
                                output = emptyList(),
                                approvalState = part.approvalState,
                                metadata = part.metadata
                            )
                        }
                    } else {
                        part
                    }
                }
                result.add(lastAssistant.copy(parts = updatedParts.toSortedMessageParts()))
            }
            // Skip the TOOL message (don't add it to result)
            i++
            continue
        }

        // For other messages, migrate their tool parts first
        result.add(message.migrateToolParts())
        i++
    }

    return result
}

/**
 * Migrate legacy TOOL role messages at the MessageNode level.
 * This handles the case where TOOL messages are stored in separate MessageNodes
 * by merging ToolResult parts into the previous ASSISTANT node's Tool parts.
 *
 * @param MessageNode A container holding one or more UIMessages for branching.
 * @return Migrated list with TOOL nodes removed and their results merged into ASSISTANT nodes.
 */
@Suppress("DEPRECATION")
fun <T> List<T>.migrateToolNodes(
    getMessages: (T) -> List<UIMessage>,
    setMessages: (T, List<UIMessage>) -> T
): List<T> {
    val result = mutableListOf<T>()
    var i = 0

    while (i < size) {
        val node = this[i]
        val messages = getMessages(node)

        // Check if this node contains TOOL role messages
        val isToolNode = messages.any { it.role == MessageRole.TOOL }

        if (isToolNode && result.isNotEmpty()) {
            // Find the previous ASSISTANT node
            val lastIndex = result.lastIndex
            val lastNode = result[lastIndex]
            val lastMessages = getMessages(lastNode)
            val isAssistantNode = lastMessages.any { it.role == MessageRole.ASSISTANT }

            if (isAssistantNode) {
                // Collect all ToolResults from the TOOL node
                val toolResults = messages.flatMap { msg ->
                    msg.parts.filterIsInstance<UIMessagePart.ToolResult>()
                }

                // Update the ASSISTANT node's messages by merging ToolResults
                val updatedMessages = lastMessages.map { assistantMsg ->
                    if (assistantMsg.role != MessageRole.ASSISTANT) return@map assistantMsg

                    val updatedParts = assistantMsg.parts.map { part ->
                        when (part) {
                            is UIMessagePart.Tool -> {
                                if (!part.isExecuted) {
                                    val matchingResult = toolResults.find { it.toolCallId == part.toolCallId }
                                    if (matchingResult != null) {
                                        part.copy(
                                            output = listOf(
                                                UIMessagePart.Text(
                                                    json.encodeToString(matchingResult.content)
                                                )
                                            )
                                        )
                                    } else part
                                } else part
                            }

                            is UIMessagePart.ToolCall -> {
                                val matchingResult = toolResults.find { it.toolCallId == part.toolCallId }
                                if (matchingResult != null) {
                                    UIMessagePart.Tool(
                                        toolCallId = part.toolCallId,
                                        toolName = part.toolName,
                                        input = part.arguments,
                                        output = listOf(
                                            UIMessagePart.Text(
                                                json.encodeToString(matchingResult.content)
                                            )
                                        ),
                                        approvalState = part.approvalState,
                                        metadata = part.metadata
                                    )
                                } else {
                                    UIMessagePart.Tool(
                                        toolCallId = part.toolCallId,
                                        toolName = part.toolName,
                                        input = part.arguments,
                                        output = emptyList(),
                                        approvalState = part.approvalState,
                                        metadata = part.metadata
                                    )
                                }
                            }

                            else -> part
                        }
                    }
                    assistantMsg.copy(parts = updatedParts.toSortedMessageParts())
                }

                result[lastIndex] = setMessages(lastNode, updatedMessages)
                // Skip the TOOL node (don't add it to result)
                i++
                continue
            }
        }

        // For non-TOOL nodes, migrate their internal tool parts
        val migratedMessages = messages.migrateToolMessages()
        result.add(setMessages(node, migratedMessages))
        i++
    }

    return result
}

@Serializable
enum class McpTaskStepKind { TOOL, AI }

@Serializable
data class McpTaskStepRecord(
    val id: String,
    val timestampMs: Long,
    val kind: McpTaskStepKind,
    val toolName: String? = null,
    val summaryText: String,
    val argumentsJson: String? = null,
    val outputText: String? = null,
    val succeeded: Boolean = true,
    val trimNote: String? = null,
    val deliveredToChat: Boolean = false,
    val chatMessageId: String? = null,
)

@Serializable
sealed class UIMessageAnnotation {
    @Serializable
    @SerialName("inline_translation")
    data class InlineTranslation(val text: String) : UIMessageAnnotation()

    @Serializable
    @SerialName("sticker")
    data class Sticker(
        val stickerId: String,
        val url: String,
        val label: String,
        val source: String,
        val ordinal: Int,
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("stream_output_stopped")
    data object StreamOutputStopped : UIMessageAnnotation()

    @Serializable
    @SerialName("heartbeat_tool_calls")
    data class HeartbeatToolCalls(val calls: List<UIMessagePart.Tool>) : UIMessageAnnotation()
    @Serializable
    @SerialName("url_citation")
    data class UrlCitation(
        val title: String,
        val url: String
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("mcp_task_reply")
    data class McpTaskReplySource(
        val taskId: String,
        val serverName: String,
        val sessionTitle: String? = null,
        val toolCallCount: Int = 0,
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("mcp_task_record")
    data class McpTaskRecord(
        val taskId: String,
        val serverId: String,
        val serverName: String,
        val sessionTitle: String? = null,
        val active: Boolean = true,
        val startedAtMs: Long,
        val endedAtMs: Long? = null,
        val promptTokens: Long = 0,
        val cachedTokens: Long = 0,
        val completionTokens: Long = 0,
        val totalTokens: Long = 0,
        val inferenceCount: Int = 0,
        val toolCallCount: Int = 0,
        val failedToolCallCount: Int = 0,
        val passCount: Int = 0,
        val rollingNotes: List<String> = emptyList(),
        val summary: String? = null,
        val steps: List<McpTaskStepRecord> = emptyList(),
        val summaryEdited: Boolean = false,
        val progressAfterSummary: List<String> = emptyList(),
        val pollingProcessId: String? = null,
        val summaryFailed: Boolean = false,
        // Keep compact facts evicted from the live card for later summary rebuilds.
        val archivedNotes: List<String> = emptyList(),
        val archivedActions: List<String> = emptyList(),
        // Parallel to rollingNotes. Legacy notes predate timestamp tracking.
        val rollingNoteTimesMs: List<Long> = emptyList(),
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("voice_call_record")
    data class VoiceCallRecord(
        val callId: String,
        val durationSeconds: Int,
        val cardAnchor: Boolean = false,
        val standalone: Boolean = false,
        val audioSegments: List<VoiceCallAudioSegment> = emptyList(),
        val messageIds: Set<String> = emptySet(),
        val audioSegmentsByMessageId: Map<String, List<VoiceCallAudioSegment>> = emptyMap(),
        val summary: String? = null,
        val pendingEndedEvent: Boolean = false,
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("voice_call_image_attachment")
    data class VoiceCallImageAttachment(
        val uri: String,
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("tts_audio")
    data class TtsAudio(
        val requestText: String,
        val chunkText: String,
        val audioUri: String,
        val format: String,
        val sampleRate: Int? = null,
        val chunkIndex: Int = 0,
        val totalChunks: Int = 1,
    ) : UIMessageAnnotation()

    @Serializable
    @SerialName("chat_voice_reply")
    data class ChatVoiceReply(
        val segments: List<ChatVoiceReplySegment>,
    ) : UIMessageAnnotation()
}

@Serializable
enum class ChatVoiceReplySegmentType {
    TEXT,
    VOICE,
}

@Serializable
data class ChatVoiceReplySegment(
    val type: ChatVoiceReplySegmentType,
    val text: String,
    val audioSegments: List<ChatVoiceAudioSegment> = emptyList(),
    val translation: String? = null,
    val pace: String? = null,
    val hasInlineTranslation: Boolean = false,
)

@Serializable
data class ChatVoiceAudioSegment(
    val text: String,
    val audioUri: String,
    val format: String,
    val sampleRate: Int? = null,
)

@Serializable
data class VoiceCallAudioSegment(
    val text: String,
    val audioUri: String,
    val format: String,
    val sampleRate: Int? = null,
    val startPositionMs: Long? = null,
    val endPositionMs: Long? = null,
)

@Serializable
data class MessageChunk(
    val id: String,
    val model: String,
    val choices: List<UIMessageChoice>,
    val usage: TokenUsage? = null,
)

@Serializable
data class UIMessageChoice(
    val index: Int,
    val delta: UIMessage?,
    val message: UIMessage?,
    val finishReason: String?
)
