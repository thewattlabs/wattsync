package wattsync.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The add-pair flow, driven the way a person drives it.
 *
 * It exists for two reasons: nothing in this module had a UI test, and the tags it uses are the harness a screen
 * reader test can build on. It runs on a device or emulator, so it is not part of the JVM suite.
 */
@RunWith(AndroidJUnit4::class)
class AddPairFlowTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun theEditorOpensFromThePairsScreen() {
        compose.onNodeWithTag("nav_pairs").performClick()
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_name").assertIsDisplayed()
    }

    @Test
    fun theSaveButtonStaysDisabledUntilTheFormMakesSense() {
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_save").assertIsNotEnabled()
        compose.onNodeWithTag("pair_name").performTextInput("Photos")
        compose.onNodeWithTag("pair_save").assertIsNotEnabled()
    }
}
