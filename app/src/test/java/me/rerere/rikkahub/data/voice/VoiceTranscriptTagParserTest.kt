package me.rerere.rikkahub.data.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTranscriptTagParserTest {
    @Test
    fun extractsCompletedLeadingTagAndStripsItFromVisibleText() {
        val raw = "<voice_transcript>\n听感：语气带点嗔怪、尾音上扬，背景安静\n原话：你没有听见我的声音吗？\n</voice_transcript>\n听见啦！"
        val result = extractVoiceTranscriptTag(raw)
        assertTrue(result.tagClosed)
        assertEquals("听感：语气带点嗔怪、尾音上扬，背景安静\n原话：你没有听见我的声音吗？", result.transcript)
        assertEquals("听见啦！", result.visibleText)
    }

    @Test
    fun hidesUnclosedLeadingTagDuringStreaming() {
        assertEquals("", stripVoiceTranscriptTagForDisplay("<voice_"))
        assertEquals("", stripVoiceTranscriptTagForDisplay("<voice_transcript>（轻笑）你好"))
        assertFalse(extractVoiceTranscriptTag("<voice_transcript>（轻笑）").tagClosed)
    }

    @Test
    fun passesThroughOrdinaryTextUnchanged() {
        val raw = "好的，我知道啦！"
        val result = extractVoiceTranscriptTag(raw)
        assertNull(result.transcript)
        assertFalse(result.tagClosed)
        assertEquals(raw, result.visibleText)
    }

    @Test
    fun formatsStructuredTranscriptWithoutLabelsAndWrapsSense() {
        val raw = "听感：疑惑、语速偏快\n原话：什么时间轴？"
        val formatted = formatVoiceTranscriptForDisplay(raw)
        assertEquals("（疑惑、语速偏快）", formatted.listeningSense)
        assertEquals("什么时间轴？", formatted.spokenText)
    }

    @Test
    fun formatsStructuredTranscriptWithoutDoubleWrappingParentheses() {
        val raw = "听感：（疑惑、语速偏快）\n原话：什么时间轴？"
        val formatted = formatVoiceTranscriptForDisplay(raw)
        assertEquals("（疑惑、语速偏快）", formatted.listeningSense)
        assertEquals("什么时间轴？", formatted.spokenText)
    }

    @Test
    fun formatsLegacySingleLineTranscript() {
        val raw = "（得意轻笑）我给你安装了新功能"
        val formatted = formatVoiceTranscriptForDisplay(raw)
        assertEquals("（得意轻笑）", formatted.listeningSense)
        assertEquals("我给你安装了新功能", formatted.spokenText)
    }

    @Test
    fun formatsPlainAsrTranscriptWithoutListeningSense() {
        val raw = "这个还是音频啊，是不是笨？"
        val formatted = formatVoiceTranscriptForDisplay(raw)
        assertNull(formatted.listeningSense)
        assertEquals(raw, formatted.spokenText)
    }
}
