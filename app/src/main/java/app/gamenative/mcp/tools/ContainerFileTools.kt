package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.mcp.McpApprovals
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.LocaleHelper
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber

private const val MAX_DIR_ENTRIES = 1000
private val DRIVE_PATH = Regex("""^([A-Za-z]):(.*)$""")

private data class Drive(val letter: Char, val root: File)

/** C: is the prefix's drive_c; the rest come from the container's drives setting. */
private fun drivesOf(container: Container): List<Drive> = buildList {
    add(Drive('C', File(container.rootDir, ".wine/drive_c")))
    // drivesIterator reuses a single String[]; read both values before advancing
    for (item in Container.drivesIterator(container.drives.orEmpty())) {
        val letter = item[0].firstOrNull()?.uppercaseChar() ?: continue
        val path = item[1]
        if (letter != 'C' && path.isNotBlank()) add(Drive(letter, File(path)))
    }
}

internal fun findContainer(context: Context, containerId: String?): Container {
    if (containerId.isNullOrBlank()) throw ToolArgumentException("containerId is required")
    return ContainerManager(context).getContainerById(containerId)
        ?: throw ToolArgumentException("No container with id '$containerId'")
}

/**
 * Resolves a Windows-style path (`C:/users/…`, `A:\Game\x.log`) to a file. The canonical result
 * must lie inside one of the container's drive roots, which blocks `..` and symlink escapes.
 */
private fun resolveDrivePath(container: Container, path: String): File {
    val drives = drivesOf(container)
    val match = DRIVE_PATH.matchEntire(path.trim())
        ?: throw ToolArgumentException("Path must start with a drive letter, e.g. C:/users. Drives: ${drives.joinToString { "${it.letter}:" }}")
    val letter = match.groupValues[1].first().uppercaseChar()
    val drive = drives.firstOrNull { it.letter == letter }
        ?: throw ToolArgumentException("No drive $letter: in this container. Drives: ${drives.joinToString { "${it.letter}:" }}")
    val relative = match.groupValues[2].replace('\\', '/').trimStart('/')
    val target = File(drive.root, relative).canonicalFile
    val inside = drives.any { d ->
        val root = d.root.canonicalFile.path
        target.path == root || target.path.startsWith("$root/")
    }
    if (!inside) throw ToolArgumentException("Path '$path' resolves outside the container's drives")
    return target
}

