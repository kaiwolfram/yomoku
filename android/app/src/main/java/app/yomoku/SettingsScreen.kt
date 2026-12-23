package app.yomoku

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.yomoku.shared.Event
import app.yomoku.shared.PageLength
import app.yomoku.shared.ViewModel

@Composable
internal fun SettingsScreen(
    view: ViewModel,
    dispatch: (Event) -> Unit,
    ankiDecks: AnkiDeckDiscoveryState = AnkiDeckDiscoveryState.Unchecked,
    checkAnkiProvider: () -> Unit = {},
    ankiBrowser: AnkiNoteBrowser? = null,
    backupActionsEnabled: Boolean = false,
    runningBackup: BackupOperation? = null,
    onBackupRequest: (BackupOperation) -> Unit = {},
    scroll: ScrollState = rememberScrollState(),
) {
    var showNotices by rememberSaveable { mutableStateOf(false) }
    var showWordNotices by rememberSaveable { mutableStateOf(false) }
    var showSvgNotices by rememberSaveable { mutableStateOf(false) }
    var showFontNotices by rememberSaveable { mutableStateOf(false) }
    if (showNotices) {
        SudachiNotices(onDismiss = { showNotices = false })
    }
    if (showWordNotices) {
        WordDictionaryNotices(onDismiss = { showWordNotices = false })
    }
    if (showSvgNotices) {
        SvgNotices(onDismiss = { showSvgNotices = false })
    }
    if (showFontNotices) {
        ReaderFontNotices(onDismiss = { showFontNotices = false })
    }
    Column(
        modifier =
            Modifier.widthIn(max = 720.dp)
                .fillMaxSize()
                .verticalScroll(scroll)
                .testTag("settings_scroll")
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StorageStatus(view)
        ReaderSaveRetry(view, dispatch)
        if (view.pageLength == null && !view.storageBusy) {
            TextButton(
                onClick = { dispatch(Event.RefreshLibrary) },
                enabled = runningBackup == null,
            ) {
                Text(stringResource(R.string.retry))
            }
        }
        SettingsSectionHeading(stringResource(R.string.settings_reader), topSpacing = false)
        SettingsDescription(stringResource(R.string.reader_typography_description))
        ReaderTypographyControls(view, dispatch, enabled = runningBackup == null)
        Text(
            stringResource(R.string.page_length_title),
            style = MaterialTheme.typography.titleMedium,
        )
        SettingsDescription(stringResource(R.string.page_length_description))
        Column(Modifier.selectableGroup()) {
            for ((length, characters) in
                listOf(
                    PageLength.CHARACTERS250 to 250,
                    PageLength.CHARACTERS500 to 500,
                    PageLength.CHARACTERS750 to 750,
                    PageLength.CHARACTERS1000 to 1000,
                )) {
                val selected = view.pageLength == length
                val enabled =
                    runningBackup == null &&
                        !view.storageBusy &&
                        !view.completionSavePending &&
                        view.pageLength != null

                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .selectable(
                                selected = selected,
                                enabled = enabled,
                                role = Role.RadioButton,
                                onClick = { dispatch(Event.SetPageLength(length)) },
                            )
                            .padding(vertical = 8.dp)
                            .testTag("page_length_$characters"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = enabled)
                    Text(pluralStringResource(R.plurals.page_length_preset, characters, characters))
                }
            }
        }
        HorizontalDivider()
        AnkiSettingsPanel(
            view.ankiSettings,
            ankiDecks,
            dispatch,
            checkAnkiProvider,
            setupBusy =
                view.ankiSetup == app.yomoku.shared.AnkiSetupPhase.Checking ||
                    view.ankiExport != null ||
                    runningBackup != null,
        )
        AnkiModelSetupPanel(view.ankiSetup)
        view.ankiExport?.let { AnkiExportPanel(it, dispatch, ankiBrowser) }
        HorizontalDivider()
        SettingsSectionHeading(stringResource(R.string.settings_backups))
        SettingsDescription(stringResource(R.string.backup_privacy))
        Column {
            SettingsActionRow(stringResource(R.string.backup_export), backupActionsEnabled) {
                onBackupRequest(BackupOperation.Export)
            }
            SettingsActionRow(stringResource(R.string.backup_import), backupActionsEnabled) {
                onBackupRequest(BackupOperation.Import)
            }
        }
        if (runningBackup != null) {
            Text(
                stringResource(
                    if (runningBackup == BackupOperation.Export) R.string.backup_exporting
                    else R.string.backup_importing
                ),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        HorizontalDivider()
        SettingsSectionHeading(stringResource(R.string.settings_about))
        SettingsDescription(stringResource(R.string.settings_about_description))
        Column {
            SettingsActionRow(stringResource(R.string.give_feedback), runningBackup == null) {
                dispatch(Event.OpenFeedback)
            }
            SettingsActionRow(stringResource(R.string.sudachi_notices_title)) { showNotices = true }
            SettingsActionRow(stringResource(R.string.word_dictionary_notices_title)) {
                showWordNotices = true
            }
            SettingsActionRow(stringResource(R.string.svg_notices_title)) { showSvgNotices = true }
            SettingsActionRow(stringResource(R.string.reader_font_notices_title)) {
                showFontNotices = true
            }
        }
    }
}

@Composable
internal fun SettingsSectionHeading(label: String, topSpacing: Boolean = true) {
    Text(
        label,
        modifier = Modifier.semantics { heading() }.padding(top = if (topSpacing) 8.dp else 0.dp),
        style = MaterialTheme.typography.titleLarge,
    )
}

@Composable
internal fun SettingsDescription(description: String) {
    Text(
        description,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SettingsActionRow(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        label,
        modifier =
            Modifier.fillMaxWidth()
                .sizeIn(minHeight = 48.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(vertical = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color =
            if (enabled) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
    )
}
