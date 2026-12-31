package app.gamenative.mcp.tools

import android.content.Context
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

private const val DEFAULT_LOGCAT_LINES = 500
private const val MAX_LOGCAT_LINES = 5000
private const val MAX_FIRST_LINE_CHARS = 200
private const val LOGCAT_TIMEOUT_SECONDS = 15L
private val PRIORITIES = listOf("V", "D", "I", "W", "E", "F")
private val SINCE_FORMAT = Regex("""\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d""")
private val THREADTIME_PREFIX = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)\s""")

private fun wineLogDir(context: Context) = File(context.getExternalFilesDir(null), "wine_logs")

/** The start of [file]'s first line, without reading all of a line that never ends. */
private fun firstLine(file: File): String =
    file.bufferedReader().use { reader ->
        val buffer = CharArray(MAX_FIRST_LINE_CHARS)
        val count = reader.read(buffer).coerceAtLeast(0)
        String(buffer, 0, count).lineSequence().first()
    }

/** Read-only tools over the Wine log files and GameNative's own logcat. */
fun Server.registerLogTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "list_wine_logs",
        title = "List Wine logs",
        description = "Lists the files in the app's wine_logs folder, newest first, with their size, when " +
            "they were last written and their first line, which for wine_debug logs is the game's app id " +
            "and start time. Read them with read_wine_log.",
        toolAnnotations = readOnly,
    ) {
        runTool("list_wine_logs") {
            val files = wineLogDir(appContext).listFiles()?.filter { it.isFile }.orEmpty()
            JsonArray(
                files.sortedByDescending { it.lastModified() }.map { file ->
                    buildJsonObject {
                        put("file", file.name)
                        put("size", file.length())
                        put("modified", Instant.ofEpochMilli(file.lastModified()).toString())
                        // A launch may be moving the logs along right now.
                        put("firstLine", runCatching { firstLine(file) }.getOrNull())
                    }
                },
            )
        }
    }

    addTool(
        name = "read_wine_log",
        title = "Read Wine log",
        description = "Reads a Wine/Box64 log from the app's wine_logs folder, one page at a time " +
            "(tails by default). wine_debug.log is the last normal launch, and wine_debug.1.log to " +
            "wine_debug.4.log are the ones before it, newest first; the first line says which game it was " +
            "and when it started. debug_run_<appId>.log is a debug run. steam_relay.log has what the last game with Steam Relay on asked Steam for. See list_wine_logs. Logs only exist " +
            "for launch_game launches and when Wine or Box64 logging is enabled in Settings > Debug.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("file", "string", "Log file name inside wine_logs (default wine_debug.log).")
                pageProps(tailByDefault = true)
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("read_wine_log") {
            val page = request.pageRequest(tailByDefault = true)
            val name = request.stringArg("file") ?: "wine_debug.log"
            val dir = wineLogDir(appContext)
            val available = dir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()
            // match against the listing: never resolve a client-supplied path
            if ('/' in name || '\\' in name || name !in available) {
                return@runTool toolError(
                    "No log '$name'. Available: ${available.ifEmpty { listOf("(none)") }.joinToString()}. " +
                        "Logs are only written when Wine or Box64 logging is enabled in Settings > Debug.",
                )
            }
            readPage(File(dir, name), name, page)
        }
    }

    addTool(
        name = "read_logcat",
        title = "Read GameNative logcat",
        description = "Returns recent logcat lines from the GameNative app process (threadtime " +
            "format). Optionally narrow by tags, minimum priority or regex. For incremental " +
            "polling pass the previous result's lastTimestamp as since (lines at that exact " +
            "timestamp are repeated).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("lines", "integer", "Most recent lines to return (default $DEFAULT_LOGCAT_LINES, max $MAX_LOGCAT_LINES).")
                putJsonObject("tags") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "string") }
                    put("description", "Only these log tags (e.g. [\"McpServerService\", \"SteamService\"]).")
                }
                prop("minPriority", "string", "Minimum priority: V, D, I, W, E or F (default V).") {
                    put("enum", JsonArray(PRIORITIES.map(::JsonPrimitive)))
                }
                prop("regex", "string", "Only lines whose message matches this regex.")
                prop("since", "string", "Only lines at or after this time, format \"MM-DD HH:MM:SS.mmm\" (use lastTimestamp).")
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("read_logcat") {
            val lines = (request.longArg("lines") ?: DEFAULT_LOGCAT_LINES.toLong())
                .coerceIn(1, MAX_LOGCAT_LINES.toLong()).toInt()
            val priority = (request.stringArg("minPriority") ?: "V").uppercase()
            if (priority !in PRIORITIES) throw ToolArgumentException("'minPriority' must be one of ${PRIORITIES.joinToString()}")
            val since = request.stringArg("since")
            if (since != null && !SINCE_FORMAT.matches(since)) {
                throw ToolArgumentException("'since' must look like \"12-13 22:59:01.123\"")
            }
            val tags = request.stringListArg("tags").orEmpty()
            if (tags.any { it.isBlank() || ':' in it || it.any(Char::isWhitespace) }) {
                throw ToolArgumentException("'tags' entries must be non-empty and contain no ':' or whitespace")
            }

            // Each client value is its own argv entry; no shell is involved.
            val command = buildList {
                addAll(listOf("logcat", "-d", "-v", "threadtime", "--pid=${android.os.Process.myPid()}"))
                if (since != null) addAll(listOf("-T", since)) else addAll(listOf("-t", lines.toString()))
                request.stringArg("regex")?.takeIf { it.isNotEmpty() }?.let { add("--regex=$it") }
                if (tags.isEmpty()) {
                    add("*:$priority")
                } else {
                    tags.forEach { add("$it:$priority") }
                    add("*:S")
                }
            }
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = try {
                process.inputStream.bufferedReader().readLines().also {
                    if (!process.waitFor(LOGCAT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) process.destroy()
                }
            } finally {
                process.destroy()
            }
            // drop logcat's "--------- beginning of main" separators; keep the last `lines`
            val logLines = output.filterNot { it.startsWith("--------- ") }.takeLast(lines)
            val lastTimestamp = logLines.asReversed().firstNotNullOfOrNull { THREADTIME_PREFIX.find(it)?.groupValues?.get(1) }
            buildJsonObject {
                put("lineCount", logLines.size)
                put("lastTimestamp", lastTimestamp)
                put("text", logLines.joinToString("\n"))
            }
        }
    }
}
