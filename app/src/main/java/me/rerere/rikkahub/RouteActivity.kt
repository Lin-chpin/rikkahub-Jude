package me.rerere.rikkahub

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.activity.viewModels
import androidx.compose.animation.core.tween
import me.rerere.rikkahub.ui.pages.assistant.detail.LocalPromptDrafts
import me.rerere.rikkahub.ui.pages.assistant.detail.PromptDrafts
import me.rerere.rikkahub.ui.pages.setting.SettingsLookup
import me.rerere.rikkahub.ui.components.ui.FeatureUpdateGuideDialog
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import com.dokar.sonner.Toaster
import com.dokar.sonner.rememberToasterState
import kotlinx.serialization.Serializable
import kotlinx.coroutines.launch
import me.rerere.highlight.Highlighter
import me.rerere.highlight.LocalHighlighter
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker
import me.rerere.rikkahub.data.db.MigrationState
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.event.AppStartupNoticeRegistry
import me.rerere.rikkahub.service.UsageReminderService
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.EXTRA_ANSWER_HEARTBEAT_CALL
import me.rerere.rikkahub.service.EXTRA_ANSWER_HEARTBEAT_TOKEN
import me.rerere.rikkahub.service.VoiceCallInviteDeadlines
import me.rerere.rikkahub.ui.activity.SafeModeActivity
import me.rerere.rikkahub.ui.components.ui.TTSController
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.rememberCustomAsrState
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.ui.pages.assistant.AssistantPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantAlbumPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantBasicPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantDetailPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantExtensionsPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantLocalToolPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantMcpPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantMemoryPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantPromptPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantRequestPage
import me.rerere.rikkahub.ui.pages.backup.BackupPage
import me.rerere.rikkahub.ui.pages.chat.ChatPage
import me.rerere.rikkahub.ui.pages.chat.HeartbeatIncomingCallBanner
import me.rerere.rikkahub.ui.pages.debug.DebugPage
import me.rerere.rikkahub.ui.pages.developer.DeveloperPage
import me.rerere.rikkahub.ui.pages.extensions.ExtensionsPage
import me.rerere.rikkahub.ui.pages.extensions.PromptPage
import me.rerere.rikkahub.ui.pages.extensions.QuickMessagesPage
import me.rerere.rikkahub.ui.pages.extensions.SkillDetailPage
import me.rerere.rikkahub.ui.pages.extensions.SkillsPage
import me.rerere.rikkahub.ui.pages.favorite.FavoritePage
import me.rerere.rikkahub.ui.pages.history.HistoryPage
import me.rerere.rikkahub.ui.pages.log.LogPage
import me.rerere.rikkahub.ui.pages.search.SearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingAboutPage
import me.rerere.rikkahub.ui.pages.setting.SettingUserGuidePage
import me.rerere.rikkahub.ui.pages.setting.SettingUserGuideAssistantPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesThemePage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesNotificationPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesGeneralPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesUIPage
import me.rerere.rikkahub.ui.pages.setting.SettingThemePage
import me.rerere.rikkahub.ui.pages.setting.SettingLiquidGlassPage
import me.rerere.rikkahub.ui.pages.setting.SettingFilesPage
import me.rerere.rikkahub.ui.pages.setting.SettingMcpPage
import me.rerere.rikkahub.ui.pages.setting.SettingImageReferencePage
import me.rerere.rikkahub.ui.pages.setting.SettingModelPage
import me.rerere.rikkahub.ui.pages.setting.SettingPage
import me.rerere.rikkahub.ui.pages.setting.SettingProviderDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingProviderPage
import me.rerere.rikkahub.ui.pages.setting.SettingSearchDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingSearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingSpeechPage
import me.rerere.rikkahub.ui.pages.setting.WeatherPage
import me.rerere.rikkahub.ui.pages.share.handler.ShareHandlerPage
import me.rerere.rikkahub.ui.pages.stats.StatsPage
import me.rerere.rikkahub.ui.pages.translator.TranslatorPage
import me.rerere.rikkahub.ui.pages.webview.WebViewPage
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.usagetracker.UsageTrackerPage
import okhttp3.OkHttpClient
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private const val TAG = "RouteActivity"

