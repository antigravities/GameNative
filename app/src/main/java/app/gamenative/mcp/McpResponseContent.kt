package app.gamenative.mcp

import io.ktor.http.ContentType
import io.ktor.http.content.NullBody
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.serialization.builtins.ListSerializer

/**
 * Renders the bodies kotlin-sdk's StreamableHttpServerTransport responds with. It calls
 * `respond(JSONRPCMessage)`, `respond(List<JSONRPCMessage>)` and `respondNullable(status, null)`
 * and expects ContentNegotiation to serialize them. We don't install that, and Ktor turns any
 * non-[OutgoingContent] body into an empty 406, so /mcp renders these three itself.
 * Anything else returns null and goes through Ktor's normal handling.
 */
internal fun mcpResponseContent(body: Any): OutgoingContent? = when {
    body is JSONRPCMessage ->
        TextContent(McpJson.encodeToString(JSONRPCMessage.serializer(), body), ContentType.Application.Json)
    body is List<*> && body.isNotEmpty() && body.all { it is JSONRPCMessage } -> {
        @Suppress("UNCHECKED_CAST")
        val messages = body as List<JSONRPCMessage>
        TextContent(McpJson.encodeToString(ListSerializer(JSONRPCMessage.serializer()), messages), ContentType.Application.Json)
    }
    // respondNullable(status, null): empty body, the status already set (202 / 200) stays.
    body === NullBody -> object : OutgoingContent.NoContent() {}
    else -> null
}
