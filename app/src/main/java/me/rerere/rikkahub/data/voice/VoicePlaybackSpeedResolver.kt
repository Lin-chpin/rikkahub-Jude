package me.rerere.rikkahub.data.voice

import kotlin.math.pow

private const val SLOW = 0.88f
private const val SLIGHTLY_SLOW = 0.94f
private const val SLIGHTLY_FAST = 1.06f
private const val FAST = 1.14f

internal const val MIN_DYNAMIC_PLAYBACK_SPEED = 0.75f
internal const val MAX_DYNAMIC_PLAYBACK_SPEED = 1.35f

internal fun String.toVoicePaceOrNull(): String? {
    val raw = trim().lowercase()
    if (raw == "slow" || raw == "fast" || raw == "normal") return raw
    return raw.toFloatOrNull()?.takeIf { it in MIN_DYNAMIC_PLAYBACK_SPEED..MAX_DYNAMIC_PLAYBACK_SPEED }?.toString()
}

private fun String.paceMultiplier(): Float = when (this) {
    "slow" -> SLOW
    "fast" -> FAST
    "normal" -> 1f
    // Only numeric AI directions need compression. Presets and the user's base rate are independent.
    else -> toFloatOrNull()
        ?.coerceIn(MIN_DYNAMIC_PLAYBACK_SPEED, MAX_DYNAMIC_PLAYBACK_SPEED)
        ?.pow(0.6f)
        ?.coerceIn(0.84f, 1.20f) ?: 1f
}

internal val VOICE_PACE_MARKER_REGEX = Regex(
    pattern = """(?i)[\[［【(（]\s*(?:pace|speed)\s*[:：=]\s*(slow|normal|fast|0?\.\d+|1\.\d+)\s*[\]］】)）]""",
)

private val BRACKETED_EMOTION_REGEX = Regex(
    pattern = """[\[［【(（]([^\]］】)）\n]{1,32})[\]］】)）]""",
)

private val SLOW_EMOTION_WORDS = setOf(
    "sad", "tired", "groans",
    "难过", "悲伤", "疲惫", "哽咽", "慢",
)

private val SLIGHTLY_SLOW_EMOTION_WORDS = setOf(
    "sigh", "breath", "whisper", "gentle", "softly", "exhale", "sniffs",
    "叹气", "轻声", "温柔", "低沉", "委屈", "叹息", "呢喃", "沙哑",
    "emm", "calm", "hesitant", "neutral_soft", "pause",
    "迟疑", "犹豫", "平静", "思考", "淡淡", "轻缓",
)

private val SLIGHTLY_FAST_EMOTION_WORDS = setOf(
    "惊讶", "惊喜", "surprised", "chuckle", "happy", "cheerful", "playful",
    "轻笑", "开心", "愉快", "高兴", "俏皮", "雀跃", "笑声", "愉悦",
)

private val FAST_EMOTION_WORDS = setOf(
    "laughs", "gasps", "excited", "angry", "urgent", "pant",
    "大笑", "激动", "兴奋", "急促", "生气", "喘气", "慌张", "欢呼",
)

internal fun String.withoutVoicePaceMarkers(): String {
    if (isBlank()) return this
    return replace(VOICE_PACE_MARKER_REGEX, "")
        .replace(Regex("""[ \t]{2,}"""), " ")
        .trimStart()
}

internal fun String.resolveVoicePlaybackSpeedMultiplier(): Float {
    val explicitMatch = VOICE_PACE_MARKER_REGEX.find(this)
    if (explicitMatch != null) {
        return explicitMatch.groupValues[1].lowercase().paceMultiplier()
    }

    voiceCallRealtimeEmotionOrNull()?.let { emotion ->
        emotionMultiplierOrNull(emotion)?.let { return it }
    }

    flexibleVoiceCallAudioTags().forEach { tag ->
        val normalized = tag.trim().lowercase()
        emotionMultiplierOrNull(normalized)?.let { return it }
    }

    BRACKETED_EMOTION_REGEX.findAll(this).forEach { match ->
        val token = match.groupValues[1].trim().lowercase()
        emotionMultiplierOrNull(token)?.let { return it }
    }

    return 1.00f
}

internal fun String.resolveVoicePlaybackSpeed(baseSpeed: Float = 1.0f, pace: String? = null): Float {
    val multiplier = pace?.toVoicePaceOrNull()?.paceMultiplier() ?: resolveVoicePlaybackSpeedMultiplier()
    return (baseSpeed * multiplier)
        .coerceIn(MIN_DYNAMIC_PLAYBACK_SPEED, MAX_DYNAMIC_PLAYBACK_SPEED)
}

private fun emotionMultiplierOrNull(raw: String): Float? {
    val value = raw.trim().lowercase()
    if (value.isEmpty()) return null
    return when {
        value in SLOW_EMOTION_WORDS || SLOW_EMOTION_WORDS.any { value.contains(it) } -> SLOW
        value in FAST_EMOTION_WORDS || FAST_EMOTION_WORDS.any { value.contains(it) } -> FAST
        value in SLIGHTLY_FAST_EMOTION_WORDS || SLIGHTLY_FAST_EMOTION_WORDS.any { value.contains(it) } -> SLIGHTLY_FAST
        value in SLIGHTLY_SLOW_EMOTION_WORDS || SLIGHTLY_SLOW_EMOTION_WORDS.any { value.contains(it) } -> SLIGHTLY_SLOW
        else -> null
    }
}
