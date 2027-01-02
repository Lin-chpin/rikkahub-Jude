package me.rerere.rikkahub.data.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallAudioTaggingTest {
    @Test
    fun readsBothStoredFormatsAndStripsOnlyVoiceMetadata() {
        for (key in listOf("voiceCallAudioTags", "elevenLabsV3VoiceCall")) {
            val metadata = Json.parseToJsonElement(
                """{"$key":{"speechText":"[quietly] Welcome","displayText":"Welcome"},"unrelated":1}"""
            ).jsonObject
            val message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("Welcome", metadata = metadata)),
            )
            assertEquals("[quietly] Welcome", message.voiceCallSpeechTextOrPlainText())
            assertEquals("Welcome", message.voiceCallDisplayTextOrPlainText())
            val text = message.withoutVoiceCallAudioTagsForNormalContext().parts.single() as UIMessagePart.Text
            assertEquals(setOf("unrelated"), text.metadata?.keys)
        }
    }

    @Test
    fun enablesSharedTaggingOnlyForMiniMaxSpeechTwoPointEight() {
        assertEquals(
            VoiceCallAudioTagFormat.MINIMAX_SPEECH_2_8,
            TTSProviderSetting.MiniMax(model = "speech-2.8-turbo").voiceCallAudioTagFormatOrNull(),
        )
        assertEquals(
            null,
            TTSProviderSetting.MiniMax(model = "speech-2.6-turbo").voiceCallAudioTagFormatOrNull(),
        )
    }

    @Test
    fun enablesOptionalOnePassTagsForElevenLabsV4() {
        val provider = TTSProviderSetting.ElevenLabs(model = "eleven_v4", voiceWorldbook = "Use [laughs]")
        assertEquals(VoiceCallAudioTagFormat.ELEVEN_LABS_V4, provider.voiceCallAudioTagFormatOrNull())
        assertEquals(VoiceCallAudioTagMode.REALTIME_MODEL, VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(provider))
    }

    @Test
    fun usesPrimaryModelTagsForElevenLabsV3() {
        val provider = TTSProviderSetting.ElevenLabs(model = "eleven_v3", voiceWorldbook = "Use [laughs]")
        assertEquals(VoiceCallAudioTagFormat.ELEVEN_LABS_V3, provider.voiceCallAudioTagFormatOrNull())
        assertEquals(VoiceCallAudioTagMode.REALTIME_MODEL, VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(provider))
    }

    @Test
    fun enablesRealtimeCallTagsForElevenLabsV4Turbo() {
        val provider = TTSProviderSetting.ElevenLabs(model = "eleven_v4_turbo", voiceWorldbook = "Use [laughs]")
        assertEquals(VoiceCallAudioTagFormat.ELEVEN_LABS_V3, provider.voiceCallAudioTagFormatOrNull())
        assertEquals(VoiceCallAudioTagMode.REALTIME_MODEL, VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(provider))
    }

    @Test
    fun preservesMiniMaxSpeechTwoPointSixModelAndGlobalEmotionSetting() {
        val setting = TTSProviderSetting.MiniMax(
            model = "speech-2.6-hd",
            emotion = "calm",
        )

        assertEquals("speech-2.6-hd", setting.model)
        assertEquals("calm", setting.emotion)
    }

    @Test
    fun stripsKnownVoiceTagsFromNormalContextButPreservesOtherBrackets() {
        val historicalReply = UIMessage.assistant(
            "[quietly] Keep this private.\n" +
                "[speaking with a warm smile] Welcome back.\n" +
                "[project note] Preserve this label."
        )

        val normalContext = historicalReply.withoutVoiceCallAudioTagsForNormalContext()

        assertEquals(
            "Keep this private.\nWelcome back.\n[project note] Preserve this label.",
            normalContext.toText(),
        )
    }

    @Test
    fun preservesUserWrittenTagTextInNormalContext() {
        val userMessage = UIMessage.user("What does [quietly] mean?")

        val normalContext = userMessage.withoutVoiceCallAudioTagsForNormalContext()

        assertEquals("What does [quietly] mean?", normalContext.toText())
    }

    @Test
    fun omitsMaterializedVoiceTextInNormalContextWhileKeepingFallbackTextOnError() {
        val parsed = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"voice","text":"[softly] 晚上好。"}]}"""
        )))
        val succeededVoiceReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-ok",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"[softly] 晚上好。"}]}""",
                    output = listOf(UIMessagePart.Text(CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT)),
                ),
            ),
        ).withChatVoiceReply(parsed)

        val projectedOk = succeededVoiceReply.withoutVoiceCallAudioTagsForNormalContext()
        assertTrue(projectedOk.parts.none { it is UIMessagePart.Text })
        assertEquals(1, projectedOk.getTools().size)

        val failedVoiceReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-err",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"晚上好。"}]}""",
                    output = listOf(UIMessagePart.Text("done")),
                ),
            ),
        )
            .withChatVoiceReplyPlainText(parsed)
            .withChatVoiceReplyToolError(ChatVoiceReplyError(ChatVoiceReplyErrorCode.BALANCE))

        val projectedErr = failedVoiceReply.withoutVoiceCallAudioTagsForNormalContext()
        assertTrue(projectedErr.toText().contains("晚上好。"))
    }
}
