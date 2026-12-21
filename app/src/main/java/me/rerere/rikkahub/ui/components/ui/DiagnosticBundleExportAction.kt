package me.rerere.rikkahub.ui.components.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.diagnostics.DiagnosticBundleExporter
import me.rerere.rikkahub.data.diagnostics.DiagnosticExportFormat

@Composable
fun DiagnosticBundleExportButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    TextButton(onClick = onClick, modifier = modifier, enabled = enabled) {
        Text(stringResource(R.string.diagnostic_bundle_export_title))
    }
}

@Composable
fun DiagnosticBundleExportConfirmationDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (DiagnosticExportFormat) -> Unit,
) {
    if (!visible) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.diagnostic_bundle_export_title)) },
        text = {
            Text(
                stringResource(R.string.diagnostic_bundle_export_privacy_notice) + "\n\n" +
                    stringResource(R.string.diagnostic_bundle_export_format_hint),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            Column {
                Button(
                    onClick = { onConfirm(DiagnosticExportFormat.TEXT_REPORT) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.diagnostic_bundle_export_txt)) }
                OutlinedButton(
                    onClick = { onConfirm(DiagnosticExportFormat.ZIP_ARCHIVE) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.diagnostic_bundle_export_zip)) }
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.diagnostic_bundle_export_cancel))
                }
            }
        },
    )
}

fun CoroutineScope.launchDiagnosticBundleExport(context: Context, format: DiagnosticExportFormat) = launch {
    runCatching { DiagnosticBundleExporter.exportAndShare(context, format) }
        .onFailure {
            Toast.makeText(
                context,
                context.getString(R.string.diagnostic_bundle_export_failed),
                Toast.LENGTH_LONG,
            ).show()
        }
}
