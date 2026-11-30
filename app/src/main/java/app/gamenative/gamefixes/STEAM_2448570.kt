package app.gamenative.gamefixes

import android.content.Context
import app.gamenative.data.GameSource
import com.winlator.container.Container
import com.winlator.core.WineRegistryEditor
import java.io.File
import timber.log.Timber

private const val ROAD_RASH_USER_KEY = "Software\\Electronic Arts\\RoadRash 95"

/**
 * Road Rash: 30th Anniversary Edition (Steam)
 *
 * RoadRash95.exe opens HKLM\SOFTWARE\Electronic Arts\RoadRash 95 at startup and quits with a
 * "not installed" message box if the key is missing. The Steam app has no install script, so
 * nothing creates it. The exe is 32-bit, so the key lives under Wow6432Node.
 *
 * The game's exclusive fullscreen mode leaves the screen black after the intro movie under Wine,
 * so its own Windowed setting (a 1-byte REG_BINARY it keeps in HKCU) defaults to on. It is only
 * written when missing, so a choice made in the game's options sticks.
 */
val STEAM_Fix_2448570: KeyedGameFix = KeyedCompositeGameFix(
    gameSource = GameSource.STEAM,
    gameId = "2448570",
    fixes = listOf(
        RegistryKeyFix(
            registryKey = "Software\\Wow6432Node\\Electronic Arts\\RoadRash 95",
            defaultValues = mapOf("Path" to INSTALL_PATH_PLACEHOLDER),
        ),
        object : GameFix {
            override fun apply(
                context: Context,
                gameId: String,
                installPath: String,
                installPathWindows: String,
                container: Container,
            ): Boolean = try {
                val userRegFile = File(container.rootDir, ".wine/user.reg")
                if (!userRegFile.isFile) {
                    userRegFile.parentFile?.mkdirs()
                    userRegFile.writeText("WINE REGISTRY Version 2\n\n")
                }
                WineRegistryEditor(userRegFile).use { editor ->
                    editor.setCreateKeyIfNotExist(true)
                    if (!editor.hasValue(ROAD_RASH_USER_KEY, "Windowed")) {
                        editor.setHexValue(ROAD_RASH_USER_KEY, "Windowed", byteArrayOf(1))
                    }
                }
                true
            } catch (e: Exception) {
                Timber.tag("GameFixes").e(e, "Failed to default Road Rash to windowed mode")
                false
            }
        },
    ),
)
