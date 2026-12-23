package me.rerere.rikkahub.utils

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val TAG = "CrashHandler"
private const val PREFS_NAME = "crash_handler"
private const val KEY_CRASHED = "crashed"
private const val KEY_STACKTRACE = "stacktrace"
private const val KEY_RECENT_CRASH_VERSION_CODE = "recent_crash_version_code"
private const val MAX_STACKTRACE_LENGTH = 8000
private const val RECENT_CRASH_PREFIX = "recent_crash_"
private const val MAX_RECENT_CRASHES = 5
private const val MAX_CRASH_CAUSES = 8
private const val MAX_CRASH_FRAMES_PER_CAUSE = 128

internal fun shouldClearStaleCrashes(savedVersionCode: String?, currentVersionCode: String): Boolean =
    savedVersionCode != currentVersionCode

internal fun formatCrashTraceHeader(timestampMillis: Long, versionName: String, versionCode: String): String {
    val formattedTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    }.format(Date(timestampMillis))
    return "Time: $formattedTime (Asia/Shanghai) | Version: $versionName (#$versionCode)"
}

object CrashHandler {
    fun install(context: Context) {
        val appContext = context.applicationContext
        clearStaleCrashesIfUpgraded(appContext)
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)
            markCrashed(appContext, thread, throwable)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun clearStaleCrashesIfUpgraded(context: Context) {
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedVersionCode = preferences.getString(KEY_RECENT_CRASH_VERSION_CODE, null)
        val currentVersionCode = BuildConfig.VERSION_CODE
        if (shouldClearStaleCrashes(savedVersionCode, currentVersionCode)) {
            preferences.edit {
                for (index in 0 until MAX_RECENT_CRASHES) {
                    remove(RECENT_CRASH_PREFIX + index)
                }
                putString(KEY_RECENT_CRASH_VERSION_CODE, currentVersionCode)
            }
        }
    }

    fun hasCrashed(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CRASHED, false)
    }

    fun getStackTrace(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STACKTRACE, null)
    }

    fun getRecentCrashTraces(context: Context): List<String> {
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return (0 until MAX_RECENT_CRASHES).mapNotNull { index ->
            preferences.getString(RECENT_CRASH_PREFIX + index, null)
        }
    }

    fun clearCrashed(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { remove(KEY_CRASHED).remove(KEY_STACKTRACE) }
    }

    private fun markCrashed(context: Context, thread: Thread, throwable: Throwable) {
        val stackTrace = buildString {
            appendLine("Thread: ${thread.name}")
            appendLine(throwable.stackTraceToString())
        }.take(MAX_STACKTRACE_LENGTH)
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previousCrashTraces = (0 until MAX_RECENT_CRASHES - 1).map { index ->
            preferences.getString(RECENT_CRASH_PREFIX + index, null)
        }
        val header = formatCrashTraceHeader(
            timestampMillis = System.currentTimeMillis(),
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
        )
        preferences.edit(commit = true) {
            putBoolean(KEY_CRASHED, true)
            putString(KEY_STACKTRACE, stackTrace)
            putString(KEY_RECENT_CRASH_VERSION_CODE, BuildConfig.VERSION_CODE)
            for (index in MAX_RECENT_CRASHES - 1 downTo 1) {
                previousCrashTraces[index - 1]?.let {
                    putString(RECENT_CRASH_PREFIX + index, it)
                } ?: remove(RECENT_CRASH_PREFIX + index)
            }
            putString(RECENT_CRASH_PREFIX + 0, "$header\n${buildSafeCrashTrace(throwable)}")
        } // commit() 同步写入，确保崩溃前写完
        runCatching {
            DiagnosticLogStore.record(
                DiagnosticEventKind.CRASH,
                mapOf(
                    DiagnosticField.SOURCE to DiagnosticValue.EnumValue("uncaught"),
                    DiagnosticField.EXCEPTION_TYPES to DiagnosticLogStore.exceptionTypes(throwable),
                ),
            )
            DiagnosticLogStore.flushSync()
        }.onFailure { Log.w(TAG, "Diagnostic flush failed", it) }
    }

    private fun buildSafeCrashTrace(throwable: Throwable): String = buildString {
        val seen = mutableSetOf<Throwable>()
        var current: Throwable? = throwable
        var causeIndex = 0
        while (current != null && seen.add(current) && causeIndex < MAX_CRASH_CAUSES) {
            if (causeIndex > 0) appendLine("Caused by:")
            appendLine(current::class.java.name)
            current.stackTrace.take(MAX_CRASH_FRAMES_PER_CAUSE).forEach { frame ->
                append("  at ")
                append(frame.className)
                append('.')
                append(frame.methodName)
                append('(')
                append(frame.fileName ?: "Unknown Source")
                if (frame.lineNumber >= 0) {
                    append(':')
                    append(frame.lineNumber)
                }
                appendLine(")")
            }
            current = current.cause
            causeIndex++
        }
    }.take(MAX_STACKTRACE_LENGTH * 3)
}
