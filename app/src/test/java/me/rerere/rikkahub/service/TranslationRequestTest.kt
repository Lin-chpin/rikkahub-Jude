package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TranslationRequestTest {
    @Test fun cancellationClearsOnlyOwnedDraftAndAllowsRetry() = runBlocking {
        val requests = TranslationRequests()
        for (part in listOf("message", "bubble:0", "segment:0")) {
            for (draft in listOf("loading", "first chunk")) {
                val target = TranslationTarget(Uuid.random(), Uuid.random(), part)
                var text: String? = null
                val cancellation = object : CancellationException() {}
                val result = runCatching {
                    requests.run(target, clear = {
                        requests.run(target, { fail() }) { fail("retry raced old cleanup") }
                        text = null
                    }) { started ->
                        started()
                        text = draft
                        throw cancellation
                    }
                }
                assertSame(cancellation, result.exceptionOrNull())
                assertNull(text)
                requests.run(target, { fail() }) { started -> started(); text = "done" }
                assertEquals("done", text)
            }
        }
    }
}
