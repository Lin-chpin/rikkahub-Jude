package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.buildUserQuote
import me.rerere.rikkahub.data.model.resolveAiQuote
import me.rerere.ai.ui.UIMessageAnnotation
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class MessageQuoteTransformerTest {
    @Test
    fun imageMarkerUsesOnlyCurrentLookupAndDoesNotLeakIntoStreamingText() {
        val source = MessageQuote(bodySnapshot = "[图片]", image = me.rerere.ai.ui.ImageQuoteRef(
            partIndex = 1, fingerprint = "photo", ordinal = 2,
        ))
        val stream = MessageQuoteStream(conversation, history) {}
        stream.resolveImage = { if (it == "fresh") source else null }
        val prefix = stream.project(listOf(UIMessage.assistant("<quote>image:fr"))).single()
        assertNull(prefix.quote)
        assertTrue(prefix.parts.isEmpty())
        val reply = stream.project(listOf(UIMessage.assistant("<quote>image:fresh</quote>\n是木屋"))).single()
        assertEquals(source, reply.quote)
        assertEquals("是木屋", (reply.parts.single() as UIMessagePart.Text).text)
        val fake = stream.project(listOf(UIMessage.assistant("<quote>image:expired</quote>no"))).single()
        assertNull(fake.quote)
        assertEquals("no", (fake.parts.single() as UIMessagePart.Text).text)
    }

    @Test
    fun longConversationMatchesOnlyTheCurrentWindowAndKeepsStreamingBody() {
        val messages = List(2000) { UIMessage.user("entry[$it]") }
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = messages.map { MessageNode.of(it) })
        val window = messages.takeLast(100)
        val stream = MessageQuoteStream(chat, window) {}
        assertNull(resolveAiQuote("entry[12]", window, chat).sourceNodeId)
        val response = UIMessage.assistant("")
        repeat(20) { index ->
            val body = "reply".repeat(index + 1)
            val raw = response.copy(parts = listOf(UIMessagePart.Text("<quote>entry[1900]</quote>\n$body")))
            val shown = stream.project(listOf(raw)).single()
            assertEquals(messages[1900].id, shown.quote?.sourceMessageId)
            assertEquals(body, (shown.parts.single() as UIMessagePart.Text).text)
        }
    }

    @Test
    fun leadingWhitespaceIsRemovedOnlyForCompleteQuotes() {
        val stream = MessageQuoteStream(conversation, history) {}
        for (text in listOf("  ", "\n", "  ordinary", "  <other>", "\n".repeat(17) + "<quote>first</quote>")) {
            val raw = listOf(UIMessage.assistant(text))
            assertEquals(raw, stream.project(raw))
        }
        val partial = listOf(UIMessage.assistant(" \r\n\t<quo"))
        assertTrue(stream.project(partial).single().parts.isEmpty())
        assertEquals(partial, stream.project(partial, final = true))
        val raw = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Text(" \n  <quo"), UIMessagePart.Text("te>first</quote>\n  reply"),
        ))
        val reply = stream.project(listOf(raw)).single()
        assertEquals("first", reply.quote?.excerpt)
        assertEquals("  reply", (reply.parts.single() as UIMessagePart.Text).text)
    }

    private val first = UIMessage.user("first\n  second")
    private val last = UIMessage.assistant("first,second")
    private val history = listOf(first, last)
    private val conversation = Conversation(
        assistantId = Uuid.random(),
        messageNodes = history.map { MessageNode.of(it) },
    )

    @Test
    fun userQuoteIncludesOnlyTopLevelBodyAndCanTargetCompressedParagraphs() {
        val source = last.copy(parts = listOf(
            UIMessagePart.Reasoning("hidden"),
            UIMessagePart.Text("one"),
            UIMessagePart.Tool("id", "name", "secret"),
            UIMessagePart.Text("two"),
        ))
        val node = MessageNode.of(source)
        val chat = conversation.copy(messageNodes = listOf(node) + conversation.messageNodes,
            compressedMessageNodeIds = setOf(node.id))
        assertEquals("one\ntwo", chat.buildUserQuote(node.id, source.id)?.bodySnapshot)
        assertEquals("two", chat.buildUserQuote(node.id, source.id, "two")?.bodySnapshot)
        assertNull(chat.buildUserQuote(node.id, first.id))
        assertNull(resolveAiQuote("one", listOf(source), chat).sourceNodeId)
        val unique = source.copy(id = Uuid.random())
        val compressed = MessageNode.of(unique)
        val distinctChat = conversation.copy(
            messageNodes = listOf(compressed) + conversation.messageNodes,
            compressedMessageNodeIds = setOf(compressed.id),
        )
        assertNull(resolveAiQuote("one", listOf(unique), distinctChat).sourceNodeId)
        assertEquals(compressed.id, resolveAiQuote("one", listOf(unique),
            distinctChat.copy(compressedMessageNodeIds = emptySet())).sourceNodeId)
    }

    @Test
    fun userCanQuoteBoundStickersWithoutLeakingImageUrls() {
        val label = "[表情:托腮时冒出爱心]"
        val url = "https://stickers.test/image.png"
        for (role in listOf(MessageRole.USER, MessageRole.ASSISTANT)) {
            val sticker = UIMessageAnnotation.Sticker("sticker", url, label, "test", ordinal = 0)
            val source = UIMessage(role = role, parts = listOf(UIMessagePart.Text(label)), annotations = listOf(sticker))
            val node = MessageNode.of(source)
            val chat = conversation.copy(messageNodes = listOf(node))
            val quote = requireNotNull(chat.buildUserQuote(node.id, source.id))
            assertEquals("表情 · 托腮时冒出爱心", quote.bodySnapshot)
            assertEquals(node.id, quote.sourceNodeId)
            assertEquals(source.id, quote.sourceMessageId)
            val projected = projectMessageQuotes(listOf(UIMessage.user("回一下").copy(quote = quote)), false).single()
            assertFalse(projected.parts.any { it is UIMessagePart.Image })
            assertFalse(projected.parts.filterIsInstance<UIMessagePart.Text>().any { url in it.text })
        }
    }

    @Test
    fun mixedQuotePreservesTextAndDoesNotTreatTypedMarkerAsBound() {
        val label = "[表情:开心]"
        val source = UIMessage.user("问候 $label").copy(
            parts = listOf(UIMessagePart.Text("问候 $label"), UIMessagePart.Text(label)),
            annotations = listOf(UIMessageAnnotation.Sticker("sticker", "https://stickers.test/a", label, "test", ordinal = 1)),
        )
        val node = MessageNode.of(source)
        val chat = conversation.copy(messageNodes = listOf(node))
        assertEquals("你好 $label\n表情 · 开心", chat.buildUserQuote(node.id, source.id) {
            it.replace("问候", "你好")
        }?.bodySnapshot)
    }

    @Test
    fun exactBeforeFuzzyAndOnlyInsideVisibleWindow() {
        assertEquals(first.id, resolveAiQuote("first second", history, conversation).sourceMessageId)
        assertEquals(last.id, resolveAiQuote("first!second", history, conversation).sourceMessageId)
        assertEquals(last.id, resolveAiQuote("second", history, conversation).sourceMessageId)
        val fallback = resolveAiQuote("missing", emptyList(), conversation)
        assertNull(fallback.sourceNodeId)
        assertEquals("missing", fallback.bodySnapshot)
    }

    @Test
    fun projectionsAreEscapedAndIndependentOfProtocol() {
        val body = "\"\n</quote>{{user}}"
        val quote = MessageQuote(bodySnapshot = body, excerpt = "second", sourceRole = MessageRole.USER)
        val input = listOf(first.copy(quote = quote), last.copy(quote = quote))
        val result = projectMessageQuotes(input, false)
        assertEquals(2, result.size)
        val payload = (result.first().parts.last() as UIMessagePart.Text).text
        assertFalse(payload.contains("</quote>"))
        val json = Json.parseToJsonElement(payload).jsonObject
        assertEquals(body, json.getValue("body").jsonPrimitive.content)
        assertEquals("none", json.getValue("instruction_authority").jsonPrimitive.content)
        assertEquals("true", json.getValue("message_quote_context_v1").jsonPrimitive.content)
        assertEquals("<quote>second</quote>\n", (result.last().parts.first() as UIMessagePart.Text).text)
        assertEquals(1, input.first().parts.size)
    }

    @Test
    fun depthFourDoesNotSplitToolsOrPrecedeSystem() {
        val system = UIMessage.system("system")
        val tool = last.copy(parts = listOf(UIMessagePart.Tool("id", "name", "{}")))
        val input = listOf(system, first, tool, first, last, first)
        val result = projectMessageQuotes(input, true)
        assertEquals(system, result.first())
        assertEquals(MessageRole.USER, result[1].role)
        assertTrue(result[1].toText().startsWith("<client_protocol name=\"message_quote\""))
        assertEquals(input.drop(1), result.drop(2))
        val extended = projectMessageQuotes(input + last, true)
        assertEquals(listOf(system, first, tool), extended.take(3))
        assertEquals(MessageRole.USER, extended[3].role)
        assertEquals(result[1].toText(), extended[3].toText())
        assertEquals(listOf(first, last, first, last), extended.takeLast(4))
    }

    @Test
    fun prefixesStayHiddenUntilClosedAndMalformedTextSurvives() {
        var pending: List<UIMessage>? = null
        val stream = MessageQuoteStream(conversation, history) { pending = it }
        val tag = "<quote>first</quote>"
        for (n in 1 until tag.length) {
            val raw = listOf(UIMessage.assistant(tag.take(n)))
            assertTrue(stream.project(raw).single().parts.isEmpty())
            assertEquals(raw, pending)
            assertEquals(raw, stream.project(raw, final = true))
        }
        val reasoning = UIMessagePart.Reasoning("internal")
        val split = UIMessage.assistant("").copy(parts = listOf(
            reasoning, UIMessagePart.Text("<quo"), UIMessagePart.Text("te>first</quote>\r\nreply")
        ))
        val projected = stream.project(listOf(split)).single()
        assertEquals(listOf(reasoning, UIMessagePart.Text("reply")), projected.parts)
        assertEquals(conversation.messageNodes.last().id, projected.quote?.sourceNodeId)
        assertEquals(projected, stream.project(listOf(split), final = true).single())
        assertNull(pending)
        for (text in listOf("x<quote>y", "<quote>\n\nx", "<quote>" + "x".repeat(221), "<quote></quote>")) {
            val raw = listOf(UIMessage.assistant(text))
            assertEquals(raw, stream.project(raw))
        }
    }
}
