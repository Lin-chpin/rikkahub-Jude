package me.rerere.rikkahub.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashHandlerTest {
    @Test
    fun staleCrashesClearOnlyWhenVersionCodeChanges() {
        assertTrue(shouldClearStaleCrashes(null, "180"))
        assertTrue(shouldClearStaleCrashes("179", "180"))
        assertFalse(shouldClearStaleCrashes("180", "180"))
    }

    @Test
    fun crashHeaderIncludesTimestampAndVersion() {
        val header = formatCrashTraceHeader(1797913197000L, "2.2.0", "180")
        assertTrue(header.startsWith("Time: "))
        assertTrue(header.contains("(Asia/Shanghai)"))
        assertTrue(header.contains("Version: 2.2.0 (#180)"))
    }
}
