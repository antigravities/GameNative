package app.gamenative.ui.screen.minimal

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.DisposableEffect
import app.gamenative.PluviaApp
import app.gamenative.events.AndroidEvent
import app.gamenative.utils.HomeScreenSwitcher
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.gamenative.PrefManager
import app.gamenative.R
import `in`.dragonbra.javasteam.enums.EPersonaState
import app.gamenative.data.GameSource
import app.gamenative.data.MinimalSyncProgress
import app.gamenative.service.SteamService
import app.gamenative.service.SteamService.Companion.ControllerConfigFetch
import app.gamenative.inputcontrols.SteamTemplateControls
import app.gamenative.utils.SteamUtils
import app.gamenative.ui.component.dialog.ContainerConfigDialog
import app.gamenative.ui.screen.library.appscreen.BaseAppScreen
import app.gamenative.ui.screen.library.appscreen.KnownConfigInstallState
import app.gamenative.ui.screen.library.appscreen.applyKnownConfig
import app.gamenative.ui.util.ContainerConfigTransfer
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomCompatService
import app.gamenative.utils.SteamGameOps
import com.skydoves.landscapist.ImageOptions
import com.skydoves.landscapist.coil.CoilImage
import com.winlator.container.ContainerData
import com.winlator.core.AppUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** What's drawn over the list (at most one at a time). */
private val PERSONA_CHOICES = listOf(EPersonaState.Online, EPersonaState.Away, EPersonaState.Invisible)

private fun personaLabel(state: EPersonaState): String = when (state) {
    EPersonaState.Online -> "Online"
    EPersonaState.Away -> "Away"
    EPersonaState.Invisible -> "Invisible (appear offline)"
    EPersonaState.Offline -> "Offline"
    else -> state.name
}

private sealed interface Overlay {
    data class Confirm(
        val message: String,
        val confirmLabel: String,
        val note: String? = null,
        val onConfirm: () -> Unit,
    ) : Overlay
    data object Menu : Overlay
    data object Status : Overlay
    data object Apps : Overlay

    /** The storage manager (free space, per-game sizes, move / remove / uninstall). */
    data object Storage : Overlay
    data class Busy(val message: String) : Overlay
    data class Config(val entry: MinimalEntry, val data: ContainerData) : Overlay

    /** Fetching + applying the known (community best) config; shows component install progress. */
    data class KnownConfig(val entry: MinimalEntry) : Overlay

    /** Applying an imported config file; shows component install progress. */
    data class ImportConfig(val entry: MinimalEntry) : Overlay

    /** Moving the game's files between internal storage and the SD card; [progress] is 0..1. */
    data class Moving(val entry: MinimalEntry, val toSdCard: Boolean, val progress: Float = 0f) : Overlay

    /** An archived game was opened while offline: its saves can't be fetched right now. */
    data class OfflineArchived(val entry: MinimalEntry) : Overlay

    /** A message to acknowledge with A; [rebuild] (on Y) rebuilds the container and reapplies settings. */
    data class Notice(val title: String, val message: String, val rebuild: (() -> Unit)? = null) : Overlay

    /** "Please enter the unhide code" (SELECT twice). */
    data object UnhideCode : Overlay

    /** First game ever hidden: explain how to get it back; Y confirms. */
    data class HideIntro(val entry: MinimalEntry) : Overlay

    /** Result of "Check all for updates": games with an update, to update one or all. */
    data class Updates(val entries: List<MinimalEntry>) : Overlay

    /** Publishing a compat report, step 1: pick the 1–4 rating ([comment] survives going back). */
    data class ReportRating(val entry: MinimalEntry, val comment: String = "") : Overlay

    /** Step 2: the optional comment. */
    data class ReportComment(val entry: MinimalEntry, val rating: Int, val comment: String = "") : Overlay
}

/** The compat service's ratings, best first: value to (short name, menu description). */
private val REPORT_RATINGS = listOf(
    4 to ("Perfect" to "Perfect: runs as it should"),
    3 to ("Playable" to "Playable: playable with some issues"),
    2 to ("Boots" to "Boots: starts, but isn't really playable"),
    1 to ("Broken" to "Broken: doesn't start, or crashes before it's playable"),
)

/** Overlays that are mid-operation; everything else closes when hidden games are hidden again. */
private fun Overlay.isWorking(): Boolean =
    this is Overlay.Busy || this is Overlay.Moving || this is Overlay.KnownConfig || this is Overlay.ImportConfig

/** Second SELECT within this long of the first opens the unhide code. */
private const val DOUBLE_SELECT_MS = 700L

private fun steamAppId(gameId: Int) = "${GameSource.STEAM.name}_$gameId"

/** Launchable apps (label → launch intent) other than GameNative, sorted by label. */
private fun launchableApps(context: Context): List<Pair<String, Intent>> {
    val pm = context.packageManager
    val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(query, 0)
        .asSequence()
        .filter { it.activityInfo.packageName != context.packageName }
        .map { info ->
            val label = info.loadLabel(pm).toString()
            label to Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(info.activityInfo.packageName, info.activityInfo.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        .distinctBy { it.second.component }
        .sortedBy { it.first.lowercase() }
        .toList()
}

/**
 * modernMinimal launcher: MinUI list of the collection's games with the selected game's
 * capsule. A / tap = context action, Y / long-press = container config, Start = menu,
 * B / back = exit. Every action is shared by its button, its hint pill and its gesture.
 */
@Composable
fun MinimalLibraryScreen(
    onChangeCollection: () -> Unit,
    onClickPlay: (appId: String, asContainer: Boolean) -> Unit,
    onExit: () -> Unit,
    onOpenSettings: () -> Unit,
    onLogout: () -> Unit,
    viewModel: MinimalLibraryViewModel = hiltViewModel(),
) {
    val m = rememberMinUiMetrics()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val content by viewModel.state.collectAsStateWithLifecycle()
    val sync by MinimalSyncProgress.progress.collectAsStateWithLifecycle()
    val entries = content.entries
    // The screen may time out in the library, except while something is downloading, since
    // nothing else holds a wakelock for downloads.
    KeepScreenOnWhile(entries.any { it.downloadPercent != null || it.starting })

    // Selection is tracked by appId so it survives list updates and returning from a game.
    var selectedAppId by rememberSaveable { mutableStateOf<Int?>(null) }
    var pageSize by remember { mutableStateOf(6) }
    var listState by remember { mutableStateOf(MinUiListState(pageSize = pageSize)) }
    LaunchedEffect(entries, pageSize) {
        val index = entries.indexOfFirst { it.appId == selectedAppId }
        listState = MinUiListState(
            selected = if (index >= 0) index else listState.selected,
            size = entries.size,
            pageSize = pageSize,
        ).resized(entries.size, pageSize)
        selectedAppId = entries.getOrNull(listState.selected)?.appId
    }
    fun update(newState: MinUiListState) {
        listState = newState
        selectedAppId = entries.getOrNull(newState.selected)?.appId
    }
    val selectedEntry: MinimalEntry? = entries.getOrNull(listState.selected)

    var overlay by remember { mutableStateOf<Overlay?>(null) }
    var showArt by remember { mutableStateOf(PrefManager.minimalShowBoxArt) }
    val sortByLastPlayed by viewModel.sortByLastPlayed.collectAsStateWithLifecycle()
    // Custom compat service ratings; re-read on each visit so a Settings change shows up on return.
    val compatRatings by viewModel.compatRatings.collectAsStateWithLifecycle()
    // Locked in the storage screen: no "Archive container" for these.
    val archiveLocked by MinimalArchiveLock.lockedIds.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refreshCompatRatings() }
    // A move can take a while on a slow card; don't let the screen sleep in the middle of it.
    KeepScreenOnWhile(overlay is Overlay.Moving)

    // Hidden games hidden again (screen off / background): close whatever was open about one.
    // Collected directly so it runs before the list drops the game (that update is async).
    val currentSelected by rememberUpdatedState(selectedEntry)
    LaunchedEffect(Unit) {
        MinimalHiddenGames.revealed.collect { revealed ->
            val o = overlay ?: return@collect
            if (revealed || o.isWorking() || o == Overlay.Storage) return@collect
            val aboutHidden = currentSelected?.hidden == true || (o as? Overlay.Config)?.entry?.hidden == true
            if (aboutHidden) overlay = null
        }
    }

    // --- Actions ---------------------------------------------------------------------------

    /** Show a blocking message while [block] runs, then return to the list. */
    fun runBusy(message: String, block: suspend () -> Unit) = launchMinUiBusy(
        scope,
        message,
        show = { overlay = Overlay.Busy(message) },
        done = {
            overlay = null
            viewModel.refreshState()
        },
        block = block,
    )

    fun confirmUninstall(entry: MinimalEntry) {
        overlay = Overlay.Confirm("Uninstall ${entry.name}?", "UNINSTALL") {
            runBusy("Uninstalling…") { MinimalGameActions.uninstallSteam(context, entry.appId, entry.name) }
        }
    }

    fun confirmCancelDownload(entry: MinimalEntry) {
        overlay = Overlay.Confirm("Cancel the download of ${entry.name}?\nDownloaded files will be deleted.", "DELETE") {
            runBusy("Cancelling…") { SteamGameOps.cancelDownload(entry.appId) }
        }
    }

    /** Only the game folder moves; the container stays on internal storage. */
    fun confirmMove(entry: MinimalEntry, toSdCard: Boolean) {
        if (toSdCard && !MinimalGameActions.canUseSdCard(context)) {
            overlay = null
            return
        }
        overlay = Overlay.Confirm(MinimalGameActions.moveConfirmMessage(entry.name, toSdCard), "MOVE") {
            overlay = Overlay.Moving(entry, toSdCard)
            scope.launch {
                val storageEntry = MinimalGameActions.steamStorageEntry(entry.appId, entry.name)
                MinimalGameActions.moveGame(context, storageEntry, entry.name, toSdCard) { p ->
                    (overlay as? Overlay.Moving)?.let { overlay = it.copy(progress = p) }
                }
                overlay = null
                viewModel.refreshState()
            }
        }
    }

    /**
     * Rebuilds an archived game's container, then launches it. The launch's cloud sync then
     * downloads the saves (it was told to forget the old sync state when the game was archived).
     */
    fun restoreAndPlay(entry: MinimalEntry) {
        overlay = Overlay.Busy("Rebuilding the container for ${entry.name}…")
        scope.launch {
            val ok = try {
                MinimalArchive.restore(context, entry.appId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Minimal: restoring ${entry.appId} failed")
                false
            }
            overlay = null
            viewModel.refreshState()
            if (ok) {
                onClickPlay(steamAppId(entry.appId), false)
            } else {
                SnackbarManager.show("Couldn't rebuild the container for ${entry.name}")
            }
        }
    }

    /** Same as the storage screen's "Archive container": confirm, sync with Steam Cloud, then delete the prefix. */
    fun confirmArchive(entry: MinimalEntry) {
        if (!SteamService.isConnected) {
            overlay = null
            SnackbarManager.show("Connect to Steam to archive containers")
            return
        }
        scope.launch {
            val bytes = MinimalArchive.prefixBytes(context, entry.appId)
            val target = ArchiveCandidate(entry.appId, entry.name, cloud = true, archived = false, lastPlayed = 0L, containerBytes = bytes)
            overlay = Overlay.Confirm(
                MinimalArchive.confirmMessage(context, listOf(target), window = null),
                "ARCHIVE",
                note = MinimalArchive.CONFIRM_NOTE,
            ) {
                runBusy("Syncing ${entry.name} with Steam Cloud…") {
                    when (val r = MinimalArchive.archive(context, entry.appId)) {
                        is ArchiveResult.Archived -> SnackbarManager.show(
                            "Archived ${entry.name}, freed ${Formatter.formatShortFileSize(context, r.bytesFreed)}",
                        )
                        is ArchiveResult.Skipped -> SnackbarManager.show("Didn't archive ${entry.name}: ${r.reason}")
                    }
                }
            }
        }
    }

    /** Unarchives [entry]'s container (saves still download on the next launch), then saves [config] again. */
    fun rebuildAndApply(entry: MinimalEntry, config: ContainerData) {
        overlay = Overlay.Busy("Rebuilding the container for ${entry.name}…")
        scope.launch {
            val ok = try {
                MinimalArchive.restore(context, entry.appId) &&
                    withContext(Dispatchers.IO) { SteamGameOps.saveContainerConfig(context, entry.appId, config) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Minimal: rebuilding ${entry.appId} to apply its config failed")
                false
            }
            viewModel.refreshState()
            overlay = if (ok) null else Overlay.Notice(entry.name, "Couldn't rebuild the container for ${entry.name}.")
        }
    }

    /**
     * Saves [config] (opened as [initial]). If the Wine settings couldn't be written (an archived
     * container without its kept registry hive), says which of the user's changes didn't save and,
     * online, offers to rebuild the container and apply them. Offline it doesn't offer that, so
     * the archived game keeps its offline warning before the saves are downloaded.
     */
    fun saveConfig(entry: MinimalEntry, initial: ContainerData, config: ContainerData) {
        scope.launch {
            val registrySaved = try {
                withContext(Dispatchers.IO) { SteamGameOps.saveContainerConfig(context, entry.appId, config) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Minimal: saving config for ${entry.appId} failed")
                overlay = Overlay.Notice(entry.name, "Settings weren't saved.\n\n${e.message ?: e.javaClass.simpleName}")
                return@launch
            }
            val unsaved = ContainerUtils.registrySettingLabels(initial, config)
            if (registrySaved || unsaved.isEmpty()) {
                overlay = null
                return@launch
            }
            val online = !MinUiSteamConnection.isOffline && SteamService.isConnected
            val names = unsaved.joinToString { context.getString(it) }
            overlay = Overlay.Notice(
                title = entry.name,
                message = "Settings saved, except: $names.\n\n" +
                    "This archived container is missing its Wine settings file. " +
                    if (online) "Rebuild it to apply them." else "Connect to the internet to rebuild it.",
                rebuild = if (online) ({ rebuildAndApply(entry, config) }) else null,
            )
        }
    }

    /** Archived games need Steam to get their saves back, so offline asks first. */
    fun playArchived(entry: MinimalEntry) {
        if (MinUiSteamConnection.isOffline || !SteamService.isConnected) {
            overlay = Overlay.OfflineArchived(entry)
        } else {
            restoreAndPlay(entry)
        }
    }

    /** Load the container settings and show the dialog (installing system files first if needed). */
    fun openConfig(entry: MinimalEntry) {
        val appId = steamAppId(entry.appId)
        suspend fun load() {
            val data = withContext(Dispatchers.IO) {
                ContainerUtils.toContainerData(ContainerUtils.getOrCreateContainer(context, appId))
            }
            overlay = Overlay.Config(entry, data)
        }
        if (SteamService.isImageFsInstalled(context)) {
            scope.launch { load() }
            return
        }
        overlay = Overlay.Confirm(
            "Install system files?\nThey're needed before ${entry.name} can be configured.",
            "INSTALL",
        ) {
            overlay = Overlay.Busy("Installing system files…")
            scope.launch {
                try {
                    SteamGameOps.installImageFs(context, appId)
                    SnackbarManager.show(context.getString(R.string.steam_imagefs_installed))
                    load()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SnackbarManager.show(context.getString(R.string.steam_imagefs_install_failed, e.message ?: ""))
                    overlay = null
                }
            }
        }
    }

    // Game whose known-config run may raise a "missing components" prompt.
    var knownConfigAppId by remember { mutableStateOf<String?>(null) }

    /**
     * Same flow as the game page's "Use known config", behind a MinUI progress screen.
     * [keepRuntime] keeps the container's own driver and Proton (see [applyKnownConfig]).
     */
    fun useKnownConfig(entry: MinimalEntry, keepRuntime: Boolean = false) {
        val appId = steamAppId(entry.appId)
        knownConfigAppId = appId
        overlay = Overlay.KnownConfig(entry)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    applyKnownConfig(context, appId, entry.appId, GameSource.STEAM, keepRuntime = keepRuntime)
                }
            } finally {
                overlay = null
            }
        }
    }

    // Game whose container config is being exported, while the file picker is open.
    var exportConfigAppId by remember { mutableStateOf<String?>(null) }
    val exportConfigLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        MinimalHiddenGames.pickerClosed()
        val appId = exportConfigAppId
        exportConfigAppId = null
        if (uri != null && appId != null) {
            scope.launch { ContainerConfigTransfer.exportConfig(context, appId, uri) }
        }
    }

    /** Same as the game page's "Export config": writes the container JSON to a picked file. */
    fun exportConfig(entry: MinimalEntry) {
        overlay = null
        exportConfigAppId = steamAppId(entry.appId)
        // The picker backgrounds us; don't hide hidden games again for that.
        MinimalHiddenGames.pickerOpened()
        exportConfigLauncher.launch("${entry.name.ifBlank { "game" }}_config.json")
    }

    // Game whose config is being imported, while the file picker is open.
    var importConfigEntry by remember { mutableStateOf<MinimalEntry?>(null) }
    val importConfigLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        MinimalHiddenGames.pickerClosed()
        val entry = importConfigEntry
        importConfigEntry = null
        if (uri == null || entry == null) return@rememberLauncherForActivityResult
        val appId = steamAppId(entry.appId)
        // Shares the known-config "missing components" prompt below.
        knownConfigAppId = appId
        overlay = Overlay.ImportConfig(entry)
        scope.launch {
            try {
                ContainerConfigTransfer.importConfig(
                    context = context,
                    appId = appId,
                    uri = uri,
                    onInstallStateChange = { visible, progress, label ->
                        scope.launch(Dispatchers.Main.immediate) {
                            if (visible) {
                                BaseAppScreen.showKnownConfigInstallState(
                                    entry.appId,
                                    KnownConfigInstallState(visible = true, progress = progress, label = label),
                                )
                            } else {
                                BaseAppScreen.hideKnownConfigInstallState(entry.appId)
                            }
                        }
                    },
                )
            } finally {
                overlay = null
            }
        }
    }

    /** Same as the game page's "Import config": applies a picked config JSON to the container. */
    fun importConfig(entry: MinimalEntry) {
        overlay = null
        importConfigEntry = entry
        MinimalHiddenGames.pickerOpened()
        importConfigLauncher.launch(arrayOf("application/json", "text/json", "text/plain"))
    }

    fun canCheckUpdates(): Boolean {
        if (MinUiSteamConnection.isOffline || !SteamService.isConnected) {
            overlay = null
            SnackbarManager.show("Connect to Steam to check for updates")
            return false
        }
        return true
    }

    /**
     * Downloads the developer's Steam Input layout for [entry] (the one Steam Deck players get),
     * whether or not Steam Input is on, and says what happened. The layout is only used with
     * Steam Input on, so when the game has its own layout it turns Steam Input on for the container
     * and says so. A stock template needs the real client's keyboard/mouse emulation, which the
     * Steam emulator can't do, so its equivalent goes into the physical controller bindings instead.
     */
    fun fetchControllerConfig(entry: MinimalEntry) {
        overlay = Overlay.Busy("Getting the controller config for ${entry.name}…")
        scope.launch {
            var turnedOn = false
            var applied: SteamTemplateControls.Preset? = null
            var applyFailed = false
            val result = withContext(Dispatchers.IO) {
                val r = SteamService.downloadSteamControllerConfig(entry.appId)
                val hasLayout = r is ControllerConfigFetch.Downloaded ||
                    r is ControllerConfigFetch.OwnManifest
                val preset = (r as? ControllerConfigFetch.StockTemplate)
                    ?.let { SteamTemplateControls.presetFor(it.templateIndex) }
                val appId = steamAppId(entry.appId)
                if ((hasLayout || preset != null) && ContainerUtils.hasContainer(context, appId)) {
                    val container = ContainerUtils.getContainer(context, appId)
                    if (hasLayout && !SteamUtils.isSteamInputEnabled(container, entry.appId)) {
                        container.putExtra("useSteamInput", true)
                        container.saveData()
                        turnedOn = true
                    }
                    if (preset != null) {
                        if (SteamTemplateControls.apply(context, container, preset)) applied = preset else applyFailed = true
                    }
                } else if (preset != null) {
                    applyFailed = true
                }
                r
            }
            overlay = null
            val onNote = if (turnedOn) ". Turned on Use Steam Input so the game uses it" else ""
            SnackbarManager.show(
                when (result) {
                    is ControllerConfigFetch.Downloaded ->
                        "Got the official controller config for ${entry.name}$onNote"
                    ControllerConfigFetch.OwnManifest ->
                        "${entry.name} ships its own controller config, nothing to download$onNote"
                    is ControllerConfigFetch.StockTemplate -> when {
                        applied == SteamTemplateControls.Preset.MOUSE ->
                            "${entry.name} has no controller support, so the ${if (SteamTemplateControls.dpadFollowsLeftStick()) "dpad and left stick now move" else "left stick now moves"} the mouse and A/B click. Change it in Edit Physical Controller"
                        applied == SteamTemplateControls.Preset.WASD ->
                            "Set up Steam's keyboard and mouse template for ${entry.name}${if (SteamTemplateControls.dpadFollowsLeftStick()) ", with the dpad as WASD" else ""}. Change it in Edit Physical Controller"
                        applyFailed ->
                            "Couldn't set up controls for ${entry.name}. Launch it once, then try again"
                        else ->
                            "${entry.name} uses a standard gamepad template, so the default controls already match"
                    }
                    ControllerConfigFetch.NoPublishedConfig ->
                        "${entry.name} doesn't have an official controller config"
                    is ControllerConfigFetch.Failed ->
                        "Couldn't get the controller config for ${entry.name}: ${result.reason}"
                },
            )
        }
    }

    /** Fetches fresh app info for [entry], then offers the update or says it's current. */
    fun checkUpdate(entry: MinimalEntry) {
        if (!canCheckUpdates()) return
        overlay = Overlay.Busy("Checking ${entry.name} for updates…")
        scope.launch {
            val found = viewModel.checkUpdates(listOf(entry.appId))
            overlay = null
            when {
                found == null -> SnackbarManager.show("Couldn't check ${entry.name} for updates")
                found.isEmpty() -> SnackbarManager.show("${entry.name} is up to date")
                else -> overlay = Overlay.Confirm("An update is available for ${entry.name}.", "UPDATE") {
                    overlay = null
                    viewModel.update(entry.appId)
                }
            }
        }
    }

    /** Checks every installed, idle game in the list (hidden ones only while shown). */
    fun checkAllUpdates() {
        if (!canCheckUpdates()) return
        val candidates = entries.filter { it.installed && !it.orphan && it.downloadPercent == null && !it.paused && !it.starting }
        if (candidates.isEmpty()) {
            overlay = null
            SnackbarManager.show("No installed games to check")
            return
        }
        overlay = Overlay.Busy("Checking ${candidates.size} game${if (candidates.size == 1) "" else "s"} for updates…")
        scope.launch {
            val found = viewModel.checkUpdates(candidates.map { it.appId })
            overlay = null
            when {
                found == null -> SnackbarManager.show("Couldn't check for updates")
                found.isEmpty() -> SnackbarManager.show("All games are up to date")
                else -> overlay = Overlay.Updates(candidates.filter { it.appId in found })
            }
        }
    }

    /** Last step of "Publish compat report": confirm, then send it behind a busy screen. */
    fun confirmPublishReport(entry: MinimalEntry, rating: Int, comment: String) {
        val ratingName = REPORT_RATINGS.firstOrNull { it.first == rating }?.second?.first ?: rating.toString()
        val device = PrefManager.customCompatDeviceLabel.ifBlank { "your device" }
        overlay = Overlay.Confirm(
            message = "Publish a $ratingName report for ${entry.name} on $device?" +
                if (comment.isNotBlank()) "\n\n\"${comment.trim()}\"" else "",
            confirmLabel = "PUBLISH",
            note = "The container config and controller profile are included. Reports are public and can't be edited or deleted from here.",
        ) {
            overlay = Overlay.Busy("Publishing report for ${entry.name}…")
            scope.launch {
                val result = try {
                    CustomCompatService.publishContainerReport(context, entry.appId, rating, comment)
                } finally {
                    overlay = null
                }
                when (result) {
                    is CustomCompatService.PublishResult.Published -> {
                        SnackbarManager.show("Published report${if (result.id > 0) " #${result.id}" else ""} for ${entry.name}")
                        viewModel.refreshCompatRatings()
                    }
                    CustomCompatService.PublishResult.BadKey -> overlay = Overlay.Notice(
                        "Report not published",
                        "The compatibility service rejected the API key.\n\n" +
                            "Check it in Settings > Emulation > Custom compatibility service.",
                    )
                    is CustomCompatService.PublishResult.RateLimited -> SnackbarManager.show(
                        "Too many reports published, try again" +
                            (result.retryAfterSec?.let { " in ${(it + 59) / 60} min" } ?: " later"),
                    )
                    is CustomCompatService.PublishResult.Error -> overlay = Overlay.Notice(
                        "Report not published",
                        "Couldn't publish the report for ${entry.name}.\n\n${result.message}",
                    )
                }
            }
        }
    }

    val onA: () -> Unit = {
        selectedEntry?.let { e ->
            when (primaryAction(e)) {
                PrimaryAction.Launch -> if (e.archived) playArchived(e) else onClickPlay(steamAppId(e.appId), false)
                // install/resume are debounced in the ViewModel (ignored while starting/running).
                PrimaryAction.Install -> viewModel.install(e.appId)
                PrimaryAction.Pause -> viewModel.pause(e.appId)
                PrimaryAction.Resume -> viewModel.resume(e.appId)
                PrimaryAction.Uninstall -> confirmUninstall(e)
                PrimaryAction.Starting -> Unit // already on its way

            }
        }
    }
    val onY: () -> Unit = { selectedEntry?.let(::openConfig) }
    val onStart: () -> Unit = { overlay = Overlay.Menu }

    fun hideNow(entry: MinimalEntry) {
        overlay = null
        MinimalHiddenGames.hide(entry.appId)
        SnackbarManager.show("Hid ${entry.name}")
    }

    /** The very first hide explains how to get hidden games back before hiding anything. */
    fun hide(entry: MinimalEntry) {
        if (MinimalHiddenGames.hiddenIds.value.isEmpty()) overlay = Overlay.HideIntro(entry) else hideNow(entry)
    }

    fun unhide(entry: MinimalEntry) {
        overlay = null
        MinimalHiddenGames.unhide(entry.appId)
        SnackbarManager.show("${entry.name} is no longer hidden")
    }

    // SELECT twice: enter the unhide code, or (already shown) hide hidden games again.
    var lastSelectAt by remember { mutableStateOf(0L) }
    val onSelect: () -> Unit = {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastSelectAt <= DOUBLE_SELECT_MS) {
            lastSelectAt = 0L
            if (MinimalHiddenGames.revealed.value) {
                MinimalHiddenGames.relock()
                SnackbarManager.show("Hidden games hidden")
            } else {
                overlay = Overlay.UnhideCode
            }
        } else {
            lastSelectAt = now
        }
    }

    // A known-config run that hit unavailable components asks "apply anyway?" (shared state
    // with the game page, which shows its own dialog for the same request).
    val missingComponents = knownConfigAppId?.let { BaseAppScreen.getMissingComponentsState(it) }
    val anyOverlay = overlay != null || missingComponents != null

    // B / system back exits (with the app's usual "press again" warning) when nothing is open.
    // As the home app there is nothing to exit to (Android would just relaunch us), so B is a
    // no-op there. Checked at press time; resolving the home activity is cheap.
    val exitOrStay: () -> Unit = { if (!HomeScreenSwitcher.isDefaultHome(context)) onExit() }
    BackHandler(enabled = !anyOverlay, onBack = exitOrStay)

    // Home key (home-screen mode) closes any open overlay.
    DisposableEffect(Unit) {
        val onHome: (AndroidEvent.HomePressed) -> Unit = { overlay = null }
        PluviaApp.events.on<AndroidEvent.HomePressed, Unit>(onHome)
        onDispose { PluviaApp.events.off<AndroidEvent.HomePressed, Unit>(onHome) }
    }

    // Re-take focus whenever an overlay closes so the controller drives the list again.
    val focus = remember { FocusRequester() }
    LaunchedEffect(anyOverlay) { if (!anyOverlay) focus.requestFocus() }

    // --- Layout ----------------------------------------------------------------------------

    Box(modifier = Modifier.fillMaxSize()) {
        MinUiScreen(
            modifier = Modifier
                .focusRequester(focus)
                .minUiKeys(
                    onUp = { update(listState.moveBy(-1)) },
                    onDown = { update(listState.moveBy(1)) },
                    onPageUp = { update(listState.pageBy(-1)) },
                    onPageDown = { update(listState.pageBy(1)) },
                    onA = onA,
                    onB = exitOrStay,
                    onY = onY,
                    onStart = onStart,
                    onSelect = onSelect,
                )
                .focusable(),
            topBar = {
                val status = syncStatusShort(sync, content.pendingCount)
                if (status != null && !content.isSyncing) {
                    Text(
                        text = status,
                        color = MinUiColors.Dim,
                        fontFamily = MinUiFont,
                        fontSize = m.smallText,
                        maxLines = 1,
                    )
                }
            },
            hints = {
                MinUiHintBar(
                    left = listOf(MinUiHint("START", "MENU", onStart)),
                    right = if (selectedEntry == null) {
                        emptyList()
                    } else {
                        listOf(MinUiHint("Y", "CONFIG", onY), MinUiHint("A", primaryAction(selectedEntry).label, onA))
                    },
                    modifier = Modifier.fillMaxHeight(),
                )
            },
        ) {
            @Composable
            fun GameList(modifier: Modifier, maxPillWidth: Dp) = MinUiList(
                items = entries,
                state = listState,
                label = MinimalEntry::name,
                trailing = { e ->
                    when {
                        e.starting -> if (e.paused) "RESUMING…" else "INSTALLING…"
                        e.downloadPercent != null -> "${e.downloadPercent}%"
                        e.paused -> "PAUSED"
                        e.updateAvailable && !e.orphan -> "UPDATE"
                        e.orphan -> "REMOVED"
                        e.archived -> "ARCHIVED"
                        e.hidden -> "HIDDEN"
                        else -> null
                    }
                },
                leading = { e ->
                    val rating = compatRatings[e.appId]
                    val sd = e.storage == GameStorage.SD_CARD
                    if (rating != null || sd) {
                        { color, size ->
                            if (rating != null) MinUiCompatPill(rating, size)
                            if (rating != null && sd) Spacer(Modifier.width(m.gutter * 0.3f))
                            if (sd) MinUiSdCardGlyph(color, size)
                        }
                    } else {
                        null
                    }
                },
                dimmed = { e -> e.orphan || (!e.installed && e.downloadPercent == null && !e.starting) },
                onSelectedChange = { update(listState.copy(selected = it)) },
                // The tapped row is already selected here, so the shared action applies to it.
                onActivate = { onA() },
                onLongPress = { index -> entries.getOrNull(index)?.let(::openConfig) },
                maxPillWidth = maxPillWidth,
                onPageSize = { pageSize = it },
                modifier = modifier,
            )

            when {
                content.isSyncing -> MinUiMessage(syncStatusLong(sync), Modifier.fillMaxSize())
                entries.isEmpty() -> MinUiMessage("This collection is empty", Modifier.fillMaxSize())
                // Box art off: the list gets the whole area, pills uncapped like the portrait list.
                !showArt -> GameList(Modifier.fillMaxSize(), Dp.Unspecified)
                m.isPortrait -> Column(modifier = Modifier.fillMaxSize()) {
                    // Portrait / phones: capsule centered in the top part, full-width list below.
                    MinimalArt(
                        appId = selectedAppId,
                        viewModel = viewModel,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.4f)
                            .padding(horizontal = m.gutter, vertical = m.gutter * 0.3f),
                    )
                    GameList(Modifier.weight(0.6f).fillMaxWidth(), Dp.Unspecified)
                }
                else -> BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    // Landscape / handhelds: MinUI list on the left, portrait capsule on the right.
                    val listWidth = maxWidth * 0.58f
                    Row(modifier = Modifier.fillMaxSize()) {
                        GameList(Modifier.weight(0.58f).fillMaxHeight(), listWidth)
                        MinimalArt(
                            appId = selectedAppId,
                            viewModel = viewModel,
                            modifier = Modifier
                                .weight(0.42f)
                                .fillMaxHeight()
                                .padding(end = m.gutter, bottom = m.gutter * 0.3f),
                        )
                    }
                }
            }
        }

        // Overlays are siblings of the list (not children) so they get the keys first.
        when (val o = overlay) {
            null -> Unit
            is Overlay.Confirm -> MinUiConfirm(
                message = o.message,
                confirmLabel = o.confirmLabel,
                onConfirm = o.onConfirm,
                onDismiss = { overlay = null },
                note = o.note,
            )
            Overlay.Menu -> {
                // The selected game's actions first under its name, then everything that isn't
                // about one game under GENERAL, so it's clear which is which.
                val headings = mutableMapOf<Int, String>()
                val items = buildList<Pair<String, () -> Unit>> {
                    // First (so preselected) while offline: START, A reconnects.
                    if (MinUiSteamConnection.isOffline && !MinUiSteamConnection.isConnecting) {
                        add("Reconnect to Steam" to {
                            overlay = null
                            MinUiSteamConnection.retry()
                        })
                    }
                    selectedEntry?.let { e ->
                        val start = size
                        if (!e.orphan) add("Use known config" to { useKnownConfig(e) })
                        if (!e.orphan) add("Known config, keep driver/Proton" to { useKnownConfig(e, keepRuntime = true) })
                        if (e.installed) add("Import config" to { importConfig(e) })
                        if (e.installed) add("Export config" to { exportConfig(e) })
                        if (e.installed && !e.orphan) add("Get controller config" to { fetchControllerConfig(e) })
                        if (e.installed && !e.orphan && CustomCompatService.canPublish) {
                            add("Publish compat report" to { overlay = Overlay.ReportRating(e) })
                        }
                        val idle = e.downloadPercent == null && !e.paused && !e.starting
                        if (e.installed && idle && !e.orphan) {
                            add((if (e.updateAvailable) "Update game" else "Check for update") to {
                                if (e.updateAvailable) {
                                    overlay = null
                                    viewModel.update(e.appId)
                                } else {
                                    checkUpdate(e)
                                }
                            })
                        }
                        if (e.installed && idle && e.storage == GameStorage.INTERNAL) add("Move to SD card" to { confirmMove(e, toSdCard = true) })
                        if (e.installed && idle && e.storage == GameStorage.SD_CARD) add("Move to internal storage" to { confirmMove(e, toSdCard = false) })
                        if (e.installed && idle && e.cloudSaves && !e.archived && e.appId !in archiveLocked) {
                            add("Archive container" to { confirmArchive(e) })
                        }
                        if (e.downloadPercent != null || e.paused || e.starting) add("Cancel download" to { confirmCancelDownload(e) })
                        if (e.installed) add("Uninstall" to { confirmUninstall(e) })
                        if (e.hidden) add("Unhide game" to { unhide(e) }) else add("Hide game" to { hide(e) })
                        if (size > start) headings[start] = e.name.uppercase()
                    }
                    headings[size] = "GENERAL"
                    add("Change collection" to {
                        overlay = null
                        onChangeCollection()
                    })
                    add("Refresh collection" to {
                        overlay = null
                        if (SteamService.isLoggedIn) {
                            SteamService.requestMinimalCollectionRefresh(force = true)
                            SnackbarManager.show("Refreshing collection…")
                        } else {
                            SnackbarManager.show("Can't refresh while offline")
                        }
                    })
                    add("Check all for updates" to { checkAllUpdates() })
                    add("Storage" to { overlay = Overlay.Storage })
                    add((if (showArt) "Hide box art" else "Show box art") to {
                        overlay = null
                        showArt = !showArt
                        PrefManager.minimalShowBoxArt = showArt
                    })
                    add((if (sortByLastPlayed) "Sort: Last played" else "Sort: A–Z") to {
                        overlay = null
                        viewModel.setSortByLastPlayed(!sortByLastPlayed)
                    })
                    add("Steam status: ${personaLabel(PrefManager.personaState)}" to {
                        overlay = Overlay.Status
                    })
                    add("Settings" to {
                        overlay = null
                        onOpenSettings()
                    })
                    // Ways out to the rest of Android (needed once this is the home screen).
                    add("Apps" to { overlay = Overlay.Apps })
                    add("Android settings" to {
                        overlay = null
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    })
                    if (HomeScreenSwitcher.isSupported) {
                        if (HomeScreenSwitcher.isEnabled(context)) {
                            add("Stop using as home screen" to {
                                overlay = null
                                HomeScreenSwitcher.setEnabled(context, false)
                            })
                        } else {
                            add("Use as home screen" to {
                                overlay = Overlay.Confirm(
                                    "Use GameNative as the home screen?\n" +
                                        "Pick it as the Home app on the next screen. Start → Apps reaches other apps; " +
                                        "\"Stop using as home screen\" undoes it.",
                                    "CONTINUE",
                                ) {
                                    overlay = null
                                    HomeScreenSwitcher.setEnabled(context, true)
                                }
                            })
                        }
                    }
                    add("Restart app" to {
                        overlay = Overlay.Confirm(
                            "Restart GameNative?\nDownloads in progress will stop.",
                            "RESTART",
                        ) {
                            overlay = null
                            AppUtils.restartApplication(context)
                        }
                    })
                    add("Log out" to {
                        overlay = Overlay.Confirm("Log out of Steam?", "LOG OUT") {
                            overlay = null
                            onLogout()
                        }
                    })
                }
                MinUiMenu(
                    title = "Menu",
                    items = items,
                    headings = headings,
                    onDismiss = { overlay = null },
                )
            }
            // Same choices as the regular build's status picker; Invisible = appear offline.
            Overlay.Status -> MinUiMenu(
                title = "Steam status",
                items = PERSONA_CHOICES.map { state ->
                    personaLabel(state) to {
                        overlay = null
                        scope.launch { SteamService.setPersonaState(state) }
                        Unit
                    }
                },
                onDismiss = { overlay = Overlay.Menu },
            )
            Overlay.Apps -> {
                // Launchable apps other than GameNative, loaded off the main thread.
                val apps by produceState<List<Pair<String, Intent>>?>(initialValue = null) {
                    value = withContext(Dispatchers.IO) { launchableApps(context) }
                }
                val list = apps
                if (list == null) {
                    MinUiBusy("Loading apps…")
                } else {
                    MinUiMenu(
                        title = "Apps",
                        items = list.map { (label, launch) ->
                            label to {
                                overlay = null
                                runCatching { context.startActivity(launch) }
                                    .onFailure { Timber.w(it, "Minimal: could not open $label") }
                                Unit
                            }
                        },
                        onDismiss = { overlay = Overlay.Menu },
                    )
                }
            }
            is Overlay.Busy -> MinUiBusy(o.message)
            Overlay.Storage -> MinimalStorageScreen(
                loadPlayHistory = viewModel::playHistory,
                onClose = {
                    overlay = null
                    // Moves and uninstalls there change install state and locations here.
                    viewModel.refreshState()
                },
            )
            is Overlay.Moving -> MinUiBusy(MinimalGameActions.movingMessage(o.entry.name, o.toSdCard), progress = o.progress)
            // A (the primary) goes back; playing anyway is the deliberate Y.
            is Overlay.OfflineArchived -> MinUiPrompt(
                title = o.entry.name,
                message = "${o.entry.name} is archived.\n\n" +
                    "Connect to the internet to rebuild its container and download your saves from Steam Cloud.",
                note = "Y plays anyway with a fresh save. Next time you're online, Steam Cloud will ask which save to keep.",
                primary = MinUiHint("A", "BACK") { overlay = null },
                onBack = { overlay = null },
                secondary = MinUiHint("Y", "PLAY WITHOUT SAVES") { restoreAndPlay(o.entry) },
            )
            is Overlay.KnownConfig -> {
                // installMissingComponentsForConfig publishes progress here (observable state).
                val install = BaseAppScreen.getKnownConfigInstallState(o.entry.appId)
                if (install?.visible == true) {
                    MinUiBusy("Installing ${install.label}…", progress = install.progress)
                } else {
                    MinUiBusy("Applying known config for ${o.entry.name}…", progress = -1f)
                }
            }
            is Overlay.ImportConfig -> {
                val install = BaseAppScreen.getKnownConfigInstallState(o.entry.appId)
                if (install?.visible == true) {
                    MinUiBusy("Installing ${install.label}…", progress = install.progress)
                } else {
                    MinUiBusy("Importing config for ${o.entry.name}…", progress = -1f)
                }
            }
            is Overlay.Config -> ContainerConfigDialog(
                visible = true,
                title = o.entry.name,
                initialConfig = o.data,
                onDismissRequest = { overlay = null },
                onSave = { config -> saveConfig(o.entry, o.data, config) },
            )
            is Overlay.Notice -> MinUiPrompt(
                title = o.title,
                message = o.message,
                primary = MinUiHint("A", "OK") { overlay = null },
                onBack = { overlay = null },
                secondary = o.rebuild?.let { MinUiHint("Y", "REBUILD & APPLY", it) },
            )
            Overlay.UnhideCode -> MinUiUnhideCode(
                onUnlock = {
                    overlay = null
                    MinimalHiddenGames.reveal()
                    SnackbarManager.show("Hidden games shown")
                },
                onDismiss = { overlay = null },
            )
            is Overlay.Updates -> MinUiMenu(
                title = "Updates available",
                items = buildList<Pair<String, () -> Unit>> {
                    if (o.entries.size > 1) {
                        add("Update all (${o.entries.size})" to {
                            overlay = null
                            o.entries.forEach { viewModel.update(it.appId) }
                        })
                    }
                    o.entries.forEach { e ->
                        add("Update ${e.name}" to {
                            // Stay on the list for the rest; drop the one just started.
                            val rest = o.entries - e
                            overlay = if (rest.isEmpty()) null else Overlay.Updates(rest)
                            viewModel.update(e.appId)
                        })
                    }
                },
                onDismiss = { overlay = null },
            )
            is Overlay.ReportRating -> MinUiMenu(
                title = "Rate ${o.entry.name}",
                items = REPORT_RATINGS.map { (rating, names) ->
                    names.second to { overlay = Overlay.ReportComment(o.entry, rating, o.comment) }
                },
                onDismiss = { overlay = Overlay.Menu },
            )
            is Overlay.ReportComment -> MinUiTextEntry(
                title = "Comment (optional)",
                label = "What works, what's broken, tweaks needed. Leave empty to skip. Don't include anything private.",
                initial = o.comment,
                onDone = { confirmPublishReport(o.entry, o.rating, it) },
                onCancel = { overlay = Overlay.ReportRating(o.entry, it) },
            )
            is Overlay.HideIntro -> MinUiHideIntro(
                name = o.entry.name,
                onConfirm = { hideNow(o.entry) },
                onCancel = { overlay = null },
            )
        }

        // Known config needs components that aren't available: offer to apply with defaults.
        val missingAppId = knownConfigAppId
        if (overlay == null && missingComponents != null && missingAppId != null) {
            MinUiConfirm(
                message = "This config needs components that aren't available:\n" +
                    missingComponents.components.joinToString() +
                    "\n\nApply it with defaults for those instead?",
                confirmLabel = "APPLY",
                onConfirm = {
                    BaseAppScreen.hideMissingComponentsDialog(missingAppId)
                    missingComponents.onApplyAnyway?.invoke()
                },
                onDismiss = { BaseAppScreen.hideMissingComponentsDialog(missingAppId) },
            )
        }
    }
}

