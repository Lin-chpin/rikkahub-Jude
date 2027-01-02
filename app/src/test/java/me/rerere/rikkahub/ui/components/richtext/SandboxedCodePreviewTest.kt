package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.*
import org.junit.Test

class SandboxedCodePreviewTest {
    @Test fun previewOnlyAppliesToClosedOrdinaryMarkup() {
        for (language in listOf("html", "svg")) {
            assertFalse(canPreviewCode(language, false))
            assertTrue(canPreviewCode(language, true))
        }
        assertFalse(canPreviewCode("html-widget", true))
        assertFalse(canPreviewCode("plaintext", true))
    }

    @Test fun policyPrecedesAllUntrustedMarkup() {
        for (code in listOf("<script>alert(1)</script><head>", "<svg onload='alert(1)'/>", "<base href='https://example.org'>")) {
            val document = sandboxDocument(code)
            val policy = document.substringBefore(code)
            assertTrue(document.endsWith(code))
            assertTrue("default-src 'none'" in policy && "base-uri 'none'" in policy && "form-action 'none'" in policy)
            assertFalse("script-src 'unsafe-inline'" in policy)
        }
    }
}
