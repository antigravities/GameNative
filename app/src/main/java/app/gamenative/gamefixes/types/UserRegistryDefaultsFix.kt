package app.gamenative.gamefixes

import android.content.Context
import com.winlator.container.Container
import com.winlator.core.WineRegistryEditor
import java.io.File
import timber.log.Timber

/**
 * Writes DWORD values to a key below HKEY_CURRENT_USER until the game has saved settings of its own
 * there, so choices made in the game stick. [savedValue] is the name of a value the game writes
 * when it saves; once it exists, nothing is written anymore.
 */
class UserRegistryDefaultsFix(
    private val registryKey: String,
    private val savedValue: String,
    private val values: (Container) -> Map<String, Int>,
) : GameFix {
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
            if (!editor.hasValue(registryKey, savedValue)) {
                editor.setCreateKeyIfNotExist(true)
                values(container).forEach { (name, value) -> editor.setDwordValue(registryKey, name, value) }
                Timber.tag("GameFixes").i("Set default registry values in $registryKey for game $gameId")
            }
        }
        true
    } catch (e: Exception) {
        Timber.tag("GameFixes").e(e, "Failed to set registry defaults for game $gameId")
        false
    }
}