/** Full-screen syncing message with package / game counts when known. */
internal fun syncStatusLong(p: MinimalSyncProgress.Progress): String = buildString {
    append("Syncing games…")
    if (p.packagesTotal > 0) append("\nPackages %,d / %,d".format(p.packagesShown, p.packagesTotal))
    if (p.appsTotal > 0) append("\nGames %,d / %,d".format(p.appsShown, p.appsTotal))
}

/** One-line status for the top bar while the list is already showing games. */
internal fun syncStatusShort(p: MinimalSyncProgress.Progress, pendingCount: Int): String? = when {
    p.packagesActive -> "Packages ${p.packagesShown * 100 / p.packagesTotal}%"
    p.appsActive -> "Games %,d / %,d".format(p.appsShown, p.appsTotal)
    pendingCount > 0 -> "Syncing $pendingCount…"
    else -> null
}

@Composable
private fun MinimalArt(
    appId: Int?,
    viewModel: MinimalLibraryViewModel,
    modifier: Modifier = Modifier,
) {
    val url by produceState<String?>(initialValue = null, appId) {
        value = appId?.let { viewModel.capsuleUrl(it) }
    }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Crossfade(targetState = url, label = "capsule") { u ->
            if (u != null) {
                CoilImage(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(12)),
                    imageModel = { u },
                    imageOptions = ImageOptions(
                        contentScale = ContentScale.Fit,
                        contentDescription = null,
                    ),
                    loading = {},
                    failure = {},
                )
            } else {
                Box(modifier = Modifier.fillMaxSize())
            }
        }
    }
}
