package me.rerere.rikkahub.data.diagnostics

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.APP_DATABASE_VERSION
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.local.LocalBuildIntegration
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.compressionDiagnosticSnapshot
import me.rerere.rikkahub.ui.hooks.readStringPreference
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
import kotlin.uuid.Uuid

data class DiagnosticBundleContents(
    val summaryJson: String,
    val eventsJsonl: String,
    val diagnosticsSnapshotJson: String,
    val crashesText: String,
)

enum class DiagnosticExportFormat(val extension: String, val mimeType: String) {
    TEXT_REPORT("txt", "text/plain"),
    ZIP_ARCHIVE("zip", "application/zip"),
}

object DiagnosticBundleExporter {
    private suspend fun conversationSnapshot(context: Context): JsonObject? {
        return try {
            val id = context.readStringPreference("lastConversationId")?.let { Uuid.parse(it) } ?: return null
            val koin = GlobalContext.get()
            // ChatService may register its lifecycle observer on first access.
            val live = withContext(Dispatchers.Main.immediate) {
                koin.get<ChatService>().conversationForDiagnostics(id)
            }
            // Read archived rows only for this export. Do not expand the live chat session.
            val conversation = if (live == null || live.hasUnloadedCompressedNodes) {
                koin.get<ConversationRepository>().getPersistedConversation(id)?.first ?: live
            } else live
            conversation?.compressionDiagnosticSnapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the rest of the report available even when conversation data is corrupt.
            null
        }
    }

    private suspend fun collectContents(context: Context): DiagnosticBundleContents {
        val appContext = context.applicationContext
        DiagnosticLogStore.initialize(appContext.filesDir)
        DiagnosticLogStore.flushSync()

        val settings = GlobalContext.get().get<SettingsStore>().settingsFlowRaw.first()
        val local = LocalBuildIntegration.diagnosticsSnapshot(appContext)
        val conversation = conversationSnapshot(appContext)
        val snapshot = if (conversation == null) local else buildJsonObject {
            if (local is JsonObject) {
                local.forEach { (key, value) -> put(key, value) }
            } else {
                put("local", local)
            }
            put("conversation", conversation)
        }
        return DiagnosticBundleContents(
            summaryJson = buildSummary(appContext, settings),
            eventsJsonl = DiagnosticLogStore.readEventsJsonl(),
            diagnosticsSnapshotJson = snapshot.toString(),
            crashesText = formatCrashTraces(CrashHandler.getRecentCrashTraces(appContext)),
        )
    }

    suspend fun export(context: Context): File = export(context, DiagnosticExportFormat.ZIP_ARCHIVE)

    suspend fun export(context: Context, format: DiagnosticExportFormat): File = withContext(Dispatchers.IO) {
        val contents = collectContents(context)
        val now = System.currentTimeMillis()
        val directory = File(context.applicationContext.cacheDir, "diagnostics").apply { mkdirs() }
        val file = File(directory, "rikkahub-diagnostics-${timestampForFile(now)}.${format.extension}")
        when (format) {
            DiagnosticExportFormat.TEXT_REPORT -> file.writeText(formatTextReport(contents, now), Charsets.UTF_8)
            DiagnosticExportFormat.ZIP_ARCHIVE -> file.outputStream().buffered().use { writeZip(it, contents) }
        }
        DiagnosticLogStore.record(
            DiagnosticEventKind.DIAGNOSTIC_BUNDLE,
            mapOf(
                DiagnosticField.RESULT to DiagnosticValue.EnumValue("exported"),
                DiagnosticField.SIZE_BYTES to DiagnosticValue.NumberValue(file.length()),
            ),
        )
        file
    }

    suspend fun exportAndShare(context: Context): File = exportAndShare(context, DiagnosticExportFormat.ZIP_ARCHIVE)

    suspend fun exportAndShare(context: Context, format: DiagnosticExportFormat): File {
        val file = export(context, format)
        share(context, file, format.mimeType)
        return file
    }

