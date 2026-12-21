package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.Temporal
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

data class PlaceholderCtx(
    val context: Context,
    val settingsStore: SettingsStore,
    val model: Model,
    val assistant: Assistant,
    val systemPrompt: String = assistant.systemPrompt,
)

interface PlaceholderProvider {
    val placeholders: Map<String, PlaceholderInfo>
}

data class PlaceholderInfo(
    val displayName: @Composable () -> Unit,
    val resolver: (PlaceholderCtx) -> String
)

class PlaceholderBuilder {
    private val placeholders = mutableMapOf<String, PlaceholderInfo>()

    fun placeholder(
        key: String,
        displayName: @Composable () -> Unit,
        resolver: (PlaceholderCtx) -> String
    ) {
        placeholders[key] = PlaceholderInfo(displayName, resolver)
    }

    fun build(): Map<String, PlaceholderInfo> = placeholders.toMap()
}

fun buildPlaceholders(block: PlaceholderBuilder.() -> Unit): Map<String, PlaceholderInfo> {
    return PlaceholderBuilder().apply(block).build()
}

object DefaultPlaceholderProvider : PlaceholderProvider {
    override val placeholders: Map<String, PlaceholderInfo> = buildPlaceholders {
        placeholder("cur_date", { Text(stringResource(R.string.placeholder_current_date)) }) {
            LocalDate.now().toDateString()
        }

        placeholder("cur_time", { Text(stringResource(R.string.placeholder_current_time)) }) {
            LocalTime.now().toTimeString()
        }

        placeholder("cur_datetime", { Text(stringResource(R.string.placeholder_current_datetime)) }) {
            LocalDateTime.now().toDateTimeString()
        }

        placeholder("model_id", { Text(stringResource(R.string.placeholder_model_id)) }) {
            it.model.modelId
        }

        placeholder("model_name", { Text(stringResource(R.string.placeholder_model_name)) }) {
            it.model.displayName
        }

        placeholder("locale", { Text(stringResource(R.string.placeholder_locale)) }) {
            Locale.getDefault().displayName
        }

        placeholder("timezone", { Text(stringResource(R.string.placeholder_timezone)) }) {
            TimeZone.getDefault().displayName
        }

        placeholder("system_version", { Text(stringResource(R.string.placeholder_system_version)) }) {
            "Android SDK v${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})"
        }

        placeholder("device_info", { Text(stringResource(R.string.placeholder_device_info)) }) {
            "${Build.BRAND} ${Build.MODEL}"
        }

        placeholder("battery_level", { Text(stringResource(R.string.placeholder_battery_level)) }) {
            it.context.batteryLevel().toString()
        }

        placeholder("nickname", { Text(stringResource(R.string.placeholder_nickname)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }

        placeholder("char", { Text(stringResource(R.string.placeholder_char)) }) {
            it.assistant.name.ifBlank { "assistant" }
        }

        placeholder("user", { Text(stringResource(R.string.placeholder_user)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }
    }

    private fun Temporal.toDateString() = DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(this)

    private fun Temporal.toTimeString() = DateTimeFormatter
        .ofLocalizedTime(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(this)

    private fun Temporal.toDateTimeString() = DateTimeFormatter
        .ofLocalizedDateTime(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(this)

    private fun Context.batteryLevel(): Int {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }
}

object PlaceholderTransformer : InputMessageTransformer, KoinComponent {
    private val defaultProvider = DefaultPlaceholderProvider

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val placeholderCtx = PlaceholderCtx(
            context = ctx.context,
            settingsStore = get<SettingsStore>(),
            model = ctx.model,
            assistant = ctx.assistant,
            systemPrompt = ctx.systemPrompt,
        )
        return expandMessages(messages, ctx.systemPrompt) { _, info -> info.resolver(placeholderCtx) }
    }

    internal fun expandMessages(
        messages: List<UIMessage>,
        systemPrompt: String,
        resolve: (String, PlaceholderInfo) -> String,
    ): List<UIMessage> {
        val lastUserMessage = messages.lastOrNull { it.role == MessageRole.USER }?.toText().orEmpty()
        return messages.map { message ->
            message.copy(parts = message.parts.map { part ->
                if (part is UIMessagePart.Text) {
                    part.copy(text = replacePlaceholders(part.text, systemPrompt, lastUserMessage, resolve))
                } else part
            })
        }
    }

    private fun replacePlaceholders(
        text: String,
        systemPrompt: String,
        lastUserMessage: String,
        resolve: (String, PlaceholderInfo) -> String,
    ): String {
        if ('{' !in text) return text
        var result = COMMENT_MACRO.replace(text, "")
        result = TRIM_MACRO.replace(result, "")
        result = result.replace("{{assistant_system_prompt}}", systemPrompt, ignoreCase = true)
        result = RANDOM_MACRO.replace(result) { match ->
            match.groupValues[1].split("::").randomOrNull(Random) ?: ""
        }

        // Earlier replacements can introduce later keys. Match the current text, including
        // the inner {key} of {{key}}, before querying dynamic values such as battery level.
        defaultProvider.placeholders.forEach { (key, placeholderInfo) ->
            if (!result.contains("{$key}", ignoreCase = true)) return@forEach
            val value = resolve(key, placeholderInfo)
            result = result
                .replace(oldValue = "{{$key}}", newValue = value, ignoreCase = true)
                .replace(oldValue = "{$key}", newValue = value, ignoreCase = true)
        }

        return result.replace("{{lastUserMessage}}", lastUserMessage, ignoreCase = true)
    }

    private val COMMENT_MACRO = Regex("""\{\{//.*?\}\}""", RegexOption.DOT_MATCHES_ALL)
    private val TRIM_MACRO = Regex("""(?:\r?\n)?[ \t]*\{\{trim\}\}[ \t]*(?:\r?\n)?""")
    private val RANDOM_MACRO = Regex("""\{\{random::(.*?)\}\}""", RegexOption.DOT_MATCHES_ALL)
}