/** Tools to browse, read, write and delete files on a container's Wine drives (writes and deletes need approval). */
fun Server.registerContainerFileTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "list_container_dir",
        title = "List container directory",
        description = "Lists a directory on one of a container's Wine drives. With no path, lists " +
            "the drives (C: is the Wine prefix's drive_c; A: is usually the game folder). Paths " +
            "are Windows-style, e.g. C:/users/xuser/AppData/Roaming. Returns up to " +
            "$MAX_DIR_ENTRIES entries.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("path", "string", "Directory, e.g. C:/ or A:/Data. Omit to list the drives.")
            },
            required = listOf("containerId"),
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("list_container_dir") {
            val container = findContainer(appContext, request.stringArg("containerId"))
            val path = request.stringArg("path")
            if (path.isNullOrBlank()) {
                return@runTool buildJsonObject {
                    put(
                        "drives",
                        JsonArray(
                            drivesOf(container).map { d ->
                                buildJsonObject {
                                    put("drive", "${d.letter}:")
                                    put("hostPath", d.root.absolutePath)
                                    put("exists", d.root.isDirectory)
                                }
                            },
                        ),
                    )
                }
            }
            val dir = resolveDrivePath(container, path)
            if (!dir.isDirectory) return@runTool toolError("'$path' is not a directory")
            val children = dir.listFiles().orEmpty()
                .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            buildJsonObject {
                put("path", path)
                put("totalEntries", children.size)
                put("truncated", children.size > MAX_DIR_ENTRIES)
                put(
                    "entries",
                    buildJsonArray {
                        children.take(MAX_DIR_ENTRIES).forEach { f ->
                            add(
                                buildJsonObject {
                                    put("name", f.name)
                                    put("type", if (f.isDirectory) "dir" else "file")
                                    if (f.isFile) put("size", f.length())
                                    put("modified", Instant.ofEpochMilli(f.lastModified()).toString())
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    addTool(
        name = "read_container_file",
        title = "Read container file",
        description = "Reads a file on one of a container's Wine drives, one page at a time: pass " +
            "the previous result's nextOffset as offset to continue, or tail=true for the end. " +
            "Paths are Windows-style, e.g. C:/users/xuser/AppData/Local/Game/log.txt.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("path", "string", "File path, e.g. A:/Game/output_log.txt.")
                pageProps(tailByDefault = false)
            },
            required = listOf("containerId", "path"),
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("read_container_file") {
            val container = findContainer(appContext, request.stringArg("containerId"))
            val path = request.stringArg("path") ?: throw ToolArgumentException("path is required")
            val page = request.pageRequest(tailByDefault = false)
            val file = resolveDrivePath(container, path)
            if (!file.isFile) return@runTool toolError("'$path' is not a file")
            readPage(file, path, page)
        }
    }

    addTool(
        name = "write_container_file",
        title = "Write container file",
        description = "Writes a file on one of a container's Wine drives (e.g. a game's .ini). The user " +
            "must approve each write on the device (they see the file path and size, not the " +
            "contents); no answer within 60 s means nothing is written. mode: overwrite (default; " +
            "creates the file if missing), append, or create (fails if the file exists). Up to " +
            "${MAX_WRITE_BYTES / (1024 * 1024)} MiB. A running game may hold the file or rewrite it. " +
            "Returns sha256 of the whole file after the write (for append, the whole file).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("path", "string", "File path, e.g. C:/users/xuser/AppData/Roaming/Game/settings.ini.")
                prop("content", "string", "File content: text, or base64 when encoding is base64.")
                prop("encoding", "string", "text (UTF-8, default) or base64 for binary content.") {
                    put("enum", JsonArray(PageEncoding.entries.map { JsonPrimitive(it.id) }))
                }
                prop("mode", "string", "overwrite (default), append or create.") {
                    put("enum", JsonArray(WriteMode.entries.map { JsonPrimitive(it.id) }))
                }
                prop("createDirs", "boolean", "Create missing parent directories (default false).")
            },
            required = listOf("containerId", "path", "content"),
        ),
        toolAnnotations = writeFileAnnotations,
    ) { request ->
        runTool("write_container_file") {
            val containerId = request.stringArg("containerId")
            val container = findContainer(appContext, containerId)
            val path = request.stringArg("path")?.takeIf { it.isNotBlank() } ?: throw ToolArgumentException("path is required")
            val content = request.stringArg("content") ?: throw ToolArgumentException("content is required (a string)")
            val bytes = when (val e = request.stringArg("encoding") ?: "text") {
                PageEncoding.TEXT.id -> content.toByteArray(Charsets.UTF_8)
                PageEncoding.BASE64.id -> runCatching { Base64.getDecoder().decode(content) }
                    .getOrElse { throw ToolArgumentException("content is not valid base64") }
                else -> throw ToolArgumentException("'encoding' must be text or base64, not \"$e\"")
            }
            if (bytes.size > MAX_WRITE_BYTES) throw ToolArgumentException("content is ${bytes.size} bytes; the limit is $MAX_WRITE_BYTES")
            val mode = request.stringArg("mode")?.let { m -> WriteMode.entries.firstOrNull { it.id == m } ?: throw ToolArgumentException("'mode' must be overwrite, append or create") }
                ?: WriteMode.OVERWRITE
            val createDirs = request.boolArg("createDirs") ?: false

            val target = checkWriteTarget(container, path, mode, createDirs)
            val existingSize = target.takeIf { it.isFile }?.length()

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val action = when {
                existingSize == null -> localized.getString(R.string.mcp_file_write_new)
                mode == WriteMode.APPEND -> localized.getString(R.string.mcp_file_write_append)
                else -> localized.getString(R.string.mcp_file_write_overwrite, existingSize)
            }
            val gameName = ContainerUtils.resolveGameName(container.id)
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_file_write_title, gameName),
                text = localized.getString(R.string.mcp_file_write_text, "$gameName (${container.id})", path, action, bytes.size),
                what = "write ${container.id}:$path (${bytes.size} bytes, ${mode.id})",
                canAllowAll = true,
            )
            if (!approved) return@runTool toolError("The write was denied on the device (or not answered within 60 s). Nothing was written.")

            // Re-check: the file may have appeared or the path changed while the prompt was open.
            val file = checkWriteTarget(container, path, mode, createDirs)
            val created = !file.exists()
            if (createDirs) file.parentFile?.mkdirs()
            when (mode) {
                WriteMode.APPEND -> FileOutputStream(file, true).use { it.write(bytes) }
                WriteMode.OVERWRITE, WriteMode.CREATE -> {
                    // write beside the target, then rename over it, so a failed write leaves the old file intact
                    val temp = File(file.parentFile, ".${file.name}.mcp-${System.nanoTime()}.tmp")
                    try {
                        FileOutputStream(temp).use { it.write(bytes) }
                        if (!temp.renameTo(file)) throw IllegalStateException("could not replace $path")
                    } finally {
                        if (temp.exists()) temp.delete()
                    }
                }
            }
            Timber.tag(TAG).i("write_container_file %s:%s %s %d bytes", container.id, path, mode.id, bytes.size)
            buildJsonObject {
                put("path", path)
                put("mode", mode.id)
                put("bytesWritten", bytes.size)
                put("size", file.length())
                put("created", created)
                // Of the whole file as it is on disk now (after an append, the whole file, not just the new part).
                put("sha256", sha256Of(file))
            }
        }
    }

    addTool(
        name = "delete_container_file",
        title = "Delete container file",
        description = "Deletes one file on one of a container's Wine drives (not folders). The user must " +
            "approve each delete on the device (they see the path and size); no answer within 60 s " +
            "means nothing is deleted. Returns the deleted file's size and sha256. Paths are " +
            "Windows-style, e.g. C:/users/xuser/AppData/Roaming/Game/settings.ini.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("path", "string", "File path, e.g. A:/Game/shadercache.bin.")
            },
            required = listOf("containerId", "path"),
        ),
        toolAnnotations = deleteFileAnnotations,
    ) { request ->
        runTool("delete_container_file") {
            val container = findContainer(appContext, request.stringArg("containerId"))
            val path = request.stringArg("path")?.takeIf { it.isNotBlank() } ?: throw ToolArgumentException("path is required")
            val size = checkDeleteTarget(container, path).length()

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val gameName = ContainerUtils.resolveGameName(container.id)
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_file_delete_title, gameName),
                text = localized.getString(R.string.mcp_file_delete_text, "$gameName (${container.id})", path, size),
                what = "delete ${container.id}:$path ($size bytes)",
            )
            if (!approved) return@runTool toolError("The delete was denied on the device (or not answered within 60 s). Nothing was deleted.")

            // Re-check: the file may have changed or gone while the prompt was open.
            val file = checkDeleteTarget(container, path)
            val sizeNow = file.length()
            val hash = sha256Of(file)
            if (!file.delete()) return@runTool toolError("Couldn't delete '$path' (a running game may hold it open)")
            Timber.tag(TAG).i("delete_container_file %s:%s %d bytes", container.id, path, sizeNow)
            buildJsonObject {
                put("path", path)
                put("deleted", true)
                put("size", sizeNow)
                put("sha256", hash)
            }
        }
    }
}

