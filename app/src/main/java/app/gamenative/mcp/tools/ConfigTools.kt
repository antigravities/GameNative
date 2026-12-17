package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.mcp.McpApprovals
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.LocaleHelper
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

private fun readConfig(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

private fun JsonElement.display(): String {
    val text = if (this is JsonPrimitive && isString) content else toString()
    return if (text.length > PROMPT_VALUE_CHARS) text.take(PROMPT_VALUE_CHARS) + "… (${text.length} chars)" else text
}

/**
 * Coerces [requested] to the JSON type of [current] where that is unambiguous (e.g. 1 -> "1" for a
 * string key, "true" -> true for a boolean key). Throws if the types can't match: a key of the
 * wrong type would fail or be dropped when the container is loaded.
 */
private fun coerceToType(key: String, current: JsonElement, requested: JsonElement): JsonElement {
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

/** Tool that changes one container setting after the user confirms it on the device. */
fun Server.registerConfigTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "set_container_config",
        title = "Set container config value",
        description = "Changes one top-level key of a container's config (as shown by " +
            "get_container_config), e.g. envVars, screenSize, dxwrapperConfig, box64Version. The " +
            "user is shown the value before and after the change on the device and must tap Allow " +
            "within 60 s, or the change is not made. The value must match the key's existing JSON " +
            "type. Only existing keys can be set. Refused while a game is running. Returns the " +
            "value actually saved, which the app may normalize.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("key", "string", "Top-level config key, e.g. envVars.")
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
            if (key in LOCKED_KEYS) throw ToolArgumentException("'$key' can't be changed")

            if (PluviaApp.xEnvironment != null) {
                return@runTool toolError("A game is running; stop it first so the change isn't overwritten.")
            }
            val container = ContainerManager(appContext).getContainerById(containerId)
                ?: return@runTool toolError("No container with id '$containerId'")
            val configFile = container.configFile
            val before = readConfig(configFile)
            val current = before[key]
                ?: return@runTool toolError("'$key' is not in this container's config (see get_container_config)")
            val newValue = coerceToType(key, current, requested)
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
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_config_change_title, key),
                text = localized.getString(
                    R.string.mcp_config_change_text,
                    "$gameName ($containerId)",
                    current.display(),
                    newValue.display(),
                ),
                what = "set $containerId.$key",
            )
            if (!approved) return@runTool toolError("The change was denied on the device (or not answered within 60 s). Nothing was changed.")

            // The file may have changed while the prompt was open; only apply over what was shown.
            val latest = readConfig(configFile)
            if (latest[key] != current) {
                return@runTool toolError("'$key' changed on the device while waiting for approval; nothing was changed. Read it again and retry.")
            }
            val updated = JsonObject(latest + (key to newValue))
            container.loadData(JSONObject(updated.toString()))
            if (!container.saveDataChecked()) return@runTool toolError("Saving the container config failed; see read_logcat.")

            val saved = readConfig(configFile)[key] ?: JsonNull
            Timber.tag(TAG).i("set_container_config %s.%s applied (normalized=%s)", containerId, key, saved != newValue)
            buildJsonObject {
                put("containerId", containerId)
                put("key", key)
                put("changed", true)
                put("before", current)
                put("requested", newValue)
                put("after", saved)
                put("normalized", saved != newValue)
            }
        }
    }
}
