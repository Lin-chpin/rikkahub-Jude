package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid

fun emergentMemoryAssistantOwnerKey(assistantId: Uuid): String = "assistant:$assistantId"

fun emergentMemoryConversationOwnerKey(conversationId: Uuid): String = "conversation:$conversationId"

data class EmergentMemoryTarget(
    val assistantId: Uuid,
    val conversationId: Uuid?,
    val isConversationScoped: Boolean,
    val defaultLorebookName: String,
    val bindToConversationLorebooks: Boolean,
) {
    val ownerKey: String
        get() = if (isConversationScoped && conversationId != null) {
            emergentMemoryConversationOwnerKey(conversationId)
        } else {
            emergentMemoryAssistantOwnerKey(assistantId)
        }
}

fun Conversation.emergentMemoryTarget(assistant: Assistant): EmergentMemoryTarget = EmergentMemoryTarget(
    assistantId = assistant.id,
    conversationId = id,
    isConversationScoped = assistant.allowConversationSystemPrompt && !customSystemPrompt.isNullOrBlank(),
    defaultLorebookName = emergentMemoryLorebookName(assistant),
    bindToConversationLorebooks = assistant.allowConversationPromptInjection,
)

fun Conversation.emergentMemoryLorebookName(assistant: Assistant): String {
    if (!assistant.allowConversationSystemPrompt || customSystemPrompt.isNullOrBlank()) {
        return "${assistant.name.trim().ifBlank { "助手" }}记忆库"
    }
    customSystemPrompt.extractAiPersonaNameSafely()?.let { return "${it}记忆库" }
    return title.trim().takeIf { it.isNotBlank() }?.let { "${it}世界书" } ?: "当前会话世界书"
}

private val explicitAiNamePattern = Regex(
    """(?:你(?:的(?:名字|姓名)\s*(?:叫做|是|叫|为)|名叫|名为|叫做|叫)|(?:AI\s*(?:名字|名称)|角色名字|角色名|人设名字|人设名)\s*(?:叫做|名为|是|为|叫|[:：])|扮演(?:角色)?\s*(?:叫做|名为|是|为|叫|[:：]))\s*([^\n，。,；;、]{1,80})""",
    RegexOption.IGNORE_CASE,
)
private val genericAiNamePattern = Regex("""(?:姓名|名字|名称|昵称)\s*(?:叫做|名为|是|为|叫|[:：])\s*(.+)""")
private val userSubjectPattern = Regex("用户|玩家|主人|我叫|我的|对用户的|称呼用户|\\buser\\b", RegexOption.IGNORE_CASE)
private val userSectionPattern = Regex("""^(?:#+\s*)?(?:用户(?:设定|信息|资料)|玩家(?:设定|信息|资料)|user(?:\s+(?:profile|settings))?)\s*[:：]?\s*$""", RegexOption.IGNORE_CASE)
private val aiSectionPattern = Regex("""^(?:#+\s*)?(?:AI|助手|角色|人设)(?:设定|信息|资料)?\s*[:：]?\s*$""", RegexOption.IGNORE_CASE)

fun String.extractAiPersonaNameSafely(): String? {
    val lines = lines()
    // Explicit AI subjects outrank generic name fields, even when user fields appear first.
    for (line in lines) {
        for (clause in line.split('，', ',', '。', '；', ';')) {
            for (match in explicitAiNamePattern.findAll(clause)) {
                if (userSubjectPattern.containsMatchIn(clause.substring(0, match.range.first))) continue
                match.groupValues[1].cleanAiPersonaName()?.let { return it }
            }
        }
    }
    var userSection = false
    for (rawLine in lines) {
        val line = rawLine.trim()
        if (userSectionPattern.matches(line)) {
            userSection = true
            continue
        }
        if (aiSectionPattern.matches(line)) userSection = false
        if (userSection || userSubjectPattern.containsMatchIn(line) || line.contains('我')) continue
        genericAiNamePattern.find(line)?.groupValues?.get(1)?.cleanAiPersonaName()?.let { return it }
    }
    return null
}

private fun String.cleanAiPersonaName(): String? {
    val stopChars = setOf('，', ',', '。', '.', '；', ';', '：', ':', '\n', '\r', '\t', ' ', '　', '/', '|', '（', '(', '）', ')', '【', '[', '】', ']', '《', '<', '》', '>', '、', '"', '\'', '“', '”', '「', '」', '『', '』')
    val name = trim()
        .trim('"', '\'', '“', '”', '「', '」', '『', '』', '《', '》', '<', '>', '【', '】', '[', ']', '(', ')')
        .takeWhile { it !in stopChars }
        .trim()
    return name.takeIf {
        it.length in 1..24 && it.lowercase() !in setOf("你", "我", "他", "她", "用户", "ai", "助手", "机器人")
    }
}
