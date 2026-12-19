package app.gamenative.gamefixes

import android.content.Context
import app.gamenative.data.GameSource
import com.winlator.container.Container
import java.io.File
import java.nio.charset.StandardCharsets
import timber.log.Timber

/**
 * Replaces a file that ships with the game, at a path relative to the install
 * folder, on every launch.
 *
 * Only touches files the game already has, so a renamed or missing file is left
 * alone instead of being created. The file is only rewritten when its contents
 * differ from [content], which also puts it back after a game update restores
 * the original.
 */
class InstallFileFix(
    private val relativePath: String,
    private val content: String,
) : GameFix {
    override fun apply(
        context: Context,
        gameId: String,
        installPath: String,
        installPathWindows: String,
        container: Container,
    ): Boolean {
        val target = File(installPath, relativePath)
        if (!target.isFile) {
            return false
        }
        return runCatching {
            if (target.readText(StandardCharsets.UTF_8) == content) {
                return false
            }
            target.writeText(content, StandardCharsets.UTF_8)
            Timber.tag("GameFixes").i("Replaced '$relativePath' for game $gameId")
            true
        }.getOrElse { error ->
            Timber.tag("GameFixes").w(error, "Failed to replace '$relativePath' for game $gameId")
            false
        }
    }
}

/**
 * Runs [fix] only when the device's model contains [modelSubstring], ignoring
 * case, spaces and punctuation.
 */
class DeviceOnlyFix(
    private val modelSubstring: String,
    private val fix: GameFix,
    private val model: () -> String = { android.os.Build.MODEL.orEmpty() },
) : GameFix {
    override fun apply(
        context: Context,
        gameId: String,
        installPath: String,
        installPathWindows: String,
        container: Container,
    ): Boolean {
        if (!normalize(model()).contains(normalize(modelSubstring))) {
            return false
        }
        return fix.apply(context, gameId, installPath, installPathWindows, container)
    }

    private fun normalize(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }
}

class KeyedDeviceOnlyFix(
    override val gameSource: GameSource,
    override val gameId: String,
    modelSubstring: String,
    fix: GameFix,
) : KeyedGameFix, GameFix by DeviceOnlyFix(modelSubstring, fix)
