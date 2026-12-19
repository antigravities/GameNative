package app.gamenative.gamefixes

import app.gamenative.data.GameSource

/**
 * Chuzzle 2 (Steam)
 *
 * The menu background is a fullscreen procedural star and nebula shader that
 * holds the Retroid Pocket Classic's gpu to under 5 fps. Swap it for a flat
 * dark purple fill, which runs at a locked 60. Only on that device.
 */
val STEAM_Fix_4157840: KeyedGameFix = KeyedDeviceOnlyFix(
    gameSource = GameSource.STEAM,
    gameId = "4157840",
    modelSubstring = "Retroid Pocket Classic",
    fix = InstallFileFix(
        relativePath = "shaders/starrynight.shader",
        content = "info {starrynight}\n" +
            "\n" +
            "psmain()\n" +
            "{\n" +
            "\tvec2 aUV=vertex.mUV;\n" +
            "\tpixel=vec4(0.04,0.02,0.08,1.0);\n" +
            "}\n" +
            "\n",
    ),
)
