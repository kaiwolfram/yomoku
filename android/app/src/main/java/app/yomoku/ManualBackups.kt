package app.yomoku

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import app.yomoku.nativebridge.BackupError
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class BackupOperation {
    Export,
    Import,
}

internal sealed interface BackupState {
    data class Picking(val operation: BackupOperation, val restored: Boolean = false) : BackupState

    data class ConfirmImport(val uri: Uri) : BackupState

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
        // Save false on completion so a retained owner overrides an older saved marker.
        const val PENDING_EXPORT = "pendingBackupExport"
    }

    // An already accepted native operation owns its staging file until the callback.
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var closed = false

    var state by
        mutableStateOf<BackupState?>(
            if (savedState.get<Boolean>(PENDING_EXPORT) == true) {
                BackupState.Picking(BackupOperation.Export, restored = true)
            } else null
        )
        private set

    val active: Boolean
        get() = state is BackupState.Running

    init {
        scope.launch(Dispatchers.IO) { runCatching { BackupStaging.prepare(stagingRoot) } }
    }

    fun begin(operation: BackupOperation): Boolean {
        if (closed || state != null || !canStart()) return false
        if (operation == BackupOperation.Export) savedState[PENDING_EXPORT] = true
        state = BackupState.Picking(operation)
        return true
    }

    fun pickerResult(operation: BackupOperation, uri: Uri?) {
        val picking = state as? BackupState.Picking ?: return
        if (closed || picking.operation != operation) return
        if (operation == BackupOperation.Export) savedState[PENDING_EXPORT] = false
        state = null
        if (uri == null) return
        when (operation) {
            BackupOperation.Export ->
                if (picking.restored) cleanInterruptedExport(uri) else start(operation, uri)
            BackupOperation.Import -> state = BackupState.ConfirmImport(uri)
        }
    }

    fun confirmImport() {
        val confirmation = state as? BackupState.ConfirmImport ?: return
        start(BackupOperation.Import, confirmation.uri)
    }

    fun pickerUnavailable(operation: BackupOperation) {
        if (state == BackupState.Picking(operation)) {
            if (operation == BackupOperation.Export) savedState[PENDING_EXPORT] = false
            state = BackupState.Notice(R.string.backup_picker_unavailable)
        }
    }

    fun dismiss() {
        if (!active) state = null
    }

    fun close() {
        closed = true
    }

    private fun cleanInterruptedExport(uri: Uri) {
        state = BackupState.Running(BackupOperation.Export)
        scope.launch {
            val deleted = withContext(Dispatchers.IO) { deleteIncompleteExport(uri) }
            if (!closed) {
                state =
                    BackupState.Notice(
                        if (deleted) R.string.backup_export_interrupted
                        else R.string.backup_export_incomplete_file
                    )
            }
        }
    }

    private fun start(operation: BackupOperation, uri: Uri) {
        val core = session()
        if (!canStart() || !core.beginBackup()) {
            if (operation == BackupOperation.Export) {
                scope.launch(Dispatchers.IO) { deleteIncompleteExport(uri) }
            }
            state = BackupState.Notice(R.string.backup_app_busy)
            return
        }
        state = BackupState.Running(operation)
        scope.launch {
            var directory: File? = null
            var notice: BackupState.Notice? = null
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
                            operation == BackupOperation.Export -> R.string.backup_export_failed
                            failure is BackupFile.InvalidFile ||
                                failure is BackupError.InvalidBackup -> R.string.backup_invalid
                            else -> R.string.backup_import_failed
                        }
                    )
            } finally {
                withContext(Dispatchers.IO) {
                    runCatching { directory?.deleteRecursively() }
                    if (operation == BackupOperation.Export && notice?.success != true) {
                        deleteIncompleteExport(uri)
                    }
                }
                core.endBackup()
                if (!closed) {
                    if (operation == BackupOperation.Import && notice?.success == true) onRestored()
                    state = notice
                }
            }
        }
    }

    // CreateDocument creates a new document. Providers can decline deletion.
    private fun deleteIncompleteExport(uri: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(resolver, uri)
    }
        .getOrDefault(false)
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
