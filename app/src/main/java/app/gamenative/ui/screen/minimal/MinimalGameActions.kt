package app.gamenative.ui.screen.minimal

import android.content.Context
import app.gamenative.R
import app.gamenative.data.DepotInfo
import app.gamenative.data.GameSource
import app.gamenative.service.SteamService
import app.gamenative.service.download.SteamDownloadMode
import app.gamenative.utils.ContainerStorageManager
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.MarkerUtils
import app.gamenative.utils.SteamGameOps
import app.gamenative.utils.SteamUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/** What A (or a tap on the selected row) does for a launcher entry. */
enum class PrimaryAction(val label: String) {
    Launch("OPEN"),
    Install("INSTALL"),
    Pause("PAUSE"),
    Resume("RESUME"),
    Uninstall("UNINSTALL"),

    /** Install/resume already requested, job not created yet: A does nothing (debounce). */
    Starting("WAIT"),
}

/** Orphans can only be uninstalled; otherwise download state wins over installed state. */
fun primaryAction(entry: MinimalEntry): PrimaryAction = when {
    entry.orphan -> PrimaryAction.Uninstall
    entry.starting -> PrimaryAction.Starting
    entry.downloadPercent != null -> PrimaryAction.Pause
    entry.paused -> PrimaryAction.Resume
    entry.installed -> PrimaryAction.Launch
    else -> PrimaryAction.Install
}

/** One downloadable depot, reduced to the two ids the DLC default needs. */
data class DepotDlc(val dlcAppId: Int, val optionalDlcId: Int)

/** Matches SteamService.INVALID_APP_ID (literal so this stays JVM-testable). */
private const val INVALID_APP = Int.MAX_VALUE

/**
 * DLC app ids a fresh install includes by default. Mirrors the pre-selection in
 * GameManagerDialog (lines ~129-151) for a game that isn't installed yet: every DLC with
 * its own depots, except "indirect" DLC (separate apps) and optional DLC. Keep in sync.
 */
fun defaultInstallDlcIds(depots: Collection<DepotDlc>, indirectDlcAppIds: Set<Int>): List<Int> {
    val optional = depots.filter { it.optionalDlcId == it.dlcAppId }.mapTo(HashSet()) { it.dlcAppId }
    return depots.asSequence()
        .map { it.dlcAppId }
        .filter { it != INVALID_APP }
        .distinct()
        .filter { it !in indirectDlcAppIds && it !in optional }
        .sorted()
        .toList()
}

/** A fresh install's default DLC and sizes; [installBytes] is what it takes on disk. */
data class InstallPlan(val dlcAppIds: List<Int>, val downloadBytes: Long, val installBytes: Long)

/** Launcher actions that talk to SteamService. All run on IO. */
object MinimalGameActions {
    /** What a fresh install of [gameId] downloads: the default DLC, and sizes from the public manifests. */
    suspend fun planInstall(gameId: Int): InstallPlan = withContext(Dispatchers.IO) {
        val depots: Map<Int, DepotInfo> = SteamService.getDownloadableDepots(gameId)
        val indirect = SteamService.getDownloadableDlcAppsOf(gameId).orEmpty().mapTo(HashSet()) { it.id }
        val dlc = defaultInstallDlcIds(depots.values.map { DepotDlc(it.dlcAppId, it.optionalDlcId) }, indirect)
        val manifests = depots.values
            .filter { it.dlcAppId == INVALID_APP || it.dlcAppId in dlc }
            .mapNotNull { it.manifests["public"] ?: it.encryptedManifests["public"] }
        InstallPlan(
            dlcAppIds = dlc,
            downloadBytes = manifests.sumOf { SteamUtils.getDownloadBytes(it) },
            installBytes = manifests.sumOf { it.size },
        )
    }

    /** Start a fresh install with the default DLC selection (no install dialog). */
    suspend fun startInstall(gameId: Int, plan: InstallPlan? = null) = withContext(Dispatchers.IO) {
        val dlc = (plan ?: planInstall(gameId)).dlcAppIds
        Timber.i("Minimal: installing $gameId with ${dlc.size} default DLC")
        // Returns null when blocked (e.g. Wi-Fi only); SteamService already notifies the user.
        SteamService.downloadApp(gameId, dlc, branch = "public", mode = SteamDownloadMode.INSTALL)
    }

    /**
     * Whether [gameId] has a download that can actually be resumed. Stricter than
     * SteamService.hasPartialDownload, which treats any existing folder without a "complete"
     * marker as partial: for an app whose PICS hasn't arrived yet the folder name is empty, so
     * that check looks at steamapps/common itself and reports every new game as paused.
     */
    fun isResumable(gameId: Int): Boolean {
        if (SteamService.workshopPausedApps.contains(gameId)) return true
        if (SteamService.getDownloadingAppInfoOf(gameId) != null) return true
        // Unknown folder name -> nothing on disk can belong to this game yet.
        if (SteamService.getAppDirName(SteamService.getAppInfoOf(gameId)).isBlank()) return false
        return MarkerUtils.hasResumablePartialInstall(SteamService.getAppDirPath(gameId))
    }

