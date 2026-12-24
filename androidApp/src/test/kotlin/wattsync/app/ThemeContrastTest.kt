package wattsync.app

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue
import wattsync.app.ui.Palette

/**
 * The contrast pairs `DESIGN.md` §3.1 promises, asserted against the tokens the theme is built from.
 *
 * The document states the ratios because it chose them rather than measured them afterwards. This test is what keeps
 * that true: edit a token into a failing pair and the suite says so, instead of the app shipping a muted grey nobody can
 * read.
 */
class ThemeContrastTest {

    private fun contrast(foreground: Long, background: Long): Double {
        val lighter = max(luminance(foreground), luminance(background))
        val darker = min(luminance(foreground), luminance(background))
        return (lighter + 0.05) / (darker + 0.05)
    }

    /**
     * The document states its ratios to one decimal, so a token is held to the value it prints within half of the last
     * place: `7.36` is the `7.4` §3.1 promises, and a token edited to `6.9` is not.
     */
    private fun assertContrast(foreground: Long, background: Long, promised: Double) {
        val actual = contrast(foreground, background)
        assertTrue(actual >= promised - ROUNDING, "$foreground on $background: $actual, promised $promised")
    }

    private fun luminance(argb: Long): Double {
        fun channel(value: Long): Double {
            val ratio = value / 255.0
            return if (ratio <= 0.03928) ratio / 12.92 else ((ratio + 0.055) / 1.055).pow(2.4)
        }
        val red = channel((argb shr 16) and 0xFF)
        val green = channel((argb shr 8) and 0xFF)
        val blue = channel(argb and 0xFF)
        return 0.2126 * red + 0.7152 * green + 0.0722 * blue
    }

    @Test
    fun mutedAndAccentTextClearTheRatioThePalettePromisesInLight() {
        assertContrast(Palette.MUTED_LIGHT, Palette.BG_LIGHT, 4.5)
        assertContrast(Palette.ACCENT, Palette.BG_LIGHT, 4.9)
        assertContrast(Palette.ACCENT_TEXT_LIGHT, Palette.BG_LIGHT, 6.4)
    }

    @Test
    fun mutedAndAccentTextClearTheRatioThePalettePromisesInDark() {
        assertContrast(Palette.MUTED_DARK, Palette.BG_DARK, 7.3)
        assertContrast(Palette.ACCENT_TEXT_DARK, Palette.BG_DARK, 7.4)
    }

    @Test
    fun theBodyColourIsLegibleOnEverySurfaceItSitsOn() {
        assertContrast(Palette.FG_LIGHT, Palette.BG_LIGHT, 7.0)
        assertContrast(Palette.FG_LIGHT, Palette.CARD_LIGHT, 7.0)
        assertContrast(Palette.FG_DARK, Palette.BG_DARK, 7.0)
        assertContrast(Palette.FG_DARK, Palette.CARD_DARK, 7.0)
    }

    @Test
    fun theThreeAddedSemanticPairsAreLegible() {
        assertContrast(Palette.WARN_FG_LIGHT, Palette.WARN_BG_LIGHT, 4.5)
        assertContrast(Palette.WARN_FG_DARK, Palette.WARN_BG_DARK, 4.5)
        assertContrast(Palette.DANGER_FG_LIGHT, Palette.DANGER_BG_LIGHT, 4.5)
        assertContrast(Palette.DANGER_FG_DARK, Palette.DANGER_BG_DARK, 4.5)
    }

    /**
     * `accent` is allowed to fill, never to set text: §3.1 says so and explains why.
     *
     * The light ratio is what makes it thin for small type; the dark one is why it fails outright.
     */
    @Test
    fun accentNeverSetsTextBecauseItIsNotLegibleEnoughOnItsOwn() {
        assertTrue(contrast(Palette.ACCENT, Palette.BG_DARK) < 4.5)
    }

    private companion object {
        const val ROUNDING = 0.05
    }

    @Test
    fun theBandKeepsItsFourHardStops() {
        val stops = Palette.BAND_STOPS
        assertTrue(stops.size == 4)
        assertTrue(stops.toSet().size == 4)
    }
}
