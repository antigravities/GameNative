package app.gamenative.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

private const val TAG = "McpTools"
private val prettyJson = Json { prettyPrint = true }

/** Annotations for tools that only read device state. */
internal val readOnly = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)

/** Runs [block] on IO; a JsonElement becomes a text result, a CallToolResult passes through, failures become isError. */
internal suspend fun runTool(name: String, block: suspend () -> Any): CallToolResult = try {
    when (val result = withContext(Dispatchers.IO) { block() }) {
        is CallToolResult -> result
        is JsonElement -> CallToolResult(content = listOf(TextContent(prettyJson.encodeToString(JsonElement.serializer(), result))))
        else -> toolError("Unexpected result type from $name")
    }
} catch (e: CancellationException) {
    throw e
} catch (e: ToolArgumentException) {
    toolError(e.message ?: "Invalid arguments")
} catch (e: Exception) {
    Timber.tag(TAG).w(e, "Tool %s failed", name)
    toolError("$name failed: ${e.message ?: e.javaClass.simpleName}")
}

internal fun toolError(message: String) = CallToolResult(content = listOf(TextContent(message)), isError = true)

/** Thrown for bad client arguments; [runTool] reports the message as an isError result. */
internal class ToolArgumentException(message: String) : IllegalArgumentException(message)

internal fun CallToolRequest.stringArg(name: String): String? =
    (params.arguments?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun CallToolRequest.longArg(name: String): Long? {
    val value = params.arguments?.get(name) ?: return null
    if (value is JsonNull) return null
    return (value as? JsonPrimitive)?.longOrNull
        ?: throw ToolArgumentException("'$name' must be an integer")
}

internal fun CallToolRequest.boolArg(name: String): Boolean? {
    val value = params.arguments?.get(name) ?: return null
    if (value is JsonNull) return null
    return (value as? JsonPrimitive)?.booleanOrNull
        ?: throw ToolArgumentException("'$name' must be a boolean")
}

internal fun CallToolRequest.stringListArg(name: String): List<String>? {
    val value = params.arguments?.get(name) ?: return null
    if (value is JsonNull) return null
    val array = value as? JsonArray ?: throw ToolArgumentException("'$name' must be an array of strings")
    return array.map {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
            ?: throw ToolArgumentException("'$name' must be an array of strings")
    }
}

/** JSON-schema property builders for [io.modelcontextprotocol.kotlin.sdk.types.ToolSchema]. */
internal fun JsonObjectBuilder.prop(name: String, type: String, description: String, extra: JsonObjectBuilder.() -> Unit = {}) {
    putJsonObject(name) {
        put("type", type)
        put("description", description)
        extra()
    }
}
