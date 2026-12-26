package app.yomoku

import android.content.ClipData
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.yomoku.shared.Event
import app.yomoku.shared.FeedbackCategory
import app.yomoku.shared.FeedbackStatus
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FeedbackScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun feedbackReturnsToTheSameSettingsScrollPosition() {
        compose.onNodeWithTag("navigation_settings").performClick()
        val feedback = compose.onNodeWithText("Give us feedback").performScrollTo()
        val before = feedback.getUnclippedBoundsInRoot().top
        feedback.performClick()
        compose.onNodeWithTag("screen_title").assertTextEquals("Give us feedback")
        compose.activityRule.scenario.recreate()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
        feedback.assertIsDisplayed()
        assertEquals(before.value, feedback.getUnclippedBoundsInRoot().top.value, 1f)
    }

    @Test
    fun sendScrollsAboveTheOpenKeyboard() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithText("Give us feedback").performScrollTo().performClick()
        compose.onNodeWithText("Bug report").performScrollTo().performClick()
        compose.onNodeWithTag("feedback_title").performScrollTo().performTextInput("Import issue")
        val message = compose.onNodeWithTag("feedback_message")
        message.performScrollTo().performClick().performTextInput("Details")
        val decor = compose.activity.window.decorView
        val ime = WindowInsetsCompat.Type.ime()
        compose.waitUntil(10_000) {
            compose.runOnUiThread { ViewCompat.getRootWindowInsets(decor)?.isVisible(ime) == true }
        }
        val send = compose.onNodeWithTag("feedback_send")
        // The IME can report visibility before its inset animation finishes.
        compose.waitUntil(10_000) { send.performScrollTo().isDisplayed() }
        val bounds = send.fetchSemanticsNode()
        val imeTop = compose.runOnUiThread {
            decor.height - checkNotNull(ViewCompat.getRootWindowInsets(decor)).getInsets(ime).bottom
        }
        assertTrue(bounds.positionInWindow.y + bounds.size.height <= imeTop)
        send.assertIsEnabled()
        message.assertIsFocused()
    }

    @Test
    fun nativeFeedbackRouteAndDraftSurviveActivityRecreation() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithText("Give us feedback").performScrollTo().performClick()
        compose.onNodeWithTag("screen_title").assertTextEquals("Give us feedback")
        compose.onNodeWithText("Feature request").performClick()
        val title = compose.onNodeWithTag("feedback_title")
        val message = compose.onNodeWithTag("feedback_message")
        val titleAtLimit = "あ".repeat(255) + "a"
        val messageAtLimit = "🙂".repeat(2048)
        compose.onNodeWithText("Maximum 256 characters").assertExists()
        compose.onNodeWithText("Maximum 2048 characters").assertExists()
        title.performScrollTo().performTextInput(titleAtLimit)
        title.assertTextContains(titleAtLimit)
        title.performTextInput("a")
        title.assertTextContains(titleAtLimit)
        // Replaying the accepted text must not dismiss the rejection notice.
        title.performTextReplacement(titleAtLimit)
        compose
            .onNodeWithText("Edit exceeds the 256 character limit. Previous text kept.")
            .assertExists()
        title.performTextReplacement("A shorter title")
        compose.onNodeWithText("Maximum 256 characters").assertExists()
        title.performTextReplacement(titleAtLimit)

        message.performScrollTo().performTextInput(messageAtLimit)
        message.assertTextContains(messageAtLimit)
        message.performTextInput("a")
        message.assertTextContains(messageAtLimit)
        message.performTextReplacement(messageAtLimit)
        compose
            .onNodeWithText("Edit exceeds the 2048 character limit. Previous text kept.")
            .assertExists()

        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("screen_title").assertTextEquals("Give us feedback")
        compose.onNodeWithText("Feature request").assertIsSelected()
        title.assertTextContains(titleAtLimit)
        message.assertTextContains(messageAtLimit)
        compose.onNodeWithTag("feedback_send").performScrollTo().assertIsEnabled()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
    }

    @Test
    fun settingsOpensFeedbackAndFailedSendKeepsTheDraftForRetry() {
        val core = ViewModelProvider(compose.activity)[CoreSessionOwner::class.java].session
        val events = mutableListOf<Event.SendFeedback>()
        val status = mutableStateOf<FeedbackStatus?>(null)
        val settings = core.view.copy(settingsOpen = true)
        val clipboard =
            object : Clipboard {
                private var clip: ClipEntry? =
                    ClipEntry(ClipData.newPlainText("Diagnostic log", "a".repeat(8_192)))

                override suspend fun getClipEntry(): ClipEntry? = clip

                override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                    clip = clipEntry
                }
            }
        compose.runOnUiThread {
            compose.activity.setContent {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    MaterialTheme {
                        YomokuApp(
                            settings.copy(feedbackStatus = status.value),
                            "feedback-test",
                            { event ->
                                when (event) {
                                    Event.OpenFeedback,
                                    Event.EditFeedback -> status.value = FeedbackStatus.EDITING
                                    Event.CloseFeedback,
                                    Event.DismissFeedbackSent -> status.value = null
                                    is Event.SendFeedback -> {
                                        events += event
                                        status.value = FeedbackStatus.SENDING
                                    }
                                    else -> Unit
                                }
                            },
                        )
                    }
                }
            }
        }

        fun openFeedback() {
            compose.onNodeWithText("Give us feedback").performScrollTo().performClick()
            compose.onNodeWithTag("screen_title").assertTextEquals("Give us feedback")
        }

        openFeedback()
        val send = compose.onNodeWithTag("feedback_send")
        send.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Bug report").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Feature request").assertExists()
        compose.onNodeWithText("Feedback").assertExists()
        compose.onNodeWithTag("feedback_title").performScrollTo().performTextInput("Import issue")
        compose.onNodeWithTag("feedback_message").performScrollTo().performTextInput("Details")
        compose.onNodeWithText("Your report will include", substring = true).assertExists()
        send.performScrollTo().assertIsEnabled().performClick()
        send.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
        assertEquals(FeedbackCategory.BUGREPORT, events.single().draft.category)
        assertEquals("Import issue", events.single().draft.title)
        assertEquals("Details", events.single().draft.body)
        assertTrue(checkNotNull(events.single().draft.versions).yomoku.isNotBlank())
        assertTrue(checkNotNull(events.single().draft.versions).android.isNotBlank())

        compose.runOnIdle { status.value = FeedbackStatus.DELIVERYFAILED }
        val message = compose.onNodeWithTag("feedback_message")
        message.performScrollTo().performSemanticsAction(SemanticsActions.PasteText) {
            assertTrue(it())
        }
        message.assertTextContains("Details")
        compose
            .onNodeWithText("Edit exceeds the 2048 character limit. Previous text kept.")
            .assertExists()
        send.performScrollTo().assertTextEquals("Retry").performClick()
        assertEquals(events[0].draft, events[1].draft)
        compose.runOnIdle { status.value = FeedbackStatus.SENT }
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
        openFeedback()
        send.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
    }
}
