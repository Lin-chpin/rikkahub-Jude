package me.rerere.ai.registry

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelAbility

fun interface ModelData<T> {
    fun getData(modelId: String): T
}

object ModelRegistry {
    private val TEXT_EMBEDDING_MODEL_IDS = setOf(
        "bge-m3",
        "qwen3-embedding-0.6b", "qwen3-embedding-4b", "qwen3-embedding-8b",
        "qwen3.7-text-embedding", "qwen3.7-text-embedding-flash",
        "text-embedding-ada-002", "text-embedding-3-small", "text-embedding-3-large",
        "text-embedding-v1", "text-embedding-v2", "text-embedding-v3", "text-embedding-v4",
    )

    fun isTextEmbeddingModel(modelId: String): Boolean =
        modelId.substringAfterLast('/').lowercase() in TEXT_EMBEDDING_MODEL_IDS

    private val GEMINI_IMAGE_MODEL_IDS = setOf(
        "gemini-2.5-flash-image",
        "gemini-2.5-flash-image-preview",
        "gemini-3-pro-image",
        "gemini-3-pro-image-preview",
        "gemini-3.1-flash-image",
        "gemini-3.1-flash-image-preview",
        "gemini-3.1-flash-lite-image",
        "gemini-nano-banana-2.1",
    )

    fun isGoogleImageGenerationModel(modelId: String): Boolean =
        modelId.lowercase() in GEMINI_IMAGE_MODEL_IDS || modelId.startsWith("imagen-", ignoreCase = true)

    private val GPT_IMAGE_MODEL_ID = Regex("gpt-image-\\d+(?:\\.\\d+)?(?:-(?:mini|sunburst|flare))?(?:-\\d{4}-\\d{2}-\\d{2})?")

    fun isOpenAIImageGenerationModel(modelId: String): Boolean {
        val normalizedId = modelId.substringAfterLast('/').lowercase()
        return GPT_IMAGE_MODEL_ID.matches(normalizedId) ||
            normalizedId in listOf("chatgpt-image-latest", "dall-e-2", "dall-e-3")
    }

    // Responses image generation is a built-in tool on documented mainline models, not a standalone model.
    private val OPENAI_RESPONSES_IMAGE_GENERATION_MODEL_IDS = setOf(
        "chat-latest",
        "gpt-5.2",
        "gpt-5.2-pro",
        "gpt-5.4",
        "gpt-5.4-mini",
        "gpt-5.4-pro",
        "gpt-5.5",
        "gpt-5.5-pro",
        "gpt-5.6-cyber",
        "gpt-5.6-luna",
        "gpt-5.6-sol",
        "gpt-5.6-terra",
        "gpt-6-astra",
        "gpt-6-cyber",
        "gpt-6-luna",
        "gpt-6-sol",
        "gpt-6.1-sol",
        "gpt-6.1-terra",
        "gpt-6.2-astra",
        "gpt-6.2-sol",
    )

    private val GPT4O = defineModel {
        tokens("gpt", "4", "o")
        visionInput()
        toolAbility()
    }

    private val GPT_4_1 = defineModel {
        tokens("gpt", "4", "1")
        visionInput()
        toolAbility()
    }

