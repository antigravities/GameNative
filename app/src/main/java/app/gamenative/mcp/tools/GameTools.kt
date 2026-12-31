package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.ui.util.ContainerConfigTransfer
import app.gamenative.utils.ContainerStorageManager
import app.gamenative.utils.ContainerUtils
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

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
            "extraData, etc.) plus its root directory. Settings the file doesn't have yet are included " +
            "with the value the app uses for them.",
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
            val config = runCatching { readFullConfig(container) }.getOrElse {
                return@runTool toolError("Container '$containerId' config is not valid JSON: ${it.message}")
            }
            buildJsonObject {
                put("containerId", containerId)
                put("rootDir", container.rootDir.absolutePath)
                put("config", config)
            }
        }
    }

    addTool(
        name = "export_container_config",
        title = "Export container config",
        description = "Returns a container's config exactly as the app's Export config button " +
            "writes it (for HTML5 games wrapped as {wine, html5}). Save `config` as a .json file " +
            "and load it on any device with the game's Import config button. Use " +
            "get_container_config to inspect the raw .container file instead.",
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
        runTool("export_container_config") {
            // Look the id up among known containers; never create one or build a path from client input.
            val container = ContainerManager(appContext).getContainerById(containerId)
                ?: return@runTool toolError("No container with id '$containerId'")
            // The container id is the app id (ContainerUtils.getContainerId is the identity).
            val exported = Json.parseToJsonElement(ContainerConfigTransfer.buildExportJson(container, containerId))
            val isHtml5 = container.containerVariant.equals(Container.CONTAINER_VARIANT_HTML5, ignoreCase = true)
            buildJsonObject {
                put("containerId", containerId)
                put("variant", if (isHtml5) "html5" else "wine")
                put("fileName", "$containerId.json")
                put("config", exported)
            }
        }
    }
}
