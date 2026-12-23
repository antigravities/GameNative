package app.gamenative.ui.screen.minimal

import android.content.Context
import android.util.LruCache
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.data.MinimalCollectionSelection
import app.gamenative.db.dao.LibraryPlayHistoryDao
import app.gamenative.db.dao.SteamAppDao
import app.gamenative.events.AndroidEvent
import app.gamenative.service.SteamService
import app.gamenative.utils.CustomCompatService
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.roundToInt
import app.gamenative.data.DownloadInfo
import app.gamenative.service.download.SteamDownloadMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import timber.log.Timber
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** modernMinimal launcher list: collection apps + installed orphans, with install/download state. */
@HiltViewModel
class MinimalLibraryViewModel @Inject constructor(
    private val steamAppDao: SteamAppDao,
    private val playHistoryDao: LibraryPlayHistoryDao,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    // Last (id, receivedPics) set seen, so install state is re-read only when it can change.
    private var lastRowKeys: Set<Pair<Int, Boolean>> = emptySet()

    /**
     * Only observed while the screen is subscribed: this ViewModel stays on the back stack under
     * a running game, and an always-hot Room observer re-ran the query (and the per-row disk
     * checks below) on every steam_app write.
     */
    private val rows = steamAppDao.observeMinimalRows()
        .onEach { r ->
            // Recompute install state when rows are added/removed AND when a row's PICS lands:
            // the install folder name (and so the on-disk checks) only exists after PICS.
            val keys = r.mapTo(HashSet()) { it.id to it.receivedPics }
            if (keys != lastRowKeys) {
                lastRowKeys = keys
                refreshInstalled(r.map { it.id })
                ensureProgressTicker()
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    private val installedIds = MutableStateFlow<Set<Int>>(emptySet())
    private val storage = MutableStateFlow<Map<Int, GameStorage>>(emptyMap())

    /** Installed games whose container is archived (prefix deleted, saves in Steam Cloud). */
    private val archivedIds = MutableStateFlow<Set<Int>>(emptySet())

    /** Installed games whose saves sync with Steam Cloud (the ones that can be archived). */
    private val cloudIds = MutableStateFlow<Set<Int>>(emptySet())
    private val downloadProgress = MutableStateFlow<Map<Int, Int>>(emptyMap())
    private val pausedIds = MutableStateFlow<Set<Int>>(emptySet())

    /**
     * Install / resume requested but the download job doesn't exist yet (depot resolution can
     * take a few seconds). appId -> request time, so a request that never produces a job is
     * dropped after [STARTING_TIMEOUT_MS] instead of sticking forever.
     */
    private val startingIds = MutableStateFlow<Map<Int, Long>>(emptyMap())

    private data class DownloadState(val progress: Map<Int, Int>, val paused: Set<Int>, val starting: Set<Int>)

    // combine() takes at most 5 typed flows, so the download-related ones are pre-combined.
    private val downloadState = combine(downloadProgress, pausedIds, startingIds) { progress, paused, starting ->
        DownloadState(progress, paused, starting.keys)
    }

    /** Installed games whose cached app info lists a newer build than the one on disk. */
    private val updateIds = MutableStateFlow<Set<Int>>(emptySet())

    private data class InstalledFlags(val archived: Set<Int>, val cloud: Set<Int>, val updates: Set<Int>)

    private val installedFlags = combine(archivedIds, cloudIds, updateIds) { archived, cloud, updates ->
        InstalledFlags(archived, cloud, updates)
    }

    private val _sortByLastPlayed = MutableStateFlow(PrefManager.minimalSortByLastPlayed)

    /** Library sorted by last played (newest first) instead of A–Z. Persisted. */
    val sortByLastPlayed: StateFlow<Boolean> = _sortByLastPlayed.asStateFlow()

    fun setSortByLastPlayed(on: Boolean) {
        _sortByLastPlayed.value = on
        PrefManager.minimalSortByLastPlayed = on
    }

    /** Steam appId -> last launch time, from the play history ("STEAM_123" keys). */
    private val lastPlayed = playHistoryDao.getAll().map { history ->
        history.mapNotNull { h ->
            h.appId.removePrefix(STEAM_PREFIX).takeIf { h.appId.startsWith(STEAM_PREFIX) }
                ?.toIntOrNull()?.let { it to h.lastPlayed }
        }.toMap()
    }

    private data class SortState(val lastPlayed: Map<Int, Long>, val byLastPlayed: Boolean)

    private val sortState = combine(lastPlayed, _sortByLastPlayed) { played, on -> SortState(played, on) }

    private data class DiskState(
        val storage: Map<Int, GameStorage>,
        val flags: InstalledFlags,
        val hidden: Set<Int>,
        val revealed: Boolean,
        val sort: SortState,
    )

    // Hidden games and the sort order ride along here too, so the outer combine stays at 5 flows.
    private val diskState = combine(
        storage,
        installedFlags,
        MinimalHiddenGames.hiddenIds,
        MinimalHiddenGames.revealed,
        sortState,
    ) { where, flags, hidden, revealed, sort -> DiskState(where, flags, hidden, revealed, sort) }

    val state: StateFlow<MinimalLibraryContent> = combine(
        rows,
        MinimalCollectionSelection.selectedAppIds.filterNotNull(),
        installedIds,
        downloadState,
        diskState,
    ) { r, collection, installed, dl, disk ->
        buildMinimalLibrary(
            r, collection, installed, dl.progress, dl.paused, dl.starting, disk.storage, disk.flags.archived, disk.flags.cloud,
            hidden = disk.hidden,
            revealed = disk.revealed,
            updates = disk.flags.updates,
            lastPlayed = disk.sort.lastPlayed,
            sortByLastPlayed = disk.sort.byLastPlayed,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MinimalLibraryContent.Empty)

    private val _compatRatings = MutableStateFlow<Map<Int, CompatRating>>(emptyMap())

    /** appId -> the custom compat service's rating for the user's device; empty when it isn't set up. */
    val compatRatings: StateFlow<Map<Int, CompatRating>> = _compatRatings.asStateFlow()

    /** Re-reads [compatRatings]; the service caches its index for 10 minutes, so this is cheap. */
    fun refreshCompatRatings() {
        viewModelScope.launch {
            _compatRatings.value = CustomCompatService.fetchDeviceRatings()
                .mapNotNull { (appId, rating) -> CompatRating.fromRating(rating)?.let { appId to it } }
                .toMap()
        }
    }

    private val capsuleCache = LruCache<Int, String>(32)
    private var progressJob: Job? = null

    private val onInstallStatusChanged: (AndroidEvent.LibraryInstallStatusChanged) -> Unit = {
        refreshInstalled()
    }
    private val onDownloadStatusChanged: (AndroidEvent.DownloadStatusChanged) -> Unit = {
        refreshInstalled()
        ensureProgressTicker()
    }

    init {
        PluviaApp.events.on<AndroidEvent.LibraryInstallStatusChanged, Unit>(onInstallStatusChanged)
        PluviaApp.events.on<AndroidEvent.DownloadStatusChanged, Unit>(onDownloadStatusChanged)
    }

    private fun refreshInstalled(ids: List<Int> = rows.value.map { it.id }) {
        viewModelScope.launch {
            val disk = withContext(Dispatchers.IO) {
                val installed = ids.filterTo(HashSet()) { SteamService.isAppInstalled(it) }
                InstallScan(
                    installed = installed,
                    paused = ids.filterTo(HashSet()) { MinimalGameActions.isResumable(it) },
                    // Only installed games can be moved or archived, so only they need checking.
                    storage = installed.associateWith { MinimalGameActions.storageOf(appContext, it) },
                    archived = installed.filterTo(HashSet()) { MinimalArchive.isArchived(appContext, it) },
                    cloud = installed.filterTo(HashSet()) { MinimalArchive.isCloudGame(it) },
                )
            }
            installedIds.value = disk.installed
            pausedIds.value = disk.paused
            storage.value = disk.storage
            archivedIds.value = disk.archived
            cloudIds.value = disk.cloud
            // Separate step, after install state is shown, so it can never hold that up.
            updateIds.value = withContext(Dispatchers.IO) {
                disk.installed.filterTo(HashSet()) { isUpdatePendingCached(it) }
            }
        }
    }

    private data class InstallScan(
        val installed: Set<Int>,
        val paused: Set<Int>,
        val storage: Map<Int, GameStorage>,
        val archived: Set<Int>,
        val cloud: Set<Int>,
    )

    /** Cached app info + local manifests only; no network. */
    private fun isUpdatePendingCached(gameId: Int): Boolean = try {
        // A download in progress is already updating (or installing); no badge for it.
        if (SteamService.getAppDownloadInfo(gameId)?.isActive() == true) {
            false
        } else {
            SteamService.isUpdatePendingLocal(gameId, SteamService.getInstalledApp(gameId)?.branch ?: "public")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Minimal: update check for $gameId failed")
        false
    }

    /**
     * Fetches fresh app info for [ids] from Steam, then re-checks them. Returns the ids with an
     * update, or null when the fetch failed (e.g. offline).
     */
    suspend fun checkUpdates(ids: List<Int>): List<Int>? {
        if (!SteamService.refreshAppInfoNow(ids)) return null
        val found = withContext(Dispatchers.IO) { ids.filter { isUpdatePendingCached(it) } }
        updateIds.update { (it - ids.toSet()) + found }
        return found
    }

    /** Download the current build of an installed game (keeps its branch and DLC). */
    fun update(gameId: Int) = startDownload(gameId) {
        withContext(Dispatchers.IO) { SteamService.downloadApp(gameId, SteamDownloadMode.UPDATE) }
    }

    /** Last launch time per app id ("STEAM_123" -> epoch ms), for the storage screen's archive menu. */
    suspend fun playHistory(): Map<String, Long> = withContext(Dispatchers.IO) {
        playHistoryDao.getAll().first().associate { it.appId to it.lastPlayed }
    }

    /** Re-read install / download state right after a user action (pause, resume, install...). */
    fun refreshState() {
        refreshInstalled()
        ensureProgressTicker()
    }

    private fun activeDownloads(): Map<Int, Int> =
        rows.value.asSequence()
            .mapNotNull { row ->
                val info = SteamService.getAppDownloadInfo(row.id) ?: return@mapNotNull null
                if (!info.isActive()) return@mapNotNull null
                row.id to (info.getProgress() * 100f).roundToInt().coerceIn(0, 100)
            }
            .toMap()

    /**
     * Poll download progress once a second while something is downloading or starting. A
     * "starting" entry clears as soon as its job shows up (or after the timeout).
     */
    private fun ensureProgressTicker() {
        if (progressJob?.isActive == true) return
        progressJob = viewModelScope.launch {
            while (isActive) {
                val active = activeDownloads()
                downloadProgress.value = active
                val now = System.currentTimeMillis()
                // Clear once the job is actually running. (A paused download's old, inactive
                // DownloadInfo may still exist, so "exists" isn't enough.)
                startingIds.update { starting ->
                    starting.filter { (id, since) -> id !in active && now - since < STARTING_TIMEOUT_MS }
                }
                if (active.isEmpty() && startingIds.value.isEmpty()) break
                delay(1_000)
            }
            refreshInstalled()
        }
    }

    private fun isBusy(gameId: Int): Boolean =
        gameId in startingIds.value || SteamService.getAppDownloadInfo(gameId)?.isActive() == true

    /** Fresh install with default DLC. Ignored while one is already starting or running. */
    fun install(gameId: Int) = startDownload(gameId) { MinimalGameActions.startInstall(gameId) }

    /** Resume a paused download. Ignored while one is already starting or running. */
    fun resume(gameId: Int) = startDownload(gameId) { MinimalGameActions.resume(gameId) }

    private fun startDownload(gameId: Int, start: suspend () -> DownloadInfo?) {
        if (isBusy(gameId)) return
        // Mark first (synchronously) so a second press in the same frame is ignored.
        startingIds.update { it + (gameId to System.currentTimeMillis()) }
        ensureProgressTicker()
        viewModelScope.launch {
            val job = try {
                start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Minimal: failed to start download for $gameId")
                null
            }
            // Blocked (e.g. Wi-Fi only) or failed: SteamService already told the user; clear now.
            if (job == null) startingIds.update { it - gameId }
            refreshState()
        }
    }

    fun pause(gameId: Int) {
        MinimalGameActions.pause(gameId)
        refreshState()
    }

    /**
     * Library capsule (600x900) for [appId]. getCapsuleUrl() already falls back to the
     * PICS-listed header file (hashed store_item_assets path); the fixed `.../header.jpg`
     * is a last resort since it no longer exists for many newer games.
     */
    suspend fun capsuleUrl(appId: Int): String? {
        capsuleCache.get(appId)?.let { return it }
        val app = withContext(Dispatchers.IO) { steamAppDao.findApp(appId) } ?: return null
        val url = app.getCapsuleUrl().ifEmpty { app.headerUrl }
        if (url.isNotEmpty()) capsuleCache.put(appId, url)
        return url.ifEmpty { null }
    }

    private companion object {
        const val STARTING_TIMEOUT_MS = 60_000L
        const val STEAM_PREFIX = "STEAM_"
    }

    override fun onCleared() {
        PluviaApp.events.off<AndroidEvent.LibraryInstallStatusChanged, Unit>(onInstallStatusChanged)
        PluviaApp.events.off<AndroidEvent.DownloadStatusChanged, Unit>(onDownloadStatusChanged)
        super.onCleared()
    }
}
