package app.gamenative.ui.screen.minimal

import android.content.Context
import android.text.format.Formatter
import androidx.room.withTransaction
import app.gamenative.data.GameSource
import app.gamenative.db.PluviaDatabase
import app.gamenative.enums.PathType
import app.gamenative.enums.SyncResult
import app.gamenative.service.SteamService
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.StorageUtils
import com.winlator.container.BasePrefix
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import com.winlator.container.ContainerOverlay
import com.winlator.contents.ContentsManager
import com.winlator.core.FileUtils
import com.winlator.xenvironment.ImageFs
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/** "Not played in …" choices for archiving several containers at once. [maxAgeMs] null = every game. */
enum class ArchiveWindow(val label: String, val maxAgeMs: Long?) {
    Day("Not played in the last day", DAY_MS),
    Week("Not played in the past 7 days", 7 * DAY_MS),
    TwoWeeks("Not played in 14 days", 14 * DAY_MS),
    Month("Not played in 30 days", 30 * DAY_MS),
    ThreeMonths("Not played in 90 days", 90 * DAY_MS),
    HalfYear("Not played in 6 months", 182 * DAY_MS),
    All("All cloud games", null),
}

private const val DAY_MS = 24L * 60 * 60 * 1000

/** What the archive menu needs to know about one container. */
data class ArchiveCandidate(
    val gameId: Int,
    val name: String,
    /** The game has Steam Auto-Cloud save patterns, i.e. the app syncs its saves. */
    val cloud: Boolean,
    val archived: Boolean,
    /** Epoch ms of the last launch from this app; 0 = never (counts as long ago). */
    val lastPlayed: Long,
    val containerBytes: Long,
    /** The user locked it against archiving (see [MinimalArchiveLock]). */
    val locked: Boolean = false,
)

/** Unlocked cloud games with a live container that weren't played within [window] (as of [now]). */
fun archiveTargets(candidates: List<ArchiveCandidate>, window: ArchiveWindow, now: Long): List<ArchiveCandidate> =
    candidates.filter { c ->
        c.cloud && !c.archived && !c.locked && (window.maxAgeMs == null || now - c.lastPlayed >= window.maxAgeMs)
    }

/** Live containers the archive menu leaves alone because their saves aren't in Steam Cloud. */
fun nonCloudCount(candidates: List<ArchiveCandidate>): Int = candidates.count { !it.cloud && !it.archived }

/** Live containers the archive menu would otherwise offer, but the user locked. */
fun lockedCount(candidates: List<ArchiveCandidate>): Int = candidates.count { it.locked && it.cloud && !it.archived }

/** Outcome of archiving one game; [reason] says why it was skipped. */
sealed interface ArchiveResult {
    data class Archived(val bytesFreed: Long) : ArchiveResult
    data class Skipped(val reason: String) : ArchiveResult
}

/**
 * Archiving a container: after a successful Steam Cloud sync its Wine prefix (.wine) is deleted,
 * keeping the config (.container) and the HKCU registry hive (games keep settings there), and the
 * game's cloud sync state is forgotten so the next launch downloads the saves like on a new device.
 * Without that, matching change numbers make the launch sync skip the saves we deleted and the
 * fresh, empty saves would later be uploaded over the real ones.
 *
 * An archived container has a marker file next to its config (and normally no prefix). The
 * marker, not the missing prefix, is what counts: something that writes into the container
 * before the next launch (e.g. applying a config that installs DLLs) can recreate parts of
 * .wine, and a launch must still rebuild it (preLaunchApp does, however the game is started).
 * [restore] rebuilds the prefix the same way a new container gets one.
 */
object MinimalArchive {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ArchiveEntryPoint {
        fun database(): PluviaDatabase
    }

    private const val WINE_DIR = ".wine"
    private const val CONFIG_FILE = ".container"
    private const val USER_HIVE = "user.reg"

    /** The hive kept next to the config while the prefix is gone (config edits go here meanwhile). */
    const val KEPT_HIVE = "user.reg.archived"

