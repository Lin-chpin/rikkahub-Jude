package me.rerere.rikkahub.data.ai.transformers

import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.loader.Loader
import io.pebbletemplates.pebble.template.PebbleTemplate
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.toLocalDate
import me.rerere.rikkahub.utils.toLocalTime
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.time.Instant

class TemplateTransformer(
    private val engine: PebbleEngine,
    private val loader: AssistantTemplateLoader,
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val template = loader.template(engine, ctx.assistant.id.toString())
        return messages.map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            val result = StringWriter()
                            template.evaluate(
                                result, mapOf(
                                    "message" to part.text,
                                    "role" to message.role.name.lowercase(),
                                    "time" to Instant.now().toLocalTime(),
                                    "date" to Instant.now().toLocalDate(),
                                )
                            )
                            part.copy(
                                text = result.toString()
                            )
                        }

                        else -> part
                    }
                }
            )
        }
    }
}

class AssistantTemplateLoader(private val settings: () -> Settings) : Loader<String> {
    @Volatile
    private var sources: Map<String, String> = emptyMap()

    // Pebble caches by assistant ID. Compile against the same snapshot used for invalidation,
    // even if settings change again while the template is being loaded.
    @Synchronized
    internal fun template(engine: PebbleEngine, assistantId: String): PebbleTemplate {
        val current = buildMap<String, String> {
            settings().assistants.forEach { putIfAbsent(it.id.toString(), it.messageTemplate) }
        }
        if (current != sources) {
            sources = current
            engine.templateCache.invalidateAll()
        }
        return engine.getTemplate(assistantId)
    }

    override fun getReader(cacheKey: String?): Reader? = cacheKey?.let { sources[it] }?.let(::StringReader)

    override fun setCharset(charset: String?) {}

    override fun setPrefix(prefix: String?) {}

    override fun setSuffix(suffix: String?) {}

    override fun resolveRelativePath(
        relativePath: String?,
        anchorPath: String?
    ): String? {
        return relativePath
    }

    override fun createCacheKey(templateName: String?): String? {
        return templateName
    }

    override fun resourceExists(templateName: String?): Boolean {
        return templateName != null && templateName in sources
    }
}
