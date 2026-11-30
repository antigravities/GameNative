package app.gamenative.gamefixes

import app.gamenative.data.GameSource

/**
 * Road Rash: 30th Anniversary Edition (Steam)
 *
 * RoadRash95.exe opens HKLM\SOFTWARE\Electronic Arts\RoadRash 95 at startup and quits with a
 * "not installed" message box if the key is missing. The Steam app has no install script, so
 * nothing creates it. The exe is 32-bit, so the key lives under Wow6432Node.
 */
val STEAM_Fix_2448570: KeyedGameFix = KeyedRegistryKeyFix(
    gameSource = GameSource.STEAM,
    gameId = "2448570",
    registryKey = "Software\\Wow6432Node\\Electronic Arts\\RoadRash 95",
    defaultValues = mapOf(
        "Path" to INSTALL_PATH_PLACEHOLDER,
    ),
)