    /** Prefix renamed out of the way first, so a delete that dies halfway leaves no half prefix. */
    private const val DELETING_DIR = ".wine.archiving"

    /** Present from archiving until the prefix has been rebuilt. */
    private const val MARKER = ".archived"

    /** Small print under every archive confirm. */
    const val CONFIRM_NOTE = "Each game syncs with Steam Cloud first and is skipped if that fails. Settings are kept."

    /**
     * "Archive 4 containers not played in 30 days?" (or "the container for X" when [window] is
     * null and there's one target), with the space it frees and the internet warning.
     */
    fun confirmMessage(context: Context, targets: List<ArchiveCandidate>, window: ArchiveWindow?): String {
        val size = Formatter.formatShortFileSize(context, targets.sumOf { it.containerBytes })
        val single = targets.singleOrNull()
        val question = when {
            window == null && single != null -> "Archive the container for ${single.name}?"
            window == ArchiveWindow.All -> "Archive all ${targets.size} cloud game containers?"
            else -> "Archive ${targets.size} containers ${window?.label?.replaceFirstChar { it.lowercase() }}?"
        }
        val games = single?.name ?: "these games"
        return "$question\nFrees about $size.\n\n" +
            "You'll need internet the next time you play $games, to rebuild the container and download your saves."
    }

    private fun containerId(gameId: Int) = "${GameSource.STEAM.name}_$gameId"

    /** Size of [gameId]'s Wine prefix, i.e. about what archiving it frees. */
    suspend fun prefixBytes(context: Context, gameId: Int): Long = withContext(Dispatchers.IO) {
        runCatching { StorageUtils.getFolderSize(File(containerDir(context, gameId), WINE_DIR).absolutePath) }.getOrDefault(0L)
    }

    private fun containerDir(context: Context, gameId: Int): File =
        File(File(ImageFs.find(context).rootDir, "home"), "${ImageFs.USER}-${containerId(gameId)}")

    /** Marked as archived (or, defensively, a config without any prefix). */
    fun isArchived(context: Context, gameId: Int): Boolean {
        val dir = containerDir(context, gameId)
        if (!File(dir, CONFIG_FILE).isFile) return false
        return File(dir, MARKER).exists() || !File(dir, WINE_DIR).exists()
    }

    /** Whether the app syncs this game's saves with Steam Cloud (Auto-Cloud save patterns). */
    fun isCloudGame(gameId: Int): Boolean =
        SteamService.getAppInfoOf(gameId)?.ufs?.saveFilePatterns?.isNotEmpty() == true

