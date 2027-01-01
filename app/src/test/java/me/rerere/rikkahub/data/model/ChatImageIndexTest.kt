package me.rerere.rikkahub.data.model

import java.io.File
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.IMAGE_GENERATION_TOOL_NAME
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ChatImageIndexTest {
    @get:Rule val temp = TemporaryFolder()

    private fun image(name: String) = UIMessagePart.Image("file:///root/files/upload/$name.png")

    private fun conversation(vararg messages: UIMessage) = Conversation(
        assistantId = Uuid.random(),
        messageNodes = messages.map { MessageNode.of(it) },
    )

    private fun generate(vararg outputs: UIMessagePart) = UIMessagePart.Tool(
        toolCallId = "draw",
        toolName = IMAGE_GENERATION_TOOL_NAME,
        input = "{}",
        output = outputs.toList(),
    )

    @Test fun userCanViewCompressedImageButModelCannotSearchIt() {
        val other = UIMessage(role = MessageRole.USER, parts = listOf(image("other")))
        val selected = other.copy(id = Uuid.random(), parts = listOf(image("selected")))
        val node = MessageNode(messages = listOf(other, selected), selectIndex = 1)
        val chat = conversation().copy(
            messageNodes = listOf(node),
            compressedSummary = "summary",
            compressedMessageNodeIds = setOf(node.id),
        )
        val quote = chat.chatImageQuotes(selected.id).single()
        assertTrue(chat.searchChatImages("", null, null, null).isEmpty())
        assertTrue(chat.chatImageQuotes(other.id).isEmpty())
        assertEquals(image("selected"), chat.resolveChatImage(quote))
        assertNull(chat.resolveChatImage(MessageQuote(bodySnapshot = "text")))
        assertNull(chat.resolveChatImage(quote.copy(sourceRole = MessageRole.ASSISTANT)))
        assertNull(chat.resolveChatImage(quote.copy(sourceNodeId = Uuid.random())))
        assertNull(chat.copy(id = Uuid.random()).resolveChatImage(quote))
        assertNull(chat.copy(messageNodes = emptyList()).resolveChatImage(quote))
        assertNull(chat.copy(messageNodes = listOf(node.copy(selectIndex = 0))).resolveChatImage(quote))
        assertNull(chat.copy(messageNodes = listOf(node.copy(selectIndex = 9))).resolveChatImage(quote))
    }

    @Test fun stableLocationIncludesToolOutputAndTheEntireImageLayout() {
        val first = image("one")
        val second = image("two")
        val tool = generate(UIMessagePart.Text("summary"), second, second)
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(first, tool))
        val chat = conversation(message)
        val quotes = chat.chatImageQuotes(message.id)
        assertEquals(listOf(1, 2), quotes.map { it.image!!.ordinal })
        val quote = quotes.last()
        val ref = quote.image!!
        assertEquals(1, ref.partIndex)
        assertEquals(1, ref.toolOutputIndex)
        assertEquals("draw", ref.toolCallId)
        assertNotEquals(quotes.first().image!!.fingerprint, ref.fingerprint)
        assertFalse(quote.toString().contains("upload"))
        assertEquals(second, chat.resolveChatImage(quote.copy(image = ref.copy(reviewed = true, contentDigest = "checked"))))
        assertNull(chat.resolveChatImage(quote.copy(image = ref.copy(toolCallId = "other"))))
        assertNull(chat.resolveChatImage(quote.copy(image = ref.copy(fingerprint = "forged"))))
        assertNull(chat.resolveChatImage(quote.copy(image = ref.copy(partIndex = 0, toolCallId = null, toolOutputIndex = null))))

        fun changed(vararg parts: UIMessagePart): Conversation {
            val changed = message.copy(parts = parts.toList())
            return chat.copy(messageNodes = listOf(chat.messageNodes.single().copy(messages = listOf(changed))))
        }
        assertNull(changed(first, tool.copy(output = tool.output.dropLast(1))).resolveChatImage(quote))
        assertNull(changed(first, tool.copy(toolCallId = "another")).resolveChatImage(quote))
        assertNull(changed(tool, first).resolveChatImage(quote))
        assertNull(changed(image("new"), tool).resolveChatImage(quote))
        assertNull(changed(first, generate(UIMessagePart.Text("summary"), image("new"), second)).resolveChatImage(quote))
    }

    @Test fun onlyOrdinaryVisibleChatImagesAreCandidates() {
        val picture = image("photo")
        val source = UIMessage(role = MessageRole.USER, parts = listOf(picture))
        val assistant = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            image("sentinel-private"),
            UIMessagePart.Image("file:///root/files/sentinel_captures/upload/capture.png"),
            UIMessagePart.Image("file:///root/files/images/%73entinel-secret.png"),
            UIMessagePart.Image("file:///root/files/stickers/private.png"),
            UIMessagePart.Image("https://example.com/upload/web.png"),
            UIMessagePart.Image("content://photos/upload/1"),
            UIMessagePart.Image("data:image/png;base64,AAA="),
            generate(picture).copy(toolName = "view_chat_image"),
            generate(picture).copy(approvalState = ToolApprovalState.Denied()),
            generate(picture).copy(approvalState = ToolApprovalState.Pending),
            generate(picture).copy(toolCallId = ""),
        ))
        val chat = conversation(
            assistant,
            source.copy(role = MessageRole.SYSTEM),
            source.copy(parts = listOf(generate(picture))),
            source.copy(annotations = listOf(UIMessageAnnotation.VoiceCallRecord("c", 1))),
            source.copy(annotations = listOf(UIMessageAnnotation.VoiceCallImageAttachment(picture.url))),
            source.copy(annotations = listOf(UIMessageAnnotation.HeartbeatToolCalls(listOf(generate(picture))))),
        )
        assertTrue(chat.chatImageQuotes(assistant.id).isEmpty())
        assertTrue(chat.searchChatImages("", null, null, null).isEmpty())
        assertTrue(chat.searchChatImages("abc", null, null, null) { error("Unexpected OCR lookup") }.isEmpty())
    }

    @Test fun fileReadsRejectMissingEmptyEscapedAndForeignFilesAndPermitRestoredRoots() {
        val root = temp.newFolder("files")
        val oldRoot = temp.newFolder("old")
        fun attachment(parent: File, name: String): File = parent.resolve(name).apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(7))
        }
        val restored = attachment(root, "upload/a b.png")
        val generated = attachment(root, "images/d.png")
        val foreign = attachment(oldRoot, "upload/a b.png")
        val empty = attachment(root, "upload/empty.png").apply { writeBytes(byteArrayOf()) }
        val source = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image(foreign.toURI().toString())))
        val chat = conversation(source)
        val quote = chat.chatImageQuotes(source.id).single()
        assertNull(chat.chatImageFile(quote, root))
        fun restoredChat(url: String): Conversation {
            val updated = source.copy(parts = listOf(UIMessagePart.Image(url)))
            return chat.copy(messageNodes = listOf(chat.messageNodes.single().copy(messages = listOf(updated))))
        }
        val valid = restoredChat(restored.toURI().toString())
        assertEquals(restored.canonicalFile, valid.chatImageFile(quote, root))
        assertEquals(restored.canonicalFile, restoredChat(restored.absolutePath).chatImageFile(quote, root))
        val generatedChat = restoredChat(generated.toURI().toString())
        val generatedQuote = generatedChat.chatImageQuotes(source.id).single()
        assertEquals(generated.canonicalFile, generatedChat.chatImageFile(generatedQuote, root))
        listOf(
            empty.toURI().toString(),
            root.resolve("upload/missing.png").toURI().toString(),
            attachment(root, "upload/nested/secret.png").toURI().toString(),
            attachment(root, "keys/secret").toURI().toString(),
            restored.toURI().toString().replace("/upload/", "/%2e%2e/files/upload/"),
            restored.toURI().toString() + "?x=1",
            "file://host/upload/a.png",
        ).forEach { url ->
            val invalid = restoredChat(url)
            val invalidQuote = invalid.chatImageQuotes(source.id).singleOrNull()
            assertNull(url, invalidQuote?.let { invalid.chatImageFile(it, root) })
        }
        assertTrue(restored.delete())
        assertNull(valid.chatImageFile(quote, root))
    }

    @Test fun dateAndRoleFiltersAreInclusiveAndDoNotWidenInvalidDates() {
        val older = UIMessage(
            role = MessageRole.ASSISTANT, parts = listOf(image("older")),
            createdAt = LocalDateTime.parse("2026-11-01T00:00:00"),
        )
        val newer = older.copy(
            id = Uuid.random(), role = MessageRole.USER, parts = listOf(image("newer")),
            createdAt = LocalDateTime.parse("2026-12-01T23:59:59"),
        )
        val chat = conversation(newer, older)
        fun search(from: String?, to: String?, role: MessageRole? = null) =
            chat.searchChatImages("", role, from, to).map { it.quote.sourceMessageId }
        assertEquals(listOf(newer.id, older.id), search("2026-11-01", "2026-12-01"))
        assertEquals(listOf(older.id), search(null, "2026-11-01"))
        assertEquals(listOf(newer.id), search("2026-12-01", null))
        assertEquals(listOf(older.id), search(null, null, MessageRole.ASSISTANT))
        assertTrue(search("2026-12-02", "2026-12-01").isEmpty())
        assertTrue(search("2026-11-31", null).isEmpty())
        assertTrue(search(null, "not-a-date").isEmpty())
    }

    @Test fun rankByDescriptionOwnTextOcrAndNearbyVisibleTextWithoutReturningRawContent() {
        val mountain = "雪山"
        val described = UIMessage(
            role = MessageRole.USER,
            parts = listOf(image("one").copy(metadata = buildJsonObject { put("description", "秘密雪山") })),
        )
        val own = UIMessage(role = MessageRole.USER, parts = listOf(image("two"), UIMessagePart.Text("秘密雪山")))
        val ocr = UIMessage(role = MessageRole.USER, parts = listOf(image("three")))
        val nearby = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(image("four")))
        val chat = conversation(described, own, ocr, UIMessage.user("秘密雪山"), nearby, UIMessage.user("最新问题"))
        val matches = chat.searchChatImages(mountain, null, null, null, limit = 20) {
            if (it == image("three")) "秘密雪山" else null
        }
        assertEquals(listOf(described.id, own.id, ocr.id), matches.map { it.quote.sourceMessageId })
        assertFalse(matches.toString().contains("秘密"))
        assertFalse(matches.toString().contains("file:"))
        assertEquals(nearby.id, chat.searchChatImages(mountain, MessageRole.ASSISTANT, null, null).single().quote.sourceMessageId)
        assertTrue(chat.searchChatImages("最新问题", null, null, null).isEmpty())
        assertTrue(chat.searchChatImages("雪山 海滩", null, null, null).isEmpty())
        assertTrue(chat.searchChatImages("", null, null, null, limit = 0).isEmpty())
    }

    @Test fun useSuccessfulGenerationSlotsOnlyAndDropAmbiguousPromptAfterDeletion() {
        val summary = """{"slots":[{"index":1,"success":false},{"index":2,"success":true},{"index":3,"success":true}]}"""
        val tool = generate(UIMessagePart.Text(summary), image("b"), image("c")).copy(
            input = """{"images":[{"prompt":"sun"},{"prompt":"moon"},{"prompt":"stars"}]}""",
        )
        fun search(term: String, part: UIMessagePart.Tool = tool) =
            conversation(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
                .searchChatImages(term, null, null, null)
        assertTrue(search("sun").isEmpty())
        assertEquals(1, search("Moon").single().quote.image!!.toolOutputIndex)
        assertEquals(2, search("STARS").single().quote.image!!.toolOutputIndex)
        assertTrue(search("moon", tool.copy(output = listOf(tool.output.first(), tool.output.last()))).isEmpty())
    }

    @Test fun longConversationScansEachImageAtMostOnceAndPicksNewestTies() {
        val at = LocalDateTime.parse("2026-12-31T12:00:00")
        val messages = List(10_000) { index ->
            UIMessage(
                role = MessageRole.USER,
                parts = if (index % 10 == 0) listOf(image("photo$index")) else listOf(UIMessagePart.Text("chat")),
                createdAt = at,
            )
        }
        val chat = conversation(*messages.toTypedArray())
        var reads = 0
        val hits = chat.searchChatImages("tree snow", null, null, null) { reads++; "tree snow" }
        assertEquals(1000, reads)
        assertEquals(listOf(9990, 9980, 9970).map { messages[it].id }, hits.map { it.quote.sourceMessageId })
    }
}
