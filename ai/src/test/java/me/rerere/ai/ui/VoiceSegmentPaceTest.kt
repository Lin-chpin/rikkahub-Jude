package me.rerere.ai.ui

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceSegmentPaceTest {
    @Test
    fun existingSegmentsLoadAndNewPaceSurvivesSerialization() {
        val codec = ChatVoiceReplySegment.serializer()
        val old = Json.decodeFromString(codec, """{"type":"VOICE","text":"[pace:slow] hello"}""")
        assertNull(old.pace)
        val current = old.copy(text = "hello", pace = "1.25")
        assertEquals(current, Json.decodeFromString(codec, Json.encodeToString(codec, current)))
    }
}