    /** Pause keeps the progress snapshot so [resume] can pick up where it left off. */
    fun pause(gameId: Int) {
        SteamService.getAppDownloadInfo(gameId)?.cancel()
    }

    suspend fun resume(gameId: Int) = withContext(Dispatchers.IO) {
        SteamService.downloadApp(gameId, SteamService.resumeModeFor(gameId))
    }

    /**
     * Where an installed game lives. Imported games keep a fixed custom path that a move
     * wouldn't update, so they (and anything outside the known install roots) are UNKNOWN.
     */
    fun storageOf(context: Context, gameId: Int): GameStorage {
        if (SteamService.getInstalledApp(gameId)?.isImported == true) return GameStorage.UNKNOWN
        val path = SteamService.getAppDirPath(gameId)
        return when (ContainerStorageManager.getStorageLocation(context, GameSource.STEAM, path)) {
            ContainerStorageManager.StorageLocation.INTERNAL -> GameStorage.INTERNAL
            ContainerStorageManager.StorageLocation.EXTERNAL -> GameStorage.SD_CARD
            ContainerStorageManager.StorageLocation.UNKNOWN -> GameStorage.UNKNOWN
        }
    }

    /** "the SD card" / "internal storage", for the move prompts and messages. */
    fun storageLabel(toSdCard: Boolean): String = if (toSdCard) "the SD card" else "internal storage"

    fun moveConfirmMessage(name: String, toSdCard: Boolean): String =
        "Move $name to ${storageLabel(toSdCard)}?\nKeep the app open until it's done."

    fun movingMessage(name: String, toSdCard: Boolean): String = "Moving $name to ${storageLabel(toSdCard)}…"

    /**
     * Moving to the SD card needs "Write to external storage" on in Settings, which is also what
     * picks the card. False (after telling the user, like the regular storage manager) when it's off.
     */
    fun canUseSdCard(context: Context): Boolean {
        if (ContainerStorageManager.isExternalStorageConfigured()) return true
        SnackbarManager.show(context.getString(R.string.container_storage_move_external_disabled))
        return false
    }

    /** Storage-manager entry for an installed Steam game, as the move needs it. */
    suspend fun steamStorageEntry(gameId: Int, name: String): ContainerStorageManager.Entry {
        val installPath = withContext(Dispatchers.IO) { SteamService.getAppDirPath(gameId) }
        return ContainerStorageManager.Entry(
            containerId = "${GameSource.STEAM.name}_$gameId",
            displayName = name,
            gameSource = GameSource.STEAM,
            appId = gameId.toString(),
            containerSizeBytes = 0L,
            status = ContainerStorageManager.Status.READY,
            installPath = installPath,
        )
    }

    /**
     * Moves [entry]'s install folder (not its container, which always stays internal) with the
     * regular build's storage manager code, then shows the outcome in a snackbar. [onProgress]
     * gets 0..1 on the main thread. Shared by the library's START menu and the storage screen.
     */
    suspend fun moveGame(
        context: Context,
        entry: ContainerStorageManager.Entry,
        name: String,
        toSdCard: Boolean,
        onProgress: (Float) -> Unit,
    ) {
        val target = if (toSdCard) ContainerStorageManager.MoveTarget.EXTERNAL else ContainerStorageManager.MoveTarget.INTERNAL
        Timber.i("Minimal: moving ${entry.containerId} to $target from ${entry.installPath}")
        val result = try {
            ContainerStorageManager.moveGame(context, entry, target) { _, fileProgress, movedFiles, totalFiles ->
                if (totalFiles > 0) onProgress(((movedFiles + fileProgress) / totalFiles).coerceIn(0f, 1f))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        result.onSuccess { SnackbarManager.show("Moved $name to ${storageLabel(toSdCard)}") }
            .onFailure {
                Timber.w(it, "Minimal: moving ${entry.containerId} failed")
                SnackbarManager.show("Couldn't move $name: ${it.message ?: "unknown error"}")
            }
    }

    /**
     * Uninstalls a Steam game and deletes its container. SteamGameOps also cleans up Nexus mods
     * and the download cache, which the storage manager's own Steam path doesn't.
     */
    suspend fun uninstallSteam(context: Context, gameId: Int, name: String) {
        val ok = SteamGameOps.uninstall(context, gameId)
        SnackbarManager.show(
            if (ok) context.getString(R.string.library_uninstall_success, name)
            else context.getString(R.string.steam_uninstall_failed),
        )
    }

    /** Uninstall from the storage screen: Steam as in the library, other stores via the storage manager. */
    suspend fun uninstall(context: Context, entry: ContainerStorageManager.Entry, name: String) {
        val id = ContainerStorageManager.normalizeContainerId(entry.containerId)
        val source = entry.gameSource ?: ContainerStorageManager.detectGameSource(id)
        val steamId = ContainerStorageManager.extractGameId(id)
        if (source == GameSource.STEAM && steamId != null) {
            uninstallSteam(context, steamId, name)
            return
        }
        ContainerStorageManager.uninstallGameAndContainer(context, entry).getOrThrow()
        SnackbarManager.show(context.getString(R.string.library_uninstall_success, name))
    }
}
