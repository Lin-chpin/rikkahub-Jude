package me.rerere.rikkahub.service

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.common.android.Logging
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.EXTRA_OPEN_USAGE_TRACKER
import me.rerere.rikkahub.R
import me.rerere.rikkahub.USAGE_LIMIT_REMINDER_CHANNEL_ID
import me.rerere.rikkahub.USAGE_REMINDER_MONITOR_CHANNEL_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.usagetracker.UsageReminderAppState
import me.rerere.usagetracker.UsageReminderConfig
import me.rerere.usagetracker.UsageReminderLock
import me.rerere.usagetracker.UsageReminderPolicy
import me.rerere.usagetracker.UsageReminderRule
import me.rerere.usagetracker.UsageReminderState
import me.rerere.usagetracker.UsageStatsReader
import me.rerere.usagetracker.todayKey
import org.koin.android.ext.android.inject
import org.koin.java.KoinJavaComponent
import java.text.DateFormat
import java.util.Date
import kotlin.math.absoluteValue

private const val TAG = "UsageReminderService"

class UsageReminderService : Service() {
    private val settingsStore by inject<SettingsStore>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var reader: UsageStatsReader
    private var monitorJob: Job? = null
    private val commands = Mutex()
    private var latestStart = 0
    private var nextRuleCheck = 0L
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (latestStart != 0) enqueue(null, latestStart)
        }
    }
    private var lockNoticeView: View? = null
    private var lockNoticeSignature: String? = null
    private var lockNoticeJob: Job? = null
    private val lastLockNotificationSignatures = mutableMapOf<String?, String>()
    private var legacyUntargetedLockNotificationCleared = false
    private var lastTargetRedirectPackageName: String? = null
    private var lastTargetRedirectAtMillis: Long = 0L

    override fun onCreate() {
        super.onCreate()
        reader = UsageStatsReader(this)
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID_MONITOR, buildMonitorNotification())
            monitorForeground.value = true
        } catch (failure: RuntimeException) {
            logUsageLock("Unable to enter foreground", failure)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        latestStart = startId
        enqueue(intent, startId)
        return START_STICKY
    }

    private fun enqueue(intent: Intent?, startId: Int) {
        scope.launch {
            // Keep lock/unlock order even if a settings transaction suspends between two commands.
            commands.withLock {
                monitorJob?.cancelAndJoin()
                try {
                    when (intent?.action) {
                        ACTION_LOCK -> lockUntil(
                            lockedUntilMillis = intent.getLongExtra(EXTRA_LOCKED_UNTIL_MILLIS, 0L),
                            reason = intent.getStringExtra(EXTRA_LOCK_REASON).orEmpty(),
                            source = intent.getStringExtra(EXTRA_LOCK_SOURCE).orEmpty().ifBlank { "ai_tool" },
                            targetPackageName = intent.getStringExtra(EXTRA_LOCK_TARGET_PACKAGE_NAME),
                            targetLabel = intent.getStringExtra(EXTRA_LOCK_TARGET_LABEL).orEmpty(),
                        )
                        ACTION_UNLOCK -> clearLocks(source = "ai_tool", targetPackageName = intent.getStringExtra(EXTRA_PACKAGE_NAME))
                        ACTION_IGNORE_TODAY -> intent.getStringExtra(EXTRA_PACKAGE_NAME)?.let { ignoreToday(it) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logUsageLock("Usage command failed", failure)
                }
                if (latestStart == startId) startMonitoring(startId)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        monitorForeground.value = false
        monitorJob?.cancel()
        unregisterReceiver(screenReceiver)
        removeLockNotice()
        scope.cancel()
        super.onDestroy()
    }

    private fun logUsageLock(message: String, throwable: Throwable? = null) {
        if (throwable == null) {
            Log.i(TAG, message)
            Logging.log("UsageLock", message)
        } else {
            Log.e(TAG, message, throwable)
            Logging.log("UsageLock", "$message\nerror=${throwable.message.orEmpty()}")
        }
    }

    private fun startMonitoring(startId: Int) {
        monitorJob = scope.launch {
            nextRuleCheck = 0L
            while (isActive) {
                val checkStartedAt = SystemClock.elapsedRealtime()
                val nextDelay = try {
                    checkUsageRules() ?: run {
                        stopSelf(startId)
                        return@launch
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logUsageLock("checkUsageRules failed", failure)
                    UsageReminderPolicy.RULE_INTERVAL_MILLIS
                }
                val elapsed = SystemClock.elapsedRealtime() - checkStartedAt
                delay((nextDelay - elapsed).coerceAtLeast(MIN_MONITOR_DELAY_MILLIS))
            }
        }
    }

    private suspend fun checkUsageRules(): Long? {
        val settings = settingsStore.settingsFlowRaw.first()
        val now = System.currentTimeMillis()
        val storedLocks = settings.usageReminderState.allLocks().values
        if (!settings.usageReminderConfig.lockEnabled) {
            if (storedLocks.any { it.source == "ai_tool" }) {
                clearLocks(source = "ai_tool")
            }
        } else if (storedLocks.any { it.source == "ai_tool" && it.lockedUntilMillis <= now }) {
            logUsageLock("checkUsageRules: clearing expired AI locks")
            clearLocks(source = "ai_tool", expiredAtMillis = now)
        }

        val config = settings.usageReminderConfig
        val activeLocks = UsageReminderPolicy.activeLocks(config, settings.usageReminderState, now)
        if (activeLocks.none { it.targetPackageName == null } && !legacyUntargetedLockNotificationCleared) {
            NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID_LOCK)
            legacyUntargetedLockNotificationCleared = true
        }
        if (!hasNotificationPermission(this)) return null
        val rules = config.rules.filter { it.enabled }
        if (activeLocks.isEmpty() && rules.isEmpty()) return null
        activeLocks.forEach(::sendLockNotification)
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (!screenOn) {
            removeLockNotice()
            return UsageReminderPolicy.nextCheckMillis(false, activeLocks, now, null)
        }

        val access = reader.hasUsageAccess()
        if (!access && activeLocks.isEmpty()) return null
        val elapsed = SystemClock.elapsedRealtime()
        val rulesDue = rules.isNotEmpty() && elapsed >= nextRuleCheck
        if (access && (rulesDue || activeLocks.any { it.targetPackageName != null })) {
            val snapshot = reader.reminderSnapshot(rulesDue)
            if (!getSystemService(PowerManager::class.java).isInteractive) {
                return UsageReminderPolicy.nextCheckMillis(false, activeLocks, now, null)
            }
            val target = activeLocks.firstOrNull {
                it.targetPackageName != null && it.targetPackageName == snapshot.foreground &&
                    it.targetPackageName != packageName && it.lockedUntilMillis > System.currentTimeMillis()
            }
            if (target != null) {
                redirectTargetToHome(target)
                showCenterLockNotice(target)
            } else {
                removeLockNotice()
            }
            if (rulesDue) {
                val today = todayKey()
                val previous = settings.usageReminderState
                val states = previous.appStates.takeIf { previous.date == today }.orEmpty()
                val updates = mutableMapOf<String, UsageReminderAppState>()
                val notifications = mutableListOf<Pair<UsageReminderRule, UsageReminderAppState>>()
                for (rule in rules) {
                    val name = rule.packageName
                    val current = states[name] ?: UsageReminderAppState()
                    val lastStart = maxOf(current.lastEventTimeMillis, snapshot.latestStarts[name] ?: 0L)
                    val evaluation = UsageReminderPolicy.evaluate(
                        current.copy(lastEventTimeMillis = lastStart),
                        snapshot.usageMillis[name] ?: 0L,
                        rule.thresholdMinutes,
                    )
                    if (evaluation.state != current) updates[name] = evaluation.state
                    if (evaluation.shouldNotify) notifications += rule to evaluation.state
                }
                if (previous.date != today || updates.isNotEmpty()) {
                    settingsStore.update { current ->
                        val live = current.usageReminderState
                        if (live.date != previous.date || current.usageReminderConfig != config ||
                            updates.keys.any { live.appStates[it] != previous.appStates[it] }
                        ) {
                            notifications.clear()
                            current
                        } else {
                            val base = live.appStates.takeIf { live.date == today }.orEmpty()
                            current.copy(usageReminderState = live.copy(date = today, appStates = base + updates))
                        }
                    }
                    notifications.forEach { (rule, state) ->
                        sendLimitNotification(rule, state.lastReminderUsageMillis, state.reminderCount, config.reminderMessages)
                    }
                }
            }
        }
        if (rulesDue) nextRuleCheck = elapsed + UsageReminderPolicy.RULE_INTERVAL_MILLIS
        return UsageReminderPolicy.nextCheckMillis(
            true, activeLocks, now, (nextRuleCheck - elapsed).takeIf { rules.isNotEmpty() },
        )
    }

    private suspend fun lockUntil(
        lockedUntilMillis: Long,
        reason: String,
        source: String,
        targetPackageName: String?,
        targetLabel: String,
    ) {
        val now = System.currentTimeMillis()
        if (lockedUntilMillis <= now) return
        if (!hasNotificationPermission(this)) return
        val lock = UsageReminderLock(
            lockedUntilMillis = lockedUntilMillis,
            reason = reason,
            source = source,
            targetPackageName = targetPackageName,
            targetLabel = targetLabel,
        )
        settingsStore.update { current ->
            if (!current.usageReminderConfig.lockEnabled) return@update current
            current.copy(
                usageReminderState = current.usageReminderState.withLocks(
                    current.usageReminderState.allLocks() + (lock.storageKey() to lock)
                )
            )
        }
    }

    private suspend fun clearLocks(
        source: String? = null,
        targetPackageName: String? = null,
        expiredAtMillis: Long? = null,
    ) {
        val removedLocks = removeStoredLocks(this, settingsStore, source, targetPackageName, expiredAtMillis)
        removedLocks.forEach { lock ->
            if (lock.targetPackageName == null) legacyUntargetedLockNotificationCleared = true
            lastLockNotificationSignatures.remove(lock.targetPackageName)
        }
        logUsageLock(
            "clearLocks: source=$source target=$targetPackageName expiredAt=$expiredAtMillis " +
                "removed=${removedLocks.map { it.targetPackageName }}"
        )
        removeLockNotice()
    }

    private fun redirectTargetToHome(lock: UsageReminderLock) {
        val targetPackageName = lock.targetPackageName ?: return
        val now = System.currentTimeMillis()
        if (
            targetPackageName == lastTargetRedirectPackageName &&
            now - lastTargetRedirectAtMillis < TARGET_REDIRECT_COOLDOWN_MILLIS
        ) {
            return
        }
        lastTargetRedirectPackageName = targetPackageName
        lastTargetRedirectAtMillis = now
        logUsageLock("redirectTargetToHome: launching HOME target=$targetPackageName")
        runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        }.onSuccess {
            logUsageLock("redirectTargetToHome: HOME intent sent target=$targetPackageName")
        }.onFailure {
            logUsageLock("redirectTargetToHome: HOME intent failed target=$targetPackageName", it)
        }
    }

    private fun showCenterLockNotice(lock: UsageReminderLock) {
        if (!canDrawOverlays(this)) {
            logUsageLock(
                "showCenterLockNotice: overlay permission missing target=${lock.targetPackageName}, " +
                    "send notification fallback"
            )
            sendLockNotification(lock)
            return
        }
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val unlockText = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(lock.lockedUntilMillis))
        val targetText = lock.targetLabel
            .ifBlank { lock.targetPackageName.orEmpty() }
            .ifBlank { getString(R.string.usage_lock_overlay_title) }
        val signature = buildString {
            append("notice|")
            append(lock.targetPackageName.orEmpty())
            append('|')
            append(lock.lockedUntilMillis)
            append('|')
            append(lock.reason)
        }
        if (lockNoticeView != null && lockNoticeSignature == signature) {
            return
        }
        removeLockNotice()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28.dp(), 22.dp(), 28.dp(), 24.dp())
            background = frostedPanelDrawable(
                color = Color.argb(218, 255, 255, 255),
                radius = 28.dp().toFloat(),
            )
            isClickable = false
            isFocusable = false
        }
        content.addView(TextView(this).apply {
            text = targetText
            setTextColor(Color.rgb(15, 23, 42))
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        content.addView(TextView(this).apply {
            text = getString(R.string.usage_lock_overlay_until, unlockText)
            setTextColor(Color.rgb(51, 65, 85))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8.dp(), 0, 0)
        })
        if (lock.reason.isNotBlank()) {
            content.addView(TextView(this).apply {
                text = lock.reason
                setTextColor(Color.rgb(71, 85, 105))
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, 8.dp(), 0, 0)
            })
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            lockOverlayFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            ),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = 24
            }
        }
        runCatching {
            windowManager.addView(content, params)
        }.onSuccess {
            logUsageLock(
                "showCenterLockNotice: notice added target=${lock.targetPackageName} " +
                    "until=${lock.lockedUntilMillis}"
            )
            lockNoticeView = content
            lockNoticeSignature = signature
            lockNoticeJob?.cancel()
            lockNoticeJob = scope.launch {
                delay(TARGET_REDIRECT_NOTICE_MILLIS)
                if (lockNoticeSignature == signature) {
                    logUsageLock("showCenterLockNotice: auto remove notice target=${lock.targetPackageName}")
                    removeLockNotice()
                }
            }
        }.onFailure {
            logUsageLock("showCenterLockNotice: addView failed target=${lock.targetPackageName}", it)
            sendLockNotification(lock)
        }
    }

    private fun removeLockNotice() {
        lockNoticeJob?.cancel()
        lockNoticeJob = null
        val view = lockNoticeView ?: return
        runCatching {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view)
        }
        lockNoticeView = null
        lockNoticeSignature = null
    }

    private fun Int.dp(): Int {
        return (this * resources.displayMetrics.density).toInt()
    }

    private fun frostedPanelDrawable(color: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            setStroke(1, Color.argb(44, 255, 255, 255))
        }
    }

    private fun sendLockNotification(lock: UsageReminderLock) {
        val notificationTag = lock.targetPackageName
        val notificationId = lockNotificationId(lock)
        val signature = buildString {
            append(lock.createdAtMillis)
            append('|')
            append(lock.lockedUntilMillis)
            append('|')
            append(lock.targetPackageName.orEmpty())
            append('|')
            append(lock.reason)
        }
        if (lastLockNotificationSignatures[notificationTag] == signature) {
            return
        }
        val unlockText = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(lock.lockedUntilMillis))
        val reasonText = lock.reason.ifBlank { getString(R.string.usage_lock_overlay_title) }
        val content = if (canDrawOverlays(this)) {
            buildString {
                append(reasonText)
                append('\n')
                append(getString(R.string.usage_lock_overlay_until, unlockText))
            }
        } else {
            getString(
                R.string.usage_lock_notification_content,
                reasonText,
                unlockText,
            )
        }
        val notificationManager = NotificationManagerCompat.from(this)
        runCatching {
            if (notificationTag != null) {
                // Clear the untagged notification posted by older releases for this app.
                notificationManager.cancel(notificationId)
            }
            notificationManager.notify(
                notificationTag,
                notificationId,
                NotificationCompat.Builder(this, USAGE_LIMIT_REMINDER_CHANNEL_ID)
                    .setSmallIcon(R.drawable.small_icon)
                    .setContentTitle(getString(R.string.usage_lock_notification_title))
                    .setContentText(content)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .build()
            )
            lastLockNotificationSignatures[notificationTag] = signature
            if (notificationTag == null) legacyUntargetedLockNotificationCleared = false
        }.onFailure {
            logUsageLock("sendLockNotification: notify failed target=${lock.targetPackageName}", it)
        }
    }

    private suspend fun ignoreToday(packageName: String) {
        settingsStore.update { settings ->
            val today = todayKey()
            val state = settings.usageReminderState.takeIf { it.date == today } ?: UsageReminderState(
                date = today,
                locks = settings.usageReminderState.allLocks(),
            )
            val nextStates = state.appStates.toMutableMap()
            val current = nextStates[packageName] ?: UsageReminderAppState()
            nextStates[packageName] = current.copy(ignored = true)
            settings.copy(
                usageReminderState = state.copy(appStates = nextStates)
            )
        }
        NotificationManagerCompat.from(this).cancel(notificationIdFor(packageName))
    }

    private fun buildMonitorNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_USAGE_TRACKER,
            Intent(this, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_OPEN_USAGE_TRACKER, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, USAGE_REMINDER_MONITOR_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.usage_reminder_monitor_title))
            .setContentText(getString(R.string.usage_reminder_monitor_desc))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
    }

    private fun sendLimitNotification(
        rule: UsageReminderRule,
        usageMillis: Long,
        reminderCount: Int,
        reminderMessages: List<String>,
    ) {
        val contentIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_USAGE_TRACKER + notificationIdFor(rule.packageName),
            Intent(this, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_OPEN_USAGE_TRACKER, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val content = buildReminderContent(rule.label, usageMillis, reminderMessages)
        val builder = NotificationCompat.Builder(this, USAGE_LIMIT_REMINDER_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(
                getString(
                    R.string.usage_reminder_limit_title,
                    rule.label,
                    rule.thresholdMinutes,
                )
            )
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)

        if (reminderCount < UsageReminderPolicy.AUTO_IGNORE_AFTER_REMINDERS) {
            builder.addAction(
                R.drawable.small_icon,
                getString(R.string.usage_reminder_ignore_today),
                PendingIntent.getService(
                    this,
                    REQUEST_IGNORE_BASE + notificationIdFor(rule.packageName),
                    Intent(this, UsageReminderService::class.java).apply {
                        action = ACTION_IGNORE_TODAY
                        putExtra(EXTRA_PACKAGE_NAME, rule.packageName)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }

        NotificationManagerCompat.from(this).notify(notificationIdFor(rule.packageName), builder.build())
    }

    private fun buildReminderContent(appLabel: String, usageMillis: Long, reminderMessages: List<String>): String {
        val message = reminderMessages.filter { it.isNotBlank() }.randomOrNull().orEmpty()
        return getString(
            R.string.usage_reminder_limit_content,
            appLabel,
            formatDuration(usageMillis),
            message,
        ).trimEnd()
    }

    private fun formatDuration(millis: Long): String {
        val minutes = millis / 60_000L
        val hours = minutes / 60L
        val restMinutes = minutes % 60L
        return when {
            hours > 0L -> getString(R.string.usage_reminder_duration_hours, hours, restMinutes)
            minutes > 0L -> getString(R.string.usage_reminder_duration_minutes, minutes)
            millis > 0L -> getString(R.string.usage_reminder_duration_less_than_minute)
            else -> getString(R.string.usage_reminder_duration_zero)
        }
    }

    companion object {
        private val monitorForeground = kotlinx.coroutines.flow.MutableStateFlow(false)
        internal val foreground: kotlinx.coroutines.flow.StateFlow<Boolean> = monitorForeground

        const val ACTION_START = "me.rerere.rikkahub.usage_reminder.START"
        const val ACTION_STOP = "me.rerere.rikkahub.usage_reminder.STOP"
        const val ACTION_IGNORE_TODAY = "me.rerere.rikkahub.usage_reminder.IGNORE_TODAY"
        const val ACTION_LOCK = "me.rerere.rikkahub.usage_reminder.LOCK"
        const val ACTION_UNLOCK = "me.rerere.rikkahub.usage_reminder.UNLOCK"
        private const val EXTRA_PACKAGE_NAME = "packageName"
        const val EXTRA_LOCKED_UNTIL_MILLIS = "lockedUntilMillis"
        const val EXTRA_LOCK_REASON = "lockReason"
        const val EXTRA_LOCK_SOURCE = "lockSource"
        const val EXTRA_LOCK_TARGET_PACKAGE_NAME = "lockTargetPackageName"
        const val EXTRA_LOCK_TARGET_LABEL = "lockTargetLabel"
        private const val NOTIFICATION_ID_MONITOR = 200_100
        private const val NOTIFICATION_ID_LOCK = 200_101
        private const val NOTIFICATION_ID_LOCK_BASE = 220_000
        private const val REQUEST_OPEN_USAGE_TRACKER = 200_200
        private const val REQUEST_IGNORE_BASE = 200_300
        private const val MIN_MONITOR_DELAY_MILLIS = 100L
        private const val TARGET_REDIRECT_NOTICE_MILLIS = 10_000L
        private const val TARGET_REDIRECT_COOLDOWN_MILLIS = 800L
        fun sync(context: Context, config: UsageReminderConfig, state: UsageReminderState) {
            val shouldStart = UsageReminderPolicy.shouldMonitor(config, state, System.currentTimeMillis())
            val intent = Intent(context, UsageReminderService::class.java).apply {
                action = if (shouldStart) ACTION_START else ACTION_STOP
            }
            if (shouldStart || foreground.value || state.allLocks().values.any { it.source == "ai_tool" }) {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun lock(
            context: Context,
            lockedUntilMillis: Long,
            reason: String,
            source: String = "ai_tool",
            targetPackageName: String? = null,
            targetLabel: String = "",
        ) {
            val intent = Intent(context, UsageReminderService::class.java).apply {
                action = ACTION_LOCK
                putExtra(EXTRA_LOCKED_UNTIL_MILLIS, lockedUntilMillis)
                putExtra(EXTRA_LOCK_REASON, reason)
                putExtra(EXTRA_LOCK_SOURCE, source)
                putExtra(EXTRA_LOCK_TARGET_PACKAGE_NAME, targetPackageName)
                putExtra(EXTRA_LOCK_TARGET_LABEL, targetLabel)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        suspend fun unlock(context: Context, targetPackageName: String? = null) {
            val intent = Intent(context, UsageReminderService::class.java).apply {
                action = ACTION_UNLOCK
                putExtra(EXTRA_PACKAGE_NAME, targetPackageName)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                // Android can reject a new foreground service while a background tool is running.
                val store = KoinJavaComponent.get<SettingsStore>(SettingsStore::class.java)
                removeStoredLocks(context, store, "ai_tool", targetPackageName, null)
            }
        }

        private suspend fun removeStoredLocks(
            context: Context,
            settingsStore: SettingsStore,
            source: String?,
            targetPackageName: String?,
            expiredAtMillis: Long?,
        ): List<UsageReminderLock> {
            val removedLocks = mutableListOf<UsageReminderLock>()
            settingsStore.update { current ->
                val locks = current.usageReminderState.allLocks()
                val toRemove = locks.filterValues { lock ->
                    (source == null || lock.source == source) &&
                        (targetPackageName == null || lock.targetPackageName == targetPackageName) &&
                        (expiredAtMillis == null || lock.lockedUntilMillis <= expiredAtMillis)
                }
                removedLocks.clear()
                removedLocks.addAll(toRemove.values)
                current.copy(
                    usageReminderState = current.usageReminderState.withLocks(locks - toRemove.keys)
                )
            }
            val notificationManager = NotificationManagerCompat.from(context)
            removedLocks.forEach { lock ->
                val notificationId = lockNotificationId(lock)
                notificationManager.cancel(lock.targetPackageName, notificationId)
                if (lock.targetPackageName != null) {
                    // Remove the untagged notification posted by the previous multi-lock build.
                    notificationManager.cancel(notificationId)
                }
            }
            return removedLocks
        }

        private fun lockNotificationId(lock: UsageReminderLock): Int = lock.targetPackageName?.let {
            NOTIFICATION_ID_LOCK_BASE + (it.hashCode() and Int.MAX_VALUE) % 10_000
        } ?: NOTIFICATION_ID_LOCK

        fun hasNotificationPermission(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun canDrawOverlays(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        }

        private fun overlayWindowType(): Int {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }

        private fun lockOverlayFlags(flags: Int): Int {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            } else {
                flags
            }
        }

        private fun notificationIdFor(packageName: String): Int {
            return 210_000 + packageName.hashCode().absoluteValue % 10_000
        }
    }
}
