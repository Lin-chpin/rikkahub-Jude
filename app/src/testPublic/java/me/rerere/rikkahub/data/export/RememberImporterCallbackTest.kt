package me.rerere.rikkahub.data.export

import org.junit.Assert.assertEquals
import org.junit.Test

class RememberImporterCallbackTest {
    @Test
    fun callbackRetainedByImporterStateUsesLatestResultHandler() {
        var firstHandlerCalls = 0
        var updatedHandlerCalls = 0
        var currentOnResult: (Result<String>) -> Unit = { firstHandlerCalls++ }
        val callbackHeldByImporterState = delegateImporterResultToCurrent { currentOnResult }

        currentOnResult = { result ->
            assertEquals("imported", result.getOrThrow())
            updatedHandlerCalls++
        }
        callbackHeldByImporterState(Result.success("imported"))

        assertEquals(0, firstHandlerCalls)
        assertEquals(1, updatedHandlerCalls)
    }
}
