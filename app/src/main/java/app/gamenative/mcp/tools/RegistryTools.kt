package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.mcp.McpApprovals
import app.gamenative.ui.screen.support.WineRegistryText
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.LocaleHelper
import com.winlator.container.Container
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

private const val TAG = "McpRegistryTools"
private const val MAX_REGISTRY_ENTRIES = 500
private const val MAX_LISTED_VALUE_CHARS = 2000
private const val PROMPT_REGISTRY_CHARS = 600
private const val REGISTRY_TYPES = "string, expand_string, multi_string, dword, qword, binary or hex(N)"

private val registryWriteAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

/** A key split into its hive ("HKCU" or "HKLM") and the path below it, which is empty for the hive itself. */
internal data class RegistryKey(val hive: String, val path: String) {
    override fun toString(): String = if (path.isEmpty()) hive else "$hive\\$path"
}

internal fun parseRegistryKey(key: String): RegistryKey {
    val segments = key.trim().trimEnd('\\').split('\\')
    val hive = when (segments.first().uppercase()) {
        "HKCU", "HKEY_CURRENT_USER" -> "HKCU"
        "HKLM", "HKEY_LOCAL_MACHINE" -> "HKLM"
        else -> throw ToolArgumentException("key must start with HKCU\\ or HKLM\\")
    }
    val path = segments.drop(1)
    if (path.any { it.isEmpty() }) throw ToolArgumentException("'$key' has an empty key name in it")
    return RegistryKey(hive, path.joinToString("\\"))
}

/** Turns a client's [value] into what [WineRegistryText.encodeValue] takes for [type]. */
internal fun registryData(type: String, value: String): String {
    fun number(bits: Int): String {
        val text = value.trim()
        val hex = text.startsWith("0x", ignoreCase = true)
        val parsed = if (hex) text.substring(2).toBigIntegerOrNull(16) else text.toBigIntegerOrNull()
        val limit = java.math.BigInteger.ONE.shiftLeft(bits)
        if (parsed == null || parsed >= limit || parsed < limit.shiftRight(1).negate()) {
            throw ToolArgumentException("value must be a whole number that fits in $bits bits, decimal or 0x hex")
        }
        return (if (parsed.signum() < 0) parsed.add(limit) else parsed).toString(16)
    }
    return when {
        type == "string" || type == "expand_string" || type == "multi_string" -> value
        type == "dword" -> number(32)
        type == "qword" -> number(64)
        type == "binary" || WineRegistryText.HEX_TYPE.matches(type) -> {
            val hex = value.filterNot { it == ',' || it.isWhitespace() }
            if (hex.length % 2 != 0 || hex.any { Character.digit(it, 16) < 0 }) {
                throw ToolArgumentException("a $type value must be hex bytes, e.g. \"01 ff 00\"")
            }
            hex
        }
        else -> throw ToolArgumentException("Can't write a value of type $type; type must be $REGISTRY_TYPES")
    }
}

/** The registry file for [hive], or null if the container has none (e.g. HKLM while it's archived). */
private fun registryFile(container: Container, hive: String): File? {
    val file = if (hive == "HKCU") ContainerUtils.userRegistryHive(container) else File(container.rootDir, ".wine/system.reg")
    return file?.takeIf { it.isFile }
}

// Wine escapes anything that isn't ASCII, so this keeps every byte of the file as it was.
private fun readRegistry(file: File): String = file.readText(Charsets.ISO_8859_1)

private fun writeRegistry(file: File, text: String) {
    val temp = File(file.parentFile, ".${file.name}.mcp-${System.nanoTime()}.tmp")
    try {
        FileOutputStream(temp).use {
            it.write(text.toByteArray(Charsets.ISO_8859_1))
            // On disk before the rename, so losing power can't leave an empty registry.
            it.fd.sync()
        }
        if (!temp.renameTo(file)) throw IllegalStateException("could not replace ${file.name}")
    } finally {
        if (temp.exists()) temp.delete()
    }
}

