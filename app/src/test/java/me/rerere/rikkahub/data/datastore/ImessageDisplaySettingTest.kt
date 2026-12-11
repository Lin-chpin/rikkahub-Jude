package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImessageDisplaySettingTest {
    @Test
    fun `old display settings without style field keep original appearance`() {
        assertFalse(JsonInstant.decodeFromString<DisplaySetting>("{}").imessageChatStyle)
    }

    @Test
    fun `enabled style survives display settings serialization`() {
        val encoded = JsonInstant.encodeToString(DisplaySetting(imessageChatStyle = true))
        assertTrue(JsonInstant.decodeFromString<DisplaySetting>(encoded).imessageChatStyle)
    }
}
