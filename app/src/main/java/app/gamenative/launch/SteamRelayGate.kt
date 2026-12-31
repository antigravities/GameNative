package app.gamenative.launch

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.gamenative.R
import app.gamenative.data.GameSource
import app.gamenative.ui.component.dialog.MessageDialog
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Warns once per game before a launch with Steam Relay, whether the user, an import, a known config or MCP turned it
 * on. The relay stays off until the user accepts. Turning it off forgets the answer (Container.saveDataChecked).
 */
object SteamRelayGate {

    private val lock = Mutex()

    private var request by mutableStateOf<CompletableDeferred<Boolean>?>(null)

    /** Only the Steam emulator uses the relay: the real client has its own connection to Steam. */
    fun usesRelay(container: Container, gameSource: GameSource): Boolean =
        container.isSteamRelay && gameSource == GameSource.STEAM && !container.isSteamOfflineMode &&
            !container.isLaunchRealSteam && !container.isLaunchBionicSteam &&
            !container.isUseLegacyDRM // a different emulator, SteamRelayDlls aren't used there

    /** False when the user cancelled the launch. */
    suspend fun confirm(
        context: Context,
        container: Container,
        gameSource: GameSource,
        isOffline: Boolean,
        temporaryOverride: Boolean,
        setLoadingDialogVisible: (Boolean) -> Unit,
    ): Boolean = lock.withLock {
        // The relay doesn't start offline, so the question can wait for a launch that uses it.
        if (isOffline || !usesRelay(container, gameSource) || container.isSteamRelayAccepted) return@withLock true

        setLoadingDialogVisible(false)
        if (!ask()) return@withLock false

        container.setSteamRelayAccepted()
        if (temporaryOverride) {
            // the launch container holds the intent's settings in memory only; the answer goes to the stored one
            ContainerManager(context).getContainerById(container.id)?.let {
                it.setSteamRelayAccepted()
                it.saveData()
            }
        } else {
            container.saveData()
        }
        setLoadingDialogVisible(true)
        true
    }

    private suspend fun ask(): Boolean {
        val result = CompletableDeferred<Boolean>()
        request = result
        return try {
            result.await()
        } finally {
            request = null
        }
    }

    @Composable
    fun Prompt() {
        val current = request ?: return
        key(current) {
            MessageDialog(
                visible = true,
                title = stringResource(R.string.steam_relay_warning_title),
                message = stringResource(R.string.steam_relay_warning_message),
                confirmBtnText = stringResource(R.string.run_app),
                dismissBtnText = stringResource(R.string.cancel),
                onConfirmClick = { current.complete(true) },
                onDismissClick = { current.complete(false) },
                onDismissRequest = { current.complete(false) },
            )
        }
    }
}