private fun valueJson(name: String, raw: String, maxChars: Int): JsonObject {
    val decoded = WineRegistryText.decodeValue(raw)
    return buildJsonObject {
        put("name", name)
        put("type", decoded.type)
        if (decoded.type == "dword") {
            put("value", decoded.data.toLong())
        } else {
            put("value", decoded.data.take(maxChars))
            if (decoded.data.length > maxChars) put("totalChars", decoded.data.length)
        }
    }
}

private fun promptValue(raw: String): String {
    val decoded = WineRegistryText.decodeValue(raw)
    // Some games pad text with NULs, which wouldn't show up in the prompt.
    val visible = decoded.data.trimEnd('\u0000')
    val padding = decoded.data.length - visible.length
    val text = visible.replace("\u0000", "\\0")
    val data = if (text.length > PROMPT_REGISTRY_CHARS) text.take(PROMPT_REGISTRY_CHARS) + "…" else text
    return "$data (${decoded.type}${if (padding > 0) ", + $padding NUL" else ""})"
}

/** Tools to read a container's Wine registry and change or delete values in it (both need approval). */
fun Server.registerRegistryTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "read_registry",
        title = "Read Wine registry",
        description = "Reads one key of a container's Wine registry: the names of its subkeys and its " +
            "values with their types. Start from HKCU\\Software or HKLM\\Software to find where a game " +
            "keeps its settings; 32-bit games' HKLM\\Software keys are under HKLM\\Software\\Wow6432Node. " +
            "Pass name to read a single value in full. dword values are numbers, qword values are decimal " +
            "strings and binary and hex(N) values are hex bytes. While a game runs, Wine keeps changes in memory and only " +
            "saves them now and then (gameRunning: true), so read again after it exits. Lists at most " +
            "$MAX_REGISTRY_ENTRIES subkeys and values.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("key", "string", "Key starting with HKCU or HKLM, e.g. HKCU\\Software\\Wine.")
                prop("name", "string", "Only read this value; \"\" is the key's default value.")
            },
            required = listOf("containerId", "key"),
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("read_registry") {
            val container = findContainer(appContext, request.stringArg("containerId"))
            val key = parseRegistryKey(request.stringArg("key") ?: throw ToolArgumentException("key is required"))
            val name = request.stringArg("name")
            val file = registryFile(container, key.hive)
                ?: return@runTool toolError("This container has no ${key.hive} registry file")
            val listing = WineRegistryText.list(readRegistry(file), key.path)
                ?: return@runTool toolError("No key '$key' in this container's registry")
            val gameRunning = PluviaApp.xEnvironment != null
            if (name != null) {
                val value = listing.values.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: return@runTool toolError("No value '$name' in '$key'")
                return@runTool buildJsonObject {
                    put("key", key.toString())
                    put("gameRunning", gameRunning)
                    put("value", valueJson(value.name, value.raw, Int.MAX_VALUE))
                }
            }
            buildJsonObject {
                put("key", key.toString())
                put("gameRunning", gameRunning)
                put("totalSubkeys", listing.subkeys.size)
                put("subkeys", JsonArray(listing.subkeys.take(MAX_REGISTRY_ENTRIES).map { JsonPrimitive(it) }))
                put("totalValues", listing.values.size)
                put(
                    "values",
                    buildJsonArray {
                        listing.values.take(MAX_REGISTRY_ENTRIES).forEach { add(valueJson(it.name, it.raw, MAX_LISTED_VALUE_CHARS)) }
                    },
                )
            }
        }
    }

    addTool(
        name = "set_registry_value",
        title = "Set Wine registry value",
        description = "Changes or adds one value in a container's Wine registry, creating the key if it's " +
            "missing. The user is shown the value before and after on the device and must tap Allow within " +
            "60 s, or the change is not made. Read the key with read_registry first. Refused while a game " +
            "is running, because Wine would overwrite the change.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("key", "string", "Key starting with HKCU or HKLM, e.g. HKCU\\Software\\Wine\\Direct3D.")
                prop("name", "string", "Value name; \"\" is the key's default value.")
                putJsonObject("value") {
                    put(
                        "description",
                        "New value: text for string, expand_string and multi_string (NUL between its strings), a number " +
                            "(or a string with decimal or 0x hex) for dword and qword, hex bytes such as " +
                            "\"01 ff 00\" for binary and hex(N).",
                    )
                }
                prop(
                    "type",
                    "string",
                    "$REGISTRY_TYPES. Default: the value's current type; required for a new value. hex(N) writes the raw " +
                        "bytes of registry type N, so hex(1) can write text with NULs in it as UTF-16LE, including the " +
                        "final 00 00.",
                )
            },
            required = listOf("containerId", "key", "name", "value"),
        ),
        toolAnnotations = registryWriteAnnotations,
    ) { request ->
        runTool("set_registry_value") {
            val container = findContainer(appContext, request.stringArg("containerId"))
            val key = parseRegistryKey(request.stringArg("key") ?: throw ToolArgumentException("key is required"))
            if (key.path.isEmpty()) throw ToolArgumentException("key must name a key below ${key.hive}")
            val name = request.stringArg("name") ?: throw ToolArgumentException("name is required (\"\" for the default value)")
            val requested = (request.params.arguments?.get("value") as? JsonPrimitive)?.takeUnless { it is JsonNull }
                ?: throw ToolArgumentException("value must be a string or a number")
            if (PluviaApp.xEnvironment != null) {
                return@runTool toolError("A game is running; stop it first so the change isn't overwritten.")
            }
            val file = registryFile(container, key.hive)
                ?: return@runTool toolError("This container has no ${key.hive} registry file")

            val current = WineRegistryText.read(readRegistry(file), key.path, listOf(name))[name]
            val type = request.stringArg("type")
                ?: current?.let { WineRegistryText.decodeValue(it).type }
                ?: throw ToolArgumentException("'$name' doesn't exist in '$key' yet, so type is required")
            val raw = WineRegistryText.encodeValue(type, registryData(type, requested.content))
            if (current != null && WineRegistryText.canonical(current) == WineRegistryText.canonical(raw)) {
                return@runTool buildJsonObject {
                    put("key", key.toString())
                    put("changed", false)
                    put("value", valueJson(name, current, MAX_LISTED_VALUE_CHARS))
                }
            }

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val gameName = ContainerUtils.resolveGameName(container.id)
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_registry_change_title, gameName),
                text = localized.getString(
                    R.string.mcp_registry_change_text,
                    "$gameName (${container.id})",
                    "$key\\${name.ifEmpty { "(Default)" }}",
                    current?.let(::promptValue) ?: localized.getString(R.string.mcp_config_value_not_set),
                    promptValue(raw),
                ),
                what = "set registry ${container.id} $key\\$name",
                canAllowAll = true,
            )
            if (!approved) return@runTool toolError("The change was denied on the device (or not answered within 60 s). Nothing was changed.")

            // A game may have started, or changed the value, while the prompt was open.
            if (PluviaApp.xEnvironment != null) {
                return@runTool toolError("A game was started while waiting for approval; nothing was changed. Stop it and retry.")
            }
            val latest = readRegistry(file)
            if (WineRegistryText.read(latest, key.path, listOf(name))[name] != current) {
                return@runTool toolError("The value changed on the device while waiting for approval; nothing was changed. Read it again and retry.")
            }
            val merged = WineRegistryText.merge(
                latest,
                key.path,
                listOf(WineRegistryText.Change(name, raw)),
                System.currentTimeMillis(),
            )
            writeRegistry(file, merged.text)

            val saved = WineRegistryText.read(readRegistry(file), key.path, listOf(name))[name]
                ?: return@runTool toolError("The value isn't in the registry after saving it; see read_logcat.")
            Timber.tag(TAG).i("set_registry_value %s %s\\%s applied", container.id, key, name)
            buildJsonObject {
                put("key", key.toString())
                put("changed", true)
                put("keyCreated", !merged.sectionExisted)
                put("before", current?.let { valueJson(name, it, MAX_LISTED_VALUE_CHARS) } ?: JsonNull)
                put("after", valueJson(name, saved, MAX_LISTED_VALUE_CHARS))
            }
        }
    }

    addTool(
        name = "delete_registry_value",
        title = "Delete Wine registry value",
        description = "Deletes one value from a container's Wine registry, e.g. so a game goes back to its " +
            "default for that setting. Keys can't be deleted. The user is shown the value on the device and " +
            "must tap Allow within 60 s every time, or nothing is deleted. Refused while a game is running, " +
            "because Wine would write the value back. The result has the deleted value, so it can be put " +
            "back with set_registry_value.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", "Container id, e.g. STEAM_123 (see list_installed_games).")
                prop("key", "string", "Key starting with HKCU or HKLM, e.g. HKCU\\Software\\Wine\\Direct3D.")
                prop("name", "string", "Value name; \"\" is the key's default value.")
            },
            required = listOf("containerId", "key", "name"),
        ),
        toolAnnotations = registryWriteAnnotations,
    ) { request ->
        runTool("delete_registry_value") {
            val container = findContainer(appContext, request.stringArg("containerId"))
            val key = parseRegistryKey(request.stringArg("key") ?: throw ToolArgumentException("key is required"))
            val name = request.stringArg("name") ?: throw ToolArgumentException("name is required (\"\" for the default value)")
            if (PluviaApp.xEnvironment != null) {
                return@runTool toolError("A game is running; stop it first so the value isn't written back.")
            }
            val file = registryFile(container, key.hive)
                ?: return@runTool toolError("This container has no ${key.hive} registry file")
            val current = WineRegistryText.read(readRegistry(file), key.path, listOf(name))[name]
                ?: return@runTool toolError("No value '$name' in '$key'")

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val gameName = ContainerUtils.resolveGameName(container.id)
            // Not covered by "Allow all", like deleting a file.
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_registry_delete_title, gameName),
                text = localized.getString(
                    R.string.mcp_registry_delete_text,
                    "$gameName (${container.id})",
                    "$key\\${name.ifEmpty { "(Default)" }}",
                    promptValue(current),
                ),
                what = "delete registry ${container.id} $key\\$name",
            )
            if (!approved) return@runTool toolError("The delete was denied on the device (or not answered within 60 s). Nothing was deleted.")

            // A game may have started, or changed the value, while the prompt was open.
            if (PluviaApp.xEnvironment != null) {
                return@runTool toolError("A game was started while waiting for approval; nothing was deleted. Stop it and retry.")
            }
            val latest = readRegistry(file)
            if (WineRegistryText.read(latest, key.path, listOf(name))[name] != current) {
                return@runTool toolError("The value changed on the device while waiting for approval; nothing was deleted. Read it again and retry.")
            }
            val merged = WineRegistryText.merge(
                latest,
                key.path,
                listOf(WineRegistryText.Change(name, null)),
                System.currentTimeMillis(),
            )
            writeRegistry(file, merged.text)

            if (WineRegistryText.read(readRegistry(file), key.path, listOf(name))[name] != null) {
                return@runTool toolError("The value is still in the registry after deleting it; see read_logcat.")
            }
            Timber.tag(TAG).i("delete_registry_value %s %s\\%s applied", container.id, key, name)
            buildJsonObject {
                put("key", key.toString())
                put("deleted", valueJson(name, current, Int.MAX_VALUE))
            }
        }
    }
}
