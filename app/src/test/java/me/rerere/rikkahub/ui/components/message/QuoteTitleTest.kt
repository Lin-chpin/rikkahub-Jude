package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole.ASSISTANT
import me.rerere.ai.core.MessageRole.USER
import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

class QuoteTitleTest {
    @Test
    fun identifiesSpeakerFromBothRoles() {
        fun name(sender: MessageRole, source: MessageRole, nick: String = "Alex", bot: String = "Mina") =
            quoteSourceName(source, sender, bot, nick, "Self", "You", "Assistant")
        assertEquals("Self", name(USER, USER))
        assertEquals("Mina", name(USER, ASSISTANT))
        assertEquals("Alex", name(ASSISTANT, USER))
        assertEquals("You", name(ASSISTANT, USER, "  "))
        assertEquals("Mina", name(ASSISTANT, ASSISTANT))
        assertEquals("Assistant", name(ASSISTANT, ASSISTANT, bot = ""))
        assertEquals("Assistant", name(USER, ASSISTANT, bot = " "))
    }
}
