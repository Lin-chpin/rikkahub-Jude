package me.rerere.rikkahub.data.diagnostics

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.APP_DATABASE_VERSION
import me.rerere.rikkahub.local.LocalBuildIntegration
import me.rerere.rikkahub.utils.CrashHandler
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DiagnosticBundleContents(
    val summaryJson: String,
    val eventsJsonl: String,
    val diagnosticsSnapshotJson: String,
    val crashesText: String,
)

object DiagnosticBundleExporter {
    suspend fun export(context: Context): File = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        DiagnosticLogStore.initialize(appContext.filesDir)
        DiagnosticLogStore.flushSync()

        val settings = GlobalContext.get().get<SettingsStore>().settingsFlowRaw.first()
        val snapshot = LocalBuildIntegration.diagnosticsSnapshot(appContext)
        val contents = DiagnosticBundleContents(
            summaryJson = buildSummary(appContext, settings),
            eventsJsonl = DiagnosticLogStore.readEventsJsonl(),
            diagnosticsSnapshotJson = snapshot.toString(),
            crashesText = formatCrashTraces(CrashHandler.getRecentCrashTraces(appContext)),
        )

        val directory = File(appContext.cacheDir, "diagnostics").apply { mkdirs() }
        val file = File(directory, "rikkahub-diagnostics-${timestampForFile(System.currentTimeMillis())}.zip")
        file.outputStream().buffered().use { output -> writeZip(output, contents) }
        DiagnosticLogStore.record(
            DiagnosticEventKind.DIAGNOSTIC_BUNDLE,
            mapOf(
                DiagnosticField.RESULT to DiagnosticValue.EnumValue("exported"),
                DiagnosticField.SIZE_BYTES to DiagnosticValue.NumberValue(file.length()),
            ),
        )
        file
    }

    suspend fun exportAndShare(context: Context): File {
        val file = export(context)
        share(context, file)
        return file
    }

    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(sendIntent, context.getString(R.string.diagnostic_bundle_export_title))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    internal fun writeZip(output: OutputStream, contents: DiagnosticBundleContents) {
        ZipOutputStream(output).use { zip ->
            zip.writeEntry("summary.json", contents.summaryJson)
            zip.writeEntry("events.jsonl", contents.eventsJsonl)
            zip.writeEntry("diagnostics_snapshot.json", contents.diagnosticsSnapshotJson)
            zip.writeEntry("crashes.txt", contents.crashesText)
        }
    }

    internal fun buildSummaryJson(
        appVersion: String,
        androidVersion: String,
        androidSdk: Int,
        manufacturer: String,
        model: String,
        roomVersion: Int,
        configSummary: JsonObject,
        permissions: JsonObject,
    ): String = buildJsonObject {
        put("app_version", appVersion)
        put("android_version", androidVersion)
        put("android_sdk", androidSdk)
        put("device_manufacturer", manufacturer)
        put("device_model", model)
        put("room_version", roomVersion)
        put("configuration", configSummary)
        put("permissions", permissions)
    }.toString()

    internal fun timestampForFile(timestampMillis: Long): String = SimpleDateFormat(
        "yyyyMMdd-HHmmss",
        Locale.US,
    ).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
        .format(Date(timestampMillis))

    private fun buildSummary(
        context: Context,
        settings: Settings,
    ): String =
        buildSummaryJson(
            appVersion = BuildConfig.VERSION_NAME,
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            androidSdk = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            roomVersion = APP_DATABASE_VERSION,
            configSummary = buildJsonObject {
                put("assistant_count", settings.assistants.size)
                put("provider_count", settings.providers.size)
                put("mcp_server_count", settings.mcpServers.size)
                put("search_service_count", settings.searchServices.size)
                put("asr_provider_count", settings.asrProviders.size)
                put("tts_provider_count", settings.ttsProviders.size)
                put("compression_api_enabled", settings.compressOpenAIConfig.enabled)
                put("ocr_api_enabled", settings.ocrOpenAIConfig.enabled)
                put("image_generation_api_enabled", settings.imageGenerationOpenAIConfig.enabled)
            },
            permissions = buildPermissionSummary(context),
        )

    private fun buildPermissionSummary(context: Context): JsonObject {
        val exactAlarmAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        val accessibilityManager = context.getSystemService(AccessibilityManager::class.java)
        return buildJsonObject {
            put("notifications_enabled", NotificationManagerCompat.from(context).areNotificationsEnabled())
            put("exact_alarms_allowed", exactAlarmAllowed)
            put(
                "accessibility_enabled",
                accessibilityManager?.isEnabled == true && isAppAccessibilityServiceEnabled(context),
            )
            put("camera_granted", hasPermission(context, android.Manifest.permission.CAMERA))
            put("microphone_granted", hasPermission(context, android.Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun isAppAccessibilityServiceEnabled(context: Context): Boolean {
        val enabledServices = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        return enabledServices.split(':').any { service ->
            service.substringBefore('/') == context.packageName
        }
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun formatCrashTraces(traces: List<String>): String = buildString {
        traces.forEachIndexed { index, trace ->
            if (index > 0) appendLine()
            appendLine("Crash ${index + 1}")
            appendLine(trace)
        }
    }

    private fun ZipOutputStream.writeEntry(name: String, contents: String) {
        putNextEntry(ZipEntry(name))
        write(contents.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
