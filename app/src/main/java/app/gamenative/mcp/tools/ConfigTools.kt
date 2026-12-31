package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.mcp.McpApprovals
import app.gamenative.mcp.McpLaunchSession
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.LocaleHelper
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.json.JSONObject
import timber.log.Timber

private const val TAG = "McpConfigTools"
private const val PROMPT_VALUE_CHARS = 600
private val LOCKED_KEYS = setOf("id")

private val writeAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

internal fun readConfig(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

/**
 * [container]'s config file plus the settings it doesn't have yet, with the values the app uses for them. A setting
 * that came with an app update is only written to the file the next time the container is saved.
 */
internal fun readFullConfig(container: Container): JsonObject {
    val saved = readConfig(container.configFile)
    val all = Json.parseToJsonElement(container.saveJson).jsonObject
    return JsonObject(saved + all.filterKeys { it !in saved })
}

private fun JsonElement.display(): String {
    val text = if (this is JsonPrimitive && isString) content else toString()
    return if (text.length > PROMPT_VALUE_CHARS) text.take(PROMPT_VALUE_CHARS) + "… (${text.length} chars)" else text
}

/**
 * Coerces [requested] to the JSON type of [current] where that is unambiguous (e.g. 1 -> "1" for a
 * string key, "true" -> true for a boolean key). Throws if the types can't match: a key of the
 * wrong type would fail or be dropped when the container is loaded.
 */
internal fun coerceToType(key: String, current: JsonElement, requested: JsonElement): JsonElement {
    fun mismatch(): Nothing = throw ToolArgumentException(
        "'$key' holds ${current.kindName()}; got ${requested.kindName()}",
    )
    return when {
        current is JsonPrimitive && current.isString ->
            if (requested is JsonPrimitive && requested !is JsonNull) JsonPrimitive(requested.content) else mismatch()
        current is JsonPrimitive && current.booleanOrNull != null ->
            (requested as? JsonPrimitive)?.takeUnless { it is JsonNull }?.booleanOrNull?.let(::JsonPrimitive) ?: mismatch()
        current is JsonPrimitive && current.doubleOrNull != null -> {
            val number = (requested as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                ?.let { it.toLongOrNull() ?: it.toDoubleOrNull() } ?: mismatch()
            JsonPrimitive(number)
        }
        current is JsonObject -> requested as? JsonObject ?: mismatch()
        current is JsonArray -> requested as? JsonArray ?: mismatch()
        else -> mismatch()
    }
}

private fun JsonElement.kindName(): String = when {
    this is JsonNull -> "null"
    this is JsonObject -> "an object"
    this is JsonArray -> "an array"
    this is JsonPrimitive && isString -> "a string"
    this is JsonPrimitive && booleanOrNull != null -> "a boolean"
    else -> "a number"
}

/**
 * Splits [key] into a path. A key that names a top-level entry as a whole is one segment, so
 * top-level keys containing a dot still work; otherwise it's split on dots.
 */
private fun parsePath(config: JsonObject, key: String): List<String> {
    if (key in config) return listOf(key)
    val path = key.split('.')
    if (path.any { it.isBlank() }) throw ToolArgumentException("'$key' has an empty path segment")
    return path
}

/** The value at [path], or null if its last key is missing. Throws if a parent isn't an object. */
private fun JsonObject.at(path: List<String>): JsonElement? {
    var node: JsonObject = this
    path.dropLast(1).forEachIndexed { i, segment ->
        val prefix = path.take(i + 1).joinToString(".")
        node = when (val child = node[segment]) {
            null -> throw ToolArgumentException("'$prefix' is not in this container's config (see get_container_config)")
            is JsonObject -> child
            else -> throw ToolArgumentException("'$prefix' is not an object")
        }
    }
    return node[path.last()]
}

/** A copy with the value at [path] replaced or added; every parent must already be an object. */
private fun JsonObject.withValueAt(path: List<String>, value: JsonElement): JsonObject {
    val head = path.first()
    if (path.size == 1) return JsonObject(this + (head to value))
    val child = this[head] as? JsonObject
        ?: throw ToolArgumentException("'$head' is not an object")
    return JsonObject(this + (head to child.withValueAt(path.drop(1), value)))
}

/** Tools that change container settings after the user confirms it on the device. */
fun Server.registerConfigTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "set_container_config",
        title = "Set container config value",
        description = "Changes one setting of a container's config (as shown by " +
            "get_container_config): a top-level key such as envVars, screenSize, dxwrapperConfig or " +
            "box64Version, or a dotted path into a nested object such as " +
            "extraData.fpsLimiterEnabled. The user is shown the value before and after the change " +
            "on the device and must tap Allow within 60 s, or the change is not made. An existing " +
            "value's JSON type must be kept. A missing last key under an existing object is added " +
            "(added: true); anything else must already exist. Refused while a game is running. " +
            "Returns the value actually saved, which the app may normalize.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop(
                    "key",
                    "string",
                    "Top-level key or dotted path into a nested object, e.g. envVars or " +
                        "extraData.fpsLimiterEnabled.",
                )
                putJsonObject("value") {
                    put("description", "New value: a string, number, boolean or object, matching the key's current type.")
                }
            },
            required = listOf("containerId", "key", "value"),
        ),
        toolAnnotations = writeAnnotations,
    ) { request ->
        runTool("set_container_config") {
            val containerId = request.stringArg("containerId")?.takeIf { it.isNotBlank() }
                ?: throw ToolArgumentException("containerId is required")
            val key = request.stringArg("key")?.takeIf { it.isNotBlank() }
                ?: throw ToolArgumentException("key is required")
            val requested = request.params.arguments?.get("value")
                ?: throw ToolArgumentException("value is required")
            if (PluviaApp.xEnvironment != null) {
                return@runTool toolError("A game is running; stop it first so the change isn't overwritten.")
            }
            val container = ContainerManager(appContext).getContainerById(containerId)
                ?: return@runTool toolError("No container with id '$containerId'")
            val configFile = container.configFile
            val before = readFullConfig(container)
            val path = parsePath(before, key)
            if (path.first() in LOCKED_KEYS) throw ToolArgumentException("'${path.first()}' can't be changed")
            if (path.first() !in before) {
                return@runTool toolError("'${path.first()}' is not in this container's config (see get_container_config)")
            }
            // null: the last key is new; at() has already checked that its parent is an object.
            val current = before.at(path)
            val newValue = when {
                current != null -> coerceToType(key, current, requested)
                requested is JsonNull -> throw ToolArgumentException("value can't be null")
                else -> requested
            }
            if (newValue == current) {
                return@runTool buildJsonObject {
                    put("containerId", containerId)
                    put("key", key)
                    put("changed", false)
                    put("value", current)
                }
            }

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val gameName = ContainerUtils.resolveGameName(containerId)
            val notSet = localized.getString(R.string.mcp_config_value_not_set)
            // Of a long list such as dxwrapperConfig, only what's different: twice the whole list doesn't fit.
            val parts = if (current is JsonPrimitive && newValue is JsonPrimitive) {
                changedParts(key, current.content, newValue.content)
            } else {
                null
            }
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_config_change_title, key),
                text = localized.getString(
                    R.string.mcp_config_change_text,
                    "$gameName ($containerId)",
                    parts?.joinToString { "${it.name}=${it.before ?: notSet}" } ?: current?.display() ?: notSet,
                    parts?.joinToString { "${it.name}=${it.after ?: notSet}" } ?: newValue.display(),
                ),
                what = "set $containerId.$key",
                canAllowAll = true,
            )
            if (!approved) return@runTool toolError("The change was denied on the device (or not answered within 60 s). Nothing was changed.")

            // The file may have changed while the prompt was open; only apply over what was shown.
            val latest = readFullConfig(container)
            val latestValue = runCatching { latest.at(path) }.getOrElse {
                return@runTool toolError("'$key' changed on the device while waiting for approval; nothing was changed. Read it again and retry.")
            }
            if (latestValue != current) {
                return@runTool toolError("'$key' changed on the device while waiting for approval; nothing was changed. Read it again and retry.")
            }
            val updated = latest.withValueAt(path, newValue)
            container.loadData(JSONObject(updated.toString()))
            if (!container.saveDataChecked()) return@runTool toolError("Saving the container config failed; see read_logcat.")

            val saved = runCatching { readConfig(configFile).at(path) }.getOrNull() ?: JsonNull
            Timber.tag(TAG).i("set_container_config %s.%s applied (normalized=%s)", containerId, key, saved != newValue)
            buildJsonObject {
                put("containerId", containerId)
                put("key", key)
                put("changed", true)
                put("added", current == null)
                put("before", current ?: JsonNull)
                put("requested", newValue)
                put("after", saved)
                put("normalized", saved != newValue)
            }
        }
    }

    addTool(
        name = "save_launch_config",
        title = "Save launch config",
        description = "Saves the one-off settings of the last launch_game launch to the game's container, so it always " +
            "starts with them: its config, env vars (added to the container's) and execArgs, all behind one prompt. " +
            "wineDebug is never saved. Name anything that was only for testing in leaveOut, e.g. DXVK_HUD. " +
            "The user is shown the new values on the device and must tap Allow within 60 s, or nothing is saved. " +
            "The list has to fit in the prompt (about $MAX_PROMPT_ROWS rows of $PROMPT_ROW_CHARS characters); a longer one is refused, " +
            "so save it in several calls with different leaveOut. Stop the game first. Only the last launch " +
            "is remembered, and only until GameNative closes.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("appId", "string", "The game that was launched, e.g. STEAM_123.")
                prop("leaveOut", "array", "Config keys, env var names or \"execArgs\" from the launch that shouldn't be saved.") {
                    putJsonObject("items") { put("type", "string") }
                }
            },
            required = listOf("appId"),
        ),
        toolAnnotations = writeAnnotations,
    ) { request ->
        runTool("save_launch_config") {
            val appId = request.stringArg("appId")?.takeIf { it.isNotBlank() } ?: throw ToolArgumentException("appId is required")
            val leaveOut = request.stringListArg("leaveOut").orEmpty().toSet()
            val launch = McpLaunchSession.lastLaunch
                ?: return@runTool toolError("Nothing was launched with launch_game since GameNative was opened")
            if (launch.appId != appId) return@runTool toolError("The last launch_game launch was ${launch.appId}, not '$appId'")
            // While a launch's settings are in effect, the container would go back to its saved ones when it's written.
            fun busy(): String? = when {
                PluviaApp.xEnvironment != null -> "A game is running; stop it first so the change isn't overwritten."
                McpLaunchSession.configOverrides(appId) != null -> "The launch hasn't fully ended yet; retry in a few seconds."
                else -> null
            }
            busy()?.let { return@runTool toolError(it) }

            val launchConfig = launch.config?.let { Json.parseToJsonElement(it.toString()).jsonObject } ?: JsonObject(emptyMap())
            val configFile = findContainer(appContext, appId).configFile
            val saved = readConfig(configFile)
            val changes = launchChanges(saved, launchConfig, launch.env, launch.execArgs, leaveOut)
            if (changes.isEmpty()) {
                return@runTool buildJsonObject {
                    put("containerId", appId)
                    put("changed", false)
                }
            }

            val lines = configPromptLines(saved, changes)
            val rows = promptRows(lines)
            if (rows > MAX_PROMPT_ROWS) {
                return@runTool toolError(
                    "Too much for one prompt: the list would take about $rows rows on the device and $MAX_PROMPT_ROWS fit. " +
                        "Nothing was saved. Save it in several calls, with a part of it in leaveOut each time:\n" + lines.joinToString("\n"),
                )
            }
            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_save_launch_title, ContainerUtils.resolveGameName(appId)),
                text = lines.joinToString("\n"),
                what = "save launch config of $appId",
                canAllowAll = true,
            )
            if (!approved) return@runTool toolError("Saving was denied on the device (or not answered within 60 s). Nothing was saved.")

            // A game may have started, or the config changed, while the prompt was open.
            busy()?.let { return@runTool toolError("$it Nothing was saved.") }
            val latest = readConfig(configFile)
            if (changes.keys.any { latest[it] != saved[it] }) {
                return@runTool toolError("The config changed on the device while waiting for approval; nothing was saved. Read it again and retry.")
            }
            val container = findContainer(appContext, appId)
            container.loadData(JSONObject(JsonObject(latest + changes).toString()))
            if (!container.saveDataChecked()) return@runTool toolError("Saving the container config failed; see read_logcat.")

            val after = readConfig(configFile)
            Timber.tag(TAG).i("save_launch_config %s: %s", appId, changes.keys)
            buildJsonObject {
                put("containerId", appId)
                put("changed", true)
                putJsonObject("changes") {
                    changes.forEach { (key, value) ->
                        putJsonObject(key) {
                            put("before", saved[key] ?: JsonNull)
                            put("after", after[key] ?: JsonNull)
                            // The app may adjust a value when it saves it.
                            if (after[key] != value) put("requested", value)
                        }
                    }
                }
            }
        }
    }
}
