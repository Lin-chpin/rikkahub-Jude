package me.rerere.rikkahub.data.model

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
import kotlin.uuid.Uuid
import org.junit.Assert.*
import org.junit.Test

class ArchivedMessagesTest {
    private val model = Uuid.random()
    private fun assistant(body: String) = UIMessage.assistant(body).copy(modelId = model)
    private val question = UIMessage.user("quote this")

    @Test fun onlyExplicitTurnCanProjectTheCompleteReplyAcrossArchivePages() = runBlocking {
        val first = assistant("one")
        val tool = UIMessagePart.Tool("call", "tool", "{}", listOf(UIMessagePart.Text("private result")))
        val second = assistant("two")
        val nodes = listOf(assistant("before"), first.copy(parts = first.parts + tool), second,
            assistant("after"), question).map { it.toMessageNode() }
        val full = Conversation(assistantId = Uuid.random(), messageNodes = nodes,
            compressedMessageNodeIds = nodes.dropLast(1).map { it.id }.toSet())
        val quote = checkNotNull(full.buildUserQuote(nodes[2].id, second.id, "tw"))
        val partial = full.copy(messageNodes = nodes.takeLast(1), storedNodeOrder = nodes.map { it.id },
            hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 4)
        val user = question.copy(quote = quote)
        val previous = UIMessage.user("prior user").copy(quote = quote)
        for (chat in listOf(partial, full)) {
            val result = chat.scopeArchivedQuotes(listOf(previous, assistant("past").copy(quote = quote), user), user.id) {
                id -> nodes.single { it.id == id }
            }
            assertNull(result[0].quote)
            assertNull(result[1].quote)
            assertEquals("【用户引用的历史消息，其他上下文已压缩】\none\n\ntwo", result.last().quote?.bodySnapshot)
            assertEquals("tw", user.quote?.bodySnapshot)
        }
    }

    @Test fun pollingGroupIsNotAReplyAndUserSelectionCannotExposeAnotherTurn() = runBlocking {
        val messages = listOf("one", "two").map {
            assistant(it).copy(annotations = listOf(McpTaskReplySource("id", "server")))
        } + UIMessage.user("user")
        val nodes = messages.map { it.toMessageNode() }
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = nodes,
            compressedMessageNodeIds = nodes.map { it.id }.toSet())
        for (node in nodes) {
            val quote = checkNotNull(chat.buildUserQuote(node.id, node.currentMessage.id))
            assertEquals(quote.bodySnapshot, chat.archivedQuoteBody(quote) { error("Unexpected load") })
            assertNull(chat.archivedQuoteBody(quote.copy(sourceMessageId = Uuid.random())) { null })
        }
    }
}
