package me.rerere.rikkahub.ui.components.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.diagnostics.DiagnosticBundleExporter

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
    onConfirm: () -> Unit,
) {
    if (!visible) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.diagnostic_bundle_export_title)) },
        text = { Text(stringResource(R.string.diagnostic_bundle_export_privacy_notice)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.diagnostic_bundle_export_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.diagnostic_bundle_export_cancel))
            }
        },
    )
}

fun CoroutineScope.launchDiagnosticBundleExport(context: Context) = launch {
    runCatching { DiagnosticBundleExporter.exportAndShare(context) }
        .onFailure {
            Toast.makeText(
                context,
                context.getString(R.string.diagnostic_bundle_export_failed),
                Toast.LENGTH_LONG,
            ).show()
        }
}
