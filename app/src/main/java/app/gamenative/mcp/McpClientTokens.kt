package app.gamenative.mcp

import app.gamenative.PrefManager
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import timber.log.Timber

/** One saved client: only the token's hash is kept, never the token. */
@Serializable
internal data class McpTokenEntry(val hash: String, val client: String, val issuedAt: Long)

internal const val MAX_MCP_TOKENS = 32
private const val TOKEN_PREFIX = "gn_"
private val tokenJson = Json { ignoreUnknownKeys = true }
private val entriesSerializer = ListSerializer(McpTokenEntry.serializer())

/** Lowercase hex SHA-256 of [token]. */
internal fun hashMcpToken(token: String): String =
    MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** [entries] plus [entry], dropping the oldest past [MAX_MCP_TOKENS]. */
internal fun addMcpToken(entries: List<McpTokenEntry>, entry: McpTokenEntry): List<McpTokenEntry> =
    (entries + entry).sortedBy { it.issuedAt }.takeLast(MAX_MCP_TOKENS)

/** Whether [token] matches a saved entry; blank or missing tokens never do. */
internal fun mcpTokenMatches(entries: List<McpTokenEntry>, token: String?): Boolean {
    if (token.isNullOrBlank()) return false
    val hash = hashMcpToken(token.trim())
    return entries.any { it.hash == hash }
}

internal fun encodeMcpTokens(entries: List<McpTokenEntry>): String = tokenJson.encodeToString(entriesSerializer, entries)

internal fun decodeMcpTokens(raw: String): List<McpTokenEntry> =
    if (raw.isBlank()) emptyList() else runCatching { tokenJson.decodeFromString(entriesSerializer, raw) }
        .onFailure { Timber.tag("McpClientTokens").w(it, "Unreadable token list; treating as empty") }
        .getOrDefault(emptyList())

/**
 * Long-lived tokens for MCP clients that were approved on the device. Approving a connection
 * issues one; a later connection that sends `Authorization: Bearer <token>` skips the prompt.
 * Only hashes are stored (PrefManager.mcpClientTokens). Cleared from Settings → MCP client tokens.
 */
object McpClientTokens {
    private val random = SecureRandom()
    private val lock = Any()

    /** Creates and saves a token for [client] (a label for logs/settings); returns it, the only time it's visible. */
    fun issue(client: String): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        val token = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        synchronized(lock) {
            val entries = decodeMcpTokens(PrefManager.mcpClientTokens)
            PrefManager.mcpClientTokens = encodeMcpTokens(
                addMcpToken(entries, McpTokenEntry(hashMcpToken(token), client.take(200), System.currentTimeMillis())),
            )
        }
        return token
    }

    fun isValid(token: String?): Boolean = mcpTokenMatches(decodeMcpTokens(PrefManager.mcpClientTokens), token)

    fun count(): Int = decodeMcpTokens(PrefManager.mcpClientTokens).size

    fun clearAll() {
        synchronized(lock) { PrefManager.mcpClientTokens = "" }
    }
}
