package app.gamenative.powercontrol

import app.gamenative.powercontrol.PowerManager.CoreCluster
import timber.log.Timber
import java.io.File

/**
 * Keeps helper work off the fastest cores while a game runs, on devices with only a few of them (the 6+2
 * Snapdragons): GameNative's coroutine workers, the PulseAudio server and Wine's winedevice.exe. A game is mostly
 * held back by one or two busy threads there, and the kernel likes to put these helpers on the same cores.
 *
 * The threads the game waits for stay where the kernel puts them: the X server, the renderer and wineserver. So does
 * the main thread, because moving the whole app to slow cores led to ANRs before.
 */
internal object HelperThreadPlacement {
    private const val TAG = "HelperThreads"

    /** Starting a game keeps the coroutine workers busy (unpacking, syncing), and that may use every core. */
    private const val FIRST_PASS_MS = 20_000L

    /** New workers start on every core, and Android resets the placement when the app comes back to the front. */
    private const val REPEAT_MS = 30_000L

    /** Thread names as the kernel has them, cut to 15 characters. Dispatchers.IO uses the same workers as Default. */
    private const val WORKER_NAME = "DefaultDispatch"
    private const val AUDIO_PROCESS = "libpulseaudio.so"
    private const val WINE_PROCESS = "winedevice.exe"

    private val lock = Object()
    private var session: Thread? = null
    private var paused = false

    /** Starts placing for the running game; does nothing on devices where [helperCores] finds no cores for it. */
    fun start(clusters: List<CoreCluster>?) {
        stop()
        val cores = clusters?.let(::helperCores).orEmpty()
        if (cores.isEmpty()) {
            Timber.tag(TAG).i("Helper threads left on all cores (clusters ${clusters?.map { "${it.cores}@${it.capacity}" }})")
            return
        }
        val all = clusters.orEmpty().flatMap { it.cores }
        synchronized(lock) {
            paused = false
            session = Thread({ run(cores, all) }, "helper-threads").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Gives the workers every core back. The audio server and Wine end with the game. */
    fun stop() {
        synchronized(lock) {
            session = null
            lock.notifyAll()
        }
    }

    /** While the game is in the background the workers may use every core. */
    fun setPaused(value: Boolean) {
        synchronized(lock) {
            if (paused == value) return
            paused = value
            lock.notifyAll()
        }
    }

    /**
     * Every core outside the fastest cluster. Empty when the capacities are unknown, when the fastest cluster has
     * enough cores for a game and its helpers, or when too few cores would be left for the helpers.
     */
    fun helperCores(clusters: List<CoreCluster>): List<Int> {
        val used = clusters.filter { it.cores.isNotEmpty() }
        val fastest = used.maxByOrNull { it.capacity }?.takeIf { it.capacity > 0L } ?: return emptyList()
        if (fastest.cores.size >= PowerManager.MIN_GAME_CLUSTER_CORES) return emptyList()
        val others = used.filter { it.capacity < fastest.capacity }.flatMap { it.cores }.sorted()
        return if (others.size >= PowerManager.MIN_GAME_CLUSTER_CORES) others else emptyList()
    }

    private fun run(cores: List<Int>, all: List<Int>) {
        var placed = false
        var logged = false
        var waitMs = FIRST_PASS_MS
        while (true) {
            val place = synchronized(lock) {
                if (session === Thread.currentThread()) lock.wait(waitMs)
                if (session !== Thread.currentThread()) return@synchronized null
                !paused
            } ?: break
            waitMs = REPEAT_MS
            if (place) {
                val moved = setCores(workers() + helperProcessThreads(), cores)
                placed = true
                if (!logged) Timber.tag(TAG).i("Placed $moved helper threads on ${PowerManager.formatRanges(cores)}")
                logged = true
            } else if (placed) {
                setCores(workers(), all)
                placed = false
            }
        }
        // A new session may already be running: its first pass comes later and places them again.
        if (placed) setCores(workers(), all)
    }

    /** Returns how many threads were moved; one that just ended is skipped. */
    private fun setCores(tids: List<Int>, cores: List<Int>): Int {
        val mask = cores.fold(0) { acc, core -> acc or (1 shl core) }
        return tids.count { TaskAffinity.set(it, mask) == 0 }
    }

    private fun workers(): List<Int> = threadsOf("self") { it == WORKER_NAME }

    private fun helperProcessThreads(): List<Int> {
        // Power control gives the audio server cores of its own.
        val names = if (PowerManager.isProfilePowerControlEnabled()) listOf(WINE_PROCESS) else listOf(WINE_PROCESS, AUDIO_PROCESS)
        return File("/proc").list().orEmpty().filter { it.toIntOrNull() != null }.flatMap { pid ->
            val command = runCatching { File("/proc/$pid/cmdline").readText() }.getOrDefault("")
            if (isProcess(command, names)) threadsOf(pid) else emptyList()
        }
    }

    /** Whether [command] (/proc/pid/cmdline) runs one of [names], on its own or through linker64 as the first argument. */
    fun isProcess(command: String, names: List<String>): Boolean =
        command.split('\u0000').take(2).any { arg -> arg.substringAfterLast('/').substringAfterLast('\\') in names }

    private fun threadsOf(pid: String, wanted: (String) -> Boolean = { true }): List<Int> =
        File("/proc/$pid/task").list().orEmpty().filter { tid ->
            runCatching { wanted(File("/proc/$pid/task/$tid/comm").readText().trim()) }.getOrDefault(false)
        }.mapNotNull { it.toIntOrNull() }
}
