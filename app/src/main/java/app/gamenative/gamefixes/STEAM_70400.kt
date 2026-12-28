package app.gamenative.gamefixes

import app.gamenative.data.GameSource

/** The game only knows these resolutions. Its `screen` setting is the position in this list. */
private val RESOLUTIONS = listOf("640x480", "800x600", "1024x768", "1280x960")

/**
 * Recettear: An Item Shop's Tale (Steam)
 *
 * The game ships set to a 1024x768 window, and the title and menu bars push the bottom of the
 * picture off the screen. This makes it fullscreen at the container's resolution. With a resolution
 * the game doesn't have, its settings are left alone.
 */
val STEAM_Fix_70400: KeyedGameFix = KeyedCompositeGameFix(
    gameSource = GameSource.STEAM,
    gameId = "70400",
    fixes = listOf(
        IniFileFix(relativePath = "recet.ini") { container ->
            val screen = RESOLUTIONS.indexOf(container.screenSize)
            if (screen < 0) emptyMap() else mapOf("winmode" to "0", "screen" to "$screen")
        },
    ),
)
