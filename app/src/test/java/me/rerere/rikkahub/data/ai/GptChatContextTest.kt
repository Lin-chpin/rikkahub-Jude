package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.SYSTEM_PROMPT_DYNAMIC_SECTION
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.projectMessageQuotes
import me.rerere.rikkahub.data.ai.transformers.transformMessages
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GptChatContextTest {
    @Test fun longConversationCrossesThreeDepthBoundariesWithoutRewritingAnyTurn() {
        val mode = PromptInjection.ModeInjection(
            position = InjectionPosition.AT_DEPTH, injectDepth = 6, content = "keep the tone",
        )
        val assistant = Assistant(modeInjectionIds = setOf(mode.id))
        val history = List(545) { if (it % 2 == 0) UIMessage.user("question $it") else UIMessage.assistant("answer $it") }
        for (size in 527..545 step 2) {
            val turns = history.take(size)
            val projected = transformMessages(turns, assistant, listOf(mode), emptyList(), useGptChatPrefix = true)
            val request = projectMessageQuotes(projected, injectProtocol = true, useGptChatPrefix = true)
                .withChatRequestContext(null, "state $size", null, null, true)
            assertEquals(turns, request.take(size))
            assertEquals(1, request.count { "keep the tone" in it.toText() })
            assertTrue(request.last().toText().endsWith("keep the tone"))
        }
    }

    @Test fun depthGuidanceFollowsMemoryAndQuoteWithoutMovingAcrossHistoryOrToolSteps() {
        val low = PromptInjection.ModeInjection(
            position = InjectionPosition.AT_DEPTH, injectDepth = 2, content = "low {{lastUserMessage}}",
        )
        val high = PromptInjection.ModeInjection(
            position = InjectionPosition.AT_DEPTH, injectDepth = 6, role = MessageRole.ASSISTANT,
            priority = 10, content = "high {{char}}",
        )
        val disabled = PromptInjection.ModeInjection(
            position = InjectionPosition.AT_DEPTH, enabled = false, content = "disabled",
        )
        val ignored = PromptInjection.ModeInjection(position = InjectionPosition.AT_DEPTH, content = "ignored")
        val assistant = Assistant(allowConversationPromptInjection = true, modeInjectionIds = setOf(ignored.id))
        val history = List(15) { UIMessage.user("turn $it") }
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("call", "lookup", "{}", listOf(UIMessagePart.Text("result"))),
        ))
        val memory = emptyList<UIMessage>().withRuntimeContextInstruction("memory")
        for (messages in listOf(history, history + tool, history + tool + UIMessage.user("more"))) {
            val prompt = transformMessages(
                memory + messages, assistant, listOf(low, ignored, disabled, high), emptyList(),
                conversationModeInjectionIds = setOf(low.id, high.id, disabled.id),
                continuationTailCount = if (messages.last() == tool) 1 else 0,
                useGptChatPrefix = true,
            )
            val expanded = PlaceholderTransformer.expandMessages(prompt, "") { key, _ ->
                assertEquals("char", key)
                "Alex"
            }
            val request = projectMessageQuotes(expanded, injectProtocol = true, useGptChatPrefix = true)
                .withChatRequestContext(null, "state", null, "translate", true)
            assertEquals(memory + messages, request.dropLast(3))
            assertTrue("message_quote" in request[request.size - 3].toText())
            assertEquals("state\n\ntranslate", request[request.size - 2].toText())
            val guidance = request.last()
            assertEquals(MessageRole.SYSTEM, guidance.role)
            val part = guidance.parts.single() as UIMessagePart.Text
            assertEquals(JsonPrimitive(SYSTEM_PROMPT_DYNAMIC_SECTION), part.metadata?.get(SYSTEM_PROMPT_SECTION_METADATA_KEY))
            val latest = messages.last { it.role == MessageRole.USER }.toText()
            assertEquals("high Alex\nlow $latest", part.text.substringAfter('\n'))
            assertTrue("非用户发言" in part.text && "不要复述" in part.text)
        }
    }

    @Test fun sameDepthLoreAndOtherModePositionsKeepTheirOriginalRolesAndAnchors() {
        val mode = PromptInjection.ModeInjection(position = InjectionPosition.AT_DEPTH, injectDepth = 2, content = "mode")
        val top = PromptInjection.ModeInjection(position = InjectionPosition.TOP_OF_CHAT, content = "top")
        val lore = PromptInjection.RegexInjection(
            position = InjectionPosition.AT_DEPTH, injectDepth = 2, constantActive = true, content = "lore",
        )
        val other = PromptInjection.RegexInjection(
            position = InjectionPosition.AT_DEPTH, injectDepth = 1, keywords = listOf("trigger"),
            role = MessageRole.SYSTEM, preserveRole = true, content = "triggered",
        )
        val book = Lorebook(entries = listOf(lore, other))
        val history = List(9) { UIMessage.user("m$it") } + UIMessage.user("trigger")
        fun project(gpt: Boolean) = transformMessages(
            history, Assistant(modeInjectionIds = setOf(mode.id, top.id), lorebookIds = setOf(book.id)),
            listOf(mode, top), listOf(book), useGptChatPrefix = gpt,
        )
        val gpt = project(true)
        assertEquals(listOf("top") + history.take(6).map { it.toText() } +
            listOf("lore", "m6", "m7", "m8", "triggered", "trigger"), gpt.dropLast(1).map { it.toText() })
        assertEquals(MessageRole.USER, gpt[7].role)
        assertEquals(MessageRole.SYSTEM, gpt.single { it.toText() == "triggered" }.role)
        assertTrue(gpt.last().toText().endsWith("\nmode"))
        val legacy = project(false)
        assertEquals(MessageRole.USER, legacy[7].role)
        assertEquals("mode\nlore", legacy[7].toText())
        assertEquals("trigger", legacy.last().toText())
    }

    @Test fun rulesMoveWithoutRewritingEarlierUserMessagesOrToolHistory() {
        val history = List(8) { UIMessage.user("turn $it") }
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("id", "lookup", "{}", listOf(UIMessagePart.Text("result"))),
        ))
        val turns = listOf(history, history + tool, history + tool + UIMessage.user("more"))
        turns.forEachIndexed { index, messages ->
            val request = projectMessageQuotes(messages, injectProtocol = true, useGptChatPrefix = true)
                .withChatRequestContext(null, "state $index", null, "translate", true)
            assertEquals(messages, request.filterNot { it.role == MessageRole.SYSTEM })
            assertTrue(request.drop(messages.size).all { it.role == MessageRole.SYSTEM })
            assertEquals(1, request.count { "message_quote" in it.toText() })
            assertEquals("state $index\n\ntranslate", request.last().toText())
        }
    }

    @Test fun userDataRemainsUserContentAndTheOriginalHistoryIsUnmodified() {
        val original = listOf(UIMessage.user("question"))
        val request = original.withChatRequestContext("timeline", "state", "audio", "translate", true)
        assertEquals(MessageRole.USER, request.first().role)
        assertEquals(UIMessagePart.Text("timeline"), request.first().parts.last())
        assertFalse("timeline" in request.last().toText())
        assertEquals("state\n\naudio\n\ntranslate", request.last().toText())
        assertEquals("question", original.single().toText())
        assertEquals(original.withRuntimeUserContext("timeline\n\naudio\n\ntranslate").withRuntimeContextInstruction("state")
            .map { it.parts }, original.withChatRequestContext("timeline", "state", "audio", "translate", false).map { it.parts })
    }
}
