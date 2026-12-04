package app.yomoku

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
    fun nativeFeedbackRouteAndDraftSurviveActivityRecreation() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithText("Give us feedback").performScrollTo().performClick()
        compose.onNodeWithTag("screen_title").assertTextEquals("Give us feedback")
        compose.onNodeWithText("Feature request").performClick()
        compose.onNodeWithTag("feedback_title").performTextInput("A saved draft")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("screen_title").assertTextEquals("Give us feedback")
        compose.onNodeWithText("Feature request").assertIsSelected()
        compose.onNodeWithTag("feedback_title").assertTextContains("A saved draft")
        compose.onNodeWithTag("feedback_send").assertIsNotEnabled()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
    }

    @Test
    fun settingsOpensFeedbackAndFailedSendKeepsTheDraftForRetry() {
        val core = ViewModelProvider(compose.activity)[CoreSessionOwner::class.java].session
        val events = mutableListOf<Event.SendFeedback>()
        val status = mutableStateOf<FeedbackStatus?>(null)
        val settings = core.view.copy(settingsOpen = true)
        compose.runOnUiThread {
            compose.activity.setContent {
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
