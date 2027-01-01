package me.rerere.rikkahub.data.ai.tools

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.projectToolImages
import me.rerere.rikkahub.data.ai.tools.runtime.ExecutionScope
import me.rerere.rikkahub.data.ai.tools.runtime.ToolPolicy
import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeOptions
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.chatImageQuotes
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ChatImageRecallTest {
    @get:Rule val folder = TemporaryFolder()
    private val question = UIMessage.user("湖边有什么？")
    private val data = "data:image/jpeg;base64,aW1hZ2U="
    private val response = UIMessage.assistant("小屋")
    private val file get() = File(folder.root, "upload/cabin.jpg")
    private lateinit var live: Conversation

    private fun photo(name: String = "cabin", text: String = "湖边") : UIMessage {
        val target = File(folder.root, "upload/$name.jpg")
        target.parentFile.mkdirs()
        target.writeText(name)
        return UIMessage.user(text).copy(parts = listOf(
            UIMessagePart.Text(text), UIMessagePart.Image(target.toURI().toString()),
        ))
    }

    private fun setup(vararg messages: UIMessage) {
        live = Conversation(assistantId = Uuid.random(), messageNodes = messages.map { MessageNode.of(it) })
    }

    private fun recall(
        selected: MessageQuote? = null,
        vision: Boolean = true,
        display: Boolean = true,
        ocr: String? = null,
        read: suspend () -> Conversation? = { live },
        encode: (File) -> String? = { data },
    ) = ChatImageRecall(
        question.id, selected, folder.root, vision, display, read,
        cachedOcr = { ocr }, encode = encode,
    )

    private suspend fun ChatImageRecall.search(query: String = ""): String {
        val result = tools().first().execute(buildJsonObject { put("query", query) })
        return (result.single() as UIMessagePart.Text).text
    }

    private fun id(text: String) = Json.parseToJsonElement(text.substringBefore(" 有多张").substringBefore(" 请调用"))
        .jsonArray.first().jsonObject.getValue("id").jsonPrimitive.content

    private suspend fun ChatImageRecall.open(token: String): UIMessage {
        val args = buildJsonObject { put("id", token) }
        val result = tools().last().execute(args)
        return response.copy(parts = listOf(UIMessagePart.Tool(
            toolName = VIEW_CHAT_IMAGE, input = args.toString(), output = result, toolCallId = "call",
        )))
    }

    @Test fun manualQuoteAttachesOnlyToSelectedUserWithoutChangingStoredMessages() = runBlocking {
        val original = photo()
        setup(original, photo("other"), question)
        val quote = live.bindImageQuote(live.chatImageQuotes(original.id).single(), folder.root)
        val user = question.copy(quote = quote)
        val recall = recall(quote, display = false)
        val request = recall.project(listOf(user, UIMessage(role = MessageRole.SYSTEM, parts = emptyList())))
        assertEquals(data, (request.first().parts.last() as UIMessagePart.Image).url)
        assertTrue(user.parts.none { it is UIMessagePart.Image })
        assertNull(recall.resolveCitation("selected"))
        assertFalse(Json.encodeToString(user).contains(file.name))
        assertTrue(recall.project(listOf(UIMessage.user("later"))).single().parts.none { it is UIMessagePart.Image })
        file.writeText("other")
        assertFalse(matchesImageDigest(file, quote))
        assertTrue(runCatching { live.bindImageQuote(quote, folder.root) }.isFailure)
        assertTrue(runCatching { recall.project(listOf(user)) }.isFailure)
    }

    @Test fun archivedImagesRequireAnExplicitUserSelectionEvenAfterLookup() = runBlocking {
        val original = photo()
        setup(original, question)
        val quote = live.bindImageQuote(live.chatImageQuotes(original.id).single(), folder.root)
        val prior = recall()
        val token = id(prior.search())
        val pending = recall()
        val result = pending.open(id(pending.search()))
        live = live.copy(compressedMessageNodeIds = setOf(live.messageNodes.first().id))
        assertFalse(recall().search().startsWith("["))
        assertTrue(prior.open(token).getTools().single().output.toString().contains("失效"))
        val denied = pending.project(listOf(question, result)).last().getTools().single().output
        assertTrue(denied.none { it is UIMessagePart.Image })
        val explicit = recall(quote).project(listOf(question.copy(quote = quote)))
        assertTrue(explicit.single().parts.last() is UIMessagePart.Image)
    }

    @Test fun visibleHistoryToolOutputIsEphemeralAndRequiresProviderEvidence() = runBlocking {
        val original = photo()
        setup(original, question, photo("future"))
        val recall = recall()
        val token = id(recall.search())
        val result = recall.open(token)
        val system = UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("runtime")))
        val request = recall.project(listOf(question, result, system)).projectToolImages(true)
        val output = request[1].getTools().single().output
        assertEquals(data, (output.last() as UIMessagePart.Image).url)
        assertSame(system, request.last())
        assertFalse(Json.encodeToString(result).contains(data))
        assertTrue(result.getTools().single().output.none { it is UIMessagePart.Image })
        assertNull(recall.finish(response).quote)
        recall.prepared(buildJsonObject { put("input", "no image") })
        assertNull(recall.finish(response).quote)
        recall.project(listOf(question, result))
        recall.prepared(buildJsonObject { put("image_url", data) })
        assertTrue(recall.finish(response).quote?.image?.reviewed == true)
        assertEquals(original.id, recall.resolveCitation(token)?.sourceMessageId)
        val later = recall()
        assertNull(later.resolveCitation(token))
        assertTrue(later.project(listOf(question, result))[1].getTools().single().output.none { it is UIMessagePart.Image })
    }

    @Test fun ambiguousMatchesRequireAChoiceWithoutLoadingPixels() = runBlocking {
        setup(photo(), photo("boat"), question)
        val recall = recall(display = false)
        val token = id(recall.search("湖边"))
        val choices = recall.finish(response).imageChoices
        assertEquals(2, choices.size)
        assertTrue(choices.all { it.image?.contentDigest != null })
        val result = recall.open(token)
        assertTrue(recall.project(listOf(question, result)).last().getTools().single().output.none { it is UIMessagePart.Image })
        assertNull(recall.resolveCitation(token))
        assertFalse(recall.search("不匹配").startsWith("["))
        assertEquals(choices, recall.finish(response).imageChoices)
    }

    @Test fun missingSiblingCannotMakeAnotherPhotoTheAutomaticChoice() = runBlocking {
        val original = photo()
        val pair = original.copy(parts = original.parts + photo("boat").parts.last())
        setup(pair, question)
        assertTrue(file.delete())
        val recall = recall(encode = { error("The user has not chosen a photo") })
        val result = recall.search("湖边")
        val choices = recall.finish(response).imageChoices
        assertEquals(2, choices.size)
        assertNull(choices.single { it.image?.ordinal == 1 }.image?.contentDigest)
        assertNotNull(choices.single { it.image?.ordinal == 2 }.image?.contentDigest)
        val records = Json.parseToJsonElement(result.substringBefore(" 有多张")).jsonArray
        val token = records.single { it.jsonObject.getValue("available").jsonPrimitive.content == "true" }
            .jsonObject.getValue("id").jsonPrimitive.content
        assertNull(recall.resolveCitation(token))
        val request = recall.project(listOf(question, recall.open(token)))
        val output = request.last().getTools().single().output.single() as UIMessagePart.Text
        assertTrue(output.text.contains("点选"))
        assertEquals(choices, recall.finish(response).imageChoices)
    }

    @Test fun changingVersionWhileEncodingBlocksManualAndToolImagesEvenWithOriginalFileIntact() = runBlocking {
        val original = photo()
        val other = photo("boat")
        setup(original, question)
        val node = live.messageNodes.first().copy(messages = listOf(original, other), selectIndex = 0)
        val initial = live.copy(messageNodes = listOf(node, live.messageNodes.last()))
        val quote = initial.bindImageQuote(initial.chatImageQuotes(original.id).single(), folder.root)
        val changeBranch: (File) -> String = {
            live = initial.copy(messageNodes = listOf(node.copy(selectIndex = 1), initial.messageNodes.last()))
            data
        }
        live = initial
        val manual = recall(quote, encode = changeBranch)
        assertTrue(runCatching { manual.project(listOf(question.copy(quote = quote))) }.isFailure)
        assertEquals(1, live.messageNodes.first().selectIndex)
        live = initial
        val tool = recall(encode = changeBranch)
        val token = id(tool.search())
        val request = tool.project(listOf(question, tool.open(token)))
        assertEquals(1, live.messageNodes.first().selectIndex)
        assertTrue(matchesImageDigest(file, quote))
        assertFalse(Json.encodeToString(request).contains(data))
        val output = request.last().getTools().single().output.single() as UIMessagePart.Text
        assertTrue(output.text.contains("失效"))
        tool.prepared(buildJsonObject { put("input", data) })
        assertFalse(tool.finish(response).quote?.image?.reviewed == true)
        assertNull(tool.resolveCitation(token))
    }

    @Test fun textOnlyUsesCachedOcrWithoutClaimingVisualAccess() = runBlocking {
        setup(photo(), question)
        val recall = recall(vision = false, ocr = "offline transcript")
        val result = recall.open(id(recall.search("transcript")))
        val request = recall.project(listOf(question, result))
        val text = (request.last().getTools().single().output.single() as UIMessagePart.Text).text
        assertTrue(text.contains("offline transcript"))
        assertFalse(Json.encodeToString(result).contains("offline transcript"))
        assertNull(recall.finish(response).quote)
        val noCache = recall(vision = false)
        val onlyText = noCache.project(listOf(question, noCache.open(id(noCache.search()))))
        assertTrue((onlyText.last().getTools().single().output.single() as UIMessagePart.Text).text.contains("视觉模型"))
    }

    @Test fun revalidatesLiveBranchAfterLookupAndBeforeProjection() = runBlocking {
        setup(photo(), question)
        val recall = recall()
        val token = id(recall.search())
        val result = recall.open(token)
        live = live.copy(messageNodes = live.messageNodes.drop(1))
        val out = recall.project(listOf(question, result)).last().getTools().single().output
        assertTrue(out.none { it is UIMessagePart.Image })
        assertTrue((out.single() as UIMessagePart.Text).text.contains("失效"))
        assertFalse(recall.finish(response).quote?.image?.reviewed == true)
        live = live.copy(messageNodes = emptyList())
        assertTrue(runCatching { recall.project(listOf(question, result)) }.isFailure)
    }

    @Test fun toolsAreBuiltInOnlyForOrdinaryChatAndRejectPathsAndStaleIds() = runBlocking {
        setup(photo(), question)
        val recall = recall()
        assertEquals(listOf(SEARCH_CHAT_IMAGES, VIEW_CHAT_IMAGE), recall.tools().map { it.name })
        for (tool in recall.tools()) for (scope in ExecutionScope.entries) {
            assertEquals(scope == ExecutionScope.NORMAL, ToolPolicy.allowed(tool, ToolRuntimeOptions(scope = scope)))
        }
        val token = id(recall.search())
        for (invalid in listOf(file.path, "file:///secret", "https://example.org", token + "x")) {
            val out = recall.open(invalid).getTools().single().output.single() as UIMessagePart.Text
            assertTrue(out.text.contains("无效"))
        }
        val denied = recall(read = { throw CancellationException("replaced") })
        assertTrue(runCatching { denied.search() }.exceptionOrNull() is CancellationException)
    }
}
