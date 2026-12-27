package app.gamenative.mcp.tools

import com.winlator.core.envvars.EnvVars
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Settings that hold several "name=value" parts in one comma-separated string. */
private val COMMA_LIST_KEYS = setOf("graphicsDriverConfig", "dxwrapperConfig", "wincomponents")

/** What to call the settings that go on the prompt's first line; "" for a value that speaks for itself. */
private val SETTING_LABELS = mapOf(
    "screenSize" to "",
    "emulator" to "emulator",
    "fexcoreVersion" to "FEXCore",
    "fexcorePreset" to "FEX preset",
    "box64Version" to "Box64",
    "box64Preset" to "Box64 preset",
)

/** One part of a list setting that differs; null where that side doesn't have it. */
internal data class PartChange(val name: String, val before: String?, val after: String?)

/** The parts of a list setting, or null if [key] isn't one or [value] can't be taken apart reliably. */
private fun configParts(key: String, value: String): Map<String, String>? {
    if (key == "envVars") return EnvVars(value).let { vars -> vars.associateWith { vars.get(it) } }
    if (key !in COMMA_LIST_KEYS) return null
    if (value.isEmpty()) return emptyMap()
    val parts = linkedMapOf<String, String>()
    for (part in value.split(',')) {
        val split = part.indexOf('=')
        if (split <= 0 || parts.put(part.substring(0, split), part.substring(split + 1)) != null) return null
    }
    return parts
}

/**
 * What differs between two values of a list setting, or null when only the whole values say it:
 * [key] isn't a list, a value is malformed, or the difference isn't in the parts (e.g. their order).
 */
internal fun changedParts(key: String, before: String, after: String): List<PartChange>? {
    val old = configParts(key, before) ?: return null
    val new = configParts(key, after) ?: return null
    return (old.keys + new.keys).filter { old[it] != new[it] }
        .map { PartChange(it, old[it], new[it]) }
        .takeIf { it.isNotEmpty() }
}

private fun JsonElement?.text(): String = when (this) {
    null, is JsonNull -> ""
    is JsonPrimitive -> content
    else -> toString()
}

/** Characters that could break or reorder the prompt's lines, made visible. */
private fun String.printable(): String = map { c ->
    val hidden = c.isISOControl() || c.category in setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)
    if (hidden) '\uFFFD' else c
}.joinToString("")

/**
 * [changes] to the [saved] config as short lines for an approval prompt: only the new values, and of
 * list settings only the parts that differ.
 */
internal fun configPromptLines(saved: JsonObject, changes: JsonObject): List<String> {
    val rest = changes.keys.toMutableSet()

    fun whole(key: String): String? {
        rest -= key
        return changes[key]?.text()?.ifEmpty { "(none)" }
    }

    fun parts(key: String): List<String> {
        rest -= key
        val after = changes[key]?.text() ?: return emptyList()
        val changed = changedParts(key, saved[key].text(), after) ?: return listOf("$key $after")
        return changed.map { (name, _, value) ->
            when {
                value == null -> "no $name"
                name == "version" && value.isNotEmpty() -> value
                else -> "$name=$value"
            }
        }
    }

    val driver = listOfNotNull(whole("graphicsDriver"), whole("graphicsDriverVersion")?.let { "driver version $it" }) +
        parts("graphicsDriverConfig")
    val newWrapper = whole("dxwrapper")
    val wrapper = listOfNotNull(newWrapper) + parts("dxwrapperConfig")
    val env = parts("envVars")
    val execArgs = whole("execArgs")
    val other = rest.map { key ->
        val label = SETTING_LABELS[key] ?: key
        "$label ${changes[key].text().ifEmpty { "(none)" }}".trim()
    }

    return buildList {
        fun line(label: String, items: List<String>) {
            if (items.isNotEmpty()) add("$label: ${items.joinToString()}")
        }
        if (other.isNotEmpty()) add(other.joinToString())
        line("driver", driver)
        line(if (newWrapper == null) saved["dxwrapper"].text().ifEmpty { "dxwrapper" } else "dxwrapper", wrapper)
        line("env", env)
        line("exec args", listOfNotNull(execArgs))
    }.map { it.printable() }
}

/**
 * The config values that make a launch's one-off settings permanent, by key, without the ones in
 * [leaveOut] (config keys, env var names or "execArgs") and the ones [saved] already has.
 */
internal fun launchChanges(
    saved: JsonObject,
    config: JsonObject,
    env: Map<String, String>,
    execArgs: String?,
    leaveOut: Set<String>,
): JsonObject {
    val unknown = leaveOut - config.keys - env.keys - setOf("execArgs")
    if (unknown.isNotEmpty()) throw ToolArgumentException("leaveOut: the launch didn't set ${unknown.joinToString()}")
    val changes = config.filter { (key, value) -> key !in leaveOut && saved[key] != value }.toMutableMap()

    val vars = EnvVars(saved["envVars"].text())
    val newVars = env.filter { (name, value) -> name !in leaveOut && (!vars.has(name) || vars.get(name) != value) }
    if (newVars.isNotEmpty()) {
        newVars.forEach { (name, value) -> vars.put(name, value) }
        changes["envVars"] = JsonPrimitive(vars.toString())
    }
    if (execArgs != null && "execArgs" !in leaveOut && saved["execArgs"].text() != execArgs) {
        changes["execArgs"] = JsonPrimitive(execArgs)
    }
    return JsonObject(changes)
}
