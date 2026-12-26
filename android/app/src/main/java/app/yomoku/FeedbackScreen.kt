package app.yomoku

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.yomoku.shared.Event
import app.yomoku.shared.FeedbackCategory
import app.yomoku.shared.FeedbackDraft
import app.yomoku.shared.FeedbackStatus
import app.yomoku.shared.FeedbackVersions
import app.yomoku.shared.ViewModel

// Match the limits in yomoku-core/src/feedback.rs.
private const val MAX_FEEDBACK_TITLE_CHARACTERS = 256
private const val MAX_FEEDBACK_BODY_CHARACTERS = 2048

internal val ViewModel.feedbackOpen: Boolean
    get() = feedbackStatus != null && feedbackStatus != FeedbackStatus.SENT

@Composable
internal fun FeedbackScreen(status: FeedbackStatus, dispatch: (Event) -> Unit) {
    var category by rememberSaveable { mutableStateOf<FeedbackCategory?>(null) }
    var title by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var titleTooLong by remember { mutableStateOf(false) }
    var bodyTooLong by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val versions =
        remember(context) { FeedbackVersions(context.versionName(), Build.VERSION.RELEASE) }
    val focus = LocalFocusManager.current
    val sending = status == FeedbackStatus.SENDING
    val error =
        when (status) {
            FeedbackStatus.DELIVERYFAILED -> R.string.feedback_delivery_failed
            FeedbackStatus.SIGNINGFAILED -> R.string.feedback_signing_failed
            else -> null
        }

    Column(
        modifier =
            Modifier.widthIn(max = 720.dp)
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsDescription(stringResource(R.string.feedback_public))
        Column(Modifier.selectableGroup()) {
            for (option in FeedbackCategory.entries) {
                val selected = category == option
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = selected,
                                enabled = !sending,
                                role = Role.RadioButton,
                                onClick = {
                                    if (category != option) {
                                        category = option
                                        if (error != null) dispatch(Event.EditFeedback)
                                    }
                                },
                            ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = !sending)
                    Text(stringResource(option.labelResource()))
                }
            }
        }
        OutlinedTextField(
            value = title,
            onValueChange = { value ->
                // Compose can echo the unchanged text after we reject an edit.
                if (value == title) return@OutlinedTextField
                titleTooLong = value.exceedsCharacterLimit(MAX_FEEDBACK_TITLE_CHARACTERS)
                if (!titleTooLong) {
                    title = value.replace('\n', ' ').replace('\r', ' ')
                    if (error != null) dispatch(Event.EditFeedback)
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("feedback_title"),
            label = { Text(stringResource(R.string.feedback_title)) },
            supportingText = { FeedbackLimit(MAX_FEEDBACK_TITLE_CHARACTERS, titleTooLong) },
            isError = titleTooLong,
            enabled = !sending,
            singleLine = true,
        )
        OutlinedTextField(
            value = body,
            onValueChange = { value ->
                if (value == body) return@OutlinedTextField
                bodyTooLong = value.exceedsCharacterLimit(MAX_FEEDBACK_BODY_CHARACTERS)
                if (!bodyTooLong) {
                    body = value
                    if (error != null) dispatch(Event.EditFeedback)
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("feedback_message"),
            label = { Text(stringResource(R.string.feedback_message)) },
            supportingText = { FeedbackLimit(MAX_FEEDBACK_BODY_CHARACTERS, bodyTooLong) },
            isError = bodyTooLong,
            enabled = !sending,
            minLines = 5,
            maxLines = 10,
        )
        if (category == FeedbackCategory.BUGREPORT) {
            SettingsDescription(
                stringResource(R.string.feedback_bug_versions, versions.yomoku, versions.android)
            )
        }
        if (error != null) {
            Text(
                stringResource(error),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Button(
            onClick = {
                val choice = category ?: return@Button
                focus.clearFocus()
                dispatch(
                    Event.SendFeedback(
                        FeedbackDraft(
                            choice,
                            title,
                            body,
                            versions.takeIf { choice == FeedbackCategory.BUGREPORT },
                        ),
                        (System.currentTimeMillis() / 1000).toULong(),
                    )
                )
            },
            enabled = !sending && category != null && title.isNotBlank() && body.isNotBlank(),
            modifier = Modifier.align(Alignment.End).testTag("feedback_send"),
        ) {
            Text(
                stringResource(
                    when {
                        sending -> R.string.feedback_sending
                        error != null -> R.string.retry
                        else -> R.string.feedback_send
                    }
                )
            )
        }
    }
}

private fun String.exceedsCharacterLimit(limit: Int): Boolean = codePointCount(0, length) > limit

@Composable
private fun FeedbackLimit(limit: Int, tooLong: Boolean) {
    Text(
        pluralStringResource(
            if (tooLong) R.plurals.feedback_edit_too_long else R.plurals.feedback_character_limit,
            limit,
            limit,
        ),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun FeedbackCategory.labelResource(): Int =
    when (this) {
        FeedbackCategory.BUGREPORT -> R.string.feedback_bug_report
        FeedbackCategory.FEATUREREQUEST -> R.string.feedback_feature_request
        FeedbackCategory.FEEDBACK -> R.string.feedback_general
    }

@Suppress("DEPRECATION")
private fun Context.versionName(): String =
    if (Build.VERSION.SDK_INT >= 33) {
        packageManager
            .getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            .versionName
            .orEmpty()
    } else {
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }
