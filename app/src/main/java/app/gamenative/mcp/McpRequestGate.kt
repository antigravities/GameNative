package app.gamenative.mcp

import io.ktor.http.HttpMethod

/**
 * Decides what happens to an incoming request before Ktor routes it.
 *
 * Works on the **raw** request path and accepts only the exact canonical spellings. Ktor's router
 * matches on a normalized path (it decodes `%77` and drops the empty segment in `//`), so a gate
 * that compared normalized paths, or let unknown spellings through to routing, could be bypassed:
 * `//ws` and `/%77s` both reached the `/ws` handler without approval. Anything that isn't spelled
 * exactly right is rejected before routing ever sees it.
 */
object McpRequestGate {
    enum class Decision {
        /** Answer 404 before routing; never prompt (a LAN scanner mustn't spam the device). */
        REJECT,

        /** Opens a new MCP session: needs the user's approval on the device. */
        PROMPT,

        /** Can't open a session (e.g. POST to an existing SSE session); let routing handle it. */
        PASS,
    }

    /**
     * [hasSessionHeader]: the request carries `mcp-session-id`, so on /mcp it can only reach a
     * Streamable HTTP session that already exists (and was approved when it was opened).
     */
    fun decide(rawPath: String, method: HttpMethod, hasSessionHeader: Boolean = false): Decision = when (rawPath) {
        McpServerService.WS_PATH -> Decision.PROMPT
        McpServerService.SSE_PATH -> if (method == HttpMethod.Get) Decision.PROMPT else Decision.PASS
        // Only a POST without a session id can open a session (initialize); GET/DELETE without
        // one just get 405/400 from the route, without bothering the user.
        McpServerService.MCP_PATH -> if (method == HttpMethod.Post && !hasSessionHeader) Decision.PROMPT else Decision.PASS
        else -> Decision.REJECT
    }
}
