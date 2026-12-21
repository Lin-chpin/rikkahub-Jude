package me.rerere.common.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SseHttpErrorDetailsTest {
    @Test
    fun mapsOnlyTrustedCodesAndKeepsProviderNamespacesSeparate() {
        assertEquals("2054", extractUpstreamCode("""{"base_resp":{"status_code":2054}}"""))
        assertEquals("invalidapikey", extractUpstreamCode("""{"code":"InvalidApiKey"}"""))
        assertNull(extractUpstreamCode("""{"status":1,"message":"secret"}"""))
        assertNull(safeUpstreamCode("sk-secret"))
        assertNull(safeUpstreamCode("123456789012"))
        assertEquals(true, upstreamErrorMessage("2054", miniMax = true)!!.contains("音色不存在"))
        assertEquals(false, upstreamErrorMessage("2054")!!.contains("音色不存在"))
        assertEquals(true, upstreamErrorMessage("2054", "permission_denied")!!.contains("权限"))
        assertEquals(true, upstreamErrorMessage("quota_exceeded")!!.contains("额度"))
    }


    @Test
    fun extractsAllowlistedProviderFieldsWithoutPreservingFreeText() {
        assertEquals(
            SseHttpErrorDetails("payment_issue", "authentication_error"),
            parseSseHttpErrorDetails(
                """{"error":{"code":"payment_issue","type":"authentication_error","message":"private body"}}""",
            ),
        )
        assertNull(parseSseHttpErrorDetails("""{"error":{"code":"token=secret"}}""").code)
        assertNull(parseSseHttpErrorDetails("not json").code)
    }
}