    /**
     * Syncs [gameId] with Steam Cloud and, only if that succeeded, deletes its prefix. Must run
     * while connected to Steam. Never throws for an expected skip; returns [ArchiveResult.Skipped].
     */
    suspend fun archive(context: Context, gameId: Int): ArchiveResult = withContext(Dispatchers.IO) {
        if (!isCloudGame(gameId)) return@withContext ArchiveResult.Skipped("no Steam Cloud saves")
        if (isArchived(context, gameId)) return@withContext ArchiveResult.Skipped("already archived")
        if (MinimalArchiveLock.isLocked(gameId)) return@withContext ArchiveResult.Skipped("locked")
        val steamId = SteamService.userSteamId
        if (!SteamService.isConnected || steamId == null) return@withContext ArchiveResult.Skipped("not connected to Steam")
        if (SteamService.instance == null) return@withContext ArchiveResult.Skipped("Steam isn't running")

        val container = runCatching { ContainerUtils.getContainer(context, containerId(gameId)) }.getOrNull()
            ?: return@withContext ArchiveResult.Skipped("no container")
        if (container.runtime == Container.RUNTIME_WEBVIEW) return@withContext ArchiveResult.Skipped("web game")

        val prefixToPath: (String) -> String = { prefix ->
            PathType.from(prefix).toAbsPath(container, gameId, steamId.accountID)
        }
        val sync = SteamService.forceSyncUserFiles(appId = gameId, prefixToPath = prefixToPath).await().syncResult
        if (sync != SyncResult.Success && sync != SyncResult.UpToDate) {
            Timber.w("Minimal: not archiving $gameId, cloud sync returned $sync")
            return@withContext ArchiveResult.Skipped("cloud sync: $sync")
        }

        val dir = container.rootDir
        val wine = File(dir, WINE_DIR)
        val bytes = runCatching { StorageUtils.getFolderSize(wine.absolutePath) }.getOrDefault(0L)
        File(wine, USER_HIVE).takeIf { it.isFile }?.let { hive ->
            Files.copy(hive.toPath(), File(dir, KEPT_HIVE).toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val deleting = File(dir, DELETING_DIR)
        if (deleting.exists()) FileUtils.delete(deleting)
        if (!wine.renameTo(deleting)) return@withContext ArchiveResult.Skipped("couldn't move the prefix")
        File(dir, MARKER).createNewFile()

        // From here the game is archived: make the next launch fetch every save from the cloud,
        // and treat it as a first boot (patches and redists are applied again).
        forgetSyncState(context, gameId)
        container.putExtra("appVersion", null)
        container.saveData()
        if (!FileUtils.delete(deleting)) Timber.w("Minimal: leftover prefix for $gameId at $deleting")
        Timber.i("Minimal: archived $gameId, freed $bytes bytes")
        ArchiveResult.Archived(bytes)
    }

    /** Makes the next sync download every save, like on a new device. */
    private suspend fun forgetSyncState(context: Context, gameId: Int) {
        val db = EntryPointAccessors.fromApplication(context.applicationContext, ArchiveEntryPoint::class.java).database()
        db.withTransaction {
            db.appChangeNumbersDao().deleteByAppId(gameId)
            db.appFileChangeListsDao().deleteByAppId(gameId)
        }
    }

    /**
     * Rebuilds an archived container's prefix (thin overlay when eligible, else the container
     * pattern), puts the kept registry hive back and leaves the cloud download to the launch.
     * Works offline as long as the base prefix / container pattern is on the device.
     * A container that isn't archived (any more) is left alone: its saves are live.
     */
    suspend fun restore(context: Context, gameId: Int): Boolean = withContext(Dispatchers.IO) {
        if (!isArchived(context, gameId)) return@withContext true
        val manager = ContainerManager(context)
        val container = manager.getContainerById(containerId(gameId)) ?: return@withContext false
        val dir = container.rootDir
        File(dir, DELETING_DIR).takeIf { it.exists() }?.let { FileUtils.delete(it) }
        val wine = File(dir, WINE_DIR)
        // Again, not only when archiving: a sync since then may have put saves in the partial prefix deleted
        // below, and the next sync would take them for deleted by the player and remove them from the cloud.
        forgetSyncState(context, gameId)
        // Anything written into the container since archiving is a partial prefix; start clean.
        if (wine.exists()) FileUtils.delete(wine)
        val contents = ContentsManager(context)

        var thin = false
        if (ContainerOverlay.isEligible(container)) {
            contents.syncContents()
            val base = BasePrefix.ensure(context, contents, container.wineVersion)
            if (base != null && ContainerOverlay.createThinPrefix(base, wine)) {
                container.setBasePrefix(ContainerOverlay.canonicalHostPath(base))
                thin = true
            } else {
                Timber.w("Minimal: thin prefix failed for $gameId, using a full one")
                FileUtils.delete(wine)
            }
        }
        if (!thin) {
            container.setBasePrefix("")
            if (!manager.extractContainerPatternFile(container.wineVersion, contents, dir, null)) {
                Timber.w("Minimal: restoring $gameId failed, container pattern didn't extract")
                FileUtils.delete(wine)
                return@withContext false
            }
        }

        val kept = File(dir, KEPT_HIVE)
        if (kept.isFile) {
            Files.copy(kept.toPath(), File(wine, USER_HIVE).toPath(), StandardCopyOption.REPLACE_EXISTING)
            kept.delete()
        }
        container.putExtra("appVersion", null)
        container.saveData()
        File(dir, MARKER).delete()
        Timber.i("Minimal: restored $gameId (${if (thin) "thin" else "full"} prefix)")
        true
    }
}
