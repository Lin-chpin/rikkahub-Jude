package me.rerere.rikkahub

import android.app.Application
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.common.android.appTempFolder
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import okhttp3.ConnectionPool
import com.whl.quickjs.android.QuickJSLoader
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.ai.gemini.GeminiOAuthAccountRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.RestoreFailedException
import me.rerere.rikkahub.local.LocalBuildIntegration
import me.rerere.rikkahub.service.HeartbeatCallForegroundObserver
import me.rerere.rikkahub.service.MomentsNotifications
import me.rerere.rikkahub.service.ModelCatalogAutoSync
import me.rerere.rikkahub.service.MomentsReplyScheduler
import me.rerere.rikkahub.service.UsageReminderService
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.utils.JsonInstant
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin

private const val TAG = "RikkaHubApp"

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val USAGE_REMINDER_MONITOR_CHANNEL_ID = "usage_reminder_monitor"
const val USAGE_LIMIT_REMINDER_CHANNEL_ID = "usage_limit_reminder"

class RikkaHubApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticLogStore.initialize(filesDir)
        DiagnosticLogStore.record(
            DiagnosticEventKind.APP_START,
            mapOf(DiagnosticField.SOURCE to DiagnosticValue.EnumValue("cold_start")),
        )
        try {
            val restored = runBlocking(Dispatchers.IO) {
                BackupManager.applyPendingRestore(this@RikkaHubApp, JsonInstant)
            }
            if (restored) {
                Toast.makeText(this, R.string.backup_page_restore_success, Toast.LENGTH_LONG).show()
            }
        } catch (e: RestoreFailedException) {
            Log.e(TAG, "Backup restore rolled back", e)
            Toast.makeText(this, "备份恢复失败，已保留原数据。请重新导入备份。", Toast.LENGTH_LONG).show()
        }
        startKoin {
            androidLogger()
            androidContext(this@RikkaHubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        if (filesDir.resolve(".managed-restore").exists()) {
            runBlocking(Dispatchers.IO) {
                get<FilesManager>().recoverManagedFiles {
                    get<SettingsStore>().replaceImportedSettings(JsonInstant.decodeFromString(it))
                }
            }
        }
        this.createNotificationChannel()
        registerActivityLifecycleCallbacks(HeartbeatCallForegroundObserver(this))
        get<MomentsNotifications>().createChannels()

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // Init QuickJS native library
        QuickJSLoader.init()

        // delete temp files
        deleteTempFiles()

        // sync upload files to DB
        syncManagedFiles()

        // Init remote config
        get<FirebaseRemoteConfig>().apply {
            setConfigSettingsAsync(remoteConfigSettings {
                minimumFetchIntervalInSeconds = 1800
            })
            setDefaultsAsync(R.xml.remote_config_defaults)
            fetchAndActivate()
        }

        // Start usage reminders if enabled in settings
        startUsageReminderIfEnabled()

        // Clear stale OkHttp connections when returning to foreground. Screen-off / Doze
        // can silently kill idle HTTP/2 connections; reusing them makes requests hang until
        // read timeout. Evict the pool on resume so the next request always uses a fresh connection.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_START) {
                    runCatching { get<ConnectionPool>().evictAll() }
                        .onFailure { Log.e(TAG, "evictAll connections failed", it) }
                    get<AppScope>().launch(Dispatchers.IO) { get<ModelCatalogAutoSync>().onForeground() }
                    get<MomentsReplyScheduler>().sync()
                    get<AppScope>().launch(Dispatchers.IO) {
                        get<GeminiOAuthAccountRepository>().warmCredentialsIfNeeded()
                    }
                }
            }
        })

        LocalBuildIntegration.onApplicationCreated(this)
        // Application can also be created by a background broadcast before any Activity starts.
        get<MomentsReplyScheduler>().sync(allowImmediate = false)

        // Increment launch count
        incrementLaunchCount()

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    private fun incrementLaunchCount() {
        get<AppScope>().launch {
            runCatching {
                val store = get<SettingsStore>()
                Log.i(TAG, "incrementLaunchCount: ${store.incrementLaunchCount()}")
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun deleteTempFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            val dir = appTempFolder
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }
    }

    private fun syncManagedFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<FilesManager>().syncFolder()
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun startUsageReminderIfEnabled() {
        get<AppScope>().launch {
            runCatching {
                delay(500)
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                val hasAiLock = settings.usageReminderState.allLocks().values.any {
                    it.source == "ai_tool" && it.lockedUntilMillis > System.currentTimeMillis()
                }
                if (settings.usageReminderConfig.rules.any { it.enabled } || hasAiLock) {
                    UsageReminderService.sync(this@RikkaHubApp, settings.usageReminderConfig, settings.usageReminderState)
                }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.e(TAG, "startUsageReminderIfEnabled failed", it)
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val usageReminderMonitorChannel = NotificationChannelCompat
            .Builder(USAGE_REMINDER_MONITOR_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_usage_reminder_monitor))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(usageReminderMonitorChannel)

        val usageLimitReminderChannel = NotificationChannelCompat
            .Builder(USAGE_LIMIT_REMINDER_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
            .setName(getString(R.string.notification_channel_usage_limit_reminder))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(usageLimitReminderChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
    }
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob()
        + Dispatchers.Main
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "AppScope exception", e)
    }
)
