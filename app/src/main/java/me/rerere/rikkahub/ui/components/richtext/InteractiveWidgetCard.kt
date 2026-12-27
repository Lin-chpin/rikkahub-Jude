package me.rerere.rikkahub.ui.components.richtext

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import androidx.annotation.Keep
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.common.android.DiagnosticLogStore
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

val LocalInteractiveWidgetEnabled = staticCompositionLocalOf { false }
val LocalInteractiveWidgetSendPrompt = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal const val WIDGET_MIN_HEIGHT_DP = 80
internal const val WIDGET_MAX_HEIGHT_DP = 340
internal const val WIDGET_PROMPT_COOLDOWN_MS = 1_000L
internal const val WIDGET_PROMPT_MAX_LENGTH = 2_000

internal fun widgetHeightDp(cssPixels: Int) = cssPixels.coerceIn(WIDGET_MIN_HEIGHT_DP, WIDGET_MAX_HEIGHT_DP)

private val HTML_TITLE_REGEX = Regex("""<title\b[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val HEAD_OPEN_REGEX = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
private val HTML_OPEN_REGEX = Regex("""<html\b[^>]*>""", RegexOption.IGNORE_CASE)

internal data class WidgetThemeColors(
    val bg: String,
    val surface: String,
    val surfaceVariant: String,
    val surfaceBorder: String,
    val text: String,
    val textMuted: String,
    val primary: String,
    val primarySoft: String,
    val primaryText: String,
)

internal class WidgetPromptCooldownGate(
    private val cooldownMs: Long = WIDGET_PROMPT_COOLDOWN_MS,
    private val maxLength: Int = WIDGET_PROMPT_MAX_LENGTH,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var lastAcceptedAtMs: Long = Long.MIN_VALUE
    private var lastPrompt: String? = null
    private var newTap = false

    @Synchronized
    fun onUserTap() {
        newTap = true
    }

    @Synchronized
    fun accept(rawPrompt: String): String? {
        val cleaned = rawPrompt.trim().take(maxLength)
        if (cleaned.isEmpty()) return null
        val now = clockMs()
        // A different option selected by a fresh tap must not be lost to script throttling.
        val switchedOption = newTap && cleaned != lastPrompt
        newTap = false
        if (!switchedOption && lastAcceptedAtMs != Long.MIN_VALUE && now - lastAcceptedAtMs < cooldownMs) {
            return null
        }
        lastPrompt = cleaned
        lastAcceptedAtMs = now
        return cleaned
    }
}

internal fun extractWidgetTitle(html: String, fallback: String = "交互小组件"): String {
    val raw = HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
        ?.replace(Regex("""\s+"""), " ")
        ?.trim()
    return raw?.takeIf { it.isNotEmpty() } ?: fallback
}

internal fun buildInteractiveWidgetHtml(
    rawHtml: String,
    theme: WidgetThemeColors,
): String {
    val csp = """<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline' data:; img-src data: blob:; font-src data:; media-src data: blob:; connect-src 'none'; frame-src 'none'; worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'">"""
    val cssVars = """<meta name="viewport" content="width=device-width, initial-scale=1"><style>body{display:flow-root}:root{--bg:${theme.bg};--surface:${theme.surface};--surface-variant:${theme.surfaceVariant};--surface-border:${theme.surfaceBorder};--text:${theme.text};--text-muted:${theme.textMuted};--primary:${theme.primary};--primary-soft:${theme.primarySoft};--primary-text:${theme.primaryText};}html,body{margin:0;background:var(--surface);color:var(--text);}</style>"""
    val bridgeScript = """<script>(function(){
window.RikkaWidget={setActions:function(question,label,draft){
  window.RikkaWidgetNative.setActions(String(question||''),String(label||''),String(draft||''));
},sendPrompt:function(t){try{if(window.RikkaWidgetNative&&window.RikkaWidgetNative.sendPrompt){window.RikkaWidgetNative.sendPrompt(String(t==null?'':t));}}catch(e){}}};
function reportHeight(){
  var b=document.body;
  if(!b)return;
  var rect=b.getBoundingClientRect(), style=getComputedStyle(b);
  var content=Math.max(rect.height,b.offsetHeight);
  if(document.compatMode==='CSS1Compat' && style.overflowY==='visible')content=Math.max(content,b.scrollHeight);
  var height=rect.top+window.scrollY+content+(parseFloat(style.marginBottom)||0);
  window.RikkaWidgetNative.reportHeight(Math.ceil(height));
}
document.addEventListener('DOMContentLoaded',function(){
  if(window.ResizeObserver)new ResizeObserver(reportHeight).observe(document.body);
  reportHeight();
});
window.addEventListener('load',reportHeight);
})();</script>"""
    val injection = csp + cssVars + bridgeScript
    // Without standards mode, a short body can inherit the previous viewport height.
    val page = if (rawHtml.trimStart().startsWith("<!doctype", ignoreCase = true)) rawHtml else "<!doctype html>$rawHtml"
    val headMatch = HEAD_OPEN_REGEX.find(page)
    if (headMatch != null) return page.replaceRange(headMatch.range, headMatch.value + injection)
    val htmlMatch = HTML_OPEN_REGEX.find(page)
    if (htmlMatch != null) return page.replaceRange(htmlMatch.range, htmlMatch.value + "<head>$injection</head>")
    val doctypeEnd = page.indexOf('>') + 1
    return page.replaceRange(doctypeEnd, doctypeEnd, "<head>$injection</head>")
}

