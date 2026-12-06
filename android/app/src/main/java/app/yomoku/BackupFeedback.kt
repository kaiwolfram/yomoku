package app.yomoku

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun BackupFeedback(backups: ManualBackups, showToast: (String) -> Unit) {
    val interrupted = backups.interruptedExport
    val interruptedMessage = stringResource(R.string.backup_export_interrupted)
    LaunchedEffect(backups, interrupted) {
        if (interrupted) {
            backups.dismissInterruptedExport()
            showToast(interruptedMessage)
        }
    }
    when (val state = backups.state) {
        is BackupState.ConfirmImport ->
            AlertDialog(
                onDismissRequest = backups::dismiss,
                title = { Text(stringResource(R.string.backup_replace_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.displayName?.let { Text(it) }
                        Text(stringResource(R.string.backup_replace_description))
                    }
                },
                confirmButton = {
                    TextButton(onClick = backups::confirmImport) {
                        Text(stringResource(R.string.backup_replace_confirm))
                    }
                },
                dismissButton = {
                    TextButton(onClick = backups::dismiss) { Text(stringResource(R.string.cancel)) }
                },
            )
        is BackupState.Notice -> {
            if (state.success) {
                val message = stringResource(state.message)
                LaunchedEffect(state) {
                    backups.dismiss()
                    showToast(message)
                }
            } else {
                AlertDialog(
                    onDismissRequest = backups::dismiss,
                    title = { Text(stringResource(R.string.backup_failed)) },
                    text = { Text(stringResource(state.message)) },
                    confirmButton = {
                        TextButton(onClick = backups::dismiss) {
                            Text(stringResource(R.string.close))
                        }
                    },
                )
            }
        }
        else -> Unit
    }
}
