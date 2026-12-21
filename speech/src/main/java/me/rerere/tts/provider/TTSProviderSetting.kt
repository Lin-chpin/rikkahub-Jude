package me.rerere.tts.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
sealed class TTSProviderSetting {
    abstract val id: Uuid
    abstract val name: String
    abstract val voiceWorldbook: String

    abstract fun copyProvider(
        id: Uuid = this.id,
        name: String = this.name,
        voiceWorldbook: String = if (id == this.id) this.voiceWorldbook else "",
    ): TTSProviderSetting

    @Serializable
    @SerialName("openai")
    data class OpenAI(
        override var id: Uuid = Uuid.random(),
        override var name: String = "OpenAI TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://api.openai.com/v1",
        val speechPath: String = "/audio/speech",
        val model: String = "gpt-4o-mini-tts",
        val voice: String = "alloy",
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("gemini")
    data class Gemini(
        override var id: Uuid = Uuid.random(),
        override var name: String = "Gemini TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
        val model: String = "gemini-2.5-flash-preview-tts",
        val voiceName: String = "Kore",
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("system")
    data class SystemTTS(
        override var id: Uuid = Uuid.random(),
        override var name: String = "System TTS",
        val speechRate: Float = 1.0f,
        val pitch: Float = 1.0f,
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("minimax")
    data class MiniMax(
        override var id: Uuid = Uuid.random(),
        override var name: String = "MiniMax TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://api.minimaxi.com/v1",
        val model: String = DEFAULT_MODEL,
        val voiceId: String = "female-shaonv",
        val speed: Float = 1.0f,
        val emotion: String? = null,
        val languageBoost: String? = null,
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        companion object {
            const val DEFAULT_MODEL = "speech-2.8-turbo"
            const val MIN_SPEED = 0.5f
            const val MAX_SPEED = 2.0f
            val MODEL_OPTIONS = listOf(
                "speech-2.8-hd",
                "speech-2.8-turbo",
                "speech-2.6-hd",
                "speech-2.6-turbo",
            )
            val SPEECH_2_6_MODELS = setOf(
                "speech-2.6-hd",
                "speech-2.6-turbo",
            )
            val GLOBAL_EMOTION_OPTIONS = listOf(
                "happy",
                "sad",
                "angry",
                "fearful",
                "disgusted",
                "surprised",
                "calm",
                "fluent",
                "whipser",
            )
        }

        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("qwen")
    data class Qwen(
        override var id: Uuid = Uuid.random(),
        override var name: String = "Qwen TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://dashscope.aliyuncs.com/api/v1",
        val model: String = "qwen3-tts-flash",
        val voice: String = "Cherry",
        val languageType: String = "Auto",
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("groq")
    data class Groq(
        override var id: Uuid = Uuid.random(),
        override var name: String = "Groq TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://api.groq.com/openai/v1",
        val model: String = "canopylabs/orpheus-v1-english",
        val voice: String = "austin",
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("xai")
    data class XAI(
        override var id: Uuid = Uuid.random(),
        override var name: String = "xAI TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://api.x.ai/v1",
        val voiceId: String = "eve",
        val language: String = "auto",
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("elevenlabs")
    data class ElevenLabs(
        override var id: Uuid = Uuid.random(),
        override var name: String = "ElevenLabs TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://api.elevenlabs.io",
        val model: String = "eleven_v3",
        val fullDuplex: Boolean = false,
        val voiceId: String = "",
        val languageCode: String? = null,
        val stability: Float = 0.5f,
        val similarityBoost: Float = 0.75f,
        val useSpeakerBoost: Boolean = true,
        val style: Float = 0.0f,
        val speed: Float = 1.0f,
        // An explicit empty value distinguishes a cleared worldbook from a pre-migration backup.
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        companion object {
            const val MIN_STABILITY = 0.0f
            const val MAX_STABILITY = 1.0f
            const val MIN_SIMILARITY_BOOST = 0.0f
            const val MAX_SIMILARITY_BOOST = 1.0f
            const val MIN_STYLE = 0.0f
            const val MAX_STYLE = 1.0f
            const val MIN_SPEED = 0.7f
            const val MAX_SPEED = 1.2f
        }

        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("mimo")
    // 默认值仅用于快捷起步 可在设置页任意修改
    data class MiMo(
        override var id: Uuid = Uuid.random(),
        override var name: String = "MiMo TTS",
        val apiKey: String = "",
        val baseUrl: String = "https://api.xiaomimimo.com/v1",
        val model: String = "mimo-v2-tts",
        val voice: String = "mimo_default",
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        override fun copyProvider(
            id: Uuid,
            name: String,
            voiceWorldbook: String,
        ): TTSProviderSetting {
            return this.copy(
                id = id,
                name = name,
                voiceWorldbook = voiceWorldbook,
            )
        }
    }

    @Serializable
    @SerialName("fish_audio")
    data class FishAudio(
        override var id: Uuid = Uuid.random(),
        override var name: String = "Fish Audio TTS",
        val apiKey: String = "",
        val model: String = DEFAULT_MODEL,
        val voiceId: String = "",
        val speed: Float = 1.0f,
        override val voiceWorldbook: String = "",
    ) : TTSProviderSetting() {
        companion object {
            const val DEFAULT_MODEL = "s2.1-pro"
            const val MIN_SPEED = 0.5f
            const val MAX_SPEED = 2.0f
            val MODEL_OPTIONS = listOf("s2.1-pro", "s2.1-pro-free")
        }

        override fun copyProvider(id: Uuid, name: String, voiceWorldbook: String): TTSProviderSetting =
            copy(id = id, name = name, voiceWorldbook = voiceWorldbook)
    }

    companion object {
        val Types by lazy {
            listOf(
                OpenAI::class,
                Gemini::class,
                SystemTTS::class,
                MiniMax::class,
                Qwen::class,
                Groq::class,
                XAI::class,
                ElevenLabs::class,
                MiMo::class,
                FishAudio::class,
            )
        }
    }
}

fun TTSProviderSetting.MiniMax.isSpeech26Model(): Boolean {
    return model.trim().lowercase() in TTSProviderSetting.MiniMax.SPEECH_2_6_MODELS
}

fun TTSProviderSetting.MiniMax.isSpeech28Model(): Boolean {
    return model.trim().lowercase() in setOf("speech-2.8-hd", "speech-2.8-turbo")
}

fun TTSProviderSetting.isElevenLabsV3(): Boolean {
    if (this !is TTSProviderSetting.ElevenLabs) return false
    return model.trim().equals("eleven_v3", ignoreCase = true) ||
        model.trim().equals("eleven_multilingual_v3", ignoreCase = true)
}

fun TTSProviderSetting.isElevenLabsV4(): Boolean =
    this is TTSProviderSetting.ElevenLabs && model.trim().equals("eleven_v4", ignoreCase = true)

fun TTSProviderSetting.isElevenLabsV4Turbo(): Boolean =
    this is TTSProviderSetting.ElevenLabs && model.trim().equals("eleven_v4_turbo", ignoreCase = true)

fun TTSProviderSetting.isElevenLabsV4Family(): Boolean = isElevenLabsV4() || isElevenLabsV4Turbo()

fun TTSProviderSetting.supportsElevenLabsAudioTags(): Boolean =
    isElevenLabsV3() || isElevenLabsV4Family()

/** Only live calls opt into Turbo; saved provider settings and ordinary TTS stay unchanged. */
fun TTSProviderSetting.ElevenLabs.forRealtimeCall(): TTSProviderSetting.ElevenLabs =
    if (fullDuplex && isElevenLabsV4Family()) copy(model = "eleven_v4_turbo") else this

fun TTSProviderSetting.withVoiceWorldbook(value: String): TTSProviderSetting =
    copyProvider(voiceWorldbook = value)
