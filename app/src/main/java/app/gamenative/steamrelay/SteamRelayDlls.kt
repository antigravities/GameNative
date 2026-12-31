package app.gamenative.steamrelay

import android.content.Context
import com.winlator.core.TarCompressorUtils
import java.io.File
import timber.log.Timber

/**
 * The Steam emulator build that knows how to use [SteamRelayServer]: steamclient.dll and steamclient64.dll from
 * https://github.com/antigravities/gbe_fork-hub. It takes the place of the two the app normally installs in a container
 * while Steam Relay is on for that game.
 */
object SteamRelayDlls {
    private const val TAG = "SteamRelay"

    /** Named after the gbe_fork-hub tag it was built from, so a new build gets installed over an old one. */
    internal const val ARCHIVE = "steam_relay/gbe_fork-hub-20261231b.txz"

    /** Next to the dlls while they're ours: [ARCHIVE], or [INSTALLING] if that didn't finish. */
    private const val MARKER = ".gamenative_steam_relay"
    private const val INSTALLING = "installing"

    enum class Action { NONE, INSTALL, RESTORE }

    /** What the Steam folder of a container needs before a launch. RESTORE = the normal emulator has to be installed again. */
    fun actionFor(enabled: Boolean, steamRootDir: File): Action {
        val installed = File(steamRootDir, MARKER).takeIf { it.exists() }?.readText()?.trim()
        return when {
            enabled -> if (installed == ARCHIVE) Action.NONE else Action.INSTALL
            installed != null -> Action.RESTORE
            else -> Action.NONE
        }
    }

    /** False if it failed. The dlls may be broken then, and [actionFor] asks for them again on the next launch. */
    fun install(context: Context, steamRootDir: File): Boolean {
        val marker = File(steamRootDir, MARKER)
        marker.writeText(INSTALLING)
        val installed = TarCompressorUtils.extract(TarCompressorUtils.Type.XZ, context, ARCHIVE, steamRootDir)
        if (installed) marker.writeText(ARCHIVE)
        Timber.tag(TAG).i("Installing %s: %b", ARCHIVE, installed)
        return installed
    }

    /** After the normal emulator was installed over ours. */
    fun onRestored(steamRootDir: File) {
        File(steamRootDir, MARKER).delete()
    }
}
