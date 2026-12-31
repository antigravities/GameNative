package app.gamenative.launch

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.gamenative.BuildConfig
import app.gamenative.R
import app.gamenative.data.GameSource
import app.gamenative.ui.component.dialog.MessageDialog
import app.gamenative.ui.screen.minimal.MinUiMessageDialog
import app.gamenative.utils.ContainerUtils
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

    private class Request(val gameName: String, val result: CompletableDeferred<Boolean>)

    private val lock = Mutex()

    private var request by mutableStateOf<Request?>(null)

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
        if (!ask(ContainerUtils.resolveGameName(container.id))) return@withLock false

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

    private suspend fun ask(gameName: String): Boolean {
        val result = CompletableDeferred<Boolean>()
        request = Request(gameName, result)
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
            val title = stringResource(R.string.steam_relay_warning_title)
            val message = stringResource(R.string.steam_relay_warning_message, current.gameName)
            val play = stringResource(R.string.run_app)
            val answer: (Boolean) -> Unit = { current.result.complete(it) }
            if (BuildConfig.MINIMAL_UI) {
                MinUiMessageDialog(
                    visible = true,
                    title = title,
                    message = message,
                    confirmBtnText = play,
                    onConfirmClick = { answer(true) },
                    // no dismiss button: it would go on X, and B already cancels
                    onDismissRequest = { answer(false) },
                )
            } else {
                MessageDialog(
                    visible = true,
                    title = title,
                    message = message,
                    confirmBtnText = play,
                    dismissBtnText = stringResource(R.string.cancel),
                    onConfirmClick = { answer(true) },
                    onDismissClick = { answer(false) },
                    onDismissRequest = { answer(false) },
                )
            }
        }
    }
}
