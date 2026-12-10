package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergentMemoryTargetTest {
    private val assistant = Assistant(name = "Default", allowConversationSystemPrompt = true)

    @Test
    fun explicitAiNameWinsOverUserFieldsAndGenericLabels() {
        listOf(
            "你叫A，我叫B",
            "用户名字：B\n你叫A",
            "我的名字是B\n角色名：A",
            "名字：Wrong\n你的名字是“A”",
            "玩家的角色名：B\nAI名称：A",
            "你叫“A”（角色背景）",
        ).forEach { prompt ->
            assertEquals(prompt, "A记忆库", conversation(prompt).emergentMemoryLorebookName(assistant))
        }
    }

    @Test
    fun genericNameSkipsUserSectionsAndResumesAtRoleSection() {
        assertEquals("A", "用户设定\n名字：B\n角色设定\n姓名：A".extractAiPersonaNameSafely())
        assertNull("User\n昵称：B".extractAiPersonaNameSafely())
        assertNull("用户名字：B\n我的姓名：B".extractAiPersonaNameSafely())
    }

    @Test
    fun unsafeOrMissingNamesFallBackToConversationTitle() {
        listOf("普通聊天规则", "你叫助手", "你的名字是${"A".repeat(25)}").forEach {
            assertEquals("海边约定世界书", conversation(it, "海边约定").emergentMemoryLorebookName(assistant))
        }
        assertEquals("当前会话世界书", conversation("普通聊天规则").emergentMemoryLorebookName(assistant))
    }

    @Test
    fun normalTargetUsesAssistantIdentityAndIndependentPromptUsesConversationIdentity() {
        val normal = conversation(null).emergentMemoryTarget(assistant)
        assertFalse(normal.isConversationScoped)
        assertEquals(emergentMemoryAssistantOwnerKey(assistant.id), normal.ownerKey)
        assertEquals("Default记忆库", normal.defaultLorebookName)
        val independent = conversation("你叫A")
        val scoped = independent.emergentMemoryTarget(assistant.copy(allowConversationPromptInjection = true))
        assertTrue(scoped.isConversationScoped)
        assertTrue(scoped.bindToConversationLorebooks)
        assertEquals(emergentMemoryConversationOwnerKey(independent.id), scoped.ownerKey)
        assertEquals("A记忆库", scoped.defaultLorebookName)
    }

    @Test
    fun disabledConversationOverrideAndBlankAssistantNameUseOrdinaryFallback() {
        val disabled = assistant.copy(name = "  ", allowConversationSystemPrompt = false)
        val target = conversation("你叫A").emergentMemoryTarget(disabled)
        assertFalse(target.isConversationScoped)
        assertEquals("助手记忆库", target.defaultLorebookName)
    }

    private fun conversation(prompt: String?, title: String = "") = Conversation(
        assistantId = assistant.id,
        messageNodes = emptyList(),
        customSystemPrompt = prompt,
        title = title,
    )
}
