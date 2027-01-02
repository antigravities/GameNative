package app.gamenative.utils

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import app.gamenative.PrefManager
import app.gamenative.data.GameSource
import app.gamenative.service.SteamService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tracks how long the user has actively been in a game, excluding time while the emulated
 * process is suspended (overlay open under AUTO/MANUAL suspend policy, or app backgrounded).
 *
 * Two figures are exposed:
 *  - [currentSessionMs] — active time for the current launch.
 *  - [totalMs] — lifetime active time, i.e. the persisted total plus the current session. For a
 *    Steam game, Steam's total replaces the persisted one, so time played on other devices counts.
 *
 * Time is measured with [SystemClock.elapsedRealtime] (a monotonic clock that keeps ticking
 * while the device is awake but is immune to wall-clock/date changes). We bank elapsed time
 * into [accumulatedMs] on each suspend, and keep a [runningSince] marker while the game runs;
 * the live value is the banked total plus the time since the last resume.
 *
 * This is a process-wide singleton, since only one game session is ever active at a time. SteamService's
 * suspend hooks drive it, because everything that suspends a game goes through them. They can run on any
 * thread, so access is synchronized.
 */
object GameSessionTimer {
    // Active time already banked across previous suspend cycles in this session.
    private var accumulatedMs = 0L

    // elapsedRealtime() captured when the game last resumed; 0L means "currently suspended".
    private var runningSince = 0L

    // Lifetime total from before this session started; current session is added on top.
    private var totalBaseMs = 0L

    /** The per-game id (e.g. "STEAM_440") this session is tracking; null when no session is active. */
    @Volatile
    var activeAppId: String? = null
        private set

    private const val STEAM_TOTAL_ATTEMPTS = 3
    private const val STEAM_TOTAL_RETRY_MS = 10_000L

    @VisibleForTesting
    internal var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var steamTotalJob: Job? = null

    /**
     * Begin tracking a new session for [appId]. Assumes the game is running on start. A no-op when that game's
     * session is already active, so a recreated screen doesn't reset it.
     */
    @Synchronized
    fun startSession(appId: String) {
        if (appId == activeAppId) return
        endSession()
        activeAppId = appId
        totalBaseMs = PrefManager.getGameTotalPlaytimeMs(appId)
        accumulatedMs = 0L
        runningSince = SystemClock.elapsedRealtime()
        if (ContainerUtils.extractGameSourceFromContainerId(appId) == GameSource.STEAM) {
            steamTotalJob = scope.launch { loadSteamTotal(appId) }
        }
    }

    /**
     * Replaces the persisted total with Steam's. Only asked for at the start: later on, Steam may already count
     * part of this session, which is added on top here. Without an answer the persisted total stays.
     */
    private suspend fun loadSteamTotal(appId: String) {
        val steamAppId = ContainerUtils.extractGameIdFromContainerId(appId)
        repeat(STEAM_TOTAL_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(STEAM_TOTAL_RETRY_MS)
            val minutes = SteamService.getPlaytimeMinutes(steamAppId) ?: return@repeat
            setTotalBase(appId, minutes * 60_000L)
            return
        }
    }

    @Synchronized
    private fun setTotalBase(appId: String, ms: Long) {
        if (appId == activeAppId) totalBaseMs = ms
    }

    /** Game suspended: bank the elapsed active time and stop the clock. Idempotent. */
    @Synchronized
    fun onSuspended() {
        if (runningSince != 0L) {
            accumulatedMs += SystemClock.elapsedRealtime() - runningSince
            runningSince = 0L
        }
    }

    /** Game resumed: restart the clock. Idempotent, and a no-op when no session is active. */
    @Synchronized
    fun onResumed() {
        if (activeAppId != null && runningSince == 0L) {
            runningSince = SystemClock.elapsedRealtime()
        }
    }

    /** Active milliseconds in the current launch (frozen while suspended). */
    @Synchronized
    fun currentSessionMs(): Long =
        accumulatedMs + if (runningSince != 0L) SystemClock.elapsedRealtime() - runningSince else 0L

    /** Lifetime active milliseconds: persisted total plus the current session. */
    @Synchronized
    fun totalMs(): Long = totalBaseMs + currentSessionMs()

    /** Persist the lifetime total and reset. Safe to call when no session is active. */
    @Synchronized
    fun endSession() {
        steamTotalJob?.cancel()
        steamTotalJob = null
        activeAppId?.let { PrefManager.setGameTotalPlaytimeMs(it, totalMs()) }
        accumulatedMs = 0L
        runningSince = 0L
        totalBaseMs = 0L
        activeAppId = null
    }
}
