package me.rerere.rikkahub.data.voice

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.util.HttpException
import me.rerere.ai.ui.ChatVoiceAudioSegment
import me.rerere.ai.ui.ChatVoiceReplySegment
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.tts.provider.TTSProviderErrorCode
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderKind
import me.rerere.tts.provider.TTSResponseParsingException
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isElevenLabsV4Family
import java.net.ConnectException
import java.net.SocketException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatVoiceReplyTest {
    @Test
    fun stripsTranscriptAcrossSegmentsBeforePaceAndTranslationParsing() {
        val saved = mutableListOf<String>()
        val parsed = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[
                {"type":"text","text":"<voice_transcript>听感：轻柔</voice_transcript>"},
                {"type":"text","text":"说明<voice_transcript>原话："},
                {"type":"voice","text":"你好</voice_transcript>[pace:slow]Hello!","translation":" 你好！ "},
                {"type":"voice","text":"Bye","translation":false}
            ]}"""
        )) { saved += it })
        assertEquals(listOf("听感：轻柔\n原话：你好"), saved)
        assertEquals(listOf("说明", "Hello!", "Bye"), parsed.segments.map { it.text })
        assertTrue(parsed.transcriptStripped)
        val voice = parsed.segments[1]
        assertEquals("slow", voice.pace)
        assertEquals("你好！", voice.translation)
        assertTrue(voice.hasInlineTranslation)
        assertFalse(parsed.segments.last().hasInlineTranslation)
        assertNull(parsed.segments.last().translation)
        val restored = Json.decodeFromString(ChatVoiceReplySegment.serializer(),
            Json.encodeToString(ChatVoiceReplySegment.serializer(), voice))
        assertEquals(voice, restored)
        val edited = UIMessage.assistant("").withChatVoiceReply(parsed)
            .withEditedChatVoiceReplySegments(listOf(voice.copy(text = "Changed")))
        val changed = requireNotNull(edited.chatVoiceReply()).segments.single()
        assertNull(changed.translation)
        assertFalse(changed.hasInlineTranslation)
    }

    @Test
    fun draftHidesUnfinishedTranscriptWithoutSavingIt() {
        val tool = UIMessagePart.Tool(
            toolCallId = "draft",
            toolName = CHAT_VOICE_REPLY_TOOL_NAME,
            input = """{"segments":[{"type":"voice","text":"Hello<voice_transcript>unfinished"}]}""",
        )
        val draft = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
            .chatVoiceReplyDraft { error("Incomplete transcript must not be saved") }
        assertEquals("Hello", draft?.plainText)
    }

    @Test
    fun voicePaceSurvivesSerializationAndAppliesToEveryAudioChunk() {
        val reply = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[
                {"type":"text","text":"[pace:slow]说明","pace":"fast"},
                {"type":"voice","text":"[pace:fast][softly]第一句","pace":0.75},
                {"type":"voice","text":"第二句","pace":"1.35"},
                {"type":"voice","text":"[pace:slow]第三句"},
                {"type":"voice","text":"[softly]第四句","pace":"normal"}
            ]}"""
        )))
        val message = UIMessage.assistant("[pace:fast]前言")
        val prepared = message.withChatVoiceReply(reply)
        val segments = requireNotNull(prepared.chatVoiceReply()).segments
        assertEquals(listOf(null, null, "0.75", "1.35", "slow", "normal"), segments.map { it.pace })
        assertEquals(listOf("前言", "说明", "[softly]第一句"), segments.take(3).map { it.text })
        assertFalse("pace" in prepared.toText())
        assertFalse("pace" in message.withChatVoiceReplyPlainText(reply).toText())
        val audio = ChatVoiceAudioSegment("第一句", "file:///voice.mp3", "MP3")
        val voice = segments[2].copy(audioSegments = listOf(audio, audio))
        val serialized = Json.encodeToString(ChatVoiceReplySegment.serializer(), voice)
        val restored = Json.decodeFromString(ChatVoiceReplySegment.serializer(), serialized)
        val sources = restored.cachedVoiceSources()
        assertEquals(2, sources.size)
        sources.forEach { assertEquals(0.8415f, requireNotNull(it.playbackSpeed), 0.001f) }
        assertTrue(segments.first().copy(audioSegments = listOf(audio)).cachedVoiceSources().isEmpty())
        assertEquals(1f, segments.last().copy(audioSegments = listOf(audio)).cachedVoiceSources().single().playbackSpeed)
    }

    @Test
    fun invalidPaceIsIgnoredAndLegacySegmentsStillPlay() {
        val reply = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"voice","text":"你好","pace":1.36},{"type":"voice","text":"在吗","pace":false}]}"""
        )))
        assertTrue(reply.segments.all { it.pace == null })
        val legacy = Json.decodeFromString(ChatVoiceReplySegment.serializer(), """{"type":"VOICE","text":"[pace:1.2]你好"}""")
        assertNull(legacy.pace)
        val audio = ChatVoiceAudioSegment("你好", "file:///voice.mp3", "MP3")
        val source = legacy.copy(audioSegments = listOf(audio)).cachedVoiceSources().single()
        assertEquals(1.1156f, requireNotNull(source.playbackSpeed), 0.001f)
    }

    @Test
    fun missingMiniMaxVoiceKeepsChineseMessageAndCodeAfterToolRoundTrip() {
        val failure = TTSProviderException(TTSProviderKind.MINIMAX,
            providerCode = TTSProviderErrorCode.VOICE_NOT_FOUND, upstreamCode = "2054")
        val error = classifyChatVoiceReplyError(IOException("wrapped", failure))
        assertEquals(ChatVoiceReplyErrorCode.MISSING_VOICE, error.code)
        val tool = UIMessagePart.Tool(
            toolCallId = "missing-voice", toolName = CHAT_VOICE_REPLY_TOOL_NAME, input = "{}",
            output = listOf(UIMessagePart.Text(encodeChatVoiceReplyError(error))),
        )
        val message = requireNotNull(tool.chatVoiceReplyError()).userMessage()
        assertTrue("2054" in message && "音色不存在" in message)
        val other = classifyChatVoiceReplyError(TTSProviderException(TTSProviderKind.QWEN, upstreamCode = "9988"))
        assertEquals(ChatVoiceReplyErrorCode.PROVIDER_ERROR, other.code)
        assertTrue("9988" in other.userMessage())
    }


    @Test
    fun parsesMixedVoiceAndTextToolArgumentsInOrder() {
        val parsed = requireNotNull(
            parseChatVoiceReplyArguments(Json.parseToJsonElement("""
                {"segments":[
                  {"type":"text","text":"先看说明"},
                  {"type":"voice","text":"我陪你试试。"},
                  {"type":"text","text":"接着检查配置"},
                  {"type":"voice","text":"我等你。"}
                ]}
            """))
        )

        assertEquals(
            listOf(
                ChatVoiceReplySegmentType.TEXT,
                ChatVoiceReplySegmentType.VOICE,
                ChatVoiceReplySegmentType.TEXT,
                ChatVoiceReplySegmentType.VOICE,
            ),
            parsed.segments.map { it.type },
        )
        assertEquals(listOf("先看说明", "我陪你试试。", "接着检查配置", "我等你。"), parsed.segments.map { it.text })
    }

    @Test
    fun keepsInlineTagsInVoiceBubbleButHidesThemFromMainReplyText() {
        val parsed = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement("""
            {"segments":[
              {"type":"voice","text":"[softly, affectionate]我想你。"},
              {"type":"text","text":"普通说明 [literal]"}
            ]}
        """)))
        val materialized = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()).withChatVoiceReply(parsed)

        assertEquals("[softly, affectionate]我想你。", parsed.segments.first().text)
        assertEquals("我想你。\n\n普通说明 [literal]", parsed.plainText)
        assertEquals("[softly, affectionate]我想你。", materialized.chatVoiceReply()?.segments?.first()?.text)
        assertFalse(materialized.toText().contains("[softly, affectionate]"))
    }

    @Test
    fun supportsOneWholeVoiceSegmentAndRejectsTextOnlyArguments() {
        val wholeVoice = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"voice","text":"第一句。第二句！第三句？"}]}"""
        )))
        assertEquals(ChatVoiceReplySegmentType.VOICE, wholeVoice.segments.single().type)
        assertNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"text","text":"普通回复"}]}"""
        )))
    }

    @Test
    fun sendsThreeSentenceMiniMaxVoiceSegmentAsOneRequestChunk() {
        val text = "第一句。第二句！第三句？"
        assertEquals(listOf(text), miniMaxChatVoiceReplyChunks(text).map { it.text })
    }

    @Test
    fun sendsElevenLabsV4VoiceSegmentAsOneRequestWithinModelLimit() {
        val text = "第一句。第二句！第三句？"
        assertEquals(listOf(text), elevenLabsV4ChatVoiceReplyChunks(text).map { it.text })
        assertTrue(TTSProviderSetting.ElevenLabs(model = "eleven_v4_turbo").isElevenLabsV4Family())
        val atLimit = text.padEnd(10_000, '字')
        assertEquals(atLimit, elevenLabsV4ChatVoiceReplyChunks(atLimit).single().text)
    }

    @Test
    fun splitsElevenLabsV4VoiceOnlyWhenTheSingleRequestLimitIsExceeded() {
        val sentence = "字".repeat(8_999) + "。"
        val text = sentence + "词".repeat(9_999) + "😀"
        val chunks = elevenLabsV4ChatVoiceReplyChunks(text)

        assertEquals(listOf(sentence, "词".repeat(9_999), "😀"), chunks.map { it.text })
        assertTrue(chunks.all { it.text.length <= 10_000 })
        assertEquals(text, chunks.joinToString("") { it.text })
    }

    @Test
    fun splitsMiniMaxVoiceOnlyWhenTheSingleRequestLimitIsExceeded() {
        val text = "这是一段很长的语音。".repeat(1_100)
        val chunks = miniMaxChatVoiceReplyChunks(text)

        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.text.length < 10_000 })
        assertEquals(text, chunks.joinToString("") { it.text })
    }

    @Test
    fun rejectsMissingOrInvalidToolArguments() {
        assertNull(parseChatVoiceReplyArguments(Json.parseToJsonElement("{}")))
        assertNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"voice","text":""}]}"""
        )))
    }

    @Test
    fun plainTextReplyNeedsNoVoiceTool() {
        val message = UIMessage.assistant("这是普通文字回复")
        assertNull(message.chatVoiceReplyDraft())
        assertNull(findChatVoiceReplyMaterializationTarget(listOf(message), emptySet()))
    }

    @Test
    fun materializationKeepsReadableTextAndOrderedSegments() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("模型流式前缀一"), UIMessagePart.Text("模型流式前缀二")),
        )
        val parsed = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"voice","text":"我好想你"},{"type":"text","text":"你刚刚没听见吧"}]}"""
        )))
        val materialized = message.withChatVoiceReply(parsed)

        assertEquals("模型流式前缀一\n\n模型流式前缀二\n\n我好想你\n\n你刚刚没听见吧", materialized.toText())
        assertEquals(3, materialized.chatVoiceReply()?.segments?.size)
        assertEquals("模型流式前缀一\n\n模型流式前缀二", materialized.chatVoiceReply()?.segments?.first()?.text)
    }

    @Test
    fun mapsVoiceAudioToSegmentsAfterExistingText() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("已有流式回复")),
        )
        val parsed = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"text","text":"说明"},{"type":"voice","text":"语音内容"}]}"""
        )))
        val prepared = message.withChatVoiceReply(parsed)
        val voiceSegments = prepared.chatVoiceReplyVoiceSegments()

        assertEquals(listOf(2 to ChatVoiceReplySegment(ChatVoiceReplySegmentType.VOICE, "语音内容")), voiceSegments)

        val audio = ChatVoiceAudioSegment(
            text = "语音内容",
            audioUri = "file:///voice.mp3",
            format = "MP3",
            sampleRate = 24_000,
        )
        val materialized = voiceSegments.fold(prepared) { current, (index, segment) ->
            current.expandChatVoiceReplySegment(
                segmentIndex = index,
                replacements = listOf(segment.copy(audioSegments = listOf(audio))),
            )
        }
        val finalSegments = requireNotNull(materialized.chatVoiceReply()).segments

        assertEquals(
            listOf(ChatVoiceReplySegmentType.TEXT, ChatVoiceReplySegmentType.TEXT, ChatVoiceReplySegmentType.VOICE),
            finalSegments.map { it.type },
        )
        assertEquals(1, finalSegments.count { it.type == ChatVoiceReplySegmentType.VOICE })
        assertEquals(1, finalSegments.single { it.type == ChatVoiceReplySegmentType.VOICE }.audioSegments.size)
    }

    @Test
    fun findsReplyInExecutedToolArguments() {
        val existingMessage = UIMessage.user("请发一条语音")
        val toolReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-1",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"我好想你"},{"type":"text","text":"你刚刚没听见吧"}]}""",
                    output = listOf(UIMessagePart.Text(CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT)),
                ),
            ),
        )

        val target = findChatVoiceReplyMaterializationTarget(
            messages = listOf(existingMessage, toolReply),
            generationBaseMessageIds = setOf(existingMessage.id),
        )

        assertEquals(toolReply.id, target?.replyMessage?.id)
        assertEquals(
            listOf(ChatVoiceReplySegmentType.VOICE, ChatVoiceReplySegmentType.TEXT),
            target?.parsedReply?.segments?.map { it.type },
        )
    }

    @Test
    fun materializesToolSegmentsOnTheFinalVisibleAssistantMessage() {
        val existingMessage = UIMessage.user("请发一条语音")
        val firstToolReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-first",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"第一次流式输出"}]}""",
                    output = listOf(UIMessagePart.Text("done")),
                ),
            ),
        )
        val finalReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("额外普通文本")),
        )

        val target = findChatVoiceReplyMaterializationTarget(
            messages = listOf(existingMessage, firstToolReply, finalReply),
            generationBaseMessageIds = setOf(existingMessage.id),
        )

        assertEquals(finalReply.id, target?.replyMessage?.id)
        assertEquals(listOf("第一次流式输出"), target?.parsedReply?.segments?.map { it.text })
    }

    @Test
    fun doesNotTreatFollowingPlainTextAsMissingVoiceArguments() {
        val existingMessage = UIMessage.user("请发一条语音")
        val toolReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-fallback",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = "{}",
                    output = listOf(UIMessagePart.Text(CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT)),
                )
            ),
        )
        val plainReply = UIMessage.assistant("这是普通回复")

        val target = findChatVoiceReplyMaterializationTarget(
            messages = listOf(existingMessage, toolReply, plainReply),
            generationBaseMessageIds = setOf(existingMessage.id),
        )

        assertNull(target)
    }

    @Test
    fun ignoresAnExecutedVoiceToolAlreadyPresentBeforeGeneration() {
        val existingMessage = UIMessage.user("请继续聊天")
        val oldToolReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-old",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = "{}",
                    output = listOf(UIMessagePart.Text("done")),
                ),
            ),
        )
        val ordinaryReply = UIMessage.assistant("这是本轮普通文字回复")

        val target = findChatVoiceReplyMaterializationTarget(
            messages = listOf(existingMessage, oldToolReply, ordinaryReply),
            generationBaseMessageIds = setOf(existingMessage.id, oldToolReply.id),
        )

        assertNull(target)
    }

    @Test
    fun readsToolArgumentsInsteadOfSurroundingTextParts() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("流式前缀"),
                UIMessagePart.Tool(
                    toolCallId = "voice-repeat",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"最终内容"},{"type":"text","text":"补充内容"}]}""",
                    output = listOf(UIMessagePart.Text("done")),
                ),
                UIMessagePart.Text("后续流式文本"),
            ),
        )

        assertEquals(
            listOf("最终内容", "补充内容"),
            message.chatVoiceReplyDraft()?.segments?.map { it.text },
        )
    }

    @Test
    fun reportsSpecificProviderAndServiceErrors() {
        assertEquals(
            ChatVoiceReplyErrorCode.MISSING_API_KEY,
            TTSProviderSetting.OpenAI(apiKey = "").configurationError()?.code,
        )
        assertEquals(
            ChatVoiceReplyErrorCode.BALANCE,
            classifyChatVoiceReplyError(HttpException("opaque", statusCode = 402)).code,
        )
        assertEquals(
            "未配置语音模型 API Key，请先填写 API Key。",
            ChatVoiceReplyError(ChatVoiceReplyErrorCode.MISSING_API_KEY).userMessage(),
        )
        assertEquals(ChatVoiceReplyErrorCode.AUTHENTICATION, classifyChatVoiceReplyError(HttpException("opaque", 401)).code)
        assertEquals(ChatVoiceReplyErrorCode.PERMISSION, classifyChatVoiceReplyError(HttpException("opaque", 403)).code)
        assertEquals(ChatVoiceReplyErrorCode.RESOURCE_NOT_FOUND, classifyChatVoiceReplyError(HttpException("model not found", 404)).code)
        assertEquals(ChatVoiceReplyErrorCode.RATE_LIMIT, classifyChatVoiceReplyError(HttpException("quota", 429)).code)
        val providerRateLimit = classifyChatVoiceReplyError(
            TTSProviderException(
                TTSProviderKind.MINIMAX,
                providerCode = TTSProviderErrorCode.RATE_LIMITED,
            ),
        )
        assertEquals(ChatVoiceReplyErrorCode.RATE_LIMIT, providerRateLimit.code)
        assertTrue(providerRateLimit.userMessage().contains("限制了请求频率或额度"))
        assertTrue(!providerRateLimit.userMessage().contains("HTTP 429"))
        assertEquals(ChatVoiceReplyErrorCode.SERVER_ERROR, classifyChatVoiceReplyError(HttpException("opaque", 503)).code)
        assertEquals(ChatVoiceReplyErrorCode.REQUEST_TOO_LARGE, classifyChatVoiceReplyError(HttpException("opaque", 413)).code)
        assertEquals(
            ChatVoiceReplyErrorCode.BALANCE,
            classifyChatVoiceReplyError(
                TTSProviderException(
                    TTSProviderKind.OPENAI_COMPATIBLE,
                    statusCode = 401,
                    providerCode = TTSProviderErrorCode.PAYMENT_ISSUE,
                ),
            ).code,
        )
        assertEquals(
            ChatVoiceReplyErrorCode.MODEL_UNAVAILABLE,
            classifyChatVoiceReplyError(
                TTSProviderException(
                    TTSProviderKind.ELEVENLABS,
                    providerCode = TTSProviderErrorCode.MODEL_NOT_FOUND,
                ),
            ).code,
        )
        assertEquals(
            ChatVoiceReplyErrorCode.RESPONSE_PARSING,
            classifyChatVoiceReplyError(TTSResponseParsingException(TTSProviderKind.GEMINI)).code,
        )
        assertTrue(ChatVoiceReplyError(ChatVoiceReplyErrorCode.REQUEST_TOO_LARGE).userMessage().contains("内容过大"))
        assertTrue(ChatVoiceReplyError(ChatVoiceReplyErrorCode.RESPONSE_PARSING).userMessage().contains("响应解析失败"))
        assertEquals(
            ChatVoiceReplyErrorCode.EMPTY_TEXT,
            classifyChatVoiceReplyError(ChatVoiceReplyGenerationException(ChatVoiceReplyErrorCode.EMPTY_TEXT)).code,
        )
        assertEquals(ChatVoiceReplyErrorCode.UNKNOWN, classifyChatVoiceReplyError(IllegalStateException("operation timeout")).code)
        assertEquals(ChatVoiceReplyErrorCode.UNKNOWN, classifyChatVoiceReplyError(IOException("connection closed")).code)
        assertEquals(ChatVoiceReplyErrorCode.UNKNOWN, classifyChatVoiceReplyError(IOException("401 unauthorized rate limit")).code)
        assertEquals(ChatVoiceReplyErrorCode.UNKNOWN, classifyChatVoiceReplyError(IOException("404 model not found")).code)
        assertEquals(ChatVoiceReplyErrorCode.UNKNOWN, classifyChatVoiceReplyError(IOException("HTTP 503")).code)
        assertEquals(ChatVoiceReplyErrorCode.TIMEOUT, classifyChatVoiceReplyError(SocketTimeoutException("read timed out")).code)
        assertEquals(ChatVoiceReplyErrorCode.NETWORK, classifyChatVoiceReplyError(ConnectException("refused")).code)
        assertTrue(classifyChatVoiceReplyError(SocketException("connection reset")).userMessage().contains("连接中断，具体阶段无法确认"))
        assertEquals(ChatVoiceReplyErrorCode.NETWORK, classifyChatVoiceReplyError(SSLException("certificate rejected")).code)
        assertTrue(ChatVoiceReplyError(ChatVoiceReplyErrorCode.AUDIO_STORAGE).userMessage().contains("保存到本地失败"))
        assertTrue(ChatVoiceReplyError(ChatVoiceReplyErrorCode.UNKNOWN).userMessage().contains("无法确认"))
    }

    @Test
    fun hidesToolReplyUntilVoiceReplyIsMaterialized() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-2",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"先隐藏这段语音正文"}]}""",
                    output = listOf(UIMessagePart.Text("done")),
                ),
            ),
        )

        assertTrue(message.hasPendingChatVoiceReply())
        val parsed = requireNotNull(message.chatVoiceReplyDraft())
        assertFalse(message.withChatVoiceReply(parsed).hasPendingChatVoiceReply())
    }

    @Test
    fun failedVoiceToolRetainsReadableReplyFromArguments() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-error",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = """{"segments":[{"type":"voice","text":"我好想你"},{"type":"text","text":"但这句话仍然要显示"}]}""",
                    output = listOf(UIMessagePart.Text("rikkahub.chat_voice_reply.error:BALANCE")),
                ),
            ),
        )
        val parsed = requireNotNull(message.chatVoiceReplyDraft())

        assertEquals(
            ChatVoiceReplyErrorCode.BALANCE,
            message.parts.filterIsInstance<UIMessagePart.Tool>().single().chatVoiceReplyError()?.code,
        )
        val fallback = message
            .withChatVoiceReplyPlainText(parsed)
            .withChatVoiceReplyToolError(ChatVoiceReplyError(ChatVoiceReplyErrorCode.BALANCE))

        assertEquals("\n我好想你\n\n但这句话仍然要显示", fallback.toText())
        assertTrue(fallback.chatVoiceReply() == null)
        assertFalse(fallback.hasPendingChatVoiceReply())
        assertEquals(
            ChatVoiceReplyErrorCode.BALANCE,
            fallback.parts.filterIsInstance<UIMessagePart.Tool>().single().chatVoiceReplyError()?.code,
        )
    }

    @Test
    fun legacyVoiceToolFreeTextDoesNotGuessProviderFailureCause() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "voice-legacy-error",
                    toolName = CHAT_VOICE_REPLY_TOOL_NAME,
                    input = "{}",
                    output = listOf(UIMessagePart.Text("""{"error":"TTS request failed: 401 unauthorized"}""")),
                ),
            ),
        )

        assertEquals(
            ChatVoiceReplyErrorCode.UNKNOWN,
            message.parts.filterIsInstance<UIMessagePart.Tool>().single().chatVoiceReplyError()?.code,
        )
    }

    @Test
    fun splitsVoiceReplyAtCallStyleSentenceBoundaries() {
        assertEquals(
            listOf("第一句。", "第二句！", "第三句？", "最后一句"),
            splitVoiceCallAudioTaggingSegments("第一句。第二句！第三句？最后一句"),
        )
    }

    @Test
    fun deduplicatesSurroundingTextThatRepeatsVoiceReplyContent() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("你好呀！今天过得怎么样？")),
        )
        val parsed = requireNotNull(parseChatVoiceReplyArguments(Json.parseToJsonElement(
            """{"segments":[{"type":"voice","text":"[softly] 你好呀，今天过得怎么样？"}]}"""
        )))

        val materialized = message.withChatVoiceReply(parsed)

        assertEquals(1, materialized.chatVoiceReply()?.segments?.size)
        assertEquals(ChatVoiceReplySegmentType.VOICE, materialized.chatVoiceReply()?.segments?.single()?.type)
        assertEquals("你好呀，今天过得怎么样？", materialized.toText())
    }
}
