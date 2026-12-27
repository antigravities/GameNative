package app.gamenative.mcp.tools

import android.content.Context
import android.os.SystemClock
import app.gamenative.powercontrol.metrics.PerformanceMetricsCollector
import app.gamenative.powercontrol.metrics.SessionRecord
import app.gamenative.utils.AppExitRecorder
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import java.time.Instant
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private const val DEFAULT_LAST_SECONDS = 60L
private const val MAX_LAST_SECONDS = 300L

/** CSV column to the key in the session log. */
private val SAMPLE_COLUMNS = listOf(
    "fps" to "fps",
    "frameP95Ms" to "frameTimeP95Ms",
    "frameMaxMs" to "frameTimeMaxMs",
    "cpuPct" to "cpuUsagePercent",
    "busiestCorePct" to "coreMaxPercent",
    "cpuMhz" to "cpuClustersMhz",
    "cpuCapMhz" to "cpuClustersCapMhz",
    "gpuPct" to "gpuUsagePercent",
    "gpuMhz" to "gpuClockMhz",
    "cpuC" to "cpuTempC",
    "gpuC" to "gpuTempC",
    "memFreeMb" to "memAvailableMb",
    "swapFreeMb" to "swapFreeMb",
    "battPct" to "batteryPercent",
    "battC" to "batteryTempC",
    "battMv" to "batteryMv",
    "battMa" to "batteryMa",
    "bottleneck" to "bottleneck",
)

private fun csvCell(value: JsonElement?): String = when (value) {
    null, is JsonNull -> ""
    // One number per CPU cluster.
    is JsonArray -> value.joinToString("/") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
    is JsonPrimitive -> value.content
    else -> value.toString()
}

/** One line per sample, starting with how many seconds before the last one it was taken. */
internal fun samplesCsv(samples: List<JsonObject>): String {
    val times = samples.map { it["timestampMs"]?.jsonPrimitive?.longOrNull ?: 0L }
    val last = times.lastOrNull() ?: return ""
    return buildString {
        append("secBeforeEnd,").append(SAMPLE_COLUMNS.joinToString(",") { it.first })
        samples.forEachIndexed { i, sample ->
            append('\n').append(String.format(Locale.US, "%.1f", (last - times[i]) / 1000.0))
            SAMPLE_COLUMNS.forEach { (_, key) -> append(',').append(csvCell(sample[key])) }
        }
    }
}

private fun JsonObjectBuilder.putSession(context: Context, file: File, session: SessionRecord) {
    val running = PerformanceMetricsCollector.sessionLogPath == file.absolutePath
    val currentBoot = PerformanceMetricsCollector.bootCount(context)
    val restarted = session.bootCount != null && currentBoot != null && session.bootCount != currentBoot
    // Only the last start's time is known, so it says nothing about a session from before an earlier one.
    val bootedAt = if (restarted && currentBoot == session.bootCount?.plus(1)) {
        System.currentTimeMillis() - SystemClock.elapsedRealtime()
    } else {
        null
    }
    val exits = session.lastSampleMs?.let { AppExitRecorder.recentExits(context, 0L, Int.MAX_VALUE) }.orEmpty()
    val exitMs = session.lastSampleMs?.takeIf { !running && session.endedMs == null }?.let { last ->
        SessionRecord.matchingExit(last, exits.map { it.optLong("timestamp") }, bootedAt)
    }
    val ending = SessionRecord.ending(running, session.endedMs, exitMs != null, session.bootCount, currentBoot)

    put("session", file.name)
    put("game", session.game)
    put("started", session.startedMs?.let { Instant.ofEpochMilli(it).toString() })
    put("lastSample", session.lastSampleMs?.let { Instant.ofEpochMilli(it).toString() })
    put("ended", ending.key)
    exitMs?.let { ms ->
        val exit = exits.first { it.optLong("timestamp") == ms }
        put("exitReason", exit.optString("reason"))
        if (!exit.isNull("description")) put("exitDescription", exit.optString("description"))
    }
    if (ending == SessionRecord.Ending.DEVICE_RESTARTED && bootedAt != null) {
        put("deviceStartedAgain", Instant.ofEpochMilli(bootedAt).toString())
    }
    put("samples", session.sampleCount)
    put("medianFps", session.medianFps)
    put("maxCpuTempC", session.maxCpuTempC)
    put("maxGpuTempC", session.maxGpuTempC)
    put("minMemFreeMb", session.minMemAvailableMb)
}

/** Tools that read the metrics of past sessions, e.g. to see what the device was doing before it died. */
fun Server.registerSessionTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "list_game_sessions",
        title = "List recorded game sessions",
        description = "Lists the last game sessions with recorded metrics, newest first: game, times, median fps, " +
            "highest temperatures, lowest free memory, and how it ended. ended is running, clean, app_died (Android " +
            "recorded why in exitReason, e.g. LOW_MEMORY), device_restarted (the device went down or was restarted " +
            "before the session was closed; compare lastSample with deviceStartedAgain) or unknown (e.g. GameNative " +
            "was force-stopped or updated). See the end of one with read_game_session. The minimal build only records " +
            "launch_game launches, and other launches while Wine debug logs, the FPS HUD or power control are on.",
        toolAnnotations = readOnly,
    ) {
        runTool("list_game_sessions") {
            JsonArray(
                PerformanceMetricsCollector.sessionFiles(appContext).map { file ->
                    buildJsonObject { putSession(appContext, file, SessionRecord.read(file)) }
                },
            )
        }
    }

    addTool(
        name = "read_game_session",
        title = "Read the end of a recorded session",
        description = "Reads the last seconds of metrics of a session from list_game_sessions, as CSV with 2 samples " +
            "per second: fps, frame times, CPU and GPU load, clocks and temperatures, free memory and swap, and " +
            "battery level, temperature, voltage and current. cpuMhz and cpuCapMhz (highest allowed) have one number per " +
            "CPU cluster, slowest first. bottleneck is get_performance's verdict. " +
            "Samples are synced to disk every second, so after a sudden shutdown only about the last second is missing.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("session", "string", "Session name from list_game_sessions. Default: the newest one.")
                prop("lastSeconds", "integer", "How much of the end to read (default $DEFAULT_LAST_SECONDS, max $MAX_LAST_SECONDS).")
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("read_game_session") {
            val lastSeconds = (request.longArg("lastSeconds") ?: DEFAULT_LAST_SECONDS).coerceIn(1, MAX_LAST_SECONDS)
            val files = PerformanceMetricsCollector.sessionFiles(appContext)
            val name = request.stringArg("session")
            // Matched against the listing: never resolve a client-supplied path.
            val file = (if (name == null) files.firstOrNull() else files.firstOrNull { it.name == name })
                ?: return@runTool toolError(if (name == null) "No recorded sessions" else "No session '$name'; see list_game_sessions")
            val session = SessionRecord.read(file, keepMs = lastSeconds * 1000)
            buildJsonObject {
                putSession(appContext, file, session)
                put("csv", samplesCsv(session.samples))
            }
        }
    }
}
