package me.rerere.rikkahub.ui.pages.chat

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ChatVoiceReplySegment
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import me.rerere.rikkahub.data.voice.withEditedChatVoiceReplySegments
import me.rerere.rikkahub.ui.components.message.ToolStepStatus
import me.rerere.rikkahub.ui.components.message.stepStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatToolContinuationGroupingTest {
    @Test
    fun toolIconsTrackEachCallEvenWhileTheRestOfTheTurnIsLoading() {
        val done = tool("call", "search", "result")
        val waiting = done.copy(output = emptyList())
        assertEquals(ToolStepStatus.Completed, done.stepStatus(loading = true, failed = false))
        assertEquals(ToolStepStatus.Failed, done.stepStatus(loading = true, failed = true))
        assertEquals(ToolStepStatus.Running, waiting.stepStatus(loading = true, failed = false))
        assertEquals(ToolStepStatus.Idle, waiting.stepStatus(loading = false, failed = false))
        val pending = waiting.copy(approvalState = ToolApprovalState.Pending)
        val denied = waiting.copy(approvalState = ToolApprovalState.Denied())
        val answered = waiting.copy(approvalState = ToolApprovalState.Answered("ok"))
        assertEquals(ToolStepStatus.Pending, pending.stepStatus(loading = true, failed = false))
        assertEquals(ToolStepStatus.Denied, denied.stepStatus(loading = true, failed = true))
        assertEquals(ToolStepStatus.Completed, answered.stepStatus(loading = true, failed = false))
    }

    @Test fun pollingSpeechIsNotTheAnswerToAnEarlierTool() {
        val model = Uuid.random()
        val tool = MessageNode.of(toolMessage(model, "call", "weather"))
        val speech = MessageNode.of(UIMessage.assistant("update").copy(
            modelId = model, annotations = listOf(UIMessageAnnotation.McpTaskReplySource("task", "server")),
        ))
        assertEquals(2, listOf(tool, speech).groupAssistantToolContinuations().size)
    }

    @Test fun toolRowsDoNotCrossMissingOrCompressedHistory() {
        val model = Uuid.random()
        val step = MessageNode.of(toolMessage(model, "call", "weather"))
        val reply = MessageNode.of(UIMessage.assistant("answer").copy(modelId = model))
        val mixed = Conversation(
            assistantId = Uuid.random(), messageNodes = listOf(step, reply),
            compressedMessageNodeIds = setOf(step.id),
        )
        val gaps = mixed.historyGaps(showCompressed = true)
        assertEquals(setOf(reply.id), gaps)
        assertEquals(2, mixed.messageNodes.groupAssistantToolContinuations(gapsBefore = gaps).size)
        assertEquals(1, mixed.messageNodes.groupAssistantToolContinuations().size)
    }

    @Test fun displayedVariantSelectionDoesNotOverwriteMoreRecentLiveChanges() {
        val first = UIMessage.user("first")
        val second = UIMessage.user("second")
        val node = MessageNode(messages = listOf(first, second))
        val newer = node.copy(messages = node.messages + UIMessage.user("new"), isFavorite = true)
        val selected = newer.applyDisplayedUpdate(node.copy(selectIndex = 1))
        assertEquals(newer.copy(selectIndex = 1), selected)
        val edit = node.copy(messages = node.messages + UIMessage.user("draft"), selectIndex = 2)
        assertEquals(newer, newer.applyDisplayedUpdate(edit))
        assertEquals(edit, node.applyDisplayedUpdate(edit))
    }

    @Test fun favoriteJumpFindsTheDisplayedRowOfACompressedGroupedSource() {
        val model = Uuid.random()
        val user = MessageNode.of(UIMessage.user("show the result"))
        val tool = MessageNode.of(toolMessage(model, "call", "weather"))
        val favorite = MessageNode.of(UIMessage.assistant("").copy(
            modelId = model,
            parts = listOf(UIMessagePart.Image("file:///favorite.png")),
        ))
        val latest = MessageNode.of(UIMessage.user("next question"))
        val chat = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(user, tool, favorite, latest),
            compressedMessageNodeIds = setOf(user.id, tool.id, favorite.id),
        )

        assertEquals(-1, chat.visibleMessageNodes.groupAssistantToolContinuations().indexOfChatNode(favorite.id))
        val revealed = chat.messageNodes.groupAssistantToolContinuations()
        assertEquals(1, revealed.indexOfChatNode(favorite.id))
        assertEquals(tool.id, revealed[1].node.id)
        assertEquals(-1, revealed.indexOfChatNode(Uuid.random()))
    }

    @Test fun directChatLinkRevealsOnlyItsTargetFromACompletedCall() {
        val favorite = MessageNode.of(UIMessage.user("saved from a call"))
        val other = MessageNode.of(UIMessage.assistant("another call message"))
        val record = MessageNode.of(UIMessage.assistant("").copy(annotations = listOf(
            UIMessageAnnotation.VoiceCallRecord(
                callId = "call",
                durationSeconds = 15,
                standalone = true,
                messageIds = setOf(favorite.currentMessage.id.toString(), other.currentMessage.id.toString()),
            ),
        )))
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = listOf(favorite, other, record))

        assertEquals(listOf(record.id), chat.forNormalChatDisplay().messageNodes.map { it.id })
        assertEquals(listOf(favorite.id, record.id), chat.forNormalChatDisplay(favorite.id).messageNodes.map { it.id })
    }

    @Test fun groupedStickerPositionsIncludeUnmatchedTagsButEditsKeepSourcePositions() {
        val model = Uuid.random()
        val label = "[表情:开心]"
        fun binding(id: String) = me.rerere.ai.ui.UIMessageAnnotation.Sticker(id, "https://img.test/$id", label, id, 0)
        val first = MessageNode.of(toolMessage(model, "a", "weather").copy(
            parts = listOf(UIMessagePart.Text(label + "[表情:没有]"), tool("a", "weather", "ok")),
            annotations = listOf(binding("first")),
        ))
        val last = MessageNode.of(UIMessage.assistant(label).copy(modelId = model, annotations = listOf(binding("last"))))
        val nodes = listOf(first, last)
        val display = nodes.groupAssistantToolContinuations().single().node
        assertEquals(listOf(binding("first"), binding("last").copy(ordinal = 2)), display.currentMessage.annotations)
        val edit = display.copy(messages = display.messages + display.currentMessage.copy(id = Uuid.random()), selectIndex = 1)
        assertEquals(listOf(binding("last")), resolveGroupedNodeUpdate(nodes, edit).currentMessage.annotations)
        assertEquals(listOf(binding("last")), last.currentMessage.annotations)
    }

    @Test
    fun groupedQuotesKeepRealSourceIdsAndOnlyVisibleText() {
        val model = Uuid.random()
        val first = MessageNode.of(UIMessage(
            role = MessageRole.ASSISTANT, modelId = model,
            parts = listOf(UIMessagePart.Text("first"), tool("id", "weather", "private"))
        ))
        val last = MessageNode.of(UIMessage(
            role = MessageRole.ASSISTANT, modelId = model,
            parts = listOf(UIMessagePart.Text("last"))
        ))
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = listOf(first, last))
        val row = chat.messageNodes.groupAssistantToolContinuations().single()
        val segment = requireNotNull(row.buildQuote(chat, "first"))
        assertEquals(first.id, segment.sourceNodeId)
        assertEquals(first.currentMessage.id, segment.sourceMessageId)
        assertEquals("first", segment.bodySnapshot)
        val whole = requireNotNull(row.buildQuote(chat, null))
        val filtered = row.buildQuote(chat, null) { it.replace("first", "") }
        assertEquals("last", filtered?.bodySnapshot)
        assertEquals(last.id, whole.sourceNodeId)
        assertEquals(last.currentMessage.id, whole.sourceMessageId)
        assertEquals("first\n\nlast", whole.bodySnapshot)
    }

    @Test
    fun `groups consecutive tool-only assistant steps without changing source messages`() {
        val modelId = Uuid.random()
        val first = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(tool("call_a", "search_webcams", "first result")),
                modelId = modelId,
                usage = TokenUsage(
                    promptTokens = 100,
                    completionTokens = 20,
                    cachedTokens = 10,
                    cachedTokensReported = true,
                    totalTokens = 120,
                ),
            )
        )
        val second = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(tool("call_b", "weather_at", "second result")),
                modelId = modelId,
                usage = TokenUsage(
                    promptTokens = 120,
                    completionTokens = 25,
                    cachedTokens = 12,
                    cachedTokensReported = false,
                    totalTokens = 145,
                ),
            )
        )

        val display = listOf(first, second).groupAssistantToolContinuations()

        assertEquals(1, display.size)
        assertEquals(listOf(first, second), display.single().sourceNodes)
        assertFalse(display.single().showActions)
        assertEquals(first.id, display.single().node.id)
        assertEquals(listOf("call_a", "call_b"), display.single().node.currentMessage.getTools().map { it.toolCallId })
        assertEquals(120, display.single().node.currentMessage.usage?.promptTokens)
        assertEquals(45, display.single().node.currentMessage.usage?.completionTokens)
        assertEquals(12, display.single().node.currentMessage.usage?.cachedTokens)
        assertEquals(false, display.single().node.currentMessage.usage?.cachedTokensReported)
        assertEquals(listOf("call_a"), first.currentMessage.getTools().map { it.toolCallId })
    }

    @Test
    fun `merges consecutive tool steps with same-model final assistant answer into one display item`() {
        val firstModel = Uuid.random()
        val otherModel = Uuid.random()
        val start = LocalDateTime(2026, 11, 25, 16, 0, 0)
        val end = LocalDateTime(2026, 11, 25, 16, 0, 8)
        val first = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("   "), tool("call_a", "search_webcams", "result-a")),
                modelId = firstModel,
                createdAt = start,
                usage = TokenUsage(promptTokens = 100, completionTokens = 20, cachedTokens = 80, cachedTokensReported = true),
            )
        )
        val second = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("Checking weather"), tool("call_b", "weather_at", "result-b")),
                modelId = firstModel,
                usage = TokenUsage(promptTokens = 150, completionTokens = 25, cachedTokens = 120, cachedTokensReported = true),
            )
        )
        val answer = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("Here is the result")),
                modelId = firstModel,
                finishedAt = end,
                translation = "这是结果",
                outputTiming = me.rerere.ai.ui.StreamOutputTiming(30, 750),
                usage = TokenUsage(promptTokens = 200, completionTokens = 30, cachedTokens = 170, cachedTokensReported = true),
            )
        )
        val subsequentReply = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("Separate follow-up")),
                modelId = firstModel,
            )
        )
        val otherModelCall = MessageNode.of(toolMessage(otherModel, "call_c", "nearby"))

        val display = listOf(first, second, answer, subsequentReply, otherModelCall).groupAssistantToolContinuations()

        assertEquals(3, display.size)
        assertEquals(listOf(first, second, answer), display[0].sourceNodes)
        assertEquals(40.0, display[0].node.currentMessage.outputTiming?.tokensPerSecond())
        assertTrue(display[0].showActions)
        assertTrue(display[0].showGenerationSpeed)
        assertEquals(first.id, display[0].node.id)
        assertEquals(answer.currentMessage.id, display[0].node.currentMessage.id)
        assertEquals(start, display[0].node.currentMessage.createdAt)
        assertEquals(end, display[0].node.currentMessage.finishedAt)
        assertEquals("这是结果", display[0].node.currentMessage.translation)
        assertEquals(200, display[0].node.currentMessage.usage?.promptTokens)
        assertEquals(75, display[0].node.currentMessage.usage?.completionTokens)
        assertEquals(170, display[0].node.currentMessage.usage?.cachedTokens)
        assertEquals(true, display[0].node.currentMessage.usage?.cachedTokensReported)
        assertEquals(
            listOf("call_a", "call_b"),
            display[0].node.currentMessage.getTools().map { it.toolCallId },
        )
        assertEquals(
            listOf("Checking weather", "Here is the result"),
            display[0].node.currentMessage.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )
        assertSame(subsequentReply, display[1].node)
        assertSame(otherModelCall, display[2].node)
    }

    @Test
    fun `does not merge tool steps across different models`() {
        val firstModel = Uuid.random()
        val otherModel = Uuid.random()
        val first = MessageNode.of(toolMessage(firstModel, "call_a", "search_webcams"))
        val otherAnswer = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("Other model answer")),
                modelId = otherModel,
            )
        )

        val display = listOf(first, otherAnswer).groupAssistantToolContinuations()

        assertEquals(2, display.size)
        assertSame(first, display[0].node)
        assertSame(otherAnswer, display[1].node)
    }

    @Test
    fun `grouped voice reply edit does not duplicate prior tool parts and favorite targets existing node`() {
        val modelId = Uuid.random()
        val first = MessageNode.of(toolMessage(modelId, "call_a", "search_webcams"))
        val voiceReplyMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Original spoken"),
                UIMessagePart.Tool(
                    toolCallId = "call_tts",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"Original spoken"}]}""",
                ),
            ),
            annotations = listOf(
                UIMessageAnnotation.ChatVoiceReply(
                    segments = listOf(ChatVoiceReplySegment(ChatVoiceReplySegmentType.VOICE, "Original spoken"))
                )
            ),
            modelId = modelId,
        )
        val last = MessageNode.of(voiceReplyMessage).copy(isFavorite = true)

        val display = listOf(first, last).groupAssistantToolContinuations().single()
        val editedDisplayMsg = display.node.currentMessage
            .withEditedChatVoiceReplySegments(
                listOf(ChatVoiceReplySegment(ChatVoiceReplySegmentType.TEXT, "Edited reply"))
            )
            .copy(id = Uuid.random())
        val updatedDisplayNode = display.node.copy(
            messages = display.node.messages + editedDisplayMsg,
            selectIndex = display.node.messages.size,
        )

        val resolvedUpdate = resolveGroupedNodeUpdate(display.sourceNodes, updatedDisplayNode)
        assertEquals(last.id, resolvedUpdate.id)
        assertEquals(2, resolvedUpdate.messages.size)
        assertEquals(1, resolvedUpdate.selectIndex)
        assertEquals(listOf("call_tts"), resolvedUpdate.currentMessage.getTools().map { it.toolCallId })
        assertEquals(
            listOf("Edited reply"),
            resolvedUpdate.currentMessage.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )

        assertEquals(last.id, resolveGroupedFavoriteTarget(display.sourceNodes).id)
        assertEquals(last.id, resolveGroupedFavoriteTarget(listOf(first, last.copy(isFavorite = false))).id)
    }

    @Test
    fun `keeps heartbeat proactive message after tool continuation in a separate bubble`() {
        val modelId = Uuid.random()
        val toolStep = MessageNode.of(toolMessage(modelId, "call_a", "search_webcams"))
        val heartbeat = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text(
                        "Proactive check-in",
                        metadata = buildJsonObject { put("heartbeat_proactive", true) },
                    ),
                ),
                modelId = modelId,
            ),
        )

        val display = listOf(toolStep, heartbeat).groupAssistantToolContinuations()

        assertEquals(2, display.size)
        assertEquals(listOf(toolStep), display[0].sourceNodes)
        assertSame(toolStep, display[0].node)
        assertEquals(listOf(heartbeat), display[1].sourceNodes)
        assertSame(heartbeat, display[1].node)
    }

    private fun tool(callId: String, name: String, result: String) = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = name,
        input = "{}",
        output = listOf(UIMessagePart.Text(result)),
    )

    private fun toolMessage(modelId: Uuid, callId: String, name: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(tool(callId, name, "result")),
        modelId = modelId,
    )
}
