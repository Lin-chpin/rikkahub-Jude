package me.rerere.rikkahub.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

class MomentsReplyService : Service() {
    private val processor: MomentsReplyProcessor by inject()
    private val scheduler: MomentsReplyScheduler by inject()
    private val notifications: MomentsNotifications by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var batch: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (batch?.isActive != true) {
            batch = scope.launch {
                var result: MomentsBackgroundResult? = null
                try {
                    promote()
                    val processed = withContext(Dispatchers.IO) { processor.processBackground() }
                    result = processed
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    notifications.publish(processed.interactions, processor::shouldNotify)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Could not process Moments replies (${e.javaClass.simpleName})")
                } finally {
                    withContext(NonCancellable) {
                        scheduler.finishRun(result) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promote() {
        val notification = notifications.processingNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this, PROCESSING_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(PROCESSING_NOTIFICATION_ID, notification)
        }
    }

    internal companion object {
        private const val TAG = "MomentsReplyService"
        private const val PROCESSING_NOTIFICATION_ID = 47082

        fun start(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, MomentsReplyService::class.java)) != null
        }.onFailure {
            Log.w(TAG, "Could not start Moments reply service (${it.javaClass.simpleName})")
        }.getOrDefault(false)
    }
}
