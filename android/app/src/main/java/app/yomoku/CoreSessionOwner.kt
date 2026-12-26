package app.yomoku

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.nio.file.Files

/** Retains the Rust session across Activity recreation without copying domain state. */
internal class CoreSessionOwner
private constructor(
    application: Application,
    private val isolatedDirectory: File?,
    savedState: SavedStateHandle,
) : AndroidViewModel(application) {
    companion object {
        const val ISOLATED_DATABASE = "app.yomoku.test.ISOLATED_DATABASE"

        fun factory(application: Application, isolated: Boolean) = viewModelFactory {
            initializer {
                val directory =
                    if (isolated)
                        Files.createTempDirectory(application.cacheDir.toPath(), "yomoku-test-")
                            .toFile()
                    else null
                CoreSessionOwner(application, directory, createSavedStateHandle())
            }
        }
    }

    var activityVisible by mutableStateOf(false)
        private set

    private var ankiLauncher: ((Intent) -> Unit)? = null

    fun setForeground(visible: Boolean) {
        activityVisible = visible
        session.setForeground(visible)
    }

    val importBookRequest = ImportBookRequest()
    private var appSession by mutableStateOf(createSession(application))
    val session: CoreSession
        get() = appSession.core

    val dictionary: ReaderDictionaryProvider
        get() = appSession.dictionary

    val fileImports: FileImports
        get() = appSession.imports

    val backupActionsEnabled: Boolean
        get() = !fileImports.active && importBookRequest.step == null && session.canStartBackup

    val backups =
        ManualBackups(
            application.contentResolver,
            File(application.noBackupFilesDir, "manual-backups"),
            savedState,
            { session },
            { backupActionsEnabled },
            ::reloadAfterRestore,
        )

    fun setAnkiLauncher(launch: ((Intent) -> Unit)?) {
        ankiLauncher = launch
        if (launch == null) {
            session.ankiBrowser.detach()
        } else {
            session.ankiBrowser.attach(launch)
            session.refreshAnkiSetup()
        }
    }

    private fun reloadAfterRestore() {
        fileImports.close()
        session.close()
        appSession = createSession(getApplication())
        session.setForeground(activityVisible)
        ankiLauncher?.let(session.ankiBrowser::attach)
    }

    private fun createSession(application: Application): AppSession {
        val dictionary = sudachiDictionaryProvider(application)
        val core =
            CoreSession(
                File(isolatedDirectory ?: application.filesDir, "yomoku.sqlite3").absolutePath,
                dictionary,
                readAnkiPreflight = AnkiPreflightReader(AnkiProviderReader(application))::read,
                invokeAnkiLive = AnkiLiveDispatcher(application)::invoke,
                needsAnkiPermission = {
                    val environment = AndroidAnkiProviderEnvironment(application)
                    environment.provider() != null && !environment.hasPermission()
                },
                readAnkiDecks = AnkiProviderReader(application)::decks,
                resolveAnkiNotes = AnkiProviderReader(application)::existingNotesIntent,
                resolveAnkiNote = AnkiProviderReader(application)::existingNoteIntent,
            )
        lateinit var imports: FileImports
        imports =
            FileImports(
                application.contentResolver,
                core,
                ImportNotifications(application, isActivityVisible = { activityVisible }) {
                    imports.cancel()
                },
                notificationsAvailable = {
                    val manager = application.getSystemService(NotificationManager::class.java)
                    manager.areNotificationsEnabled() &&
                        manager.getNotificationChannel(ImportNotifications.CHANNEL)?.importance !=
                            NotificationManager.IMPORTANCE_NONE
                },
            )
        return AppSession(core, imports, dictionary)
    }

    private data class AppSession(
        val core: CoreSession,
        val imports: FileImports,
        val dictionary: ReaderDictionaryProvider,
    )

    override fun onCleared() {
        backups.close()
        fileImports.close()
        if (isolatedDirectory != null) session.onClosed = { isolatedDirectory.deleteRecursively() }
        session.close()
    }
}
