package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.repository.MemoryRepository

// Chat and live background requests must use the same switch and ownership for long-term memory.
internal fun buildAssistantMemoryTools(json: Json, assistant: Assistant, repository: MemoryRepository): List<Tool> {
    if (!assistant.enableMemory) return emptyList()
    val scope = MemoryScope.assistant(assistant.id)
    return buildMemoryTools(json,
        onCreation = { repository.addMemory(scope, it) },
        onUpdate = { id, content -> repository.updateMemory(scope, id, content) },
        onDelete = { repository.deleteMemory(scope, it) },
    )
}
