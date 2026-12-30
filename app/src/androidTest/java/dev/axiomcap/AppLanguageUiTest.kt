package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppLanguageUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun option(text: String) = hasText(text) and hasAnyAncestor(hasTestTag("language"))

    private fun awaitSelection(label: String) {
        ui.waitUntil(10_000) {
            ui.onAllNodes(option(label) and isSelected())
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    @Test fun switchLanguageAndReturnToSystemWithoutChangingTheme() {
        val app = ui.activity.application as CapApp
        val original = app.appLanguage
        val theme = app.appearance
        try {
            ui.onNodeWithContentDescription(uiText(R.string.more_options)).performClick()
            ui.onNode(option("简体中文")).performClick()
            awaitSelection("简体中文")
            ui.onNodeWithText("语言").assertIsDisplayed()
            assertEquals("抓包", WorkspaceTab.CAPTURE.title)

            ui.onNode(option("English")).performClick()
            awaitSelection("English")
            ui.activityRule.scenario.recreate()
            awaitSelection("English")
            ui.onNodeWithText("Language").assertIsDisplayed()
            assertEquals("Capture", WorkspaceTab.CAPTURE.title)

            ui.onNode(option("Follow system")).performClick()
            ui.waitUntil(10_000) { app.appLanguage == AppLanguage.SYSTEM }
            ui.waitForIdle()
            awaitSelection(uiText(R.string.follow_system))
            assertEquals(theme, app.appearance)
        } finally {
            ui.activityRule.scenario.onActivity { it.setAppLanguage(original) }
        }
    }
}