const val EXTRA_OPEN_USAGE_TRACKER = "openUsageTracker"
const val EXTRA_OPEN_MODEL_SETTINGS = "openModelSettings"
const val EXTRA_OPEN_MOMENTS = "openMoments"
const val EXTRA_MOMENTS_SCOPE_ID = "momentsScopeId"

private const val STATE_MOMENTS_CONVERSATION_ID = "momentsRouteConversationId"
private const val STATE_HEARTBEAT_CALL_ID = "heartbeatCallId"

private const val STATE_MCP_REPLY = "mcpReplyConversationId"

private fun Intent.mcpReplyConversationId(): Uuid? {
    val uri = data ?: return null
    if (uri.scheme != "rikkahub" || uri.host != "mcp-task-reply") return null
    val segments = uri.pathSegments
    if (segments.size != 2 || segments.first() != "open") return null
    return Uuid.parseOrNull(segments.last())
}

private fun Intent.momentsNotificationRoute(): MomentsNotificationRoute? {
    if (!getBooleanExtra(EXTRA_OPEN_MOMENTS, false)) return null
    return MomentsNotificationRoute.parse(
        conversationId = getStringExtra("conversationId"),
        scopeId = getStringExtra(EXTRA_MOMENTS_SCOPE_ID),
    )
}

class RouteActivity : ComponentActivity() {
    private val highlighter by inject<Highlighter>()
    private val okHttpClient by inject<OkHttpClient>()
    private val settingsStore by inject<SettingsStore>()
    private val chatService by inject<ChatService>()
    private var navStack: MutableList<NavKey>? = null
    private var pendingMcpReply by mutableStateOf<Uuid?>(null)
    private var pendingMomentsRoute by mutableStateOf<MomentsNotificationRoute?>(null)
    private var heartbeatAnswerId by mutableStateOf<String?>(null)
    private val promptDrafts by viewModels<PromptDrafts>()