    val OPENAI_O_MODELS = defineModel {
        tokens(tokenRegex("^o$"), tokenRegex("^\\d+$"))
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_OSS = defineModel {
        tokens("gpt", "oss")
        toolReasoningAbility()
    }

    val GPT_5 = defineModel {
        tokens("gpt", "5")
        notTokens("gpt", "5", ".")
        notTokens("gpt", "5", "chat")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_1 = defineModel {
        tokens("gpt", "5", "1")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_2 = defineModel {
        tokens("gpt", "5", "2")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_3 = defineModel {
        tokens("gpt", "5", "3")
        visionInput()
        toolAbility()
    }

    private val GPT_5_4 = defineModel {
        tokens("gpt", "5", "4")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_4_MINI = defineModel {
        tokens("gpt", "5", "4", "mini")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_4_NANO = defineModel {
        tokens("gpt", "5", "4", "nano")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_5 = defineModel {
        tokens("gpt", "5", "5")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_6_TERRA = defineModel {
        exact("gpt-5.6-Terra")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_6_LUNA = defineModel {
        exact("gpt-5.6-Luna")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_6_SOL = defineModel {
        exact("gpt-5.6-Sol")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_5_6_CYBER = defineModel {
        exact("gpt-5.6-cyber")
        visionInput()
        toolReasoningAbility()
    }

    private val CHAT_LATEST = defineModel {
        exact("chat-latest")
        visionInput()
        toolReasoningAbility()
    }

    private val GPT_6 = defineModel {
        tokens("gpt", "6")
        notTokens("gpt", "5")
        visionInput()
        toolReasoningAbility()
    }

    private val GEMINI_20_FLASH = defineModel {
        tokens("gemini", "2", "0", "flash")
        visionInput()
        toolAbility()
    }

    val GEMINI_2_5_FLASH = defineModel {
        tokens("gemini", "2", "5", "flash")
        notTokens("image")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_2_5_PRO = defineModel {
        tokens("gemini", "2", "5", "pro")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_4 = defineModel {
        tokens("gemini", "4")
        reasoningAbility()
    }

    val GEMINI_4_XHIGH = defineGroup {
        add(
            defineModel { tokens("gemini", "4", "neon") },
            defineModel { tokens("gemini", "4", "hydrogen") },
        )
    }

    val GEMINI_2_5_IMAGE = defineModel {
        tokens("gemini", "2", "5", "flash", "image")
        visionInput()
        imageOutput()
    }

    val GEMINI_3_PRO_IMAGE = defineModel {
        tokens("gemini", "3", "pro", "image")
        visionInput()
        imageOutput()
        reasoningAbility()
    }

    val GEMINI_NANO_BANANA = defineModel {
        tokens("nano", "banana")
        visionInput()
        imageOutput()
    }

    val GEMINI_3_PRO = defineModel {
        tokens("gemini", "3", "pro")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_FLASH = defineModel {
        tokens("gemini", "3", "flash")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_7_FLASH = defineModel {
        tokens("gemini", "3", "7", "flash")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_6_FLASH = defineModel {
        tokens("gemini", "3", "6", "flash")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_1_PRO_PREVIEW = defineModel {
        tokens("gemini", "3", "1", "pro", "preview")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_1_PRO_PREVIEW_CUSTOMTOOLS = defineModel {
        tokens("gemini", "3", "1", "pro", "preview", "customtools")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_1_FLASH_IMAGE = defineModel {
        tokens("gemini", "3", "1", "flash", "image")
        visionInput()
        imageOutput()
        reasoningAbility()
    }

    val GEMINI_3_5 = defineModel {
        tokens("gemini", "3", "5")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_3_8_FLASH = defineModel {
        tokens("gemini", "3", "8", "flash")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_FLASH_LATEST = defineModel {
        exact("gemini-flash-latest")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_PRO_LATEST = defineModel {
        exact("gemini-pro-latest")
        visionInput()
        toolReasoningAbility()
    }

    val GEMINI_LATEST = defineGroup {
        add(GEMINI_FLASH_LATEST, GEMINI_PRO_LATEST)
    }

    val GEMINI_3_SERIES = defineGroup {
        add(
            GEMINI_3_PRO,
            GEMINI_3_FLASH,
            GEMINI_3_1_PRO_PREVIEW,
            GEMINI_3_1_PRO_PREVIEW_CUSTOMTOOLS,
            GEMINI_3_5,
            GEMINI_3_6_FLASH,
            GEMINI_3_7_FLASH,
            GEMINI_3_8_FLASH,
        )
    }

    val GEMINI_SERIES = defineGroup {
        add(GEMINI_20_FLASH, GEMINI_2_5_FLASH, GEMINI_2_5_PRO, GEMINI_3_SERIES, GEMINI_4, GEMINI_LATEST)
    }

    private val CLAUDE_SONNET_3_5 = defineModel {
        tokens("claude", "3", "5", "sonnet")
        visionInput()
        toolReasoningAbility()
    }

    private val CLAUDE_SONNET_3_7 = defineModel {
        tokens("claude", "3", "7", "sonnet")
        visionInput()
        toolReasoningAbility()
    }

    private val CLAUDE_4 = defineModel {
        tokens("claude", "4")
        visionInput()
        toolReasoningAbility()
    }

    val CLAUDE_4_5 = defineModel {
        tokens("claude", "4", "5")
        visionInput()
        toolReasoningAbility()
    }

    private val CLAUDE_SONNET_4_6 = defineModel {
        tokens("claude", "sonnet", "4", "6")
        visionInput()
        toolReasoningAbility()
    }

    private val CLAUDE_OPUS_4_6 = defineModel {
        tokens("claude", "opus", "4", "6")
        visionInput()
        toolReasoningAbility()
    }

    private val CLAUDE_OPUS_4_7 = defineModel {
        tokens("claude", "opus", "4", "7")
        visionInput()
        toolReasoningAbility()
    }

    val CLAUDE_SERIES = defineGroup {
        add(CLAUDE_SONNET_3_5, CLAUDE_SONNET_3_7, CLAUDE_4, CLAUDE_4_5, CLAUDE_SONNET_4_6, CLAUDE_OPUS_4_6, CLAUDE_OPUS_4_7)
    }

    private val DEEPSEEK_V3_MODEL = defineModel {
        tokens("deepseek", "v", "3")
        toolAbility()
    }

    private val DEEPSEEK_CHAT = defineModel {
        tokens("deepseek", "chat")
        toolAbility()
    }

    private val DEEPSEEK_V3 = defineGroup {
        add(DEEPSEEK_V3_MODEL, DEEPSEEK_CHAT)
    }

    private val DEEPSEEK_R1_MODEL = defineModel {
        tokens("deepseek", "r", "1")
        toolReasoningAbility()
    }

    private val DEEPSEEK_REASONER = defineModel {
        tokens("deepseek", "reasoner")
        toolReasoningAbility()
    }

    private val DEEPSEEK_V4_FLASH = defineModel {
        tokens("deepseek", "v", "4", "flash")
        visionInput()
        toolReasoningAbility()
    }

    private val DEEPSEEK_V4_PRO = defineModel {
        tokens("deepseek", "v", "4", "pro")
        toolReasoningAbility()
    }

    private val DEEPSEEK_V4_OR_LATER = defineModel {
        tokens(
            tokenRegex("deepseek"),
            tokenRegex("v"),
            tokenRegex("(?:[4-9]|[1-9][0-9]+)")
        )
        toolReasoningAbility()
    }

    private val DEEPSEEK_FLASH = defineModel {
        tokens(tokenRegex("deepseek"), tokenRegex("flash"))
        visionInput()
        toolReasoningAbility()
    }

    val DEEPSEEK_RESPONSES = defineGroup {
        add(DEEPSEEK_V4_OR_LATER, DEEPSEEK_FLASH)
    }

    private val DEEPSEEK_R1 = defineGroup {
        add(DEEPSEEK_R1_MODEL, DEEPSEEK_REASONER)
    }

    private val DEEPSEEK_V3_1 = defineModel {
        tokens("deepseek", "v", "3", "1")
        toolReasoningAbility()
    }

    private val DEEPSEEK_V3_2 = defineModel {
        tokens("deepseek", "v", "3", "2")
        toolReasoningAbility()
    }

    private val QWEN_3 = defineModel {
        tokens("qwen", "3")
        toolReasoningAbility()
    }

    private val QWEN_3_5 = defineModel {
        tokens("qwen", "3", "5")
        visionInput()
        toolReasoningAbility()
    }

    private val QWEN_3_6 = defineModel {
        tokens("qwen", "3", "6")
        visionInput()
        toolReasoningAbility()
    }

    private val QWEN_3_7 = defineModel {
        tokens("qwen", "3", "7")
        visionInput()
        toolReasoningAbility()
    }

    private val DOUBAO_1_6 = defineModel {
        tokens("doubao", "1", "6")
        visionInput()
        toolReasoningAbility()
    }

    private val DOUBAO_1_8 = defineModel {
        tokens("doubao", "1", "8")
        visionInput()
        toolReasoningAbility()
    }

    private val GROK_4 = defineModel {
        tokens("grok", "4")
        visionInput()
        toolReasoningAbility()
    }

    private val KIMI_K2 = defineModel {
        tokens("kimi", "k", "2")
        toolReasoningAbility()
    }

    private val KIMI_K2_5 = defineModel {
        tokens("kimi", "k", "2", "5")
        visionInput()
        toolReasoningAbility()
    }

    private val KIMI_K2_6 = defineModel {
        tokens("kimi", "k", "2", "6")
        visionInput()
        toolReasoningAbility()
    }

    private val STEP_3 = defineModel {
        tokens("step", "3")
        visionInput()
        toolReasoningAbility()
    }

    private val INTERN_S1 = defineModel {
        tokens("intern", "s", "1")
        visionInput()
        toolReasoningAbility()
    }

    private val GLM_4_5 = defineModel {
        tokens("glm", "4", "5")
        toolReasoningAbility()
    }

    private val GLM_4_6 = defineModel {
        tokens("glm", "4", "6")
        toolReasoningAbility()
    }

    private val GLM_4_7 = defineModel {
        tokens("glm", "4", "7")
        toolReasoningAbility()
    }

    private val GLM_5 = defineModel {
        tokens("glm", "5")
        toolReasoningAbility()
    }

    private val GLM_5_1 = defineModel {
        tokens("glm", "5", "1")
        toolReasoningAbility()
    }

    private val MINIMAX_M2 = defineModel {
        tokens("minimax", "m", "2")
        toolReasoningAbility()
    }

    private val MINIMAX_M2_5 = defineModel {
        tokens("minimax", "m", "2", "5")
        toolReasoningAbility()
    }

    private val MINIMAX_M2_7 = defineModel {
        tokens("minimax", "m", "2", "7")
        toolReasoningAbility()
    }

    private val XIAOMI_MIMO_V2 = defineModel {
        tokens("mimo", "v", "2")
        toolReasoningAbility()
    }

    private val XIAOMI_MIMO_V2_PRO = defineModel {
        tokens("mimo", "v", "2", "pro")
        toolReasoningAbility()
    }

    private val XIAOMI_MIMO_V2_5 = defineModel {
        tokens("mimo", "v", "2", "5")
        visionInput()
        toolReasoningAbility()
    }

    private val XIAOMI_MIMO_V2_5_PRO = defineModel {
        tokens("mimo", "v", "2", "5", "pro")
        toolReasoningAbility()
    }

    val QWEN_MT = defineModel {
        tokens("qwen", "mt")
    }

    private val ALL_MODELS = listOf(
        GPT4O,
        GPT_4_1,
        OPENAI_O_MODELS,
        GPT_OSS,
        GPT_5,
        GPT_5_1,
        GPT_5_2,
        GPT_5_3,
        GPT_5_4,
        GPT_5_4_MINI,
        GPT_5_4_NANO,
        GPT_5_5,
        GPT_5_6_TERRA,
        GPT_5_6_LUNA,
        GPT_5_6_SOL,
        GPT_5_6_CYBER,
        CHAT_LATEST,
        GPT_6,
        GEMINI_20_FLASH,
        GEMINI_2_5_FLASH,
        GEMINI_2_5_PRO,
        GEMINI_4,
        GEMINI_2_5_IMAGE,
        GEMINI_3_PRO_IMAGE,
        GEMINI_NANO_BANANA,
        GEMINI_3_PRO,
        GEMINI_3_FLASH,
        GEMINI_3_1_PRO_PREVIEW,
        GEMINI_3_1_PRO_PREVIEW_CUSTOMTOOLS,
        GEMINI_3_1_FLASH_IMAGE,
        GEMINI_3_5,
        GEMINI_3_8_FLASH,
        GEMINI_FLASH_LATEST,
        GEMINI_PRO_LATEST,
        CLAUDE_SONNET_3_5,
        CLAUDE_SONNET_3_7,
        CLAUDE_4,
        CLAUDE_4_5,
        CLAUDE_SONNET_4_6,
        CLAUDE_OPUS_4_6,
        CLAUDE_OPUS_4_7,
        DEEPSEEK_V3_MODEL,
        DEEPSEEK_CHAT,
        DEEPSEEK_R1_MODEL,
        DEEPSEEK_REASONER,
        DEEPSEEK_V4_FLASH,
        DEEPSEEK_V4_PRO,
        DEEPSEEK_V4_OR_LATER,
        DEEPSEEK_FLASH,
        DEEPSEEK_V3_1,
        DEEPSEEK_V3_2,
        QWEN_3,
        QWEN_3_5,
        QWEN_3_6,
        QWEN_3_7,
        DOUBAO_1_6,
        DOUBAO_1_8,
        GROK_4,
        KIMI_K2,
        KIMI_K2_5,
        KIMI_K2_6,
        STEP_3,
        INTERN_S1,
        GLM_4_5,
        GLM_4_6,
        GLM_4_7,
        GLM_5,
        GLM_5_1,
        MINIMAX_M2,
        MINIMAX_M2_5,
        MINIMAX_M2_7,
        XIAOMI_MIMO_V2,
        XIAOMI_MIMO_V2_PRO,
        XIAOMI_MIMO_V2_5,
        XIAOMI_MIMO_V2_5_PRO,
        QWEN_MT
    )

    val MODEL_INPUT_MODALITIES = ModelData { modelId ->
        resolveModalities(modelId) { it.inputModalities }
    }

    val MODEL_OUTPUT_MODALITIES = ModelData { modelId ->
        resolveModalities(modelId) { it.outputModalities }
    }

    val MODEL_ABILITIES = ModelData { modelId ->
        val abilities = resolveModels(modelId)
            .flatMap { it.abilities }
            .toSet()
        buildList {
            if (ModelAbility.TOOL in abilities) add(ModelAbility.TOOL)
            if (ModelAbility.REASONING in abilities) add(ModelAbility.REASONING)
        }
    }

    val MODEL_BUILT_IN_TOOLS = ModelData { modelId ->
        if (modelId.lowercase() in OPENAI_RESPONSES_IMAGE_GENERATION_MODEL_IDS) {
            setOf(BuiltInTools.ImageGeneration)
        } else {
            emptySet()
        }
    }

    private val CONTEXT_MODEL_VENDOR_PREFIXES = setOf("openai", "google", "anthropic", "deepseek", "qwen")
    private val CONTEXT_MODEL_DATE_SUFFIX = Regex("-\\d{4}-\\d{2}-\\d{2}$")
    private val CONTEXT_GEMINI_MODEL = Regex(
        "gemini-(?:2(?:\\.\\d+)?|3(?:\\.\\d+)?)-(?:flash|pro)(?:-(?:lite|thinking|preview|experimental|exp|customtools|latest|\\d+))*"
    )
    private val CONTEXT_GPT_4_1_MODEL = Regex("gpt-4\\.1(?:-(?:mini|nano))?")
    private val CONTEXT_GPT_5_6_MODEL = Regex(
        "(?:gpt-5(?:\\.[1-5])?(?:-(?:mini|nano|pro|chat-latest|codex|codex-mini|codex-max))?|" +
            "gpt-5\\.6-(?:cyber|luna|sol|terra)|gpt-6(?:\\.[12])?(?:-(?:astra|cyber|luna|sol|terra))?)"
    )
    private val CONTEXT_CLAUDE_MODEL = Regex(
        "claude-(?:(?:3(?:[.-][57])?|4(?:[.-]\\d+)?)-(?:haiku|sonnet|opus)|" +
            "(?:haiku|sonnet|opus)-(?:3(?:[.-][57])?|4(?:[.-]\\d+)?))(?:-(?:latest|\\d{8}))?"
    )
    private val CONTEXT_GPT_4O_MODEL = Regex("(?:gpt-4o(?:-mini)?|chatgpt-4o-latest)")
    private val CONTEXT_OPENAI_O_MODEL = Regex("o[134](?:-(?:mini|preview|pro|deep-research))?")
    private val CONTEXT_DEEPSEEK_MODEL = Regex(
        "deepseek-(?:chat|reasoner|flash|r1(?:-0528)?|v[34](?:[.-]\\d+)?(?:-(?:flash|pro))?)"
    )
    private val CONTEXT_QWEN_MODEL = Regex(
        "qwen(?:2\\.5|3(?:\\.[567])?)(?:-(?:\\d+(?:\\.\\d+)?b|a\\d+b|instruct|thinking|coder|vl|omni|next|plus|turbo|max|fp8|awq|gptq|\\d{4}))*"
    )

    /** Product fallback budgets apply only to recognized model IDs; API metadata takes precedence. */
    fun resolveContextLength(modelId: String): Int? {
        val normalizedId = modelId.trim().lowercase()
        val unqualifiedId = if ('/' in normalizedId) {
            if (normalizedId.substringBefore('/') !in CONTEXT_MODEL_VENDOR_PREFIXES) return null
            normalizedId.substringAfter('/')
        } else normalizedId
        val id = unqualifiedId.replace(CONTEXT_MODEL_DATE_SUFFIX, "")
        return when {
            CONTEXT_GEMINI_MODEL.matches(id) || CONTEXT_GPT_4_1_MODEL.matches(id) -> 1_000_000
            CONTEXT_GPT_5_6_MODEL.matches(id) -> 256_000
            CONTEXT_CLAUDE_MODEL.matches(id) -> 200_000
            CONTEXT_GPT_4O_MODEL.matches(id) || CONTEXT_OPENAI_O_MODEL.matches(id) ||
                CONTEXT_DEEPSEEK_MODEL.matches(id) || CONTEXT_QWEN_MODEL.matches(id) -> 128_000
            else -> null
        }
    }

    private fun resolveModels(modelId: String): List<ModelDefinition> {
        var bestScore: Int? = null
        val matches = mutableListOf<ModelDefinition>()
        for (model in ALL_MODELS) {
            val score = model.matchScore(modelId) ?: continue
            when {
                bestScore == null || score > bestScore -> {
                    bestScore = score
                    matches.clear()
                    matches.add(model)
                }

                score == bestScore -> matches.add(model)
            }
        }
        return matches
    }

    private fun resolveModalities(
        modelId: String,
        selector: (ModelDefinition) -> Set<Modality>
    ): List<Modality> {
        val modalities = resolveModels(modelId)
            .flatMap { selector(it) }
            .toSet()
        return if (modalities.isEmpty()) {
            listOf(Modality.TEXT)
        } else {
            listOf(Modality.TEXT, Modality.IMAGE).filter { it in modalities }
        }
    }

    private fun ModelDefinitionBuilder.visionInput() {
        input(Modality.TEXT, Modality.IMAGE)
    }

    private fun ModelDefinitionBuilder.imageOutput() {
        output(Modality.TEXT, Modality.IMAGE)
    }

    private fun ModelDefinitionBuilder.toolAbility() {
        ability(ModelAbility.TOOL)
    }

    private fun ModelDefinitionBuilder.reasoningAbility() {
        ability(ModelAbility.REASONING)
    }

    private fun ModelDefinitionBuilder.toolReasoningAbility() {
        ability(ModelAbility.TOOL, ModelAbility.REASONING)
    }
}
