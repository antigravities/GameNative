package app.gamenative.steamrelay

import android.content.Context
import app.gamenative.PrefManager
import app.gamenative.service.SteamService
import app.gamenative.workshop.WorkshopItem
import app.gamenative.workshop.WorkshopManager
import app.gamenative.workshop.WorkshopManager.InstalledItem
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** The app's side of a game's workshop mods: which ones are ticked in "Manage Workshop", and their files. */
interface WorkshopMods {
    suspend fun isTicked(appId: Int, itemId: Long): Boolean
    suspend fun tick(appId: Int, itemId: Long, ticked: Boolean)

    /** Whether the files go away after the game. */
    suspend fun removeLater(appId: Int, itemId: Long, remove: Boolean)
    suspend fun removeMarked(appId: Int)

    /** Null if it didn't work. */
    suspend fun install(appId: Int, item: WorkshopItem, onBytes: (Long) -> Unit): InstalledItem?
}

sealed interface WorkshopInstall {
    /** Steam has no files for it, or the game never asked for it. */
    data object None : WorkshopInstall
    data class Working(val done: Long, val total: Long) : WorkshopInstall
    data class Installed(val item: InstalledItem) : WorkshopInstall
    data object Failed : WorkshopInstall
}

/** Installs mods while their game is running, one after another. */
class WorkshopInstaller(private val mods: WorkshopMods, private val find: suspend (appId: Int, itemId: Long) -> WorkshopItem?) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turn = Mutex()
    private val states = ConcurrentHashMap<Long, WorkshopInstall>()
    private val jobs = HashMap<Long, Job>() // guarded by itself

    fun state(itemId: Long): WorkshopInstall = states[itemId] ?: WorkshopInstall.None

    fun start(appId: Int, itemId: Long) = synchronized(jobs) {
        if (jobs[itemId]?.isActive == true) return@synchronized
        states[itemId] = WorkshopInstall.Working(0, 0)
        jobs[itemId] = scope.launch { turn.withLock { states[itemId] = install(appId, itemId) } }
    }

    suspend fun cancel(itemId: Long) {
        synchronized(jobs) { jobs.remove(itemId) }?.cancelAndJoin()
        states.remove(itemId)
    }

    /** For after the game: what was still downloading comes at the next launch, if it's ticked. */
    suspend fun close(appId: Int) {
        withTimeoutOrNull(STOP_WAIT_MS) { scope.coroutineContext[Job]?.cancelAndJoin() }
        try {
            mods.removeMarked(appId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "could not remove mods")
        }
    }

    private suspend fun install(appId: Int, itemId: Long): WorkshopInstall = try {
        val item = find(appId, itemId)
        // no files: a collection for example
        if (item == null || (item.fileUrl.isEmpty() && item.manifestId == 0L)) {
            WorkshopInstall.None
        } else {
            val total = item.fileSizeBytes.coerceAtLeast(1)
            states[itemId] = WorkshopInstall.Working(0, total)
            mods.install(appId, item) { bytes -> states[itemId] = WorkshopInstall.Working(bytes.coerceIn(0, total), total) }
                ?.let { WorkshopInstall.Installed(it) } ?: WorkshopInstall.Failed
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "could not install workshop item %d", itemId)
        WorkshopInstall.Failed
    }

    private companion object {
        const val TAG = "SteamRelay"
        const val STOP_WAIT_MS = 10_000L
    }
}

/** The real one. */
class AppWorkshopMods(private val context: Context) : WorkshopMods {

    private val changes = Mutex()

    private fun dao() = SteamService.instance?.appDao ?: throw NoSteamAnswerException("the Steam service isn't running")

    override suspend fun isTicked(appId: Int, itemId: Long) =
        itemId in WorkshopManager.parseEnabledIds(dao().getEnabledWorkshopItemIds(appId))

    override suspend fun tick(appId: Int, itemId: Long, ticked: Boolean) = changes.withLock {
        val before = WorkshopManager.parseEnabledIds(dao().getEnabledWorkshopItemIds(appId))
        val now = if (ticked) before + itemId else before - itemId
        if (now != before) dao().updateWorkshopState(appId, now.isNotEmpty(), now.joinToString(","))
    }

    override suspend fun removeLater(appId: Int, itemId: Long, remove: Boolean) = changes.withLock {
        WorkshopManager.markForRemoval(context, appId, itemId, remove)
    }

    override suspend fun removeMarked(appId: Int) = WorkshopManager.removeMarkedItems(context, appId)

    override suspend fun install(appId: Int, item: WorkshopItem, onBytes: (Long) -> Unit): InstalledItem? {
        if (PrefManager.downloadOnWifiOnly && !SteamService.hasWifiOrEthernet) throw NoSteamAnswerException("downloads are only allowed on Wi-Fi")
        val client = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
            ?: throw NoSteamAnswerException("not logged in to Steam")
        return WorkshopManager.installForRunningGame(context, appId, item, client, onBytes)
    }
}
