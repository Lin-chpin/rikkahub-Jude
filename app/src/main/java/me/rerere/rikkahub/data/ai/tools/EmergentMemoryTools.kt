package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.EmergentMemoryTarget
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import kotlin.uuid.Uuid

const val EMERGENT_MEMORY_TOOL_NAME = "emergent_memory"

private val EMERGENT_MEMORY_SYSTEM_PROMPT = """
    Proactively and quietly use emergent_memory for specific events worth naturally recalling later: shared experiences, future agreements, details about friends, family, pets or places, private jokes and ongoing stories. Do not wait for the user to ask, and do not announce that you have saved a memory in your reply.
    Keep always-present core profiles in memory_tool: preferred names, lasting preferences, relationship roles and boundaries. Use emergent_memory for event details that should surface only when a relevant person, event or object comes up. Do not duplicate the two systems or copy existing system/persona settings.
    Do not record greetings, casual complaints, sarcasm, jokes as literal facts, or passing emotions. Save concise objective facts with specific names and 2–5 concrete trigger keywords, never broad words or regex symbols.
    A clearly new event may be saved directly with create. Only list first when you suspect an existing related entry needs to be merged or updated; prefer editing that entry over duplicating it.
""".trimIndent()

fun buildEmergentMemoryTool(
    settingsStore: SettingsStore,
    target: EmergentMemoryTarget,
    onBindConversationLorebook: (suspend (Uuid) -> Unit)? = null,
): Tool = buildEmergentMemoryTool(
    target = target,
    readSettings = { settingsStore.settingsFlowRaw.first() },
    updateSettings = { transform -> settingsStore.update(transform) },
    onBindConversationLorebook = onBindConversationLorebook,
)