    fun share(context: Context, file: File, mimeType: String = "application/zip") {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(sendIntent, context.getString(R.string.diagnostic_bundle_export_title))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private const val MAX_RECENT_EVENTS = 800
    private const val MAX_RECENT_BYTES = 180 * 1024
    private val failedStates = setOf("failed", "failure", "error", "timed_out", "empty_output", "aborted_repetition")

    private fun JsonObject.value(key: String) = (this[key] as? JsonPrimitive)?.content

    private val speechFailures = setOf(
        "provider_error", "invalid_response", "transport_error", "empty_audio", "invalid_hex", "invalid_status",
    )

    private fun isError(event: String?, fields: JsonObject): Boolean =
        event == "crash" || event == "provider_failure" ||
            (event == "heartbeat" && fields.value("handshake_retry_attempted") == "true" &&
                fields.value("handshake_retry_succeeded") == "false") ||
            (event == "mcp_polling" && fields.value("silent_pause") == "true") ||
            (event == "minimax_speech" && fields.value("speech_outcome") in speechFailures) ||
            ("status_code" in fields && fields.value("status_code")?.toIntOrNull() !in 200..299) ||
            "exception_types" in fields || "failure_stage" in fields || "voice_error" in fields ||
            fields.value("result") in failedStates || fields.value("state") in failedStates

    private data class ReportEvent(val line: String, val error: Boolean)

    private class ConnectedRun(val first: JsonObject, val fields: JsonObject, var lastTime: Long) {
        var count = 1

        fun foldedLine() = buildJsonObject {
            first.forEach { (key, value) -> put(key, value) }
            put("folded_count", count)
            put("first_timestamp_ms", first.getValue("timestamp_ms"))
            put("last_timestamp_ms", lastTime)
        }.toString()
    }

    private fun foldEvents(jsonl: String, events: MutableList<ReportEvent>): Int {
        var rawCount = 0
        var run: ConnectedRun? = null
        fun finishRun() {
            val completed = run ?: return
            if (completed.count > 1) events[events.lastIndex] = ReportEvent(completed.foldedLine(), false)
            run = null
        }

        for (line in jsonl.lineSequence().filter { it.isNotBlank() }) {
            rawCount++
            val record = Json.parseToJsonElement(line) as JsonObject
            val fields = record["fields"] as? JsonObject ?: JsonObject(emptyMap())
            val kind = record.value("event")
            val error = isError(kind, fields)
            val time = (record["timestamp_ms"] as? JsonPrimitive)?.longOrNull
            val previous = run
            if (!error && kind == "sentinel_accessibility" && fields.value("state") == "connected" && time != null) {
                if (previous != null && previous.fields == fields) {
                    previous.count++
                    previous.lastTime = time
                    continue
                }
                finishRun()
                run = ConnectedRun(record, fields, time)
            } else {
                finishRun()
            }
            events.add(ReportEvent(line, error))
        }
        finishRun()
        return rawCount
    }

    internal fun formatTextReport(contents: DiagnosticBundleContents, exportedAtMillis: Long): String {
        val events = mutableListOf<ReportEvent>()
        val rawCount = foldEvents(contents.eventsJsonl, events)
        var start = events.size
        var bytes = 0
        while (start > 0 && events.size - start < MAX_RECENT_EVENTS) {
            val size = events[start - 1].line.toByteArray(Charsets.UTF_8).size + 1
            if (bytes > 0 && bytes + size > MAX_RECENT_BYTES) break
            bytes += size
            start--
        }
        val olderErrors = events.subList(0, start).filter { it.error }
        val omitted = start - olderErrors.size
        val exported = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        }.format(Date(exportedAtMillis))
        return buildString {
            appendLine("RikkaHub diagnostics — $exported (Asia/Shanghai)")
            appendLine("Raw events: $rawCount")
            appendLine("Folded noise: ${rawCount - events.size}")
            appendLine("Recent events: ${events.size - start}")
            appendLine("Older errors: ${olderErrors.size}")
            appendLine()
            appendLine("=== 1. SUMMARY (summary.json) ===")
            appendLine(contents.summaryJson)
            val snapshot = runCatching { Json.parseToJsonElement(contents.diagnosticsSnapshotJson) as? JsonObject }.getOrNull()
            snapshot?.get("mcpPolling")?.let { appendLine("MCP polling: $it") }
            snapshot?.get("heartbeatSchedules")?.let { appendLine("Heartbeat schedules: $it") }
            appendLine("=== 2. DIAGNOSTICS SNAPSHOT (diagnostics_snapshot.json) ===")
            appendLine(contents.diagnosticsSnapshotJson)
            appendLine("=== 3. RECENT CRASHES (crashes.txt) ===")
            appendLine(contents.crashesText.ifEmpty { "(none)" })
            generationTimingReport(contents.eventsJsonl)?.let { appendLine(it) }
            if (olderErrors.isNotEmpty()) {
                appendLine("=== 4. OLDER ERRORS ===")
                // Keep overflow in separate groups so an error burst cannot hide its first cause.
                olderErrors.chunked(100).forEachIndexed { index, group ->
                    if (index > 0) appendLine()
                    group.forEach { appendLine(it.line) }
                }
            }
            appendLine("=== 5. RECENT EVENTS (events.jsonl) ===")
            if (omitted > 0) {
                appendLine("Omitted $omitted older routine events; export full .zip archive for complete multi-day history.")
            }
            for (index in start until events.size) appendLine(events[index].line)
        }
    }

