package app.gamenative.gamefixes

import app.gamenative.data.GameSource

/**
 * Disney's The Lion King (Steam)
 *
 * The game runs in DOSBox, whose stock settings are too much for the Retroid Pocket Classic and
 * make the sound crackle. These draw every other frame, skip the software aspect correction and
 * halve the audio work; the game still runs at full speed. Only on that device.
 */
val STEAM_Fix_561120: KeyedGameFix = KeyedDeviceOnlyFix(
    gameSource = GameSource.STEAM,
    gameId = "561120",
    modelSubstring = "Retroid Pocket Classic",
    fix = IniFileFix(
        relativePath = "dosbox_lionking.conf",
        defaultValues = mapOf(
            "aspect" to "false",
            "frameskip" to "1",
            "core" to "dynamic",
            "rate" to "22050",
            "blocksize" to "2048",
            "prebuffer" to "100",
            "oplrate" to "22050",
        ),
    ),
)
