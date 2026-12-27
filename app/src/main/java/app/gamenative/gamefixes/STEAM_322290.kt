package app.gamenative.gamefixes

import app.gamenative.data.GameSource
import com.winlator.xenvironment.ImageFs

private val MUSIC_BAR_CLOCK = mapOf("BGMDOUKI" to "0")

/**
 * Gurumin: A Monstrous Adventure (Steam)
 *
 * With BGMDOUKI on, the music bar follows the sound buffer's position, which jumps around under
 * Wine, so its notes leap ahead and snap back. Off, it follows a clock started with the song.
 *
 * The game reads its settings from bin/gurumin.def until it has saved its config.ini. Settings
 * missing from config.ini count as 0, so that file is only changed, never created.
 */
val STEAM_Fix_322290: KeyedGameFix = KeyedCompositeGameFix(
    gameSource = GameSource.STEAM,
    gameId = "322290",
    fixes = listOf(
        IniFileFix(relativePath = "bin/gurumin.def", defaultValues = MUSIC_BAR_CLOCK),
        PrefixIniKeyFix(
            driveCRelativePath = "users/${ImageFs.USER}/Application Data/FALCOM/GURUMIN/config.ini",
            section = "CONFIG",
            values = MUSIC_BAR_CLOCK,
            createIfMissing = false,
        ),
    ),
)
