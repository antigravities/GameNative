package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.events.AndroidEvent
import app.gamenative.mcp.McpLaunchSession
import app.gamenative.service.ActiveGameRegistry
import app.gamenative.utils.ContainerStorageManager
import com.winlator.core.ProcessHelper
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

private const val TAG = "McpLaunchTools"
private val ENV_KEY = Regex("[A-Za-z_][A-Za-z0-9_]*")

private val launchAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false)
private val stopAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

private fun sessionRunning() = PluviaApp.xEnvironment != null

private fun envArg(arguments: JsonObject?): Map<String, String> {
    val value = arguments?.get("env") ?: return emptyMap()
    if (value is JsonNull) return emptyMap()
    val obj = value as? JsonObject ?: throw ToolArgumentException("'env' must be an object of NAME: value")
    return obj.mapValues { (key, v) ->
        if (!ENV_KEY.matches(key)) throw ToolArgumentException("Invalid env var name '$key'")
        val text = (v as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
            ?: throw ToolArgumentException("env var '$key' must be a string, number or boolean")
        if ('\u0000' in text) throw ToolArgumentException("env var '$key' contains a NUL character")
        text
    }
}

/** Tools to launch a game with one-off overrides, stop it, and check what's running. */
fun Server.registerLaunchTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "launch_game",
        title = "Launch game",
        description = "Launches an installed game with one-off overrides that are NOT saved to its " +
            "container: extra env vars (override the container's and the app's), exec args " +
            "(replace the container's for this run) and WINEDEBUG channels. Output is written to " +
            "wine_debug.log (read_wine_log) unless captureLog is false. Returns immediately; poll " +
            "get_game_status. GameNative must be open in the foreground on the device and no game " +
            "may be running.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("appId", "string", "Game app id, e.g. STEAM_123 (see list_installed_games).")
                putJsonObject("env") {
                    put("type", "object")
                    putJsonObject("additionalProperties") { put("type", "string") }
                    put("description", "Extra environment variables for this launch, e.g. {\"DXVK_HUD\": \"fps\"}.")
                }
                prop("execArgs", "string", "Command-line arguments for the game exe; replaces the container's for this run.")
                prop("wineDebug", "string", "WINEDEBUG value for this run, e.g. \"+seh,+loaddll\" or \"warn+all\".")
                prop("captureLog", "boolean", "Write Wine/Box64 output to wine_debug.log (default true).")
            },
            required = listOf("appId"),
        ),
        toolAnnotations = launchAnnotations,
    ) { request ->
        runTool("launch_game") {
            val appId = request.stringArg("appId")?.takeIf { it.isNotBlank() }
                ?: throw ToolArgumentException("appId is required")
            val env = envArg(request.params.arguments)
            val execArgs = request.stringArg("execArgs")?.takeIf { it.isNotEmpty() }
            val wineDebug = request.stringArg("wineDebug")?.takeIf { it.isNotBlank() }
            if (wineDebug != null && ('\u0000' in wineDebug || wineDebug.any(Char::isWhitespace))) {
                throw ToolArgumentException("'wineDebug' must not contain whitespace")
            }
            val captureLog = request.boolArg("captureLog") ?: true

            if (sessionRunning()) {
                return@runTool toolError("A game is already running (${McpLaunchSession.launchedAppId ?: "unknown"}). Call stop_game first.")
            }
            if (!PluviaApp.isActivityInForeground) {
                return@runTool toolError("GameNative is not in the foreground. Open it on the device, then retry (Android blocks launching from the background).")
            }
            val installed = ContainerStorageManager.listInstalledGames(appContext)
            if (installed.none { it.appId == appId }) {
                return@runTool toolError("'$appId' is not an installed game (see list_installed_games)")
            }

            McpLaunchSession.request(McpLaunchSession.Request(appId, env, wineDebug, captureLog))
            Timber.tag(TAG).i("launch_game %s: env keys=%s, execArgs set=%s, wineDebug=%s", appId, env.keys, execArgs != null, wineDebug)
            withContext(Dispatchers.Main) {
                PluviaApp.events.emit(AndroidEvent.ExternalGameLaunch(appId, execArgs))
            }
            buildJsonObject {
                put("launching", appId)
                put(
                    "note",
                    "Launch requested. The app may still show sign-in, download or sync dialogs on the " +
                        "device. Poll get_game_status; the overrides expire if the game hasn't started within 5 minutes.",
                )
            }
        }
    }

    addTool(
        name = "stop_game",
        title = "Stop game",
        description = "Exits the running game as if \"Exit game\" was chosen in the in-game menu. " +
            "With force=true, first SIGKILLs all Wine processes (for a hung game).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("force", "boolean", "Kill all Wine processes immediately instead of a clean exit (default false).")
            },
        ),
        toolAnnotations = stopAnnotations,
    ) { request ->
        runTool("stop_game") {
            if (!sessionRunning()) return@runTool toolError("No game is running")
            // Read before the exit starts: exiting clears it.
            val appId = McpLaunchSession.launchedAppId
            val force = request.boolArg("force") ?: false
            if (force) {
                Timber.tag(TAG).w("stop_game: force-killing all Wine processes")
                ProcessHelper.killAllWineProcesses()
            }
            withContext(Dispatchers.Main) {
                PluviaApp.events.emit(AndroidEvent.ExitGameRequested(if (force) "mcp_force_stop" else "mcp_stop"))
            }
            buildJsonObject {
                put("stopping", appId)
                put("force", force)
                put("note", "Exit requested; poll get_game_status until running is false.")
            }
        }
    }

    addTool(
        name = "get_game_status",
        title = "Get game status",
        description = "Reports whether a game session is running, which game (when known), whether " +
            "it was started with launch_game, and any launch_game request still waiting to start.",
        toolAnnotations = readOnly,
    ) {
        runTool("get_game_status") {
            val mcpAppId = McpLaunchSession.launchedAppId
            buildJsonObject {
                put("running", sessionRunning())
                put("appId", mcpAppId)
                put("steamAppId", ActiveGameRegistry.get()?.appId)
                put("launchedViaMcp", mcpAppId != null && sessionRunning())
                put("pendingLaunch", McpLaunchSession.pendingAppId())
                put("appInForeground", PluviaApp.isActivityInForeground)
            }
        }
    }
}
