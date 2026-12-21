package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.OutlinedNumberInput
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isElevenLabsV4Family
import me.rerere.tts.provider.isSpeech26Model
import java.util.Base64

private const val MIMO_MAX_BASE64_AUDIO_SIZE = 10 * 1024 * 1024

private data class ElevenLabsModelOption(
    val id: String,
    val name: String,
)

private data class TtsLanguageOption(
    val label: String,
    val value: String?,
)

private val elevenLabsModelOptions = listOf(
    ElevenLabsModelOption(
        id = "eleven_multilingual_v2",
        name = "Eleven Multilingual v2",
    ),
    ElevenLabsModelOption(
        id = "eleven_v3",
        name = "Eleven v3",
    ),
    ElevenLabsModelOption(
        id = "eleven_v4",
        name = "Eleven v4",
    ),
    ElevenLabsModelOption(
        id = "eleven_v4_turbo",
        name = "Eleven v4 Turbo",
    ),
)

private val elevenLabsLanguageOptions = listOf(
    TtsLanguageOption("自动", null),
    TtsLanguageOption("普通话", "zh"),
    TtsLanguageOption("英语", "en"),
    TtsLanguageOption("日语", "ja"),
    TtsLanguageOption("韩语", "ko"),
    TtsLanguageOption("法语", "fr"),
    TtsLanguageOption("德语", "de"),
    TtsLanguageOption("西班牙语", "es"),
    TtsLanguageOption("葡萄牙语", "pt"),
)

private val miniMaxLanguageOptions = listOf(
    TtsLanguageOption("自动", null),
    TtsLanguageOption("普通话", "Chinese"),
    TtsLanguageOption("粤语", "Chinese,Yue"),
    TtsLanguageOption("英语", "English"),
    TtsLanguageOption("日语", "Japanese"),
    TtsLanguageOption("韩语", "Korean"),
    TtsLanguageOption("法语", "French"),
    TtsLanguageOption("德语", "German"),
    TtsLanguageOption("西班牙语", "Spanish"),
    TtsLanguageOption("葡萄牙语", "Portuguese"),
)

private fun String.isMiMoVoiceDesignModel(): Boolean {
    return equals("mimo-v2.5-tts-voicedesign", ignoreCase = true)
}

private fun String.isMiMoVoiceCloneModel(): Boolean {
    return equals("mimo-v2.5-tts-voiceclone", ignoreCase = true)
}

private data class MiMoTtsMode(
    val label: String,
    val model: String,
)

private val miMoTtsModes = listOf(
    MiMoTtsMode("预置音色", "mimo-v2.5-tts"),
    MiMoTtsMode("文本设置音色", "mimo-v2.5-tts-voicedesign"),
    MiMoTtsMode("音频克隆音色", "mimo-v2.5-tts-voiceclone"),
)

private fun String.isMiMoAudioDataUrl(): Boolean {
    return startsWith("data:audio/", ignoreCase = true) && contains(";base64,", ignoreCase = true)
}

private fun Context.readMiMoVoiceCloneAudioDataUrl(uri: Uri): String {
    val mimeType = contentResolver.getType(uri).toMiMoAudioMimeType(uri)
        ?: error("Only mp3 and wav audio samples are supported")
    val audioBytes = contentResolver.openInputStream(uri)?.use { input ->
        input.readBytes()
    } ?: error("Unable to read selected audio")
    val encoded = Base64.getEncoder().encodeToString(audioBytes)
    if (encoded.length > MIMO_MAX_BASE64_AUDIO_SIZE) {
        error("Base64 audio sample must be 10 MB or smaller")
    }
    return "data:$mimeType;base64,$encoded"
}

private fun String?.toMiMoAudioMimeType(uri: Uri): String? {
    val normalized = this?.lowercase()
    return when {
        normalized in setOf("audio/mpeg", "audio/mp3") -> "audio/mpeg"
        normalized in setOf("audio/wav", "audio/x-wav", "audio/wave") -> "audio/wav"
        uri.toString().lowercase().endsWith(".mp3") -> "audio/mpeg"
        uri.toString().lowercase().endsWith(".wav") -> "audio/wav"
        else -> null
    }
}

