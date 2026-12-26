package app.yomoku

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.lifecycle.ViewModelProvider
import app.yomoku.shared.ContentRoute
import app.yomoku.shared.Event
import app.yomoku.theme.YomokuTheme
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var owner: CoreSessionOwner
    private val core
        get() = owner.session

    private val fileImports
        get() = owner.fileImports

    private val importBookRequest
        get() = owner.importBookRequest

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (importBookRequest.pickerResult() && uri != null) fileImports.start(uri)
        }
    private val notificationPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Grant, denial and an unavailable prompt all continue to the picker.
            if (importBookRequest.permissionResult()) openBookPicker()
        }
    private val ankiPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            core.ankiPermissionResult(granted)
        }
    private lateinit var backupSavePicker: ActivityResultLauncher<String>
    private val backupOpenPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            owner.backups.pickerResult(BackupOperation.Import, uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val isolated =
            (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
                intent.getBooleanExtra(CoreSessionOwner.ISOLATED_DATABASE, false)
        owner =
            ViewModelProvider(this, CoreSessionOwner.factory(application, isolated))[
                CoreSessionOwner::class.java]
        val backupSaveContract = ActivityResultContracts.CreateDocument(BackupFile.MIME_TYPE)
        owner.backups.restoredExportPickerKey?.let { key ->
            activityResultRegistry.register(key, this, backupSaveContract) { uri ->
                owner.backups.restoredExportResult(uri)
            }
        }
        backupSavePicker =
            activityResultRegistry.register(
                owner.backups.exportPickerKey,
                this,
                backupSaveContract,
            ) { uri ->
                owner.backups.pickerResult(BackupOperation.Export, uri)
            }
        setContent {
            YomokuTheme {
                val core = owner.session
                val fileImports = owner.fileImports
                BackHandler(
                    enabled =
                        owner.backups.active ||
                            core.view.feedbackOpen ||
                            core.view.settingsOpen ||
                            core.view.contentRoute != ContentRoute.MAIN
                ) {
                    if (!owner.backups.active) {
                        core.dispatch(
                            when {
                                core.view.feedbackOpen -> Event.CloseFeedback
                                core.view.settingsOpen -> Event.CloseSettings
                                else -> Event.CloseDocument
                            }
                        )
                    }
                }
                key(core.sessionKey) {
                    if (
                        owner.activityVisible &&
                            core.view.contentRoute == ContentRoute.READER &&
                            !core.view.settingsOpen &&
                            !core.view.effectiveReaderTokens?.tokens.isNullOrEmpty()
                    ) {
                        val dictionary = owner.dictionary
                        LaunchedEffect(dictionary) {
                            withContext(Dispatchers.IO) { dictionary.prepareWordIndex() }
                        }
                    }
                    YomokuApp(
                        core.view,
                        core.sessionKey,
                        core::dispatch,
                        core.images,
                        core.covers,
                        libraryActionsEnabled =
                            !fileImports.active && importBookRequest.step == null,
                        importActive = fileImports.active,
                        ankiDecks = core.ankiDecks.state,
                        ankiBrowser = core.ankiBrowser,
                        checkAnkiProvider = {
                            core.configureAnki {
                                ankiPermissionRequest.launch(AnkiProviderReader.PERMISSION)
                            }
                        },
                        backupActionsEnabled =
                            owner.backupActionsEnabled && owner.backups.state == null,
                        backups = owner.backups,
                        onBackupRequest = ::openBackupPicker,
                    ) {
                        when (importBookRequest.begin(needsNotificationPermission())) {
                            ImportBookRequest.Step.PERMISSION -> {
                                if (Build.VERSION.SDK_INT >= 33) {
                                    notificationPermissionRequest.launch(
                                        Manifest.permission.POST_NOTIFICATIONS
                                    )
                                }
                            }
                            ImportBookRequest.Step.PICKER -> openBookPicker()
                            null -> Unit
                        }
                    }
                    FileImportDialogs(fileImports)
                }
            }
        }
    }

    private fun openBackupPicker(operation: BackupOperation) {
        if (!owner.backups.begin(operation)) return
        try {
            when (operation) {
                BackupOperation.Export ->
                    backupSavePicker.launch("Yomoku-${LocalDate.now()}.${BackupFile.EXTENSION}")
                BackupOperation.Import -> backupOpenPicker.launch(arrayOf("*/*"))
            }
        } catch (_: ActivityNotFoundException) {
            owner.backups.pickerUnavailable(operation)
        } catch (_: SecurityException) {
            owner.backups.pickerUnavailable(operation)
        }
    }

    private fun needsNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED

    private fun openBookPicker() {
        fileImports.refreshNotifications()
        // Providers frequently label SRT as text/plain or application/octet-stream.
        // Validate the literal display-name extension in FileImports.
        filePicker.launch(arrayOf("*/*"))
    }

    override fun onStart() {
        super.onStart()
        owner.setForeground(true)
        fileImports.refreshNotifications()
    }

    override fun onResume() {
        super.onResume()
        owner.setAnkiLauncher { startActivity(it) }
    }

    override fun onPause() {
        owner.setAnkiLauncher(null)
        super.onPause()
    }

    override fun onStop() {
        // Configuration changes retain the worker and its warm analyzer.
        if (!isChangingConfigurations) owner.setForeground(false)
        super.onStop()
    }
}
