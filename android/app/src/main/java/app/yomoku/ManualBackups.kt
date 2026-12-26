package app.yomoku

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import app.yomoku.nativebridge.BackupError
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class BackupOperation {
    Export,
    Import,
}

internal sealed interface BackupState {
    data class Picking(val operation: BackupOperation) : BackupState

    data class ConfirmImport(val uri: Uri, val displayName: String? = null) : BackupState

    data class Running(val operation: BackupOperation) : BackupState

    data class Notice(@StringRes val message: Int, val success: Boolean = false) : BackupState
}

/** Main-thread request ownership, retained across Activity recreation. */
internal class ManualBackups(
    private val resolver: ContentResolver,
    private val stagingRoot: File,
    private val savedState: SavedStateHandle,
    private val session: () -> CoreSession,
    private val canStart: () -> Boolean,
    private val onRestored: () -> Unit,
) {
    private companion object {
        const val PENDING_EXPORT = "pendingBackupExport"
    }

    // An already accepted native operation owns its staging file until the callback.
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var closed = false

    // Separate registry keys keep a late result from becoming a fresh export destination.
    val exportPickerKey = "backup-export-${UUID.randomUUID()}"
    var restoredExportPickerKey = savedState.get<Any>(PENDING_EXPORT) as? String
        private set

    var interruptedExport by mutableStateOf(false)
        private set

    var state by mutableStateOf<BackupState?>(null)
        private set

    val active: Boolean
        get() = state is BackupState.Running

    init {
        scope.launch(Dispatchers.IO) {
            // Startup cleanup is best effort. Each backup retries preparation and reports failures.
            val _ = runCatching { BackupStaging.prepare(stagingRoot) }
        }
    }

    fun begin(operation: BackupOperation): Boolean {
        if (closed || state != null || !canStart()) return false
        if (operation == BackupOperation.Export) savedState[PENDING_EXPORT] = exportPickerKey
        state = BackupState.Picking(operation)
        return true
    }

    fun pickerResult(operation: BackupOperation, uri: Uri?) {
        val picking = state as? BackupState.Picking ?: return
        if (closed || picking.operation != operation) return
        if (operation == BackupOperation.Export) clearSavedExport(exportPickerKey)
        state = null
        if (uri == null) return
        when (operation) {
            BackupOperation.Export -> start(operation, uri)
            BackupOperation.Import -> requestImportConfirmation(uri)
        }
    }

    fun restoredExportResult(uri: Uri?) {
        val key = restoredExportPickerKey ?: return
        if (closed) return
        restoredExportPickerKey = null
        clearSavedExport(key)
        if (uri != null) interruptedExport = true
    }

    fun dismissInterruptedExport() {
        interruptedExport = false
    }

    private fun clearSavedExport(key: String) {
        if (savedState.get<String>(PENDING_EXPORT) == key) {
            savedState[PENDING_EXPORT] = restoredExportPickerKey
        }
    }

    private fun requestImportConfirmation(uri: Uri) {
        val confirmation = BackupState.ConfirmImport(uri)
        state = confirmation
        scope.launch {
            val name =
                withContext(Dispatchers.IO) {
                    runCatching {
                        resolver
                            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor ->
                                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (column >= 0 && cursor.moveToFirst()) {
                                    cursor.getString(column)?.takeIf { it.isNotBlank() }
                                } else null
                            }
                    }
                        .getOrNull()
                }
            if (!closed && state === confirmation && name != null) {
                state = confirmation.copy(displayName = name)
            }
        }
    }

    fun confirmImport() {
        val confirmation = state as? BackupState.ConfirmImport ?: return
        start(BackupOperation.Import, confirmation.uri)
    }

    fun pickerUnavailable(operation: BackupOperation) {
        if (state == BackupState.Picking(operation)) {
            if (operation == BackupOperation.Export) clearSavedExport(exportPickerKey)
            state = BackupState.Notice(R.string.backup_picker_unavailable)
        }
    }

    fun dismiss() {
        if (!active) state = null
    }

    fun close() {
        closed = true
    }

    private fun start(operation: BackupOperation, uri: Uri) {
        val core = session()
        if (!canStart() || !core.beginBackup()) {
            state = BackupState.Notice(R.string.backup_app_busy)
            return
        }
        state = BackupState.Running(operation)
        scope.launch {
            var directory: File? = null
            var notice: BackupState.Notice? = null
            var openingExportDestination = false
            try {
                val snapshot =
                    withContext(Dispatchers.IO) {
                        val root = BackupStaging.prepare(stagingRoot)
                        val stage = Files.createTempDirectory(root.toPath(), "snapshot-").toFile()
                        directory = stage
                        File(stage, "snapshot.sqlite3").also { file ->
                            if (operation == BackupOperation.Import) {
                                val input = resolver.openInputStream(uri) ?: throw IOException()
                                input.buffered().use { BackupFile.read(it, file) }
                            }
                        }
                    }
                if (closed) return@launch
                core.runBackup(operation, snapshot.absolutePath)
                if (operation == BackupOperation.Export) {
                    openingExportDestination = true
                    withContext(Dispatchers.IO) {
                        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException()
                        output.buffered().use { BackupFile.write(snapshot, it) }
                    }
                }
                notice =
                    BackupState.Notice(
                        if (operation == BackupOperation.Export) R.string.backup_exported
                        else R.string.backup_imported,
                        success = true,
                    )
            } catch (failure: Exception) {
                notice =
                    BackupState.Notice(
                        when {
                            openingExportDestination -> R.string.backup_export_incomplete_file
                            operation == BackupOperation.Export -> R.string.backup_export_failed
                            failure is BackupFile.InvalidFile ||
                                failure is BackupError.InvalidBackup -> R.string.backup_invalid
                            else -> R.string.backup_import_failed
                        }
                    )
            } finally {
                withContext(Dispatchers.IO) { runCatching { directory?.deleteRecursively() } }
                core.endBackup()
                if (!closed) {
                    if (operation == BackupOperation.Import && notice?.success == true) onRestored()
                    state = notice
                }
            }
        }
    }
}

/** Clean only our staging directory, once per process, before accepting new files. */
private object BackupStaging {
    private val initialized = mutableSetOf<File>()

    @Synchronized
    fun prepare(root: File): File {
        if (root !in initialized) {
            if (!root.isDirectory && !root.mkdirs()) throw IOException()
            val orphans =
                root.listFiles { file -> file.name.startsWith("snapshot-") } ?: throw IOException()
            for (orphan in orphans) {
                if (!orphan.deleteRecursively()) throw IOException()
            }
            initialized.add(root)
        }
        return root
    }
}