@Composable
fun TTSProviderConfigure(
    setting: TTSProviderSetting,
    modifier: Modifier = Modifier,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.verticalScroll(rememberScrollState())
    ) {
        // Provider type selector
        var expanded by remember { mutableStateOf(false) }
        val providers = remember { TTSProviderSetting.Types }

        FormItem(
            label = { Text(stringResource(R.string.setting_tts_page_provider_type)) },
            description = { Text(stringResource(R.string.setting_tts_page_provider_type_description)) },
        ) {
            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = !expanded }
            ) {
                OutlinedTextField(
                    value = when (setting) {
                        is TTSProviderSetting.OpenAI -> "OpenAI"
                        is TTSProviderSetting.Gemini -> "Gemini"
                        is TTSProviderSetting.SystemTTS -> "System TTS"
                        is TTSProviderSetting.MiniMax -> "MiniMax"
                        is TTSProviderSetting.Qwen -> "Qwen"
                        is TTSProviderSetting.Groq -> "Groq"
                        is TTSProviderSetting.XAI -> "xAI"
                        is TTSProviderSetting.ElevenLabs -> "ElevenLabs"
                        is TTSProviderSetting.MiMo -> "MiMo"
                        is TTSProviderSetting.FishAudio -> "Fish Audio"
                    },
                    onValueChange = {},
                    readOnly = true,
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                )
                ExposedDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    providers.forEach { providerClass ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    when (providerClass) {
                                        TTSProviderSetting.OpenAI::class -> "OpenAI"
                                        TTSProviderSetting.Gemini::class -> "Gemini"
                                        TTSProviderSetting.SystemTTS::class -> "System TTS"
                                        TTSProviderSetting.MiniMax::class -> "MiniMax"
                                        TTSProviderSetting.Qwen::class -> "Qwen"
                                        TTSProviderSetting.Groq::class -> "Groq"
                                        TTSProviderSetting.XAI::class -> "xAI"
                                        TTSProviderSetting.ElevenLabs::class -> "ElevenLabs"
                                        TTSProviderSetting.MiMo::class -> "MiMo"
                                        TTSProviderSetting.FishAudio::class -> "Fish Audio"
                                        else -> providerClass.simpleName ?: "Unknown"
                                    }
                                )
                            },
                            onClick = {
                                expanded = false
                                if (providerClass == setting::class) return@DropdownMenuItem
                                val newSetting = when (providerClass) {
                                    TTSProviderSetting.OpenAI::class -> TTSProviderSetting.OpenAI(
                                        id = setting.id,
                                        name = "OpenAI TTS"
                                    )

                                    TTSProviderSetting.Gemini::class -> TTSProviderSetting.Gemini(
                                        id = setting.id,
                                        name = "Gemini TTS"
                                    )

                                    TTSProviderSetting.SystemTTS::class -> TTSProviderSetting.SystemTTS(
                                        id = setting.id,
                                        name = "System TTS"
                                    )

                                    TTSProviderSetting.MiniMax::class -> TTSProviderSetting.MiniMax(
                                        id = setting.id,
                                        name = "MiniMax TTS"
                                    )

                                    TTSProviderSetting.Qwen::class -> TTSProviderSetting.Qwen(
                                        id = setting.id,
                                        name = "Qwen TTS"
                                    )

                                    TTSProviderSetting.Groq::class -> TTSProviderSetting.Groq(
                                        id = setting.id,
                                        name = "Groq TTS"
                                    )

                                    TTSProviderSetting.XAI::class -> TTSProviderSetting.XAI(
                                        id = setting.id,
                                        name = "xAI TTS"
                                    )

                                    TTSProviderSetting.ElevenLabs::class -> TTSProviderSetting.ElevenLabs(
                                        id = setting.id,
                                        name = "ElevenLabs TTS"
                                    )

                                    TTSProviderSetting.MiMo::class -> TTSProviderSetting.MiMo(
                                        id = setting.id,
                                        name = "MiMo TTS"
                                    )

                                    TTSProviderSetting.FishAudio::class -> TTSProviderSetting.FishAudio(
                                        id = setting.id,
                                        name = "Fish Audio TTS"
                                    )

                                    else -> setting
                                }
                                onValueChange(newSetting)
                            }
                        )
                    }
                }
            }
        }

        // Name
        FormItem(
            label = { Text(stringResource(R.string.setting_tts_page_name)) },
            description = { Text(stringResource(R.string.setting_tts_page_name_description)) }
        ) {
            OutlinedTextField(
                value = setting.name,
                onValueChange = { newName ->
                    onValueChange(setting.copyProvider(name = newName))
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.setting_tts_page_name_placeholder)) }
            )
        }

        // Provider-specific fields
        when (setting) {
            is TTSProviderSetting.OpenAI -> OpenAITTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.Gemini -> GeminiTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.MiniMax -> MiniMaxTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.SystemTTS -> SystemTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.Qwen -> QwenTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.Groq -> GroqTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.XAI -> XAITTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.ElevenLabs -> ElevenLabsTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.MiMo -> MiMoTTSConfiguration(setting, onValueChange)
            is TTSProviderSetting.FishAudio -> FishAudioTTSConfiguration(setting, onValueChange)
        }
        if (setting !is TTSProviderSetting.MiniMax) {
            VoiceWorldbookField(setting, onValueChange)
        }
    }
}

