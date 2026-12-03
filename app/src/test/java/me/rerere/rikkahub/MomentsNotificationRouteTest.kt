package me.rerere.rikkahub

import androidx.navigation3.runtime.NavKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class MomentsNotificationRouteTest {
    @Test
    fun `notification reopens an existing chat without duplicating its navigation entry`() {
        val conversationId = Uuid.random()
        val scopeId = Uuid.random()
        val current = Screen.Chat(id = conversationId.toString(), text = "shared draft")
        val backStack = mutableListOf<NavKey>(current, Screen.Setting)
        val route = requireNotNull(MomentsNotificationRoute.parse(current.id, scopeId.toString()))

        route.navigate(backStack)
        route.navigate(backStack)

        assertEquals(scopeId, route.scopeId)
        assertSame(current, backStack.single())
    }

    @Test
    fun `notification without a conversation targets a new chat for the scope assistant`() {
        val scopeId = Uuid.random()
        val route = requireNotNull(MomentsNotificationRoute.parse(null, scopeId.toString()))
        val backStack = mutableListOf<NavKey>(Screen.Setting)

        route.navigate(backStack)

        val chat = backStack.last() as Screen.Chat
        assertEquals(route.conversationId.toString(), chat.id)
        assertEquals(scopeId.toString(), chat.initialAssistantId)
        assertNotEquals(scopeId.toString(), chat.id)
    }

    @Test
    fun `invalid route IDs do not create a destination`() {
        assertNull(MomentsNotificationRoute.parse("invalid conversation", "invalid scope"))
    }
}
