package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMessageToolWarningTest {
    @Test
    fun imageGenerationWarningIsProjectedIntoChatUi() {
        val warning = "当前助手未配置生图参考图，本次未启用锁脸。"
        val content = buildJsonObject { put("warning", warning) }

        assertEquals(warning, imageReferenceWarningMessage("generate_image", content))
    }

    @Test
    fun warningFromAnotherToolIsNotShownAsAnImageGenerationWarning() {
        val content = buildJsonObject { put("warning", "unrelated") }

        assertNull(imageReferenceWarningMessage("search_web", content))
    }

    @Test
    fun imageWarningRemainsVisibleWhenToolCardsAreHidden() {
        val warning = "当前助手未配置生图参考图，本次未启用锁脸。"
        val tool = UIMessagePart.Tool(
            toolCallId = "image-tool",
            toolName = "generate_image",
            input = "{}",
            output = listOf(UIMessagePart.Text("""{"success":true,"warning":"$warning"}""")),
        )

        val displayed = listOf(tool).groupMessageParts().forChatDisplay(hideThinkingAndToolCards = true)

        assertEquals(listOf(MessagePartBlock.NoticeBlock(warning)), displayed)
    }

    @Test
    fun momentImageWarningRemainsVisibleWhenToolCardsAreHidden() {
        val warning = "当前助手未配置生图参考图，本次未启用锁脸。"
        val tool = UIMessagePart.Tool(
            toolCallId = "moment-tool",
            toolName = "post_moment",
            input = "{}",
            output = listOf(UIMessagePart.Text("""{"success":true,"warning":"$warning"}""")),
        )

        val displayed = listOf(tool).groupMessageParts().forChatDisplay(hideThinkingAndToolCards = true)

        assertEquals(listOf(MessagePartBlock.NoticeBlock(warning)), displayed)
    }
}