@Composable
private fun FishAudioTTSConfiguration(
    setting: TTSProviderSetting.FishAudio,
    onValueChange: (TTSProviderSetting) -> Unit,
) {
    var modelExpanded by remember { mutableStateOf(false) }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_fish_audio_api_key_description)) },
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { onValueChange(setting.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.apiKey.isBlank(),
            placeholder = { Text("Paste API key") },
        )
    }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice_id)) },
        description = { Text(stringResource(R.string.setting_tts_page_fish_audio_voice_id_description)) },
    ) {
        OutlinedTextField(
            value = setting.voiceId,
            onValueChange = { onValueChange(setting.copy(voiceId = it)) },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.voiceId.isBlank(),
            placeholder = { Text("Voice ID") },
        )
    }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_fish_audio_model_description)) },
    ) {
        val selectedLabel = if (setting.model == "s2.1-pro-free") {
            "${setting.model} (${stringResource(R.string.setting_tts_page_fish_audio_free_developer_model)})"
        } else setting.model
        ExposedDropdownMenuBox(
            expanded = modelExpanded,
            onExpandedChange = { modelExpanded = !modelExpanded },
        ) {
            OutlinedTextField(
                value = selectedLabel,
                onValueChange = {},
                readOnly = true,
                modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelExpanded) },
            )
            ExposedDropdownMenu(
                expanded = modelExpanded,
                onDismissRequest = { modelExpanded = false },
            ) {
                TTSProviderSetting.FishAudio.MODEL_OPTIONS.forEach { model ->
                    DropdownMenuItem(
                        text = {
                            if (model == "s2.1-pro-free") {
                                Column {
                                    Text(model)
                                    Text(
                                        text = stringResource(R.string.setting_tts_page_fish_audio_free_developer_model),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else Text(model)
                        },
                        onClick = {
                            onValueChange(setting.copy(model = model))
                            modelExpanded = false
                        },
                    )
                }
            }
        }
    }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_speed)) },
        description = { Text(stringResource(R.string.setting_tts_page_fish_audio_speed_description)) },
    ) {
        OutlinedNumberInput(
            value = setting.speed,
            onValueChange = { speed ->
                if (speed in TTSProviderSetting.FishAudio.MIN_SPEED..TTSProviderSetting.FishAudio.MAX_SPEED) {
                    onValueChange(setting.copy(speed = speed))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_speed),
        )
    }
}

