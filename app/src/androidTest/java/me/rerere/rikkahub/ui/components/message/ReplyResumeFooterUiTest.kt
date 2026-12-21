package me.rerere.rikkahub.ui.components.message

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyResumeFooterUiTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun label(count: Int) = context.getString(R.string.chat_message_resume_count, count)
    private val message = mutableStateOf(UIMessage.assistant("reply").copy(resumeCount = 2))
    private val display = mutableStateOf(DisplaySetting())

    private fun mount() {
        val settings = Settings(providers = emptyList())
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings.copy(displaySetting = display.value)) {
                MaterialTheme { ChatMessageNerdLine(message.value, Modifier.testTag("footer")) }
            }
        }
    }

    @Test fun noUsageShowsLiveCountAndNoEmptyOrClickableRow() {
        mount()
        compose.onNodeWithText(label(2)).assertIsDisplayed()
        compose.onNodeWithTag("footer").assertHasNoClickAction()
        compose.runOnIdle { message.value = message.value.copy(resumeCount = 3) }
        compose.onNodeWithText(label(2)).assertDoesNotExist()
        compose.onNodeWithText(label(3)).assertIsDisplayed()
        compose.runOnIdle { display.value = display.value.copy(showResumeCount = false) }
        compose.onNodeWithTag("footer").assertDoesNotExist()
        compose.runOnIdle { display.value = DisplaySetting(); message.value = UIMessage.assistant("normal") }
        compose.onNodeWithTag("footer").assertDoesNotExist()
    }

    @Test fun turningOffTokenStatsStillShowsOnlyTheCount() {
        display.value = DisplaySetting(showTokenUsage = false)
        message.value = message.value.copy(usage = TokenUsage(400, 100, 20))
        mount()
        compose.onNodeWithText(label(2)).assertIsDisplayed()
        compose.onNodeWithTag("footer").assertHasNoClickAction()
        compose.runOnIdle { display.value = display.value.copy(showResumeCount = false) }
        compose.onNodeWithTag("footer").assertDoesNotExist()
    }

    @Test fun zeroContextShowsCountBeforeTapAndInDetails() {
        message.value = message.value.copy(cumulativeRequestCount = 3)
        mount()
        compose.onAllNodesWithText(label(2), useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("footer").performClick()
        compose.onNodeWithText(context.getString(R.string.chat_message_usage_title)).assertIsDisplayed()
        compose.onAllNodesWithText(label(2), useUnmergedTree = true).assertCountEquals(2)
    }

    @Test fun ordinaryUsageHasOneInlineCountAndNoCountWhenDisabled() {
        message.value = message.value.copy(usage = TokenUsage(400, 100, 20))
        mount()
        compose.onAllNodesWithText(label(2), useUnmergedTree = true).assertCountEquals(1)
        compose.runOnIdle { display.value = display.value.copy(showResumeCount = false) }
        compose.onAllNodesWithText(label(2), useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("footer").performClick()
        compose.onNodeWithText(context.getString(R.string.chat_message_usage_title)).assertIsDisplayed()
        compose.onAllNodesWithText(label(2), useUnmergedTree = true).assertCountEquals(0)
    }
}
