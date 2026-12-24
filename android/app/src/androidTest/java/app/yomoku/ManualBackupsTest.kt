package app.yomoku

import android.app.Activity
import android.app.Application.ActivityLifecycleCallbacks
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.yomoku.shared.Destination
import app.yomoku.shared.Event
import app.yomoku.shared.ReaderFontSize
import app.yomoku.shared.ReaderLineSpacing
import app.yomoku.shared.ReaderTypography
import java.io.DataInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ManualBackupsTest {
    @get:Rule(order = 0) val compose = createEmptyComposeRule()
    @get:Rule(order = 1) internal val isolated = IsolatedMainActivity()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val resolver = instrumentation.targetContext.contentResolver

    private fun owner() = ViewModelProvider(isolated.activity)[CoreSessionOwner::class.java]

    private fun fixture(): Uri {
        return Uri.parse("content://app.yomoku.test.backup-fixtures/backup-${System.nanoTime()}")
    }

    private fun deleteAttempts(uri: Uri): Int =
        checkNotNull(resolver.call(uri, "deleteAttempts", uri.lastPathSegment, null))
            .getInt("count")

    private fun recreateWithoutViewModels() {
        val previous = owner()
        compose.runOnIdle {
            isolated.activity.registerActivityLifecycleCallbacks(
                object : ActivityLifecycleCallbacks {
                    override fun onActivityPostSaveInstanceState(
                        activity: Activity,
                        state: Bundle,
                    ) {
                        // Keep the framework's saved state, as when returning after process death.
                        (activity as MainActivity).viewModelStore.clear()
                    }

                    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit

                    override fun onActivityStarted(activity: Activity) = Unit

                    override fun onActivityResumed(activity: Activity) = Unit

                    override fun onActivityPaused(activity: Activity) = Unit

                    override fun onActivityStopped(activity: Activity) = Unit

                    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) =
                        Unit

                    override fun onActivityDestroyed(activity: Activity) = Unit
                }
            )
        }
        isolated.recreate()
        assertNotSame(previous, owner())
    }

    private fun beginExport() {
        compose.runOnIdle { assertTrue(owner().backups.begin(BackupOperation.Export)) }
    }

    private fun deliverExportResult(uri: Uri?) = compose.runOnIdle {
        owner().backups.pickerResult(BackupOperation.Export, uri)
    }

    private fun assertBackupFile(uri: Uri) {
        val signature = ByteArray(8)
        DataInputStream(checkNotNull(resolver.openInputStream(uri))).use { it.readFully(signature) }
        assertEquals("YOMOKUDB", signature.toString(Charsets.US_ASCII))
    }

    private fun pick(action: String, row: String, uri: Uri?) {
        val monitor: ActivityMonitor =
            instrumentation.addMonitor(
                IntentFilter(action).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addDataType("*/*")
                },
                ActivityResult(
                    if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                    uri?.let { Intent().setData(it) },
                ),
                true,
            )
        try {
            compose.onNodeWithText(row).performScrollTo().assertIsEnabled().performClick()
            compose.waitForIdle()
            assertEquals(1, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun pickExport(uri: Uri?) = pick(Intent.ACTION_CREATE_DOCUMENT, "Export backup", uri)

    private fun pickImport(uri: Uri?) = pick(Intent.ACTION_OPEN_DOCUMENT, "Import backup", uri)

    private fun openSettings() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.waitUntil(30_000) { owner().backupActionsEnabled }
    }

    private fun setFontSize(size: ReaderFontSize) {
        val typography = ReaderTypography(size, ReaderLineSpacing.PERCENT150)
        compose.runOnIdle { owner().session.dispatch(Event.SetReaderTypography(typography)) }
        compose.waitUntil(30_000) {
            owner().backupActionsEnabled && owner().session.view.readerTypography == typography
        }
    }

    @Test
    fun settingsExportAndConfirmedImportReplaceTheSessionAfterActivityRecreation() {
        val uri = fixture()
        try {
            openSettings()
            setFontSize(ReaderFontSize.SP18)
            val old = owner().session
            pickExport(uri)
            compose.waitUntil(30_000) { owner().backups.state == null }
            assertBackupFile(uri)
            setFontSize(ReaderFontSize.SP20)

            pickImport(uri)
            compose.onNodeWithText("Replace all Yomoku data?").assertIsDisplayed()
            val name = compose.onNodeWithText("${uri.lastPathSegment}.yomoku-backup")
            compose.waitUntil(10_000) { name.isDisplayed() }
            isolated.recreate()
            compose.onNodeWithText("Replace all Yomoku data?").assertIsDisplayed()
            name.assertIsDisplayed()
            assertSame(old, owner().session)
            assertEquals(ReaderFontSize.SP20, old.view.readerTypography?.fontSize)
            compose.onNodeWithText("Replace data").performClick()
            compose.waitUntil(30_000) {
                val session = owner().session
                session !== old && session.view.readerTypography?.fontSize == ReaderFontSize.SP18
            }
            assertTrue(old.isClosed)
            val restored = owner().session.view
            assertFalse(restored.settingsOpen)
            assertEquals(Destination.LIBRARY, restored.destination)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun retainedOwnerExportsAfterActivityRecreation() {
        val uri = fixture()
        try {
            openSettings()
            val backups = owner().backups
            beginExport()
            isolated.recreate()
            assertSame(backups, owner().backups)
            deliverExportResult(uri)
            compose.waitUntil(30_000) { backups.state == null }
            assertBackupFile(uri)

            recreateWithoutViewModels()
            deliverExportResult(uri)
            assertNull(owner().backups.state)
            assertEquals(0, deleteAttempts(uri))
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun lateExportResultPreservesExistingBackupAndCannotConsumeFreshRequest() {
        val uri = fixture()
        try {
            openSettings()
            pickExport(uri)
            compose.waitUntil(30_000) { owner().backups.state == null }
            val before = backupBytes(uri)
            val originalKey = owner().backups.exportPickerKey
            beginExport()
            recreateWithoutViewModels()
            openSettings()
            compose.onNodeWithText("Import backup").performScrollTo().assertIsEnabled()
            compose.onNodeWithText("Export backup").performScrollTo().assertIsEnabled()
            val backups = owner().backups
            assertEquals(originalKey, backups.restoredExportPickerKey)
            assertNotEquals(originalKey, backups.exportPickerKey)
            beginExport()
            compose.runOnIdle {
                backups.restoredExportResult(uri)
                assertTrue(backups.interruptedExport)
                assertEquals(BackupState.Picking(BackupOperation.Export), backups.state)
                backups.dismissInterruptedExport()
                backups.restoredExportResult(uri)
                assertFalse(backups.interruptedExport)
            }
            deliverExportResult(null)
            recreateWithoutViewModels()
            assertNull(owner().backups.restoredExportPickerKey)
            assertArrayEquals(before, backupBytes(uri))
            assertEquals(0, deleteAttempts(uri))
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun busyAndFailedWritesPreserveExistingBackup() {
        val uri = fixture()
        try {
            openSettings()
            pickExport(uri)
            compose.waitUntil(30_000) { owner().backups.state == null }
            val before = backupBytes(uri)
            beginExport()
            compose.runOnIdle {
                val owner = owner()
                assertTrue(owner.session.beginBackup())
                owner.backups.pickerResult(BackupOperation.Export, uri)
                owner.session.endBackup()
            }
            assertEquals(BackupState.Notice(R.string.backup_app_busy), owner().backups.state)
            compose.onNodeWithText("Close").performClick()

            val rejectWrite = uri.buildUpon().path("/fail-write/${uri.lastPathSegment}").build()
            pickExport(rejectWrite)
            compose.waitUntil(30_000) { owner().backups.state is BackupState.Notice }
            compose
                .onNodeWithText("An incomplete file may remain", substring = true)
                .assertIsDisplayed()
            assertArrayEquals(before, backupBytes(uri))
            assertEquals(0, deleteAttempts(uri))
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private fun backupBytes(uri: Uri): ByteArray =
        checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    @Test
    fun restoredExportCancellationIgnoresAStaleResult() {
        openSettings()
        beginExport()
        recreateWithoutViewModels()
        compose.runOnIdle {
            val backups = owner().backups
            backups.restoredExportResult(null)
            backups.restoredExportResult(fixture())
            assertNull(backups.restoredExportPickerKey)
            assertFalse(backups.interruptedExport)
        }
    }

    @Test
    fun unavailableExportPickerClearsSavedRequest() {
        openSettings()
        beginExport()
        compose.runOnIdle { owner().backups.pickerUnavailable(BackupOperation.Export) }
        compose.onNodeWithText("The system file picker could not open.").assertIsDisplayed()
        recreateWithoutViewModels()
        deliverExportResult(fixture())
        assertNull(owner().backups.state)
    }

    @Test
    fun cancelledPickersDeclinedConfirmationAndFailedImportsKeepCurrentData() {
        val uri = fixture()
        checkNotNull(resolver.openOutputStream(uri, "wt")).use {
            it.write("invalid backup".toByteArray())
        }
        try {
            openSettings()
            val session = owner().session
            setFontSize(ReaderFontSize.SP24)
            pickImport(null)
            pickExport(null)
            assertNull(owner().backups.state)

            // A pending picker result stays associated with the retained request.
            compose.runOnIdle { assertTrue(owner().backups.begin(BackupOperation.Import)) }
            isolated.recreate()
            compose.runOnIdle { owner().backups.pickerResult(BackupOperation.Import, uri) }
            compose.onNodeWithText("Replace all Yomoku data?").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            assertNull(owner().backups.state)

            pickImport(uri)
            compose.onNodeWithText("Replace data").performClick()
            compose.waitUntil(30_000) { owner().backups.state is BackupState.Notice }
            compose
                .onNodeWithText("This file is damaged or uses an unsupported backup format.")
                .assertIsDisplayed()
            compose.onNodeWithText("Close").performClick()

            pickImport(fixture())
            compose.onNodeWithText("Replace data").performClick()
            compose.waitUntil(30_000) { owner().backups.state is BackupState.Notice }
            compose
                .onNodeWithText("Could not restore the backup.", substring = true)
                .assertIsDisplayed()
            assertSame(session, owner().session)
            assertEquals(ReaderFontSize.SP24, session.view.readerTypography?.fontSize)
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