@Composable
private fun OpenAITTSConfiguration(
    setting: TTSProviderSetting.OpenAI,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_api_key_placeholder_openai)) },
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_base_url_placeholder)) }
        )
    }

    // Speech Path
    FormItem(
        label = { Text("Speech path") },
        description = { Text("Leave empty when Base URL is the full TTS endpoint") }
    ) {
        OutlinedTextField(
            value = setting.speechPath,
            onValueChange = { newSpeechPath ->
                onValueChange(setting.copy(speechPath = newSpeechPath))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("/audio/speech") }
        )
    }

    // Model
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        OutlinedTextField(
            value = setting.model,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_model_placeholder_openai)) }
        )
    }

    // Voice
    var voiceExpanded by remember { mutableStateOf(false) }
    val voices = listOf("alloy", "echo", "fable", "onyx", "nova", "shimmer")

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        ExposedDropdownMenuBox(
            expanded = voiceExpanded,
            onExpandedChange = { voiceExpanded = !voiceExpanded }
        ) {
            OutlinedTextField(
                value = setting.voice,
                onValueChange = { newVoice ->
                    onValueChange(setting.copy(voice = newVoice))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = voiceExpanded,
                onDismissRequest = { voiceExpanded = false }
            ) {
                voices.forEach { voice ->
                    DropdownMenuItem(
                        text = { Text(voice) },
                        onClick = {
                            voiceExpanded = false
                            onValueChange(setting.copy(voice = voice))
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ElevenLabsTTSConfiguration(
    setting: TTSProviderSetting.ElevenLabs,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var languageMenuExpanded by remember { mutableStateOf(false) }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text("Required. Sent in the xi-api-key header") }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.apiKey.isBlank(),
            placeholder = { Text("xi-xxx") },
        )
    }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text("Optional. Defaults to the official ElevenLabs API") }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("https://api.elevenlabs.io") }
        )
    }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice_id)) },
        description = { Text("Required. The ElevenLabs voice ID used in the request path") }
    ) {
        OutlinedTextField(
            value = setting.voiceId,
            onValueChange = { newVoiceId ->
                onValueChange(setting.copy(voiceId = newVoiceId))
            },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.voiceId.isBlank(),
            placeholder = { Text("21m00Tcm4TlvDq8ikWAM") },
        )
    }

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text("Select an ElevenLabs text-to-speech model") }
    ) {
        val selectedModel = elevenLabsModelOptions.firstOrNull {
            it.id.equals(setting.model, ignoreCase = true) ||
                (it.id == "eleven_v3" && setting.model.equals("eleven_multilingual_v3", ignoreCase = true))
        } ?: elevenLabsModelOptions.first()
        ExposedDropdownMenuBox(
            expanded = modelMenuExpanded,
            onExpandedChange = {
                modelMenuExpanded = !modelMenuExpanded
            },
        ) {
            OutlinedTextField(
                value = "${selectedModel.name} (${selectedModel.id})",
                onValueChange = {},
                readOnly = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelMenuExpanded)
                },
            )
            ExposedDropdownMenu(
                expanded = modelMenuExpanded,
                onDismissRequest = { modelMenuExpanded = false },
            ) {
                elevenLabsModelOptions.forEach { model ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(model.name)
                                Text(
                                    text = model.id,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        onClick = {
                            onValueChange(setting.copy(model = model.id))
                            modelMenuExpanded = false
                        },
                    )
                }
            }
        }
    }

    FormItem(
        label = { Text("语言") },
        description = { Text("可选。用于指定语言和文本规范化；口音仍由所选音色决定。Eleven Multilingual v2 不支持此参数。") },
    ) {
        val selectedLanguage = elevenLabsLanguageOptions.firstOrNull {
            it.value == setting.languageCode
        }
        ExposedDropdownMenuBox(
            expanded = languageMenuExpanded,
            onExpandedChange = { languageMenuExpanded = !languageMenuExpanded },
        ) {
            OutlinedTextField(
                value = selectedLanguage?.label ?: setting.languageCode.orEmpty(),
                onValueChange = {},
                readOnly = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = languageMenuExpanded)
                },
            )
            ExposedDropdownMenu(
                expanded = languageMenuExpanded,
                onDismissRequest = { languageMenuExpanded = false },
            ) {
                elevenLabsLanguageOptions.forEach { language ->
                    DropdownMenuItem(
                        text = { Text(language.label) },
                        onClick = {
                            onValueChange(setting.copy(languageCode = language.value))
                            languageMenuExpanded = false
                        },
                    )
                }
            }
        }
    }

    FormItem(
        label = { Text("Stability") },
        description = { Text("0.0–1.0. Lower values are more expressive; default is 0.5") }
    ) {
        OutlinedNumberInput(
            value = setting.stability,
            onValueChange = { newStability ->
                if (newStability in TTSProviderSetting.ElevenLabs.MIN_STABILITY..TTSProviderSetting.ElevenLabs.MAX_STABILITY) {
                    onValueChange(setting.copy(stability = newStability))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = "Stability",
        )
    }

    FormItem(
        label = { Text("Similarity boost") },
        description = { Text("0.0–1.0. Higher values follow the selected voice more closely; default is 0.75") }
    ) {
        OutlinedNumberInput(
            value = setting.similarityBoost,
            onValueChange = { newSimilarityBoost ->
                if (newSimilarityBoost in TTSProviderSetting.ElevenLabs.MIN_SIMILARITY_BOOST..TTSProviderSetting.ElevenLabs.MAX_SIMILARITY_BOOST) {
                    onValueChange(setting.copy(similarityBoost = newSimilarityBoost))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = "Similarity boost",
        )
    }

    if (!setting.model.trim().startsWith("eleven_v4", ignoreCase = true)) {
        FormItem(
            label = { Text("Speaker boost") },
            description = { Text("Boosts similarity to the original speaker; may increase latency") },
            tail = {
                Switch(
                    checked = setting.useSpeakerBoost,
                    onCheckedChange = { enabled ->
                        onValueChange(setting.copy(useSpeakerBoost = enabled))
                    },
                )
            },
        )

        FormItem(
            label = { Text("Style") },
            description = { Text("0.0–1.0. Default is 0; high values can sound theatrical or unstable") }
        ) {
            OutlinedNumberInput(
                value = setting.style,
                onValueChange = { newStyle ->
                    if (newStyle in TTSProviderSetting.ElevenLabs.MIN_STYLE..TTSProviderSetting.ElevenLabs.MAX_STYLE) {
                        onValueChange(setting.copy(style = newStyle))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = "Style",
            )
        }

        FormItem(
            label = { Text("Speed") },
            description = { Text("0.7–1.2. Default is 1.0; Eleven v3 may ignore this setting") }
        ) {
            OutlinedNumberInput(
                value = setting.speed,
                onValueChange = { newSpeed ->
                    if (newSpeed in TTSProviderSetting.ElevenLabs.MIN_SPEED..TTSProviderSetting.ElevenLabs.MAX_SPEED) {
                        onValueChange(setting.copy(speed = newSpeed))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = "Speed",
            )
        }
    }
}

@Composable
private fun MiMoTTSConfiguration(
    setting: TTSProviderSetting.MiMo,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isVoiceCloneModel = setting.model.isMiMoVoiceCloneModel()
    val isAudioDataUrl = setting.voice.isMiMoAudioDataUrl()
    var modeExpanded by remember { mutableStateOf(false) }
    var audioImportError by remember { mutableStateOf<String?>(null) }
    var isImportingAudio by remember { mutableStateOf(false) }
    val selectedMode = miMoTtsModes.firstOrNull {
        setting.model.equals(it.model, ignoreCase = true)
    }
    val audioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            isImportingAudio = true
            audioImportError = null
            runCatching {
                withContext(Dispatchers.IO) {
                    context.readMiMoVoiceCloneAudioDataUrl(uri)
                }
            }.onSuccess { dataUrl ->
                onValueChange(setting.copy(voice = dataUrl))
            }.onFailure { throwable ->
                audioImportError = throwable.message ?: "Failed to import audio"
            }
            isImportingAudio = false
        }
    }

    // MiMo 配置均为自由输入 默认值只是占位
    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("mimo-xxx") },
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("https://api.xiaomimimo.com/v1") }
        )
    }

    // Mode
    FormItem(
        label = { Text("模式") },
        description = { Text("选择预置音色、文本设置音色或音频克隆音色") }
    ) {
        ExposedDropdownMenuBox(
            expanded = modeExpanded,
            onExpandedChange = { modeExpanded = !modeExpanded }
        ) {
            OutlinedTextField(
                value = selectedMode?.label ?: "自定义模型",
                onValueChange = {},
                readOnly = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(modeExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = modeExpanded,
                onDismissRequest = { modeExpanded = false }
            ) {
                miMoTtsModes.forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(mode.label) },
                        onClick = {
                            modeExpanded = false
                            val nextVoice = when {
                                mode.model.isMiMoVoiceCloneModel() && !isAudioDataUrl -> ""
                                mode.model.isMiMoVoiceDesignModel() && isAudioDataUrl -> ""
                                !mode.model.isMiMoVoiceCloneModel() && isAudioDataUrl -> "mimo_default"
                                else -> setting.voice
                            }
                            onValueChange(setting.copy(model = mode.model, voice = nextVoice))
                            audioImportError = null
                        }
                    )
                }
            }
        }
    }

    // Model
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        OutlinedTextField(
            value = setting.model,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("mimo-v2-tts") }
        )
    }

    // Voice
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        OutlinedTextField(
            value = if (isAudioDataUrl) "Audio sample selected" else setting.voice,
            onValueChange = { newVoice ->
                onValueChange(setting.copy(voice = newVoice))
            },
            readOnly = isAudioDataUrl,
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(
                    when {
                        isVoiceCloneModel -> "Upload mp3/wav audio or paste data:audio/...;base64,..."
                        setting.model.isMiMoVoiceDesignModel() -> "Voice description"
                        else -> "mimo_default"
                    }
                )
            }
        )
        if (isVoiceCloneModel) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        audioPickerLauncher.launch(
                            arrayOf(
                                "audio/mpeg",
                                "audio/mp3",
                                "audio/wav",
                                "audio/x-wav",
                            )
                        )
                    },
                    enabled = !isImportingAudio,
                ) {
                    Text(if (isImportingAudio) "Importing..." else "Upload audio")
                }
                if (isAudioDataUrl) {
                    TextButton(
                        onClick = {
                            onValueChange(setting.copy(voice = ""))
                            audioImportError = null
                        }
                    ) {
                        Text("Clear")
                    }
                }
            }
            audioImportError?.let { error ->
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (isAudioDataUrl) {
                Text(
                    text = "Audio sample is stored in Voice",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun MiniMaxTTSConfiguration(
    setting: TTSProviderSetting.MiniMax,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    var languageBoostExpanded by remember { mutableStateOf(false) }

    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.apiKey.isBlank(),
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.baseUrl.isBlank(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_base_url_placeholder)) }
        )
    }

    // Model
    var modelExpanded by remember { mutableStateOf(false) }
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        ExposedDropdownMenuBox(
            expanded = modelExpanded,
            onExpandedChange = { modelExpanded = !modelExpanded }
        ) {
            OutlinedTextField(
                value = setting.model,
                onValueChange = { newModel ->
                    onValueChange(
                        setting.copy(
                            model = newModel,
                            emotion = newModel.trim().lowercase()
                                .takeIf { it in TTSProviderSetting.MiniMax.SPEECH_2_6_MODELS }
                                ?.let { setting.emotion },
                        )
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                isError = setting.model.isBlank(),
                placeholder = { Text(TTSProviderSetting.MiniMax.DEFAULT_MODEL) },
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = modelExpanded,
                onDismissRequest = { modelExpanded = false }
            ) {
                TTSProviderSetting.MiniMax.MODEL_OPTIONS.forEach { model ->
                    DropdownMenuItem(
                        text = { Text(model) },
                        onClick = {
                            modelExpanded = false
                            onValueChange(
                                setting.copy(
                                    model = model,
                                    emotion = setting.emotion.takeIf {
                                        model in TTSProviderSetting.MiniMax.SPEECH_2_6_MODELS
                                    },
                                )
                            )
                        }
                    )
                }
            }
        }
    }

    VoiceWorldbookField(setting, onValueChange)

    FormItem(
        label = { Text("语言/方言") },
        description = { Text("可选。增强指定语言或方言的识别；音色和口音仍主要由 Voice ID 决定。") },
    ) {
        val selectedLanguage = miniMaxLanguageOptions.firstOrNull {
            it.value == setting.languageBoost
        }
        ExposedDropdownMenuBox(
            expanded = languageBoostExpanded,
            onExpandedChange = { languageBoostExpanded = !languageBoostExpanded },
        ) {
            OutlinedTextField(
                value = selectedLanguage?.label ?: setting.languageBoost.orEmpty(),
                onValueChange = {},
                readOnly = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = languageBoostExpanded)
                },
            )
            ExposedDropdownMenu(
                expanded = languageBoostExpanded,
                onDismissRequest = { languageBoostExpanded = false },
            ) {
                miniMaxLanguageOptions.forEach { language ->
                    DropdownMenuItem(
                        text = { Text(language.label) },
                        onClick = {
                            onValueChange(setting.copy(languageBoost = language.value))
                            languageBoostExpanded = false
                        },
                    )
                }
            }
        }
    }

    if (setting.isSpeech26Model()) {
        var emotionExpanded by remember { mutableStateOf(false) }
        FormItem(
            label = { Text("Global emotion") },
            description = { Text("MiniMax Speech 2.6 的全局情绪参数；不会作为逐句语气标签处理") }
        ) {
            ExposedDropdownMenuBox(
                expanded = emotionExpanded,
                onExpandedChange = { emotionExpanded = !emotionExpanded }
            ) {
                OutlinedTextField(
                    value = setting.emotion.orEmpty(),
                    onValueChange = { newEmotion ->
                        onValueChange(setting.copy(emotion = newEmotion.takeIf { it.isNotBlank() }))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(MenuAnchorType.PrimaryEditable),
                    placeholder = { Text("不指定") },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = emotionExpanded)
                    }
                )
                ExposedDropdownMenu(
                    expanded = emotionExpanded,
                    onDismissRequest = { emotionExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("不指定") },
                        onClick = {
                            emotionExpanded = false
                            onValueChange(setting.copy(emotion = null))
                        }
                    )
                    TTSProviderSetting.MiniMax.GLOBAL_EMOTION_OPTIONS.forEach { emotion ->
                        DropdownMenuItem(
                            text = { Text(emotion) },
                            onClick = {
                                emotionExpanded = false
                                onValueChange(setting.copy(emotion = emotion))
                            }
                        )
                    }
                }
            }
        }
    }
    // Voice ID
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice_id)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_id_description)) }
    ) {
        OutlinedTextField(
            value = setting.voiceId,
            onValueChange = { newVoiceId ->
                onValueChange(setting.copy(voiceId = newVoiceId))
            },
            modifier = Modifier.fillMaxWidth(),
            isError = setting.voiceId.isBlank(),
        )
    }

    // Speed
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_speed)) },
        description = { Text(stringResource(R.string.setting_tts_page_speed_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.speed,
            onValueChange = { newSpeed ->
                if (newSpeed in TTSProviderSetting.MiniMax.MIN_SPEED..TTSProviderSetting.MiniMax.MAX_SPEED) {
                    onValueChange(setting.copy(speed = newSpeed))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_speed)
        )
    }
}

@Composable
private fun GeminiTTSConfiguration(
    setting: TTSProviderSetting.Gemini,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_api_key_placeholder_gemini)) },
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_base_url_placeholder)) }
        )
    }

    // Model
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        OutlinedTextField(
            value = setting.model,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_model_placeholder_gemini)) }
        )
    }

    // Voice Name
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice_name)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_name_description)) }
    ) {
        OutlinedTextField(
            value = setting.voiceName,
            onValueChange = { newVoiceName ->
                onValueChange(setting.copy(voiceName = newVoiceName))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_voice_name_placeholder)) }
        )
    }
}