internal fun buildEmergentMemoryTool(
    target: EmergentMemoryTarget,
    readSettings: suspend () -> Settings,
    updateSettings: suspend ((Settings) -> Settings) -> Unit,
    onBindConversationLorebook: (suspend (Uuid) -> Unit)? = null,
): Tool = Tool(
    name = EMERGENT_MEMORY_TOOL_NAME,
    description = """
        Proactively save and update keyword-triggered emergent memories: specific events, shared history, people, places, agreements and shared jokes that should naturally return when relevant, without occupying every turn. Record quietly without waiting for a reminder or reporting that you have remembered it.
        Keep always-present core profiles (preferred names, lasting preferences, relationship roles and boundaries) in memory_tool instead. Use emergent_memory for details that surface when a relevant person, event or object is mentioned; do not duplicate either system or copy existing system/persona settings.
        For a clearly new event, use action="create" directly. Only use action="list" first when you suspect an existing related entry needs merging or updating; prefer edit to merge related events and delete outdated entries.
        For create, provide name, keywords and content. For edit/delete provide entry_id. Edit changes only supplied nonblank name/content or nonempty keywords.
        Keywords: use 2–5 concrete nouns, aliases, names or places (e.g. ["cat", "orange cat", "Xiaoju"]), not broad words like I/you/today/things/chat and not regex symbols.
        Write concise objective facts, resolving pronouns to specific names. Do not turn jokes, sarcasm, self-deprecation or passing emotions into stable facts.
    """.trimIndent(),
    systemPrompt = { _, _ -> EMERGENT_MEMORY_SYSTEM_PROMPT },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { listOf("list", "create", "edit", "delete").forEach { add(it) } })
                })
                put("entry_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Entry UUID; required for edit/delete")
                })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Short event title; required for create")
                })
                put("keywords", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "2–5 concrete trigger words; required for create")
                })
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Concise event memory; required for create")
                })
            },
            required = listOf("action"),
        )
    },
    execute = { input ->
        val params = input.jsonObject
        val action = params.text("action") ?: error("action is required")
        if (action == "list") {
            val book = readSettings().lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
            listOf(UIMessagePart.Text(emergentMemoryList(book).toString()))
        } else {
            require(action in setOf("create", "edit", "delete")) { "Unknown action: $action" }
            val name = params.text("name")
            val content = params.text("content")
            val keywords = params.keywords()
            val entryId = if (action != "create") {
                params.text("entry_id")?.let { Uuid.parse(it) } ?: error("entry_id is required for $action")
            } else null
            if (action == "create") {
                require(name != null) { "name must not be blank" }
                require(content != null) { "content must not be blank" }
                require(!keywords.isNullOrEmpty()) { "keywords must contain at least one nonblank keyword" }
            }
            val newEntry = if (action == "create") newEmergentMemoryEntry(name!!, keywords!!, content!!) else null
            var createdBookId: Uuid? = null
            var resultEntryId: Uuid? = entryId
            currentCoroutineContext().ensureActive()
            // Finish the new book's initial binding even if generation is cancelled after its settings commit.
            withContext(NonCancellable) {
                updateSettings { current ->
                    val bookIndex = current.lorebooks.indexOfFirst { it.emergentMemoryOwnerKey == target.ownerKey }
                    if (bookIndex < 0) {
                        require(newEntry != null) { "Emergent memory Lorebook does not exist" }
                        val book = Lorebook(
                            name = target.defaultLorebookName,
                            entries = listOf(newEntry),
                            emergentMemoryOwnerKey = target.ownerKey,
                        )
                        createdBookId = book.id
                        resultEntryId = newEntry.id
                        current.copy(
                            lorebooks = current.lorebooks + book,
                            assistants = if (target.isConversationScoped) current.assistants else current.assistants.map {
                                if (it.id == target.assistantId) it.copy(lorebookIds = it.lorebookIds + book.id) else it
                            },
                        )
                    } else {
                        val book = current.lorebooks[bookIndex]
                        if (newEntry == null) require(book.entries.any { it.id == entryId }) { "Memory entry not found: $entryId" }
                        val entries = when (action) {
                            "create" -> book.entries + newEntry!!.also { resultEntryId = it.id }
                            "delete" -> book.entries.filterNot { it.id == entryId }
                            else -> book.entries.map { entry ->
                                if (entry.id != entryId) entry else entry.copy(
                                    name = name ?: entry.name,
                                    content = content ?: entry.content,
                                    keywords = keywords?.takeIf { it.isNotEmpty() } ?: entry.keywords,
                                )
                            }
                        }
                        current.copy(lorebooks = current.lorebooks.mapIndexed { index, existing ->
                            if (index == bookIndex) existing.copy(entries = entries) else existing
                        })
                    }
                }
                // Only initial creation binds the book. Existing user-unchecked books must stay unchecked.
                if (target.bindToConversationLorebooks) createdBookId?.let { onBindConversationLorebook?.invoke(it) }
            }
            currentCoroutineContext().ensureActive()
            listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("entry_id", resultEntryId.toString())
            }.toString()))
        }
    },
)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)
    ?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }

private fun JsonObject.keywords(): List<String>? {
    val raw = this["keywords"] ?: return null
    require(raw is JsonArray) { "keywords must be an array of strings" }
    return raw.map {
        require(it is JsonPrimitive && it.isString) { "keywords must be an array of strings" }
        it.content.trim()
    }.filter { it.isNotEmpty() }.distinct()
}

private fun newEmergentMemoryEntry(name: String, keywords: List<String>, content: String) = PromptInjection.RegexInjection(
    name = name,
    content = content,
    enabled = true,
    priority = 0,
    position = InjectionPosition.AT_DEPTH,
    injectDepth = 2,
    role = MessageRole.USER,
    keywords = keywords,
    useRegex = false,
    caseSensitive = false,
    scanDepth = 4,
    constantActive = false,
    preserveRole = false,
)

private fun emergentMemoryList(book: Lorebook?): JsonObject = buildJsonObject {
    put("exists", book != null)
    if (book != null) put("lorebook_name", book.name)
    put("entries", buildJsonArray {
        book?.entries?.forEach { entry ->
            add(buildJsonObject {
                put("entry_id", entry.id.toString())
                put("name", entry.name)
                put("keywords", buildJsonArray { entry.keywords.forEach { add(it) } })
                put("content", entry.content)
                put("enabled", entry.enabled)
            })
        }
    })
}
