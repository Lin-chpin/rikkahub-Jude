package me.rerere.rikkahub.data.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoicePlaybackSpeedResolverTest {
    @Test
    fun structuredPaceWinsOverLegacyAndEmotion() {
        assertEquals(1.14f, "[pace:slow] hello".resolveVoicePlaybackSpeed(pace = "FAST"), 0.001f)
        assertEquals(1f, "[sad] hi".resolveVoicePlaybackSpeed(pace = "normal"), 0.001f)
        assertEquals(1.176f, "hello".resolveVoicePlaybackSpeed(pace = "1.31"), 0.001f)
        assertEquals(0.88f, "[sad] hi".resolveVoicePlaybackSpeed(pace = "NaN"), 0.001f)
    }

    @Test
    fun `explicit pace markers take priority and strip cleanly`() {
        assertEquals(0.88f, "[pace:slow] 别担心，我在呢".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.14f, "（pace:fast）太棒啦！".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.00f, "[pace:normal] 好呀".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.0704f, "[speed:1.12] 真的吗！".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(0.8415f, "[speed:0.50] 慢一点".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.1975f, "[speed:1.80] 快一点".resolveVoicePlaybackSpeedMultiplier(), 0.001f)

        val cleaned = "[pace:slow] 别担心，我在呢".withoutVoicePaceMarkers()
        assertEquals("别担心，我在呢", cleaned)
        assertFalse(cleaned.contains("pace", ignoreCase = true))
    }

    @Test
    fun `falls back to English and Chinese emotion tags when pace marker is omitted`() {
        assertEquals(0.94f, "（叹气）今天好累啊".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(0.88f, "__VOICE_CALL_EMOTION__:sad 没事的".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(0.94f, "（迟疑）我再想想".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.06f, "（轻笑）真可爱".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.14f, "[laughs] 哈哈太好笑了".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.14f, "（大笑）好久不见！".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
        assertEquals(1.00f, "普通的一句话".resolveVoicePlaybackSpeedMultiplier(), 0.001f)
    }

    @Test
    fun ordinaryEmotionsAndBaseRateStayIndependent() {
        assertEquals(0.94f, "[温柔]你好".resolveVoicePlaybackSpeed(), 0.001f)
        assertEquals(0.94f, "[轻声]你好".resolveVoicePlaybackSpeed(), 0.001f)
        assertEquals(1.06f, "[惊讶]你好".resolveVoicePlaybackSpeed(), 0.001f)
        assertEquals(1.1f * 1.0704f, "你好".resolveVoicePlaybackSpeed(1.1f, "1.12"), 0.001f)
    }

    @Test
    fun `clamps final playback speed to safe range`() {
        assertEquals(MIN_DYNAMIC_PLAYBACK_SPEED, "[pace:slow] test".resolveVoicePlaybackSpeed(baseSpeed = 0.7f), 0.001f)
        assertEquals(MAX_DYNAMIC_PLAYBACK_SPEED, "[pace:fast] test".resolveVoicePlaybackSpeed(baseSpeed = 1.3f), 0.001f)
    }
}
