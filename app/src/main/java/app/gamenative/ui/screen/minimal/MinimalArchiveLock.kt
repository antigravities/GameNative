package app.gamenative.ui.screen.minimal

import app.gamenative.PrefManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Steam games whose container must not be archived, e.g. because it holds mods or settings that
 * Steam Cloud doesn't sync. Set from the storage screen; [MinimalArchive.archive] refuses these,
 * and the menus leave them out. Kept by app id in the app's settings, not in the container, so
 * the lock is still there after the container is removed or the game is reinstalled.
 */
object MinimalArchiveLock {
    private val _lockedIds = MutableStateFlow<Set<Int>>(emptySet())
    val lockedIds: StateFlow<Set<Int>> = _lockedIds.asStateFlow()

    fun isLocked(appId: Int): Boolean = appId in _lockedIds.value

    fun lock(appId: Int) = save { it + appId }

    fun unlock(appId: Int) = save { it - appId }

    private fun save(change: (Set<Int>) -> Set<Int>) {
        _lockedIds.update(change)
        PrefManager.minimalArchiveLockedAppIds = _lockedIds.value
    }

    /** Loads the saved locks. Call once, after PrefManager.init. */
    fun load() {
        _lockedIds.value = PrefManager.minimalArchiveLockedAppIds
    }
}
