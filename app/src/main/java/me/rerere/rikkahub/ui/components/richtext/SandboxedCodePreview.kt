package me.rerere.rikkahub.ui.components.richtext

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

internal fun canPreviewCode(language: String, closed: Boolean): Boolean =
    closed && (language == "html" || language == "svg")

internal fun sandboxDocument(code: String): String {
    // Policy precedes untrusted markup, including any head, base or refresh supplied in the block.
    val policy = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'"
    return """<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="$policy"><meta name="viewport" content="width=device-width, initial-scale=1">$code"""
}

@Composable
internal fun SandboxedCodePreview(code: String, modifier: Modifier) {
    key(code) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                WebView(context).apply {
                    settings.apply {
                        javaScriptEnabled = false
                        domStorageEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        blockNetworkLoads = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        setGeolocationEnabled(false)
                        builtInZoomControls = true
                        displayZoomControls = false
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                            WebResourceResponse("text/plain", "utf-8", null)
                    }
                    loadDataWithBaseURL(null, sandboxDocument(code), "text/html", "UTF-8", null)
                }
            },
            onRelease = { view ->
                try {
                    view.stopLoading()
                } finally {
                    view.destroy()
                }
            },
        )
    }
}