    // Volume key listener registry — last registered handler wins
    internal val volumeKeyListeners = mutableListOf<(isVolumeUp: Boolean) -> Boolean>()
    internal var suppressVolumeKeyListeners = false

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && !suppressVolumeKeyListeners) {
            val isVolumeUp = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> true
                KeyEvent.KEYCODE_VOLUME_DOWN -> false
                else -> return super.dispatchKeyEvent(event)
            }
            if (volumeKeyListeners.lastOrNull()?.invoke(isVolumeUp) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        disableNavigationBarContrast()
        super.onCreate(savedInstanceState)
        if (CrashHandler.hasCrashed(this)) {
            intent?.let(::requestHeartbeatNotificationAnswer)
            heartbeatAnswerId?.let(chatService::abandonHeartbeatVoiceCallAnswer)
            startActivity(Intent(this, SafeModeActivity::class.java))
            finish()
            return
        }
        pendingMcpReply = if (savedInstanceState == null) {
            intent?.mcpReplyConversationId()
        } else {
            savedInstanceState.getString(STATE_MCP_REPLY)?.let(Uuid::parseOrNull)
        }
        pendingMomentsRoute = if (savedInstanceState == null) {
            intent?.momentsNotificationRoute()
        } else {
            savedInstanceState.getString(STATE_MOMENTS_CONVERSATION_ID)?.let(Uuid::parseOrNull)?.let {
                MomentsNotificationRoute(
                    conversationId = it,
                    scopeId = savedInstanceState.getString(EXTRA_MOMENTS_SCOPE_ID)?.let(Uuid::parseOrNull),
                )
            }
        }
        val restoredHeartbeatAnswer = savedInstanceState?.getString(STATE_HEARTBEAT_CALL_ID)
        if (restoredHeartbeatAnswer != null && VoiceCallInviteDeadlines.ownsHeartbeatAnswer(restoredHeartbeatAnswer)) {
            heartbeatAnswerId = restoredHeartbeatAnswer
        } else if (savedInstanceState == null) {
            intent?.let(::requestHeartbeatNotificationAnswer)
        }
        setContent {
            RikkahubTheme {
                setSingletonImageLoaderFactory { context ->
                    ImageLoader.Builder(context)
                        .crossfade(true)
                        .components {
                            add(OkHttpNetworkFetcherFactory(
                                callFactory = { okHttpClient },
                                cacheStrategy = { CacheControlCacheStrategy() },
                            ))
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                add(AnimatedImageDecoder.Factory())
                            } else {
                                add(GifDecoder.Factory())
                            }
                            add(SvgDecoder.Factory(scaleToDensity = true))
                        }
                        .build()
                }
                AppRoutes()
            }
        }
    }

    private fun requestHeartbeatVoiceCallAnswer(invitationId: String) {
        if (VoiceCallInviteDeadlines.claimHeartbeatAnswer(this, invitationId)) heartbeatAnswerId = invitationId
    }

    private fun requestHeartbeatNotificationAnswer(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ANSWER_HEARTBEAT_CALL) ?: return
        val token = intent.getStringExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN) ?: return
        if (VoiceCallInviteDeadlines.claimHeartbeatNotificationAnswer(this, id, token)) heartbeatAnswerId = id
    }

    private fun finishHeartbeatAnswerRoute(id: String) {
        if (heartbeatAnswerId != id) return
        chatService.abandonHeartbeatVoiceCallAnswer(id)
        heartbeatAnswerId = null
    }

    override fun onDestroy() {
        if (isFinishing) heartbeatAnswerId?.let(chatService::abandonHeartbeatVoiceCallAnswer)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_HEARTBEAT_CALL_ID, heartbeatAnswerId)
        outState.putString(STATE_MCP_REPLY, pendingMcpReply?.toString())
        pendingMomentsRoute?.let {
            outState.putString(STATE_MOMENTS_CONVERSATION_ID, it.conversationId.toString())
            outState.putString(EXTRA_MOMENTS_SCOPE_ID, it.scopeId?.toString())
        }
    }

    private fun disableNavigationBarContrast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    @Composable
    private fun ShareHandler(backStack: MutableList<NavKey>) {
        val shareIntent = remember {
            Intent().apply {
                action = intent?.action
                putExtra(Intent.EXTRA_TEXT, intent?.getStringExtra(Intent.EXTRA_TEXT))
                putExtra(Intent.EXTRA_STREAM, intent?.getStringExtra(Intent.EXTRA_STREAM))
                putExtra(Intent.EXTRA_PROCESS_TEXT, intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
            }
        }

        LaunchedEffect(backStack) {
            when (shareIntent.action) {
                Intent.ACTION_SEND -> {
                    val text = shareIntent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                    val imageUri = shareIntent.getStringExtra(Intent.EXTRA_STREAM)
                    backStack.add(Screen.ShareHandler(text, imageUri))
                }

                Intent.ACTION_PROCESS_TEXT -> {
                    val text = shareIntent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString() ?: ""
                    backStack.add(Screen.ShareHandler(text, null))
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_ANSWER_HEARTBEAT_CALL)) {
            requestHeartbeatNotificationAnswer(intent)
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_MODEL_SETTINGS, false)) {
            navStack?.add(Screen.SettingModels)
            intent.removeExtra(EXTRA_OPEN_MODEL_SETTINGS)
        }
        intent.mcpReplyConversationId()?.let {
            pendingMomentsRoute = null
            pendingMcpReply = it
            return
        }
        val momentsRoute = intent.momentsNotificationRoute()
        if (momentsRoute != null) {
            pendingMcpReply = null
            pendingMomentsRoute = momentsRoute
        } else {
            intent.getStringExtra("conversationId")?.let(Uuid::parseOrNull)?.let {
                navStack?.add(Screen.Chat(it.toString()))
            }
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_USAGE_TRACKER, false)) {
            navStack?.add(Screen.UsageTracker)
            intent.removeExtra(EXTRA_OPEN_USAGE_TRACKER)
        }
    }

    @Composable
    fun AppRoutes() {
        val toastState = rememberToasterState()
        val context = LocalContext.current
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val tts = rememberCustomTtsState()
        val asr = rememberCustomAsrState()
        val eventBus = koinInject<AppEventBus>()
        LaunchedEffect(tts) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.Speak -> tts.speak(event.text)
                }
            }
        }
        val migrationState by DatabaseMigrationTracker.state.collectAsStateWithLifecycle()
        val startupNotice by AppStartupNoticeRegistry.notice.collectAsStateWithLifecycle()

        val startScreen = remember {
            val notificationConversationId = pendingMcpReply ?: intent?.data?.takeIf {
                it.scheme == "rikkahub" && it.host in setOf("heartbeat-call", "heartbeat-message") &&
                    it.pathSegments.firstOrNull() == "open"
            }?.let { intent?.getStringExtra("conversationId") }?.let(Uuid::parseOrNull)
            pendingMomentsRoute?.chatScreen() ?: Screen.Chat(
                id = notificationConversationId?.toString() ?: if (readBooleanPreference("create_new_conversation_on_start", true)) {
                    Uuid.random().toString()
                } else {
                    readStringPreference("lastConversationId") ?: Uuid.random().toString()
                }
            )
        }

        // Older saved back stacks may contain the removed standalone image generation route.
        val backStack = key("chat-image-generation") { rememberNavBackStack(startScreen) }
        SideEffect { this@RouteActivity.navStack = backStack }

        val currentHeartbeatInvite by VoiceCallInviteDeadlines.heartbeatInvitation.collectAsStateWithLifecycle()
        val requestedAnswer = heartbeatAnswerId
        val chatService = this@RouteActivity.chatService
        val answerInvite = currentHeartbeatInvite?.takeIf { it.id == requestedAnswer }
        LaunchedEffect(backStack, requestedAnswer, answerInvite) {
            val invitation = answerInvite ?: return@LaunchedEffect
            val conversationId = invitation.conversationId
            val existingChat = backStack.indexOfLast { (it as? Screen.Chat)?.id == conversationId }
            if (existingChat < 0) {
                backStack.add(Screen.Chat(conversationId, initialAssistantId = invitation.caller?.assistantId))
            } else {
                repeat(backStack.lastIndex - existingChat) { backStack.removeLastOrNull() }
            }
        }

        val mcpReply = pendingMcpReply
        LaunchedEffect(backStack, mcpReply) {
            val id = mcpReply ?: return@LaunchedEffect
            val existing = backStack.indexOfLast { (it as? Screen.Chat)?.id == id.toString() }
            if (existing < 0) {
                backStack.add(Screen.Chat(id.toString()))
            } else {
                repeat(backStack.lastIndex - existing) { backStack.removeLastOrNull() }
            }
            pendingMcpReply = null
            NotificationUtil.cancelMcpTaskReply(this@RouteActivity, id)
        }

        val momentsRoute = pendingMomentsRoute
        LaunchedEffect(backStack, momentsRoute) {
            momentsRoute?.navigate(backStack)
        }

        LaunchedEffect(backStack) {
            if (intent?.getBooleanExtra(EXTRA_OPEN_MODEL_SETTINGS, false) == true) {
                backStack.add(Screen.SettingModels)
                intent?.removeExtra(EXTRA_OPEN_MODEL_SETTINGS)
            }
            if (intent?.getBooleanExtra(EXTRA_OPEN_USAGE_TRACKER, false) == true) {
                backStack.add(Screen.UsageTracker)
                intent?.removeExtra(EXTRA_OPEN_USAGE_TRACKER)
            }
        }

        val normalLaunch = remember {
            intent.action == Intent.ACTION_MAIN && intent.data == null &&
                !intent.hasExtra(EXTRA_OPEN_MOMENTS) && !intent.hasExtra(EXTRA_ANSWER_HEARTBEAT_CALL) &&
                !intent.hasExtra("conversationId") && !intent.hasExtra(EXTRA_OPEN_MODEL_SETTINGS) &&
                !intent.hasExtra(EXTRA_OPEN_USAGE_TRACKER)
        }
        ShareHandler(backStack)

        SharedTransitionLayout {
            CompositionLocalProvider(
                LocalPromptDrafts provides promptDrafts,
                LocalNavController provides Navigator(backStack),
                LocalSharedTransitionScope provides this,
                LocalSettings provides settings,
                LocalHighlighter provides highlighter,
                LocalToaster provides toastState,
                LocalTTSState provides tts,
                LocalASRState provides asr,
            ) {
                Toaster(
                    state = toastState,
                    darkTheme = LocalDarkMode.current,
                    richColors = true,
                    alignment = Alignment.TopCenter,
                    showCloseButton = true,
                )
                TTSController()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    NavDisplay(
                        backStack = backStack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        modifier = Modifier.fillMaxSize(),
                        onBack = {
                            val leavingChat = backStack.lastOrNull() as? Screen.Chat
                            answerInvite?.takeIf { it.conversationId == leavingChat?.id }?.let {
                                finishHeartbeatAnswerRoute(it.id)
                            }
                            backStack.removeLastOrNull()
                        },
                        transitionSpec = {
                            if (backStack.size == 1) fadeIn() togetherWith fadeOut()
                            else {
                                slideInHorizontally(tween(280)) { it / 5 } + fadeIn(tween(200)) togetherWith
                                    slideOutHorizontally(tween(280)) { -it / 8 } + fadeOut(tween(200))
                            }
                        },
                        popTransitionSpec = {
                            slideInHorizontally(tween(280)) { -it / 8 } + fadeIn(tween(200)) togetherWith
                                slideOutHorizontally(tween(280)) { it / 5 } + fadeOut(tween(200))
                        },
                        predictivePopTransitionSpec = {
                            slideInHorizontally(tween(280)) { -it / 8 } + fadeIn(tween(200)) togetherWith
                                slideOutHorizontally(tween(280)) { it / 5 } + fadeOut(tween(200))
                        },
                        entryProvider = entryProvider {
                            entry<Screen.Chat>(
                                metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                        + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                            ) { key ->
                                val momentTarget = momentsRoute?.takeIf {
                                    it.conversationId.toString() == key.id && backStack.lastOrNull() == key
                                }
                                ChatPage(
                                    id = Uuid.parse(key.id),
                                    text = key.text,
                                    files = key.files.map { it.toUri() },
                                    nodeId = key.nodeId?.let { Uuid.parse(it) },
                                    jumpRequestId = key.jumpRequestId,
                                    initialAssistantId = key.initialAssistantId?.let(Uuid::parseOrNull),
                                    heartbeatAnswerId = answerInvite?.takeIf {
                                        it.conversationId == key.id && backStack.lastOrNull() == key
                                    }?.id,
                                    onHeartbeatAnswerHandled = ::finishHeartbeatAnswerRoute,
                                    requestedMomentsScopeId = momentTarget?.scopeId,
                                    onMomentsRouteHandled = momentTarget?.let { target ->
                                        {
                                            if (pendingMomentsRoute == target) pendingMomentsRoute = null
                                        }
                                    },
                                )
                            }

                            entry<Screen.ShareHandler> { key ->
                                ShareHandlerPage(
                                    text = key.text,
                                    image = key.streamUri
                                )
                            }

                            entry<Screen.History> {
                                HistoryPage()
                            }

                            entry<Screen.Favorite> {
                                FavoritePage()
                            }

                            entry<Screen.Assistant> {
                                AssistantPage()
                            }

                            entry<Screen.AssistantDetail> { key ->
                                AssistantDetailPage(key.id)
                            }

                            entry<Screen.AssistantAlbum> { key ->
                                AssistantAlbumPage(key.id)
                            }

                            entry<Screen.AssistantBasic> { key ->
                                AssistantBasicPage(key.id)
                            }

                            entry<Screen.AssistantPrompt> { key ->
                                AssistantPromptPage(key.id)
                            }

                            entry<Screen.AssistantMemory> { key ->
                                AssistantMemoryPage(key.id)
                            }

                            entry<Screen.AssistantRequest> { key ->
                                AssistantRequestPage(key.id)
                            }

                            entry<Screen.AssistantMcp> { key ->
                                AssistantMcpPage(key.id)
                            }

                            entry<Screen.AssistantLocalTool> { key ->
                                AssistantLocalToolPage(key.id)
                            }

                            entry<Screen.AssistantInjections> { key ->
                                AssistantExtensionsPage(key.id)
                            }

                            entry<Screen.Translator> {
                                TranslatorPage()
                            }

                            entry<Screen.Setting> {
                                SettingPage()
                            }

                            entry<Screen.SettingsLookup> { SettingsLookup() }
                            entry<Screen.LookupModel> { SettingModelPage(initialItem = it.index) }
                            entry<Screen.LookupSpeech> { SettingSpeechPage(initialTab = it.tab) }

                            entry<Screen.Backup> {
                                BackupPage()
                            }

                            entry<Screen.WebView> { key ->
                                WebViewPage(key.url, key.content)
                            }

                            entry<Screen.SettingTheme> {
                                SettingThemePage()
                            }

                            entry<Screen.SettingLiquidGlass> {
                                SettingLiquidGlassPage()
                            }

                            entry<Screen.SettingPreferences> {
                                SettingPreferencesPage()
                            }

                            entry<Screen.SettingPreferencesTheme> {
                                SettingPreferencesThemePage()
                            }

                            entry<Screen.SettingPreferencesNotification> {
                                SettingPreferencesNotificationPage()
                            }

                            entry<Screen.SettingPreferencesGeneral> {
                                SettingPreferencesGeneralPage()
                            }

                            entry<Screen.SettingPreferencesUI> {
                                SettingPreferencesUIPage()
                            }

                            entry<Screen.SettingProvider> {
                                SettingProviderPage()
                            }

                            entry<Screen.SettingProviderDetail> { key ->
                                val id = Uuid.parse(key.providerId)
                                SettingProviderDetailPage(id = id)
                            }

                            entry<Screen.SettingImageReference> {
                                SettingImageReferencePage()
                            }
                            entry<Screen.Stickers> {
                                me.rerere.rikkahub.ui.pages.setting.StickerPage()
                            }

                            entry<Screen.SettingModels> {
                                SettingModelPage()
                            }

                            entry<Screen.SettingAbout> {
                                SettingAboutPage()
                            }

                            entry<Screen.SettingUserGuide> {
                                SettingUserGuidePage()
                            }

                            entry<Screen.SettingUserGuideAssistant> {
                                SettingUserGuideAssistantPage()
                            }

                            entry<Screen.SettingSearch> {
                                SettingSearchPage()
                            }

                            entry<Screen.SettingSearchDetail> { key ->
                                val id = Uuid.parse(key.serviceId)
                                SettingSearchDetailPage(id)
                            }

                            entry<Screen.SettingSpeech> {
                                SettingSpeechPage()
                            }

                            entry<Screen.SettingMcp> {
                                SettingMcpPage()
                            }

                            entry<Screen.SettingFiles> {
                                SettingFilesPage()
                            }

                            entry<Screen.UsageTracker> {
                                val assistant = settings.getCurrentAssistant()
                                val scope = rememberCoroutineScope()
                                UsageTrackerPage(
                                    onBack = {
                                        backStack.removeLastOrNull()
                                    },
                                    usageStatsToolEnabled = assistant.localTools.contains(LocalToolOption.UsageStats),
                                    usageReminderConfig = settings.usageReminderConfig,
                                    usageReminderState = settings.usageReminderState,
                                    onUsageStatsToolEnabledChange = { enabled ->
                                        val localTools = if (enabled) {
                                            assistant.localTools + LocalToolOption.UsageStats
                                        } else {
                                            assistant.localTools - LocalToolOption.UsageStats
                                        }
                                        scope.launch {
                                            settingsStore.update { current ->
                                                current.copy(
                                                    assistants = current.assistants.map {
                                                        if (it.id == assistant.id) {
                                                            it.copy(localTools = localTools.distinct())
                                                        } else {
                                                            it
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    },
                                    onUsageReminderConfigChange = { config ->
                                        scope.launch {
                                            settingsStore.update { current ->
                                                current.copy(usageReminderConfig = config)
                                            }
                                            UsageReminderService.sync(context, config, settings.usageReminderState)
                                        }
                                    },
                                    onUsageReminderStateChange = { state ->
                                        scope.launch {
                                            settingsStore.update { current ->
                                                current.copy(usageReminderState = state)
                                            }
                                        }
                                    },
                                )
                            }

                            entry<Screen.Weather> {
                                WeatherPage()
                            }

                            entry<Screen.Developer> {
                                DeveloperPage()
                            }

                            entry<Screen.Debug> {
                                DebugPage()
                            }

                            entry<Screen.Log> {
                                LogPage()
                            }

                            entry<Screen.Extensions> {
                                ExtensionsPage()
                            }

                            entry<Screen.QuickMessages> {
                                QuickMessagesPage()
                            }

                            entry<Screen.Prompts> {
                                PromptPage()
                            }

                            entry<Screen.Skills> {
                                SkillsPage()
                            }

                            entry<Screen.SkillDetail> { key ->
                                SkillDetailPage(skillName = key.skillName)
                            }

                            entry<Screen.MessageSearch> {
                                SearchPage()
                            }

                            entry<Screen.Stats> {
                                StatsPage()
                            }
                        }
                    )
                    currentHeartbeatInvite?.takeIf { it.heartbeatCaller != null && it.id != requestedAnswer }?.let { invitation ->
                        HeartbeatIncomingCallBanner(
                            invitation = invitation,
                            onAnswer = { requestHeartbeatVoiceCallAnswer(invitation.id) },
                            onDecline = { chatService.declineHeartbeatVoiceCall(invitation.id) },
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    }
                    if (normalLaunch && currentHeartbeatInvite == null && pendingMomentsRoute == null &&
                        requestedAnswer == null && !settings.init && migrationState !is MigrationState.Migrating &&
                        backStack.size == 1 && backStack.lastOrNull() is Screen.Chat
                    ) {
                        FeatureUpdateGuideDialog {
                            backStack.add(Screen.Setting)
                            backStack.add(Screen.SettingsLookup)
                        }
                    }
                    AnimatedVisibility(
                        visible = migrationState is MigrationState.Migrating,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val state = migrationState as? MigrationState.Migrating
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = stringResource(R.string.db_migrating),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                if (state != null) {
                                    Text(
                                        text = "v${state.from} → v${state.to}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    startupNotice?.takeIf { migrationState !is MigrationState.Migrating }?.let { notice ->
                        AlertDialog(
                            onDismissRequest = {
                                notice.onDismiss?.invoke()
                                AppStartupNoticeRegistry.clear(notice.id)
                            },
                            title = { Text(notice.title) },
                            text = { Text(notice.message) },
                            confirmButton = {
                                val actionLabel = notice.actionLabel
                                if (actionLabel != null) {
                                    TextButton(
                                        onClick = {
                                            notice.onAction?.invoke()
                                            AppStartupNoticeRegistry.clear(notice.id)
                                        },
                                    ) {
                                        Text(actionLabel)
                                    }
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = {
                                        notice.onDismiss?.invoke()
                                        AppStartupNoticeRegistry.clear(notice.id)
                                    },
                                ) {
                                    Text(notice.dismissLabel ?: stringResource(android.R.string.ok))
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

sealed interface Screen : NavKey {
    @Serializable
    data class Chat(
        val id: String,
        val text: String? = null,
        val files: List<String> = emptyList(),
        val nodeId: String? = null,
        val initialAssistantId: String? = null,
        val jumpRequestId: String? = null,
    ) : Screen

    @Serializable
    data class ShareHandler(val text: String, val streamUri: String? = null) : Screen

    @Serializable
    data object History : Screen

    @Serializable
    data object Favorite : Screen

    @Serializable
    data object Assistant : Screen

    @Serializable
    data class AssistantDetail(val id: String) : Screen

    @Serializable
    data class AssistantAlbum(val id: String) : Screen

    @Serializable
    data class AssistantBasic(val id: String) : Screen

    @Serializable
    data class AssistantPrompt(val id: String) : Screen

    @Serializable
    data class AssistantMemory(val id: String) : Screen

    @Serializable
    data class AssistantRequest(val id: String) : Screen

    @Serializable
    data class AssistantMcp(val id: String) : Screen

    @Serializable
    data class AssistantLocalTool(val id: String) : Screen

    @Serializable
    data class AssistantInjections(val id: String) : Screen

    @Serializable
    data object Translator : Screen

    @Serializable
    data object Setting : Screen

    @Serializable
    data object SettingsLookup : Screen

    @Serializable
    data class LookupModel(val index: Int) : Screen

    @Serializable
    data class LookupSpeech(val tab: Int) : Screen

    @Serializable
    data object Backup : Screen

    @Serializable
    data class WebView(val url: String = "", val content: String = "") : Screen

    @Serializable
    data object SettingTheme : Screen

    @Serializable
    data object SettingLiquidGlass : Screen

    @Serializable
    data object SettingPreferences : Screen

    @Serializable
    data object SettingPreferencesTheme : Screen

    @Serializable
    data object SettingPreferencesNotification : Screen

    @Serializable
    data object SettingPreferencesGeneral : Screen

    @Serializable
    data object SettingPreferencesUI : Screen

    @Serializable
    data object SettingProvider : Screen

    @Serializable
    data class SettingProviderDetail(val providerId: String) : Screen

    @Serializable
    data object SettingImageReference : Screen

    @Serializable
    data object Stickers : Screen

    @Serializable
    data object SettingModels : Screen

    @Serializable
    data object SettingAbout : Screen

    @Serializable
    data object SettingUserGuide : Screen

    @Serializable
    data object SettingUserGuideAssistant : Screen

    @Serializable
    data object SettingSearch : Screen

    @Serializable
    data class SettingSearchDetail(val serviceId: String) : Screen

    @Serializable
    data object SettingSpeech : Screen

    @Serializable
    data object SettingMcp : Screen

    @Serializable
    data object SettingFiles : Screen

    @Serializable
    data object UsageTracker : Screen

    @Serializable
    data object Weather : Screen

    @Serializable
    data object Developer : Screen

    @Serializable
    data object Debug : Screen

    @Serializable
    data object Log : Screen

    @Serializable
    data object Extensions : Screen

    @Serializable
    data object QuickMessages : Screen

    @Serializable
    data object Prompts : Screen

    @Serializable
    data object Skills : Screen

    @Serializable
    data class SkillDetail(val skillName: String) : Screen

    @Serializable
    data object MessageSearch : Screen

    @Serializable
    data object Stats : Screen
}
