package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class SettingStatusTest {
    @Test
    fun selectedServiceReflectsCurrentOrderWithoutPretendingToTestIt() {
        val services = listOf("one", "two")
        assertEquals("two", selectedServiceName(services, 1) { it })
        assertEquals("one", selectedServiceName(services.reversed(), 1) { it })
    }

    @Test
    fun absentAndStaleSelectionsDoNotSubstituteAnUnselectedService() {
        assertNull(selectedServiceName(emptyList<String>(), 0) { it })
        assertNull(selectedServiceName(listOf("one"), 1) { it })
        assertNull(selectedServiceName(listOf(" "), 0) { it })
    }

    @Test
    fun canceledRequestCannotPublishALateResult() = runBlocking {
        var published: Result<String>? = null
        launch {
            published = runSettingsTest {
                cancel()
                Result.success("obsolete")
            }
        }.join()
        assertNull(published)
    }

    @Test
    fun failedRequestCanBeRetried() = runBlocking {
        val error = IllegalStateException("test")
        assertEquals(error, runSettingsTest<String> { throw error }.exceptionOrNull())
        assertEquals("ok", runSettingsTest { Result.success("ok") }.getOrThrow())
    }
}
