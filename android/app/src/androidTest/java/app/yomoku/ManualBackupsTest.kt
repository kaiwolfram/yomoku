package app.yomoku

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.yomoku.shared.Destination
import app.yomoku.shared.Event
import app.yomoku.shared.PageLength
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

    private fun fixture(): Uri =
        Uri.parse("content://app.yomoku.test.backup-fixtures/backup-${System.nanoTime()}")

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

    private fun pageLength(length: PageLength) {
        compose.runOnIdle { owner().session.dispatch(Event.SetPageLength(length)) }
        compose.waitUntil(30_000) {
            owner().backupActionsEnabled && owner().session.view.pageLength == length
        }
    }

    @Test
    fun settingsExportAndConfirmedImportReplaceTheSessionAfterActivityRecreation() {
        val uri = fixture()
        try {
            openSettings()
            pageLength(PageLength.CHARACTERS500)
            val old = owner().session
            pickExport(uri)
            compose.waitUntil(30_000) { owner().backups.state == null }
            val signature = ByteArray(8)
            java.io.DataInputStream(checkNotNull(resolver.openInputStream(uri))).use {
                it.readFully(signature)
            }
            assertEquals("YOMOKUDB", signature.toString(Charsets.US_ASCII))
            pageLength(PageLength.CHARACTERS750)

            pickImport(uri)
            compose.onNodeWithText("Replace all Yomoku data?").assertIsDisplayed()
            isolated.recreate()
            compose.onNodeWithText("Replace all Yomoku data?").assertIsDisplayed()
            assertSame(old, owner().session)
            assertEquals(PageLength.CHARACTERS750, old.view.pageLength)
            compose.onNodeWithText("Replace data").performClick()
            compose.waitUntil(30_000) {
                val session = owner().session
                session !== old && session.view.pageLength == PageLength.CHARACTERS500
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
    fun cancelledPickersDeclinedConfirmationAndFailedImportsKeepCurrentData() {
        val uri = fixture()
        checkNotNull(resolver.openOutputStream(uri, "wt")).use {
            it.write("invalid backup".toByteArray())
        }
        try {
            openSettings()
            val session = owner().session
            pageLength(PageLength.CHARACTERS1000)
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
            assertEquals(PageLength.CHARACTERS1000, session.view.pageLength)
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