/** Resolves [path] and checks it's an existing regular file; throws [ToolArgumentException] if not. */
private fun checkDeleteTarget(container: Container, path: String): File {
    val file = resolveDrivePath(container, path)
    if (file.isDirectory) throw ToolArgumentException("'$path' is a directory; only files can be deleted")
    if (!file.isFile) throw ToolArgumentException("'$path' doesn't exist")
    return file
}

/** Lowercase hex SHA-256 of [file]'s contents, streamed. */
private fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private const val TAG = "McpContainerFiles"
private const val MAX_WRITE_BYTES = 8 * 1024 * 1024

private enum class WriteMode(val id: String) { OVERWRITE("overwrite"), APPEND("append"), CREATE("create") }

private val writeFileAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false)
private val deleteFileAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

/** Resolves [path] for writing and checks it can be written under [mode]; throws [ToolArgumentException] if not. */
private fun checkWriteTarget(container: Container, path: String, mode: WriteMode, createDirs: Boolean): File {
    val file = resolveDrivePath(container, path)
    if (file.isDirectory) throw ToolArgumentException("'$path' is a directory")
    if (mode == WriteMode.CREATE && file.exists()) throw ToolArgumentException("'$path' already exists (mode=create)")
    val parent = file.parentFile ?: throw ToolArgumentException("'$path' has no parent directory")
    if (!createDirs && !parent.isDirectory) throw ToolArgumentException("The folder for '$path' doesn't exist; pass createDirs=true to create it")
    if (parent.exists() && !parent.isDirectory) throw ToolArgumentException("A parent of '$path' is a file, not a folder")
    return file
}
