package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.repository.MomentRepository

class MomentsReplyScheduler(
    private val context: Context,
    private val appScope: AppScope,
    private val repository: MomentRepository,
) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val mutex = Mutex()
    private val retry = MomentsReplyRetry()
    private var runRequested = false

    fun sync(allowImmediate: Boolean = true, resetBackoff: Boolean = false) {
        appScope.launch(Dispatchers.IO) { syncNow(allowImmediate, resetBackoff) }
    }

    internal suspend fun syncNow(allowImmediate: Boolean = true, resetBackoff: Boolean = false) = mutex.withLock {
        if (resetBackoff) retry.recordManualSuccess()
        if (!runRequested) syncLocked(allowImmediate)
    }

    internal suspend fun finishRun(result: MomentsBackgroundResult?, stopService: () -> Unit) = mutex.withLock {
        try {
            retry.update(
                SystemClock.elapsedRealtime(),
                result?.completedCount ?: 0,
                result?.outcome ?: MomentsBackgroundOutcome.FAILED,
            )
            Log.d(TAG, "Moments reply batch finished outcome=${result?.outcome} count=${result?.completedCount ?: 0}")
            syncLocked(allowImmediate = false)
        } finally {
            // Finish stopping this service before a concurrent sync can start another batch.
            runRequested = false
            stopService()
        }
    }

    private suspend fun syncLocked(allowImmediate: Boolean) {
        try {
            val dueAt = repository.getNextPendingReplyDueAt()
            val schedule = momentsReplySchedule(
                dueAt,
                System.currentTimeMillis(),
                retry.remainingMillis(SystemClock.elapsedRealtime()),
                allowImmediate,
            )
            when (schedule) {
                MomentsReplySchedule.Cancel -> {
                    retry.clear()
                    alarmManager.cancel(alarmIntent())
                }
                MomentsReplySchedule.RunNow -> {
                    runRequested = MomentsReplyService.start(context)
                    if (runRequested) {
                        alarmManager.cancel(alarmIntent())
                    } else if (canScheduleExact()) {
                        // A recovery broadcast may lack the exemption a real exact alarm has.
                        arm(System.currentTimeMillis() + MOMENTS_BUSY_RETRY_MILLIS)
                    }
                }
                is MomentsReplySchedule.Alarm -> arm(schedule.triggerAt)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not synchronize Moments alarm (${e.javaClass.simpleName})")
        }
    }

    private fun arm(triggerAt: Long) {
        val intent = alarmIntent()
        if (canScheduleExact()) {
            try {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, intent)
                Log.d(TAG, "Armed Moments alarm at=$triggerAt mode=exact")
                return
            } catch (_: SecurityException) {
                // The permission can be revoked between the check and registration.
            }
        }
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, intent)
        Log.d(TAG, "Armed Moments alarm at=$triggerAt mode=inexact")
    }

    private fun canScheduleExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    private fun alarmIntent(): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, MomentsReplyAlarmReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private companion object {
        const val TAG = "MomentsReplyScheduler"
        const val REQUEST_CODE = 47081
    }
}
