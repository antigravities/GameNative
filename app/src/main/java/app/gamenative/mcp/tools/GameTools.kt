package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.utils.ContainerStorageManager
import app.gamenative.utils.ContainerUtils
import com.winlator.container.ContainerManager
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

private const val TAG = "McpGameTools"
private val prettyJson = Json { prettyPrint = true }
private val readOnly = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)

/** Read-only tools over installed games and their Wine containers. */
fun Server.registerGameTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "list_installed_games",
        title = "List installed games",
        description = "Lists every installed game across all stores (Steam, GOG, Epic, Amazon, EA, " +
            "Ubisoft, custom). Each entry has appId (e.g. STEAM_123), source, numeric gameId, name, " +
            "installPath, and containerId (null if the game has no container yet, i.e. never " +
            "launched or configured). Pass containerId to get_container_config.",
        toolAnnotations = readOnly,
    ) {
        runTool("list_installed_games") {
            val games = ContainerStorageManager.listInstalledGames(appContext)
            val containers = ContainerManager(appContext)
            buildJsonArray {
                games.sortedBy { it.displayName.lowercase() }.forEach { game ->
                    add(
                        buildJsonObject {
                            put("appId", game.appId)
                            put("source", game.gameSource.name)
                            put("gameId", runCatching { ContainerUtils.extractGameIdFromContainerId(game.appId) }.getOrNull())
                            put("name", game.displayName)
                            put("installPath", game.installPath)
                            val containerId = ContainerUtils.getContainerId(game.appId)
                            put("containerId", if (containers.hasContainer(containerId)) JsonPrimitive(containerId) else JsonNull)
                        },
                    )
                }
            }
        }
    }

    addTool(
        name = "get_container_config",
        title = "Get container config",
        description = "Returns the full configuration of one Wine container: the parsed contents of " +
            "its .container file (graphics driver, DXVK/VKD3D, Box64, env vars, screen size, " +
            "extraData, etc.) plus its root directory.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("containerId") {
                    put("type", "string")
                    put("description", "Container id, e.g. STEAM_123 (see list_installed_games).")
                }
            },
            required = listOf("containerId"),
        ),
        toolAnnotations = readOnly,
    ) { request ->
        val containerId = request.params.arguments?.get("containerId")?.jsonPrimitive?.contentOrNull
        if (containerId.isNullOrBlank()) return@addTool toolError("containerId is required")
        runTool("get_container_config") {
            // Look the id up among known containers; never build a path from client input.
            val container = ContainerManager(appContext).getContainerById(containerId)
                ?: return@runTool toolError("No container with id '$containerId'")
            val configFile = container.configFile
            if (!configFile.isFile) return@runTool toolError("Container '$containerId' has no .container file")
            val config = runCatching { Json.parseToJsonElement(configFile.readText()) }.getOrElse {
                return@runTool toolError("Container '$containerId' config is not valid JSON: ${it.message}")
            }
            buildJsonObject {
                put("containerId", containerId)
                put("rootDir", container.rootDir.absolutePath)
                put("config", config)
            }
        }
    }
}

/** Runs [block] on IO; a JsonElement becomes a text result, a CallToolResult passes through, failures become isError. */
private suspend fun runTool(name: String, block: suspend () -> Any): CallToolResult = try {
    when (val result = withContext(Dispatchers.IO) { block() }) {
        is CallToolResult -> result
        is JsonElement -> CallToolResult(content = listOf(TextContent(prettyJson.encodeToString(JsonElement.serializer(), result))))
        else -> toolError("Unexpected result type from $name")
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Timber.tag(TAG).w(e, "Tool %s failed", name)
    toolError("$name failed: ${e.message ?: e.javaClass.simpleName}")
}

private fun toolError(message: String) = CallToolResult(content = listOf(TextContent(message)), isError = true)