private fun Color.toCssHex(): String {
    val argb = toArgb()
    return String.format("#%06X", 0xFFFFFF and argb)
}

private fun Color.toCssRgba(alpha: Float): String {
    val r = (red * 255f).toInt().coerceIn(0, 255)
    val g = (green * 255f).toInt().coerceIn(0, 255)
    val b = (blue * 255f).toInt().coerceIn(0, 255)
    return String.format(java.util.Locale.ROOT, "rgba(%d,%d,%d,%.2f)", r, g, b, alpha)
}

@Composable
internal fun InteractiveWidgetCard(
    html: String,
    onSendPrompt: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val themeColors = remember(colorScheme) {
        WidgetThemeColors(
            bg = colorScheme.background.toCssHex(),
            surface = colorScheme.surfaceContainerLow.toCssHex(),
            surfaceVariant = colorScheme.surfaceContainer.toCssHex(),
            surfaceBorder = colorScheme.outlineVariant.toCssHex(),
            text = colorScheme.onSurface.toCssHex(),
            textMuted = colorScheme.onSurfaceVariant.toCssHex(),
            primary = colorScheme.primary.toCssHex(),
            primarySoft = colorScheme.primary.toCssRgba(0.14f),
            primaryText = colorScheme.onPrimary.toCssHex(),
        )
    }
    val title = remember(html) { extractWidgetTitle(html) }
    val preparedHtml = remember(html, themeColors) { buildInteractiveWidgetHtml(html, themeColors) }
    var showSource by remember(html) { mutableStateOf(false) }
    var frameHeightDp by remember(html) { mutableIntStateOf(200) }
    val cooldownGate = remember { WidgetPromptCooldownGate() }
    var fullscreen by remember(html) { mutableStateOf(false) }
    var showLogs by remember(html) { mutableStateOf(false) }
    var errors by remember(html) { mutableStateOf(emptyList<String>()) }
    var errorCount by remember(html) { mutableIntStateOf(0) }
    val onError: (Int, String) -> Unit = { line, message ->
        errorCount++
        errors = errors.takeLast(49) + "L$line · ${message.take(512)}"
        // Console text can contain private chat content. Export only structured metadata.
        DiagnosticLogStore.recordTextLog("InteractiveWidget", "stage=widget_js_error line=$line count=$errorCount")
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(colorScheme.surfaceContainer),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WidgetActionChip(if (showSource) "预览" else "源码") { showSource = !showSource }
                WidgetActionChip("全屏") { fullscreen = true }
            }
        }

        if (showSource) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .background(colorScheme.surfaceContainerLowest)
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
            ) {
                Text(
                    text = html,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = colorScheme.onSurface,
                )
            }
        } else {
            WidgetWebView(
                preparedHtml, cooldownGate, onSendPrompt.takeUnless { fullscreen }, onError,
                Modifier.fillMaxWidth().height(frameHeightDp.dp),
            ) { frameHeightDp = it }
        }
    }
    if (fullscreen) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (errorCount > 0) {
                            TextButton(onClick = { showLogs = true }) {
                                Text("日志 ($errorCount)", color = colorScheme.error)
                            }
                        }
                        TextButton(onClick = { fullscreen = false }) { Text("关闭") }
                    }
                    WidgetWebView(
                        preparedHtml, cooldownGate,
                        onSendPrompt?.let { fill ->
                            { prompt ->
                                fill(prompt)
                                fullscreen = false
                            }
                        },
                        onError, Modifier.fillMaxSize(),
                    )
                }
            }
        }
        if (showLogs) {
            AlertDialog(
                onDismissRequest = { showLogs = false },
                title = { Text("脚本错误（最近 ${errors.size} 条）") },
                text = { Text(errors.joinToString("\n"), Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { showLogs = false }) { Text("关闭") } },
            )
        }
    }
}

