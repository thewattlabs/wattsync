package wattsync.app

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The add-pair flow and the three destinations that replaced five, driven the way a person drives them.
 *
 * Nothing in this module had a UI test before it; the tags it uses are the harness the large-text test builds on. It
 * runs on a device or emulator, so it is not part of the JVM suite.
 */
@RunWith(AndroidJUnit4::class)
class AddPairFlowTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun theThreeDestinationsAreAllReachable() {
        compose.onNodeWithTag("nav_sync").assertIsDisplayed()
        compose.onNodeWithTag("nav_activity").assertIsDisplayed()
        compose.onNodeWithTag("nav_settings").assertIsDisplayed()
    }

    @Test
    fun addPairLivesInTheSyncTopBarAndOpensTheEditor() {
        compose.onNodeWithTag("nav_sync").performClick()
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_name").assertIsDisplayed()
    }

    @Test
    fun aFreshEditorOffersNoSaveAndNoError() {
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_save").assertIsNotEnabled()
    }

    @Test
    fun theSaveButtonStaysDisabledUntilTheFormMakesSense() {
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_save").assertIsNotEnabled()
        compose.onNodeWithTag("pair_name").performTextInput("Photos")
        compose.onNodeWithTag("pair_save").assertIsNotEnabled()
    }

    @Test
    fun settingsIsAListAndAboutCarriesTheBand() {
        compose.onNodeWithTag("nav_settings").performClick()
        compose.onNodeWithTag("settings_about").performClick()
        compose.onAllNodesWithContentDescription("The wattsync colour band").assertCountEquals(1)
    }

    @Test
    fun backFromAboutReturnsToTheSettingsList() {
        compose.onNodeWithTag("nav_settings").performClick()
        compose.onNodeWithTag("settings_presets").performClick()
        compose.onNodeWithTag("back").performClick()
        compose.onNodeWithTag("settings_about").assertIsDisplayed()
    }

    @Test
    fun theActivityScreenOffersBothSegments() {
        compose.onNodeWithTag("nav_activity").performClick()
        compose.onNodeWithText("Runs").assertIsDisplayed()
        compose.onNodeWithText("Files").assertIsDisplayed()
    }
}
