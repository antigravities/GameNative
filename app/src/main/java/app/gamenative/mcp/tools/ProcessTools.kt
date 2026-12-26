package app.gamenative.mcp.tools

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import app.gamenative.utils.ProcStatParser
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val DEFAULT_SECONDS = 3L
private const val MAX_SECONDS = 15L
private const val DEFAULT_THREADS = 5L
private const val MAX_THREADS = 100L
private const val BYTES_PER_MB = 1024L * 1024L

/** CPU time a process or thread has used since it started, in clock ticks. */
internal class CpuTicks(val user: Long, val kernel: Long)

/** CPU use over an interval in percent of one core. */
internal class CpuShare(val user: Double, val kernel: Double) {
    val total: Double get() = user + kernel
}

private class ThreadReading(val name: String, val state: Char, val lastCore: Int?, val ticks: CpuTicks)

private class ProcessReading(
    val name: String,
    val readAtMs: Long,
    val ticks: CpuTicks,
    val threads: Map<Int, ThreadReading>,
)

/**
 * CPU use between two readings. Without a [before], or when the ticks went backwards (the id was reused), it
 * started during the interval, so everything it has used counts.
 */
internal fun cpuShare(before: CpuTicks?, after: CpuTicks, intervalSec: Double, ticksPerSec: Long): CpuShare {
    if (intervalSec <= 0.0 || ticksPerSec <= 0L) return CpuShare(0.0, 0.0)
    val base = before?.takeIf { it.user <= after.user && it.kernel <= after.kernel } ?: CpuTicks(0L, 0L)
    fun percent(ticks: Long) = ticks * 100.0 / (ticksPerSec * intervalSec)
    return CpuShare(percent(after.user - base.user), percent(after.kernel - base.kernel))
}

/** Reads the app's own processes (same uid; Android hides the rest), or only [onlyPid]. */
private fun readProcesses(onlyPid: Int?): Map<Int, ProcessReading> {
    val uid = Process.myUid()
    val pids = onlyPid?.let { listOf(it) } ?: File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }
    val result = HashMap<Int, ProcessReading>()
    for (pid in pids) {
        val dir = File("/proc/$pid")
        // A process can exit while it's being read.
        runCatching {
            if (Os.stat(dir.path).st_uid != uid) return@runCatching
            val readAtMs = SystemClock.elapsedRealtime()
            val stat = ProcStatParser.parse(File(dir, "stat").readText()) ?: return@runCatching
            val cmdline = runCatching { String(File(dir, "cmdline").readBytes()) }.getOrDefault("")
            result[pid] = ProcessReading(
                name = ProcStatParser.processName(cmdline, stat.comm),
                readAtMs = readAtMs,
                ticks = CpuTicks(stat.utime, stat.stime),
                threads = readThreads(dir),
            )
        }
    }
    return result
}

private fun readThreads(processDir: File): Map<Int, ThreadReading> {
    val result = HashMap<Int, ThreadReading>()
    for (name in File(processDir, "task").list().orEmpty()) {
        val tid = name.toIntOrNull() ?: continue
        val stat = runCatching { ProcStatParser.parse(File(processDir, "task/$name/stat").readText()) }.getOrNull() ?: continue
        result[tid] = ThreadReading(stat.comm, stat.state, stat.processor, CpuTicks(stat.utime, stat.stime))
    }
    return result
}

private fun readRssMb(pid: Int, pageSize: Long): Long? = runCatching {
    File("/proc/$pid/statm").readText().trim().split(' ')[1].toLong() * pageSize / BYTES_PER_MB
}.getOrNull()

private fun oneDecimal(value: Double): Double = (value * 10).roundToInt() / 10.0

private fun JsonObjectBuilder.putShare(share: CpuShare) {
    put("cpuPercent", oneDecimal(share.total))
    put("userPercent", oneDecimal(share.user))
    put("kernelPercent", oneDecimal(share.kernel))
}

