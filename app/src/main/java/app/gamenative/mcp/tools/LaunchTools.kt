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
import org.json.JSONObject
import timber.log.Timber

private const val TAG = "McpLaunchTools"
private val ENV_KEY = Regex("[A-Za-z_][A-Za-z0-9_]*")

private val launchAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false)
private val stopAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

/**
 * Settings launch_game can replace for one launch. All of them are read again on every launch, so
 * nothing of them stays behind. Left out: the Proton version and other settings that change what's
 * in the container, and envVars and execArgs, which have their own arguments.
 */
private val LAUNCH_CONFIG_KEYS = listOf(
    "screenSize",
    "graphicsDriver",
    "graphicsDriverVersion",
    "graphicsDriverConfig",
    "rendererPresentMode",
    "displayRendererMode",
    "useDRI3",
    "dxwrapper",
    "dxwrapperConfig",
    "emulator",
    "fexcoreVersion",
    "fexcorePreset",
    "box64Version",
    "box64Preset",
    "audioDriver",
    "pulseaudioLowLatency",
    "gnaudioLowLatency",
    "cpuList",
    "cpuListWoW64",
    "startupSelection",
    "inputType",
    "dinputMapperType",
    "sdlControllerAPI",
    "showFPS",
)

/** Left out of the saved config while they're empty. */
private val OPTIONAL_CONFIG_KEYS = setOf("graphicsDriverConfig", "dxwrapperConfig")

/** The requested one-off settings that differ from the [saved] config, with the types the config needs. */
internal fun launchConfig(requested: JsonObject, saved: JsonObject): JsonObject {
    val changes = requested.mapValues { (key, value) ->
        if (key !in LAUNCH_CONFIG_KEYS) {
            throw ToolArgumentException("'$key' can't be changed for one launch. Possible: ${LAUNCH_CONFIG_KEYS.joinToString()}")
        }
        val current = saved[key]
            ?: JsonPrimitive("").takeIf { key in OPTIONAL_CONFIG_KEYS }
            ?: throw ToolArgumentException("'$key' is not in this container's config (see get_container_config)")
        coerceToType(key, current, value)
    }
    return JsonObject(changes.filter { (key, value) -> saved[key] != value })
}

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
            "(replace the container's for this run), container settings such as the driver, DXVK version, " +
            "resolution or emulator (config), and WINEDEBUG channels. Once they work, save_launch_config " +
            "keeps them. Output is written to wine_debug.log (read_wine_log) unless captureLog is false. Returns immediately; poll " +
            "get_game_status. GameNative must be open in the foreground on the device and no game " +
            "may be running. An archived game is unarchived first, which needs internet and takes longer.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("appId", "string", "Game app id, e.g. STEAM_123 (see list_installed_games).")
                putJsonObject("env") {
                    put("type", "object")
                    putJsonObject("additionalProperties") { put("type", "string") }
                    put("description", "Extra environment variables for this launch, e.g. {\"DXVK_HUD\": \"fps\"}.")
                }
                prop("execArgs", "string", "Command-line arguments for the game exe; replaces the container's for this run.")
                putJsonObject("config") {
                    put("type", "object")
                    put(
                        "description",
                        "Container settings to use for this launch instead of the saved ones, with the keys and " +
                            "complete values get_container_config shows, e.g. {\"screenSize\": \"640x480\", " +
                            "\"emulator\": \"Box64\"}. Possible keys: ${LAUNCH_CONFIG_KEYS.joinToString()}. Changes " +
                            "made to these in the in-game menus aren't saved either. Pick versions from " +
                            "list_installed_components; the app may download others before launching.",
                    )
                }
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

            var savedConfig = JsonObject(emptyMap())
            var config = JsonObject(emptyMap())
            request.params.arguments?.get("config")?.takeUnless { it is JsonNull }?.let { value ->
                val requested = value as? JsonObject ?: throw ToolArgumentException("'config' must be an object of key: value")
                // The file, not the container: that has the last request's settings while it's pending.
                savedConfig = readConfig(findContainer(appContext, appId).configFile)
                config = launchConfig(requested, savedConfig)
            }

            McpLaunchSession.request(
                McpLaunchSession.Request(
                    appId,
                    env,
                    wineDebug,
                    captureLog,
                    config = config.takeIf { it.isNotEmpty() }?.let { JSONObject(it.toString()) },
                    execArgs = execArgs,
                ),
            )
            Timber.tag(TAG).i(
                "launch_game %s: env keys=%s, execArgs set=%s, wineDebug=%s, config=%s",
                appId, env.keys, execArgs != null, wineDebug, config,
            )
            withContext(Dispatchers.Main) {
                PluviaApp.events.emit(AndroidEvent.ExternalGameLaunch(appId, execArgs))
            }
            buildJsonObject {
                put("launching", appId)
                if (config.isNotEmpty()) {
                    putJsonObject("configForThisLaunch") {
                        config.forEach { (key, value) ->
                            putJsonObject(key) {
                                put("saved", savedConfig[key] ?: JsonNull)
                                put("thisLaunch", value)
                            }
                        }
                    }
                }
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
