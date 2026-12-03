package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

class MomentsReplyAlarmReceiver : BroadcastReceiver(), KoinComponent {
    override fun onReceive(context: Context, intent: Intent) {
        syncMomentsReplies()
    }
}

class MomentsReplyBootReceiver : BroadcastReceiver(), KoinComponent {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> syncMomentsReplies()
        }
    }
}

private fun <T> T.syncMomentsReplies() where T : BroadcastReceiver, T : KoinComponent {
    val appScope = get<AppScope>()
    val scheduler = get<MomentsReplyScheduler>()
    val pending = goAsync()
    appScope.launch(Dispatchers.IO) {
        try {
            scheduler.syncNow()
        } finally {
            pending.finish()
        }
    }
}
