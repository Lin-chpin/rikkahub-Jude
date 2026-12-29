package me.rerere.rikkahub.ui.components.ui

import android.content.Context
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.pages.setting.SettingsLookupDemo
import me.rerere.rikkahub.ui.pages.setting.shouldShowLookupGuide

private data class GuidePage(
    val key: String,
    val title: Int,
    val demo: @Composable (Boolean) -> Unit,
    val tryAction: (() -> Unit)? = null,
)

internal data class GuideSelection(val pending: List<String>, val markSeen: List<String>)

internal fun selectFeatureGuides(first: Long, updated: Long, keys: List<String>, seen: Set<String>): GuideSelection {
    val unseen = keys.filterNot(seen::contains)
    return if (shouldShowLookupGuide(first, updated, false)) GuideSelection(unseen, emptyList())
    else GuideSelection(emptyList(), unseen)
}

@Composable
internal fun FeatureUpdateGuideDialog(onTryLookup: () -> Unit) {
    val context = LocalContext.current
    val pages = listOf(
        GuidePage("settings_lookup_v1", R.string.lookup_new, { SettingsLookupDemo() }, onTryLookup),
        GuidePage("inline_translation_v1", R.string.feature_translation_title, { TranslationDemo(it) }),
    )
    val prefs = remember(context) { context.getSharedPreferences("feature_guides", Context.MODE_PRIVATE) }
    var pending by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    LaunchedEffect(Unit) {
        if (pending != null) return@LaunchedEffect
        val keys = pages.map { it.key }
        pending = withContext(Dispatchers.IO) {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val selection = selectFeatureGuides(info.firstInstallTime, info.lastUpdateTime, keys,
                keys.filter { prefs.getBoolean(it, false) }.toSet())
            if (selection.markSeen.isNotEmpty()) {
                prefs.edit().apply { selection.markSeen.forEach { putBoolean(it, true) } }.apply()
            }
            ArrayList(selection.pending)
        }
    }
    val pendingPages = pages.filter { pending?.contains(it.key) == true }
    if (pendingPages.isEmpty()) return
    val pager = rememberPagerState { pendingPages.size }
    val scope = rememberCoroutineScope()
    val current = pager.settledPage
    val page = pendingPages[current]
    // Keep the pager stable while marking only pages that actually came to rest.
    LaunchedEffect(page.key) { prefs.edit().putBoolean(page.key, true).apply() }
    val dismiss = { pending = arrayListOf<String>() }
    fun move(index: Int) {
        scope.launch { pager.animateScrollToPage(index) }
    }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                HorizontalPager(state = pager, verticalAlignment = Alignment.Top) { index ->
                    val item = pendingPages[index]
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(stringResource(item.title), style = MaterialTheme.typography.headlineSmall)
                        item.demo(index == current)
                    }
                }
                if (pendingPages.size > 1) {
                    Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        repeat(pendingPages.size) {
                            val color = if (it == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                            Box(Modifier.size(7.dp).background(color, CircleShape))
                        }
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (current > 0) {
                        TextButton(onClick = { move(current - 1) }) { Text(stringResource(R.string.feature_previous)) }
                    }
                    page.tryAction?.let { action ->
                        TextButton(onClick = { dismiss(); action() }) { Text(stringResource(R.string.lookup_try)) }
                    }
                    if (current < pendingPages.lastIndex) {
                        Button(onClick = { move(current + 1) }) { Text(stringResource(R.string.feature_next)) }
                    } else {
                        Button(onClick = dismiss) { Text(stringResource(R.string.feature_done)) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TranslationSwitch(showChinese: Boolean, content: @Composable (Boolean) -> Unit) {
    Column(Modifier.animateContentSize()) {
        AnimatedContent(showChinese, transitionSpec = {
            (slideInVertically { it / 4 } + fadeIn()) togetherWith
                (slideOutVertically { -it / 4 } + fadeOut())
        }, label = "inline translation") { translated -> content(translated) }
        Text(
            stringResource(if (showChinese) R.string.inline_chinese else R.string.inline_original),
            Modifier.align(Alignment.End).padding(top = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = LocalContentColor.current.copy(alpha = 0.72f),
        )
    }
}

@Composable
private fun TranslationDemo(active: Boolean) {
    var chinese by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    val sweep = remember { Animatable(0f) }
    val interactions = remember { MutableInteractionSource() }
    LaunchedEffect(active, manual) {
        val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (!active || manual || scale <= 0f) return@LaunchedEffect
        while (true) {
            delay((1650 * scale).toLong().coerceAtLeast(1))
            sweep.snapTo(0f)
            sweep.animateTo(1f, tween(800))
            val press = PressInteraction.Press(Offset.Unspecified)
            interactions.emit(press)
            try {
                delay((160 * scale).toLong())
                chinese = !chinese
            } finally {
                interactions.tryEmit(PressInteraction.Release(press))
            }
        }
    }
    val glow = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.12f)
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer) {
        Box(Modifier.fillMaxWidth().clickable(interactionSource = interactions, indication = ripple()) {
            manual = true
            chinese = !chinese
        }.drawWithContent {
            drawContent()
            if (!manual && sweep.value > 0f && sweep.value < 1f) {
                val x = size.width * (1.6f * sweep.value - 0.3f)
                drawRect(Brush.horizontalGradient(listOf(Color.Transparent, glow, Color.Transparent),
                    x - size.width * 0.3f, x + size.width * 0.3f))
            }
        }.padding(16.dp)) {
            TranslationSwitch(chinese) {
                Text(stringResource(if (it) R.string.feature_translation_zh else R.string.feature_translation_sample))
            }
        }
    }
    Text(stringResource(R.string.feature_translation_voice), style = MaterialTheme.typography.bodyMedium)
}