/** Which of the app's processes and threads use the CPU. */
fun Server.registerProcessTools() {
    addTool(
        name = "get_process_cpu",
        title = "Get CPU use per process",
        description = "Measures for a few seconds how much CPU each of GameNative's processes and their busiest " +
            "threads use: the app itself, the game, wineserver and the other Wine processes. Works without a running " +
            "game too, e.g. to find Wine processes a game left behind. Percentages are of one core (100 = one core " +
            "fully busy, a process can go over it), split into userPercent and kernelPercent. lastCore is the core " +
            "a thread last ran on; state is the kernel's letter (R running, S sleeping, D waiting on I/O, T stopped, " +
            "Z zombie). Processes that used no CPU are only counted in idleProcesses unless includeIdle is true. " +
            "Android hides other apps and system processes: if get_performance's cores.loads add up to much more " +
            "than totalPercent, the rest is outside GameNative.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("seconds", "integer", "How long to measure (default $DEFAULT_SECONDS, max $MAX_SECONDS).")
                prop("pid", "integer", "Only this process.")
                prop("maxThreads", "integer", "Busiest threads to list per process (default $DEFAULT_THREADS, max $MAX_THREADS; 0 = none).")
                prop("includeIdle", "boolean", "Also list processes that used no CPU (default false).")
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("get_process_cpu") {
            val seconds = (request.longArg("seconds") ?: DEFAULT_SECONDS).coerceIn(1, MAX_SECONDS)
            val onlyPid = request.longArg("pid")?.let { pid ->
                pid.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt() ?: throw ToolArgumentException("'pid' must be a process id")
            }
            val maxThreads = (request.longArg("maxThreads") ?: DEFAULT_THREADS).coerceIn(0, MAX_THREADS).toInt()
            val includeIdle = request.boolArg("includeIdle") ?: false
            val ticksPerSec = Os.sysconf(OsConstants._SC_CLK_TCK)
            val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)

            val startedMs = SystemClock.elapsedRealtime()
            val before = readProcesses(onlyPid)
            if (onlyPid != null && before.isEmpty()) {
                return@runTool toolError("Process $onlyPid doesn't exist or isn't one of GameNative's")
            }
            delay(seconds * 1000)
            val after = readProcesses(onlyPid)
            if (onlyPid != null && after.isEmpty()) return@runTool toolError("Process $onlyPid exited while it was measured")

            var total = 0.0
            var idle = 0
            val listed = ArrayList<Pair<Double, JsonObject>>()
            for ((pid, process) in after) {
                val previous = before[pid]
                val intervalSec = (process.readAtMs - (previous?.readAtMs ?: startedMs)) / 1000.0
                val share = cpuShare(previous?.ticks, process.ticks, intervalSec, ticksPerSec)
                total += share.total
                if (share.total <= 0.0) {
                    idle++
                    if (!includeIdle && onlyPid == null) continue
                }
                val threads = process.threads
                    .map { (tid, thread) ->
                        Triple(tid, thread, cpuShare(previous?.threads?.get(tid)?.ticks, thread.ticks, intervalSec, ticksPerSec))
                    }
                    .filter { it.third.total > 0.0 }
                    .sortedByDescending { it.third.total }
                    .take(maxThreads)
                listed += share.total to buildJsonObject {
                    put("pid", pid)
                    put("name", process.name)
                    putShare(share)
                    put("rssMb", readRssMb(pid, pageSize))
                    put("threadCount", process.threads.size)
                    put(
                        "threads",
                        JsonArray(
                            threads.map { (tid, thread, threadShare) ->
                                buildJsonObject {
                                    put("tid", tid)
                                    put("name", thread.name)
                                    putShare(threadShare)
                                    put("state", thread.state.toString())
                                    put("lastCore", thread.lastCore)
                                }
                            },
                        ),
                    )
                }
            }
            buildJsonObject {
                put("measuredSeconds", seconds)
                put("coreCount", Os.sysconf(OsConstants._SC_NPROCESSORS_CONF))
                put("totalPercent", oneDecimal(total))
                put("idleProcesses", idle)
                put("processes", JsonArray(listed.sortedByDescending { it.first }.map { it.second }))
            }
        }
    }
}