@Composable
private fun SystemTTSConfiguration(
    setting: TTSProviderSetting.SystemTTS,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // Speech Rate
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_speech_rate)) },
        description = { Text(stringResource(R.string.setting_tts_page_speech_rate_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.speechRate,
            onValueChange = { newRate ->
                if (newRate in 0.1f..3.0f) {
                    onValueChange(setting.copy(speechRate = newRate))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_speech_rate)
        )
    }

    // Pitch
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_pitch)) },
        description = { Text(stringResource(R.string.setting_tts_page_pitch_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.pitch,
            onValueChange = { newPitch ->
                if (newPitch in 0.1f..2.0f) {
                    onValueChange(setting.copy(pitch = newPitch))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_pitch)
        )
    }
}

@Composable
private fun QwenTTSConfiguration(
    setting: TTSProviderSetting.Qwen,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("sk-xxx") },
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_base_url_placeholder)) }
        )
    }

    // Model
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        OutlinedTextField(
            value = setting.model,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("qwen3-tts-flash") }
        )
    }

    // Voice
    var voiceExpanded by remember { mutableStateOf(false) }
    val voices = listOf(
        "Cherry", "Serene", "Ethan", "Chelsie",
        "Momo", "Vivian", "Moon", "Maia", "Kai",
        "Nofish", "Bella", "Jennifer", "Ryan",
        "Katerina", "Aiden", "Eldric Sage", "Mia",
        "Mochi", "Bellona", "Vincent", "Bunny",
        "Neil", "Elias", "Arthur", "Nini"
    )

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        ExposedDropdownMenuBox(
            expanded = voiceExpanded,
            onExpandedChange = { voiceExpanded = !voiceExpanded }
        ) {
            OutlinedTextField(
                value = setting.voice,
                onValueChange = { newVoice ->
                    onValueChange(setting.copy(voice = newVoice))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = voiceExpanded,
                onDismissRequest = { voiceExpanded = false }
            ) {
                voices.forEach { voice ->
                    DropdownMenuItem(
                        text = { Text(voice) },
                        onClick = {
                            voiceExpanded = false
                            onValueChange(setting.copy(voice = voice))
                        }
                    )
                }
            }
        }
    }

    // Language Type
    var languageExpanded by remember { mutableStateOf(false) }
    val languageTypes = listOf("Auto", "Chinese", "English", "Japanese", "Korean")

    FormItem(
        label = { Text("Language Type") },
        description = { Text("Language type for TTS synthesis") }
    ) {
        ExposedDropdownMenuBox(
            expanded = languageExpanded,
            onExpandedChange = { languageExpanded = !languageExpanded }
        ) {
            OutlinedTextField(
                value = setting.languageType,
                onValueChange = { newLanguageType ->
                    onValueChange(setting.copy(languageType = newLanguageType))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = languageExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = languageExpanded,
                onDismissRequest = { languageExpanded = false }
            ) {
                languageTypes.forEach { languageType ->
                    DropdownMenuItem(
                        text = { Text(languageType) },
                        onClick = {
                            languageExpanded = false
                            onValueChange(setting.copy(languageType = languageType))
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun GroqTTSConfiguration(
    setting: TTSProviderSetting.Groq,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("gsk_xxx") },
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_base_url_placeholder)) }
        )
    }

    // Model
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_model)) },
        description = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        OutlinedTextField(
            value = setting.model,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("canopylabs/orpheus-v1-english") }
        )
    }

    // Voice
    var voiceExpanded by remember { mutableStateOf(false) }
    val voices = listOf("austin", "natalie", "kailin")

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        ExposedDropdownMenuBox(
            expanded = voiceExpanded,
            onExpandedChange = { voiceExpanded = !voiceExpanded }
        ) {
            OutlinedTextField(
                value = setting.voice,
                onValueChange = { newVoice ->
                    onValueChange(setting.copy(voice = newVoice))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = voiceExpanded,
                onDismissRequest = { voiceExpanded = false }
            ) {
                voices.forEach { voice ->
                    DropdownMenuItem(
                        text = { Text(voice) },
                        onClick = {
                            voiceExpanded = false
                            onValueChange(setting.copy(voice = voice))
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun XAITTSConfiguration(
    setting: TTSProviderSetting.XAI,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // API Key
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_api_key)) },
        description = { Text(stringResource(R.string.setting_tts_page_api_key_description)) }
    ) {
        OutlinedTextField(
            value = setting.apiKey,
            onValueChange = { newApiKey ->
                onValueChange(setting.copy(apiKey = newApiKey))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("xai-xxx") },
        )
    }

    // Base URL
    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_base_url)) },
        description = { Text(stringResource(R.string.setting_tts_page_base_url_description)) }
    ) {
        OutlinedTextField(
            value = setting.baseUrl,
            onValueChange = { newBaseUrl ->
                onValueChange(setting.copy(baseUrl = newBaseUrl))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("https://api.x.ai/v1") }
        )
    }

    // Voice ID
    var voiceExpanded by remember { mutableStateOf(false) }
    val voices = listOf(
        "eve" to "Eve",
        "ara" to "Ara",
        "rex" to "Rex",
        "sal" to "Sal",
        "leo" to "Leo"
    )

    FormItem(
        label = { Text(stringResource(R.string.setting_tts_page_voice)) },
        description = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        ExposedDropdownMenuBox(
            expanded = voiceExpanded,
            onExpandedChange = { voiceExpanded = !voiceExpanded }
        ) {
            OutlinedTextField(
                value = setting.voiceId,
                onValueChange = { newVoiceId ->
                    onValueChange(setting.copy(voiceId = newVoiceId))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = voiceExpanded,
                onDismissRequest = { voiceExpanded = false }
            ) {
                voices.forEach { (voiceId, description) ->
                    DropdownMenuItem(
                        text = { Text(description) },
                        onClick = {
                            voiceExpanded = false
                            onValueChange(setting.copy(voiceId = voiceId))
                        }
                    )
                }
            }
        }
    }

    // Language
    var languageExpanded by remember { mutableStateOf(false) }
    val languages = listOf(
        "auto" to "Auto-detect",
        "en" to "English",
        "zh" to "Chinese (Simplified)",
        "ja" to "Japanese",
        "ko" to "Korean",
        "fr" to "French",
        "de" to "German",
        "es-ES" to "Spanish (Spain)",
        "es-MX" to "Spanish (Mexico)",
        "pt-BR" to "Portuguese (Brazil)",
        "pt-PT" to "Portuguese (Portugal)",
        "it" to "Italian",
        "ru" to "Russian",
        "ar-EG" to "Arabic (Egypt)",
        "hi" to "Hindi",
        "tr" to "Turkish",
        "vi" to "Vietnamese",
        "id" to "Indonesian",
        "bn" to "Bengali"
    )

    FormItem(
        label = { Text("Language") },
    ) {
        ExposedDropdownMenuBox(
            expanded = languageExpanded,
            onExpandedChange = { languageExpanded = !languageExpanded }
        ) {
            OutlinedTextField(
                value = setting.language,
                onValueChange = { newLanguage ->
                    onValueChange(setting.copy(language = newLanguage))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = languageExpanded)
                }
            )
            ExposedDropdownMenu(
                expanded = languageExpanded,
                onDismissRequest = { languageExpanded = false }
            ) {
                languages.forEach { (code, displayName) ->
                    DropdownMenuItem(
                        text = { Text("$displayName ($code)") },
                        onClick = {
                            languageExpanded = false
                            onValueChange(setting.copy(language = code))
                        }
                    )
                }
            }
        }
    }
}
