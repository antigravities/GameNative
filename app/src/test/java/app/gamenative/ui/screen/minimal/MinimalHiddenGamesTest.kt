package app.gamenative.ui.screen.minimal

import app.gamenative.ui.screen.minimal.MinimalHiddenGames.Input.A
import app.gamenative.ui.screen.minimal.MinimalHiddenGames.Input.B
import app.gamenative.ui.screen.minimal.MinimalHiddenGames.Input.L
import app.gamenative.ui.screen.minimal.MinimalHiddenGames.Input.OTHER
import app.gamenative.ui.screen.minimal.MinimalHiddenGames.Input.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MinimalHiddenGamesTest {
    @Test fun codeIsLRLRBBAB() {
        assertTrue(MinimalHiddenGames.matches(listOf(L, R, L, R, B, B, A, B)))
    }

    @Test fun wrongOrderDoesNotMatch() {
        assertFalse(MinimalHiddenGames.matches(listOf(R, L, R, L, B, B, A, B)))
        assertFalse(MinimalHiddenGames.matches(listOf(L, R, L, R, B, B, B, A)))
    }

    @Test fun otherButtonsOrWrongLengthDoNotMatch() {
        assertFalse(MinimalHiddenGames.matches(listOf(L, R, L, R, B, B, A, OTHER)))
        assertFalse(MinimalHiddenGames.matches(listOf(L, R, L, R, B, B, A)))
        assertFalse(MinimalHiddenGames.matches(listOf(L, R, L, R, B, B, A, B, B)))
        assertFalse(MinimalHiddenGames.matches(emptyList()))
    }
}