    internal fun writeZip(output: OutputStream, contents: DiagnosticBundleContents) {
        ZipOutputStream(output).use { zip ->
            zip.writeEntry("summary.json", contents.summaryJson)
            zip.writeEntry("events.jsonl", contents.eventsJsonl)
            zip.writeEntry("diagnostics_snapshot.json", contents.diagnosticsSnapshotJson)
            zip.writeEntry("crashes.txt", contents.crashesText)
            generationTimingReport(contents.eventsJsonl)?.let { zip.writeEntry("generation_timing.txt", it) }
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
            configSummary = configurationSummary(settings),
            permissions = buildPermissionSummary(context),
        )

    internal fun configurationSummary(settings: Settings): JsonObject = buildJsonObject {
        put("assistant_count", settings.assistants.size)
        put("provider_count", settings.providers.size)
        put("mcp_server_count", settings.mcpServers.size)
        put("mcp_tool_loading_policy", when (settings.mcpToolLoadingPolicy) {
            McpToolLoadingPolicy.ALWAYS_ON_DEMAND -> "always_on_demand"
            McpToolLoadingPolicy.ALWAYS_FULL -> "always_full"
            McpToolLoadingPolicy.AUTO -> "auto"
        })
        put("search_service_count", settings.searchServices.size)
        put("asr_provider_count", settings.asrProviders.size)
        put("tts_provider_count", settings.ttsProviders.size)
        put("compression_api_enabled", settings.compressOpenAIConfig.enabled)
        put("ocr_api_enabled", settings.ocrOpenAIConfig.enabled)
        put("image_generation_api_enabled", settings.imageGenerationOpenAIConfig.enabled)
    }

    private fun buildPermissionSummary(context: Context): JsonObject {
        val exactAlarmAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        val accessibilityManager = context.getSystemService(AccessibilityManager::class.java)
        return buildJsonObject {
            put("notifications_enabled", NotificationManagerCompat.from(context).areNotificationsEnabled())
            put("exact_alarms_allowed", exactAlarmAllowed)
            put("ignoring_battery_optimizations",
                context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true)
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
            if (!trace.startsWith("Time:")) {
                appendLine("[Legacy crash record without version/timestamp]")
            }
            appendLine(trace)
        }
    }

    private fun ZipOutputStream.writeEntry(name: String, contents: String) {
        putNextEntry(ZipEntry(name))
        write(contents.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
