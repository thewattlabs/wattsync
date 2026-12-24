package wattsync.app

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import wattsync.app.ui.WattsyncApp
import wattsync.app.ui.WattsyncTheme

/**
 * The screens at 200 % and 250 % text, which is where a fixed height or an unweighted row shows itself.
 *
 * `DESIGN.md` §7 asks for rows and cards that grow with the font scale, targets of at least 48 dp, and a primary action
 * that stays reachable. The font scale is provided around the app rather than written into the device's settings, so the
 * test leaves the emulator as it found it.
 */
@RunWith(AndroidJUnit4::class)
class LargeTextTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun atFontScale(scale: Float) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale = scale),
                ) {
                    WattsyncTheme {
                        WattsyncApp()
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun syncKeepsItsPrimaryActionAtTwoHundredPercent() {
        atFontScale(2f)
        compose.onNodeWithTag("nav_sync").assertIsDisplayed()
        compose.onNodeWithTag("add_pair").assertIsDisplayed()
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_name").assertIsDisplayed()
    }

    @Test
    fun theEditorKeepsItsSaveBarAtTwoHundredPercent() {
        atFontScale(2f)
        compose.onNodeWithTag("add_pair").performClick()
        compose.onNodeWithTag("pair_save").assertIsDisplayed()
    }

    @Test
    fun settingsAndActivityStayReachableAtTwoHundredFiftyPercent() {
        atFontScale(2.5f)
        compose.onNodeWithTag("nav_activity").performClick()
        compose.onNodeWithTag("nav_settings").assertIsDisplayed()
        compose.onNodeWithTag("nav_settings").performClick()
        compose.onNodeWithTag("settings_about").assertIsDisplayed()
    }
}
