package me.rerere.ai.provider.providers

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Returns whether a Google provider uses an endpoint controlled by Google's official API. */
fun ProviderSetting.Google.isOfficialGoogleEndpoint(): Boolean =
    authType == GoogleAuthType.GEMINI_SUBSCRIPTION ||
        vertexAI ||
        baseUrl.toHttpUrlOrNull()?.host == "generativelanguage.googleapis.com"

/** Returns only levels represented by this app that the official model accepts. */
fun officialGoogleReasoningLevels(modelId: String): List<ReasoningLevel>? = when {
    ModelRegistry.GEMINI_4.match(modelId) -> buildList {
        add(ReasoningLevel.AUTO)
        add(ReasoningLevel.LOW)
        add(ReasoningLevel.MEDIUM)
        add(ReasoningLevel.HIGH)
        if (ModelRegistry.GEMINI_4_XHIGH.match(modelId)) add(ReasoningLevel.XHIGH)
    }

    ModelRegistry.GEMINI_3_PRO_IMAGE.match(modelId) ||
        ModelRegistry.GEMINI_3_1_FLASH_IMAGE.match(modelId) -> listOf(
        ReasoningLevel.AUTO,
        ReasoningLevel.HIGH,
    )

    ModelRegistry.GEMINI_3_1_PRO_PREVIEW.match(modelId) ||
        ModelRegistry.GEMINI_3_1_PRO_PREVIEW_CUSTOMTOOLS.match(modelId) -> listOf(
        ReasoningLevel.AUTO,
        ReasoningLevel.LOW,
        ReasoningLevel.MEDIUM,
        ReasoningLevel.HIGH,
    )

    ModelRegistry.GEMINI_3_PRO.match(modelId) -> listOf(
        ReasoningLevel.AUTO,
        ReasoningLevel.LOW,
        ReasoningLevel.HIGH,
    )

    ModelRegistry.GEMINI_3_SERIES.match(modelId) -> listOf(
        ReasoningLevel.AUTO,
        ReasoningLevel.LOW,
        ReasoningLevel.MEDIUM,
        ReasoningLevel.HIGH,
    )

    ModelRegistry.GEMINI_2_5_PRO.match(modelId) -> listOf(
        ReasoningLevel.AUTO,
        ReasoningLevel.LOW,
        ReasoningLevel.MEDIUM,
        ReasoningLevel.HIGH,
    )

    ModelRegistry.GEMINI_2_5_FLASH.match(modelId) -> if (modelId.contains("lite", ignoreCase = true)) {
        listOf(ReasoningLevel.AUTO, ReasoningLevel.LOW, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH)
    } else {
        listOf(ReasoningLevel.AUTO, ReasoningLevel.OFF, ReasoningLevel.LOW, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH)
    }

    else -> null
}

/** Keeps legacy saved settings consistent with the level the official endpoint will receive. */
fun normalizeOfficialGoogleReasoningLevel(modelId: String, selected: ReasoningLevel): ReasoningLevel {
    val supported = officialGoogleReasoningLevels(modelId) ?: return selected
    if (selected in supported) return selected
    return when (selected) {
        ReasoningLevel.OFF -> supported.firstOrNull { it == ReasoningLevel.LOW }
            ?: supported.firstOrNull { it != ReasoningLevel.AUTO }
            ?: ReasoningLevel.AUTO
        ReasoningLevel.XHIGH -> supported.firstOrNull { it == ReasoningLevel.HIGH }
            ?: supported.lastOrNull { it != ReasoningLevel.AUTO }
            ?: ReasoningLevel.AUTO
        ReasoningLevel.AUTO -> ReasoningLevel.AUTO
        else -> supported.firstOrNull { it == ReasoningLevel.LOW }
            ?: supported.firstOrNull { it != ReasoningLevel.AUTO }
            ?: ReasoningLevel.AUTO
    }
}