@Keep
private class RikkaWidgetNative(
    private val onActions: (WidgetActions?) -> Unit,
    private val onPrompt: (String) -> Unit,
    private val onHeight: ((Int) -> Unit)?,
) {
    private val main = Handler(Looper.getMainLooper())
    private var released = false

    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
    }

    // Web content can describe actions, but only an app-owned button can start a paid request.
    @JavascriptInterface
    fun setActions(question: String?, label: String?, draft: String?) {
        val actions = widgetActions(question, label, draft)
        main.post { if (!released) onActions(actions) }
    }

    @JavascriptInterface
    fun sendPrompt(rawText: String?) {
        val prompt = rawText?.trim()?.take(WIDGET_PROMPT_MAX_LENGTH) ?: return
        if (prompt.isNotEmpty()) main.post { if (!released) onPrompt(prompt) }
    }

    @JavascriptInterface
    fun reportHeight(cssPixels: Int) {
        if (cssPixels > 0 && onHeight != null) {
            main.post { if (!released) onHeight(widgetHeightDp(cssPixels)) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
private fun WidgetWebView(
    preparedHtml: String,
    gate: WidgetPromptCooldownGate,
    onSendPrompt: ((String) -> Unit)?,
    onError: (Int, String) -> Unit,
    modifier: Modifier,
    onHeight: ((Int) -> Unit)? = null,
) {
    val fill by rememberUpdatedState(onSendPrompt)
    val resize by rememberUpdatedState(onHeight)
    val report by rememberUpdatedState(onError)
    key(preparedHtml) {
        var actions by remember { mutableStateOf<WidgetActions?>(null) }
        val bridge = remember {
            RikkaWidgetNative(
                onActions = { actions = it },
                onPrompt = { text -> fill?.let { callback -> gate.accept(text)?.let(callback) } },
                onHeight = if (onHeight == null) null else { height -> resize?.invoke(height) },
            )
        }
        Column(if (onHeight == null) modifier else Modifier.fillMaxWidth()) {
            val webModifier = if (onHeight == null) Modifier.weight(1f).fillMaxWidth() else modifier
            AndroidView(
                modifier = webModifier,
                factory = { context ->
                    WebView(context).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            domStorageEnabled = false
                            @Suppress("DEPRECATION")
                            databaseEnabled = false
                            allowFileAccess = false
                            allowContentAccess = false
                            blockNetworkLoads = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setGeolocationEnabled(false)
                            cacheMode = WebSettings.LOAD_NO_CACHE
                        }
                        webViewClient = object : WebViewClient() {
                            @Deprecated("Deprecated in Java")
                            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true

                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean = true
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                    report(message.lineNumber(), message.message().orEmpty())
                                }
                                return true
                            }
                        }
                        setOnTouchListener { view, event ->
                            when (event.actionMasked) {
                                android.view.MotionEvent.ACTION_DOWN ->
                                    view.parent?.requestDisallowInterceptTouchEvent(view.canScrollVertically(1) || view.canScrollVertically(-1))
                                android.view.MotionEvent.ACTION_UP -> {
                                    gate.onUserTap()
                                    view.parent?.requestDisallowInterceptTouchEvent(false)
                                }
                                android.view.MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                            false
                        }
                        addJavascriptInterface(bridge, "RikkaWidgetNative")
                        loadDataWithBaseURL("https://rikkahub-widget.invalid/", preparedHtml, "text/html", "UTF-8", null)
                    }
                },
                onRelease = { webView ->
                    bridge.release()
                    webView.stopLoading()
                    webView.removeJavascriptInterface("RikkaWidgetNative")
                    webView.webChromeClient = null
                    webView.destroy()
                },
            )
            val current = actions
            if (current != null && onSendPrompt != null) {
                key(current) { WidgetActionBar(current, onSendPrompt) }
            }
        }
    }
}

@Composable
private fun WidgetActionChip(
    label: String,
    onClick: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = colorScheme.surfaceContainer,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
