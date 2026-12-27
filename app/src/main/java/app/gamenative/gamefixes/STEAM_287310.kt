package app.gamenative.gamefixes

import app.gamenative.data.GameSource
import com.winlator.container.Container

// How the game stores a binding: the kind of input in the top byte, its number below.
private const val PAD_BUTTON = 0x01000000
private const val PAD_AXIS_NEGATIVE = 0x02000000
private const val PAD_AXIS_POSITIVE = 0x03000000

/** Button numbers as the game's dinput.dll reports them for an Xbox controller. */
private val CONTROLS = mapOf(
    // The first controller. The game goes back to the keyboard by itself when there's none.
    "Joystick" to 0,
    "KeyLeft" to PAD_AXIS_NEGATIVE,
    "KeyRight" to PAD_AXIS_POSITIVE,
    "KeyFwd" to PAD_BUTTON, // A
    "KeyBack" to PAD_BUTTON + 2, // X
    "KeyReset" to PAD_BUTTON + 3, // Y, flips the car
    "KeyHonka" to PAD_BUTTON + 4, // LB
    "KeyFire" to PAD_BUTTON + 5, // RB
    "KeyReposition" to PAD_BUTTON + 8, // Back
    "KeyPause" to PAD_BUTTON + 9, // Start
)

/** The container's resolution in true color, or nothing when it isn't 4:3, which the game is made for. */
private fun video(container: Container): Map<String, Int> {
    val size = container.screenSize.split('x').mapNotNull { it.toIntOrNull() }
    if (size.size != 2 || size[0] * 3 != size[1] * 4) return emptyMap()
    return mapOf("ScreenWidth" to size[0], "ScreenHeight" to size[1], "ScreenBpp" to 32, "Texture24" to 1)
}

/**
 * Re-Volt (Steam)
 *
 * The game starts with the keyboard selected, which ignores the controller until another one is
 * picked in its options, and in a low resolution with 16-bit textures. It keeps both in the
 * registry, where these are only the defaults for the first launch.
 *
 * It ships a dinput.dll that makes the d-pad steer. Wine only uses that one when told to.
 */
val STEAM_Fix_287310: KeyedGameFix = KeyedCompositeGameFix(
    gameSource = GameSource.STEAM,
    gameId = "287310",
    fixes = listOf(
        WineEnvVarFix(mapOf("WINEDLLOVERRIDES" to "dinput=n,b")),
        UserRegistryDefaultsFix(
            registryKey = "Software\\Acclaim\\Re-Volt\\1.0",
            // Not one of the values above: the game writes this one whenever it quits.
            savedValue = "PlayerName",
            values = { container -> CONTROLS + video(container) },
        ),
    ),
)
