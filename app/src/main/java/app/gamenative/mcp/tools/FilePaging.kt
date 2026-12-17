package app.gamenative.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DEFAULT_PAGE_BYTES = 64 * 1024L
internal const val MAX_PAGE_BYTES = 512 * 1024L

internal enum class PageEncoding(val id: String) { TEXT("text"), BASE64("base64") }

internal data class PageRequest(
    val offset: Long?,
    val length: Long,
    val tail: Boolean,
    val encoding: PageEncoding,
)

/** Reads offset / length / tail / encoding, applying [tailByDefault] when tail isn't given. */
internal fun CallToolRequest.pageRequest(tailByDefault: Boolean): PageRequest {
    val offset = longArg("offset")
    if (offset != null && offset < 0) throw ToolArgumentException("'offset' must be >= 0")
    val length = (longArg("length") ?: DEFAULT_PAGE_BYTES)
    if (length <= 0) throw ToolArgumentException("'length' must be > 0")
    val encoding = when (val e = stringArg("encoding") ?: "text") {
        "text" -> PageEncoding.TEXT
        "base64" -> PageEncoding.BASE64
        else -> throw ToolArgumentException("'encoding' must be \"text\" or \"base64\", not \"$e\"")
    }
    // an explicit offset means the client is paging; only tail when it didn't give one
    val tail = boolArg("tail") ?: (tailByDefault && offset == null)
    return PageRequest(offset, length.coerceAtMost(MAX_PAGE_BYTES), tail, encoding)
}

/** Schema properties for [pageRequest]. */
internal fun JsonObjectBuilder.pageProps(tailByDefault: Boolean) {
    prop("offset", "integer", "Byte offset to start reading at. Pass a previous result's nextOffset to read the next page.")
    prop(
        "length",
        "integer",
        "Maximum bytes to return (default ${DEFAULT_PAGE_BYTES / 1024} KiB, max ${MAX_PAGE_BYTES / 1024} KiB).",
    )
    prop(
        "tail",
        "boolean",
        "Read the last `length` bytes instead of from `offset`. Default ${if (tailByDefault) "true (unless offset is given)" else "false"}.",
    )
    prop("encoding", "string", "\"text\" (UTF-8; a page edge may split a character) or \"base64\" for binary files. Default text.") {
        put("enum", JsonArray(PageEncoding.entries.map { JsonPrimitive(it.id) }))
    }
}

/** Reads one page of [file]; [displayPath] is what the result reports as path. */
internal fun readPage(file: File, displayPath: String, page: PageRequest): JsonObject {
    RandomAccessFile(file, "r").use { raf ->
        val size = raf.length()
        val start = if (page.tail) (size - page.length).coerceAtLeast(0) else (page.offset ?: 0L).coerceAtMost(size)
        val count = (size - start).coerceAtMost(page.length).toInt()
        val bytes = ByteArray(count)
        raf.seek(start)
        raf.readFully(bytes)
        val end = start + count
        val content = when (page.encoding) {
            PageEncoding.TEXT -> Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
            PageEncoding.BASE64 -> Base64.getEncoder().encodeToString(bytes)
        }
        return buildJsonObject {
            put("path", displayPath)
            put("size", size)
            put("offset", start)
            put("length", count)
            put("nextOffset", end)
            put("eof", end >= size)
            put("encoding", page.encoding.id)
            put("content", content)
        }
    }
}
