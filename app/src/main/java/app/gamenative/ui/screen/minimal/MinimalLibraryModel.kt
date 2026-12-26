package app.gamenative.ui.screen.minimal

import app.gamenative.db.dao.MinimalAppRow
import app.gamenative.enums.AppType

/** One launcher row. */
data class MinimalEntry(
    val appId: Int,
    val name: String,
    val installed: Boolean,
    /** Installed but no longer in the selected collection: uninstall-only. */
    val orphan: Boolean,
    /** Non-null while a download is in progress. */
    val downloadPercent: Int?,
    /** A partial download exists but nothing is downloading (paused). */
    val paused: Boolean = false,
    /** Install / resume was requested but the download job doesn't exist yet. */
    val starting: Boolean = false,
    /** Where the installed game's files live; UNKNOWN when not installed or not movable. */
    val storage: GameStorage = GameStorage.UNKNOWN,
    /** Container archived: launching rebuilds it and pulls the saves from Steam Cloud. */
    val archived: Boolean = false,
    /** Installed and its saves sync with Steam Cloud, so its container can be archived. */
    val cloudSaves: Boolean = false,
    /** Hidden by the user; only listed while hidden games are revealed. */
    val hidden: Boolean = false,
    /** Installed, and the cached Steam app info lists a newer build than what's on disk. */
    val updateAvailable: Boolean = false,
)

/** Install location of a game, as far as moving it between storages is concerned. */
enum class GameStorage { UNKNOWN, INTERNAL, SD_CARD }

data class MinimalLibraryContent(
    val entries: List<MinimalEntry>,
    /** Collection apps whose PICS hasn't landed yet (not shown). */
    val pendingCount: Int,
    /** Number of apps in the selected collection, shown or not. */
    val collectionSize: Int = 0,
    /** Games left out because they're hidden (and not revealed). */
    val hiddenCount: Int = 0,
) {
    /** Nothing to show yet, but the collection isn't empty: still syncing (not just all hidden). */
    val isSyncing: Boolean get() = entries.isEmpty() && hiddenCount == 0 && (pendingCount > 0 || collectionSize > 0)

    companion object {
        val Empty = MinimalLibraryContent(emptyList(), 0)
    }
}

internal val LAUNCHABLE_TYPES = setOf(AppType.game, AppType.application, AppType.tool, AppType.demo)

/** Matches SteamService.INVALID_APP_ID (kept literal so this stays a pure, JVM-testable function). */
private const val NO_PARENT = Int.MAX_VALUE

fun buildMinimalLibrary(
    rows: List<MinimalAppRow>,
    collectionIds: Set<Int>,
    installed: Set<Int>,
    downloading: Map<Int, Int>,
    paused: Set<Int> = emptySet(),
    starting: Set<Int> = emptySet(),
    storage: Map<Int, GameStorage> = emptyMap(),
    archived: Set<Int> = emptySet(),
    cloudSaves: Set<Int> = emptySet(),
    hidden: Set<Int> = emptySet(),
    revealed: Boolean = false,
    updates: Set<Int> = emptySet(),
    /** appId -> last launch time (epoch ms); only used when [sortByLastPlayed]. */
    lastPlayed: Map<Int, Long> = emptyMap(),
    sortByLastPlayed: Boolean = false,
): MinimalLibraryContent {
    val byName = compareBy<MinimalEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.appId }
    // Played games newest first, then never-played ones A–Z.
    val order = if (sortByLastPlayed) {
        compareByDescending<MinimalEntry> { lastPlayed[it.appId] ?: Long.MIN_VALUE }.then(byName)
    } else {
        byName
    }
    val all = rows.asSequence()
        .filter { it.receivedPics && it.type in LAUNCHABLE_TYPES }
        .filter { it.dlcForAppId <= 0 || it.dlcForAppId == NO_PARENT }
        .mapNotNull { row ->
            val inCollection = row.id in collectionIds
            val isInstalled = row.id in installed
            if (!inCollection && !isInstalled) return@mapNotNull null
            MinimalEntry(
                appId = row.id,
                name = row.name.ifBlank { row.id.toString() },
                installed = isInstalled,
                orphan = !inCollection,
                downloadPercent = downloading[row.id],
                paused = row.id in paused && row.id !in downloading,
                starting = row.id in starting && row.id !in downloading,
                storage = if (isInstalled) storage[row.id] ?: GameStorage.UNKNOWN else GameStorage.UNKNOWN,
                archived = isInstalled && row.id in archived,
                cloudSaves = isInstalled && row.id in cloudSaves,
                hidden = row.id in hidden,
                updateAvailable = isInstalled && row.id in updates,
            )
        }
        .sortedWith(order)
        .toList()
    val entries = if (revealed) all else all.filterNot { it.hidden }

    // Collection apps with a stub row still waiting for PICS. Ids without any row (e.g. not
    // owned, or package not mapped yet) aren't counted, so this can't get stuck above zero.
    val pending = rows.count { !it.receivedPics && it.id in collectionIds }
    return MinimalLibraryContent(entries, pending, collectionIds.size, hiddenCount = all.size - entries.size)
}
