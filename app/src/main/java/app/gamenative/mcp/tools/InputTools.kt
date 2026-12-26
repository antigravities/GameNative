package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.mcp.McpApprovals
import app.gamenative.mcp.McpLaunchSession
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.LocaleHelper
import com.winlator.xserver.Pointer
import com.winlator.xserver.XKeycode
import com.winlator.xserver.XServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import timber.log.Timber

private const val TAG = "McpInput"
internal const val MAX_INPUT_STEPS = 100
internal const val MAX_INPUT_WAIT_MS = 30_000
internal const val MAX_TEXT_LENGTH = 1_000
private const val DEFAULT_HOLD_MS = 50
private const val CHAR_DELAY_MS = 15
private const val MAX_SCROLL = 20
private const val MAX_COMBO_KEYS = 6

internal enum class PressAction(val id: String) { TAP("tap"), DOWN("down"), UP("up") }

internal enum class MouseButton(val id: String) { LEFT("left"), RIGHT("right"), MIDDLE("middle") }

/** One validated step of a send_game_input call. */
internal sealed interface InputStep {
    /** One key, or a combo: [keys] are pressed in order and released in reverse. */
    data class Key(val keys: List<XKeycode>, val action: PressAction, val holdMs: Int) : InputStep
    data class Text(val text: String) : InputStep
    data class Move(val x: Int, val y: Int) : InputStep
    data class MoveRelative(val dx: Int, val dy: Int) : InputStep
    data class Click(val button: MouseButton, val action: PressAction, val x: Int?, val y: Int?, val holdMs: Int) : InputStep
    data class Scroll(val up: Boolean, val amount: Int) : InputStep
    data class Wait(val ms: Int) : InputStep
}

private val KEY_ALIASES = mapOf(
    "ESCAPE" to "ESC",
    "BACKSPACE" to "BKSP",
    "DELETE" to "DEL",
    "RETURN" to "ENTER",
    "PAGEUP" to "PRIOR",
    "PAGE_UP" to "PRIOR",
    "PGUP" to "PRIOR",
    "PAGEDOWN" to "NEXT",
    "PAGE_DOWN" to "NEXT",
    "PGDN" to "NEXT",
    "CTRL" to "CTRL_L",
    "CONTROL" to "CTRL_L",
    "SHIFT" to "SHIFT_L",
    "ALT" to "ALT_L",
    "CAPSLOCK" to "CAPS_LOCK",
    "PRINTSCREEN" to "PRTSCN",
)

/** Keys an agent may name (everything but the KEY_NONE / KEY_MAX markers), without the KEY_ prefix. */
internal val validKeyNames: List<String> =
    XKeycode.entries.filter { it != XKeycode.KEY_NONE && it != XKeycode.KEY_MAX }.map { it.name.removePrefix("KEY_") }

/** Maps "w", "KEY_W", "Escape", "page up" … to an [XKeycode], or null when there's no such key. */
internal fun parseKeyName(raw: String): XKeycode? {
    val name = raw.trim().uppercase().replace(' ', '_').replace('-', '_').removePrefix("KEY_")
    if (name.isEmpty()) return null
    val resolved = KEY_ALIASES[name] ?: KEY_ALIASES[name.replace("_", "")] ?: name
    return XKeycode.entries.firstOrNull {
        it != XKeycode.KEY_NONE && it != XKeycode.KEY_MAX && it.name == "KEY_$resolved"
    }
}

/** "esc" or a combo joined with +, e.g. "ctrl+shift+esc"; throws on an empty, unknown or repeated key. */
private fun parseKeyCombo(name: String, step: Int): List<XKeycode> {
    val parts = name.split('+').map { it.trim() }
    if (parts.size > MAX_COMBO_KEYS) throw ToolArgumentException("Step $step: at most $MAX_COMBO_KEYS keys in a combo, got ${parts.size}")
    val keys = parts.map { part ->
        if (part.isEmpty()) throw ToolArgumentException("Step $step: empty key in '$name'")
        parseKeyName(part)
            ?: throw ToolArgumentException("Step $step: unknown key '$part'. Keys: ${validKeyNames.joinToString()}")
    }
    keys.groupBy { it }.values.firstOrNull { it.size > 1 }?.let {
        throw ToolArgumentException("Step $step: ${it.first().name.removePrefix("KEY_")} appears twice in '$name'")
    }
    return keys
}

private fun JsonObject.str(name: String, step: Int): String? {
    val v = this[name] ?: return null
    if (v is JsonNull) return null
    return (v as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw ToolArgumentException("Step $step: '$name' must be a string")
}

private fun JsonObject.int(name: String, step: Int): Int? {
    val v = this[name] ?: return null
    if (v is JsonNull) return null
    return (v as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        ?: throw ToolArgumentException("Step $step: '$name' must be an integer")
}

private fun pressAction(obj: JsonObject, step: Int): PressAction {
    val id = obj.str("action", step) ?: return PressAction.TAP
    return PressAction.entries.firstOrNull { it.id == id }
        ?: throw ToolArgumentException("Step $step: 'action' must be tap, down or up")
}

private fun holdMs(obj: JsonObject, step: Int): Int {
    val ms = obj.int("holdMs", step) ?: return DEFAULT_HOLD_MS
    if (ms < 0 || ms > MAX_INPUT_WAIT_MS) throw ToolArgumentException("Step $step: 'holdMs' must be 0..$MAX_INPUT_WAIT_MS")
    return ms
}

/**
 * Validates every step before anything is sent, so a bad step means no input at all.
 * Throws [ToolArgumentException] with the step number (1-based) on the first problem.
 */
internal fun parseInputSteps(actions: JsonArray): List<InputStep> {
    if (actions.isEmpty()) throw ToolArgumentException("'actions' is empty")
    if (actions.size > MAX_INPUT_STEPS) throw ToolArgumentException("At most $MAX_INPUT_STEPS steps per call, got ${actions.size}")
    val steps = actions.mapIndexed { i, element ->
        val n = i + 1
        val obj = element as? JsonObject ?: throw ToolArgumentException("Step $n must be an object")
        when (val type = obj.str("type", n) ?: throw ToolArgumentException("Step $n: 'type' is required")) {
            "key" -> {
                val name = obj.str("key", n) ?: throw ToolArgumentException("Step $n: 'key' is required")
                InputStep.Key(parseKeyCombo(name, n), pressAction(obj, n), holdMs(obj, n))
            }
            "text" -> {
                val text = obj.str("text", n) ?: throw ToolArgumentException("Step $n: 'text' is required")
                if (text.length > MAX_TEXT_LENGTH) throw ToolArgumentException("Step $n: text is longer than $MAX_TEXT_LENGTH characters")
                InputStep.Text(text)
            }
            "move" -> InputStep.Move(
                obj.int("x", n) ?: throw ToolArgumentException("Step $n: 'x' is required"),
                obj.int("y", n) ?: throw ToolArgumentException("Step $n: 'y' is required"),
            )
            "move_relative" -> InputStep.MoveRelative(obj.int("dx", n) ?: 0, obj.int("dy", n) ?: 0)
            "click" -> {
                val button = obj.str("button", n)?.let { b ->
                    MouseButton.entries.firstOrNull { it.id == b }
                        ?: throw ToolArgumentException("Step $n: 'button' must be left, right or middle")
                } ?: MouseButton.LEFT
                val x = obj.int("x", n)
                val y = obj.int("y", n)
                if ((x == null) != (y == null)) throw ToolArgumentException("Step $n: give both x and y, or neither")
                InputStep.Click(button, pressAction(obj, n), x, y, holdMs(obj, n))
            }
            "scroll" -> {
                val up = when (val d = obj.str("direction", n) ?: throw ToolArgumentException("Step $n: 'direction' is required")) {
                    "up" -> true
                    "down" -> false
                    else -> throw ToolArgumentException("Step $n: 'direction' must be up or down, not \"$d\"")
                }
                val amount = obj.int("amount", n) ?: 1
                if (amount !in 1..MAX_SCROLL) throw ToolArgumentException("Step $n: 'amount' must be 1..$MAX_SCROLL")
                InputStep.Scroll(up, amount)
            }
            "wait" -> {
                val ms = obj.int("ms", n) ?: throw ToolArgumentException("Step $n: 'ms' is required")
                if (ms < 0) throw ToolArgumentException("Step $n: 'ms' must not be negative")
                InputStep.Wait(ms)
            }
            else -> throw ToolArgumentException(
                "Step $n: unknown type \"$type\" (key, text, move, move_relative, click, scroll or wait)",
            )
        }
    }
    val waited = steps.sumOf { stepWaitMs(it).toLong() }
    if (waited > MAX_INPUT_WAIT_MS) throw ToolArgumentException("Waits, holds and typing add up to ${waited} ms; the limit is $MAX_INPUT_WAIT_MS ms per call")
    return steps
}

/** Time a step spends waiting, counted against [MAX_INPUT_WAIT_MS]. */
internal fun stepWaitMs(step: InputStep): Int = when (step) {
    is InputStep.Wait -> step.ms
    is InputStep.Key -> if (step.action == PressAction.TAP) step.holdMs else 0
    is InputStep.Click -> if (step.action == PressAction.TAP) step.holdMs else 0
    is InputStep.Text -> step.text.codePointCount(0, step.text.length) * CHAR_DELAY_MS
    else -> 0
}

private fun MouseButton.toPointer(): Pointer.Button = when (this) {
    MouseButton.LEFT -> Pointer.Button.BUTTON_LEFT
    MouseButton.RIGHT -> Pointer.Button.BUTTON_RIGHT
    MouseButton.MIDDLE -> Pointer.Button.BUTTON_MIDDLE
}

/** Runs [steps] on [xServer]; whatever is still held at the end (or on failure / cancellation) is released. */
private suspend fun runSteps(xServer: XServer, steps: List<InputStep>): List<String> {
    val heldKeys = LinkedHashSet<XKeycode>()
    val heldButtons = LinkedHashSet<Pointer.Button>()
    val untyped = mutableListOf<String>()

    fun keyDown(k: XKeycode) { xServer.injectKeyPress(k); heldKeys += k }
    fun keyUp(k: XKeycode) { xServer.injectKeyRelease(k); heldKeys -= k }
    fun buttonDown(b: Pointer.Button) { xServer.injectPointerButtonPress(b); heldButtons += b }
    fun buttonUp(b: Pointer.Button) { xServer.injectPointerButtonRelease(b); heldButtons -= b }

    try {
        for (step in steps) {
            when (step) {
                is InputStep.Key -> when (step.action) {
                    PressAction.DOWN -> step.keys.forEach(::keyDown)
                    PressAction.UP -> step.keys.asReversed().forEach(::keyUp)
                    PressAction.TAP -> {
                        step.keys.forEach(::keyDown)
                        delay(step.holdMs.toLong())
                        step.keys.asReversed().forEach(::keyUp)
                    }
                }
                is InputStep.Text -> {
                    var i = 0
                    while (i < step.text.length) {
                        val cp = step.text.codePointAt(i)
                        i += Character.charCount(cp)
                        when (cp) {
                            '\n'.code -> { keyDown(XKeycode.KEY_ENTER); keyUp(XKeycode.KEY_ENTER) }
                            '\t'.code -> { keyDown(XKeycode.KEY_TAB); keyUp(XKeycode.KEY_TAB) }
                            '\r'.code -> Unit
                            else -> if (!xServer.injectCharacter(cp)) untyped += String(Character.toChars(cp))
                        }
                        delay(CHAR_DELAY_MS.toLong())
                    }
                }
                is InputStep.Move -> xServer.injectPointerMove(step.x, step.y)
                is InputStep.MoveRelative -> xServer.injectPointerMoveDelta(step.dx, step.dy)
                is InputStep.Click -> {
                    if (step.x != null && step.y != null) xServer.injectPointerMove(step.x, step.y)
                    val b = step.button.toPointer()
                    when (step.action) {
                        PressAction.DOWN -> buttonDown(b)
                        PressAction.UP -> buttonUp(b)
                        PressAction.TAP -> {
                            buttonDown(b)
                            delay(step.holdMs.toLong())
                            buttonUp(b)
                        }
                    }
                }
                is InputStep.Scroll -> {
                    val b = if (step.up) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
                    repeat(step.amount) {
                        buttonDown(b)
                        buttonUp(b)
                    }
                }
                is InputStep.Wait -> delay(step.ms.toLong())
            }
        }
    } finally {
        // Never leave a key or button stuck down, also when the agent disconnects mid-call.
        withContext(NonCancellable) {
            heldKeys.toList().forEach { runCatching { xServer.injectKeyRelease(it) } }
            heldButtons.toList().forEach { runCatching { xServer.injectPointerButtonRelease(it) } }
        }
    }
    return untyped
}

/**
 * send_game_input: keyboard, text and mouse input into the running game's X server. The first
 * call of each MCP session asks on the device; this function runs once per session (see
 * [app.gamenative.mcp.GameNativeMcpServer.create]), so the flag below is per session.
 */
fun Server.registerInputTools(context: Context) {
    val appContext = context.applicationContext
    val approved = AtomicBoolean(false)
    val approvalLock = Mutex()

    // The "Allow all for 15 min" window this session's input was allowed in: only good until that ends.
    var allowedInWindow: Long? = null

    suspend fun ensureApproved(): Boolean {
        if (approved.get()) return true
        return approvalLock.withLock {
            if (approved.get()) return@withLock true
            val window = McpApprovals.allowAll.current()
            if (window != null && window == allowedInWindow) return@withLock true
            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val appId = McpLaunchSession.launchedAppId
            val gameName = appId?.let { runCatching { ContainerUtils.resolveGameName(it) }.getOrNull() } ?: "the running game"
            val ok = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_input_title, gameName),
                text = localized.getString(
                    if (window != null) R.string.mcp_input_text_allow_all else R.string.mcp_input_text,
                    appId?.let { "$gameName ($it)" } ?: gameName,
                ),
                what = "game input for this session",
                canAllowAll = true,
            )
            if (ok) {
                // [window] first: if it ran out just now, this must not turn into a lasting approval.
                val openWindow = window ?: McpApprovals.allowAll.current()
                if (openWindow != null) allowedInWindow = openWindow else approved.set(true)
            }
            ok
        }
    }

    addTool(
        name = "send_game_input",
        title = "Send input to game",
        description = "Sends keyboard, text and mouse input to the running game, as a list of steps run in " +
            "order. The first call of each connection must be approved on the device. Step types: " +
            "key {key, action: tap|down|up, holdMs}; text {text} (types it; \\n presses Enter); " +
            "move {x, y}; move_relative {dx, dy}; click {button: left|right|middle, action: tap|down|up, " +
            "x?, y?, holdMs}; scroll {direction: up|down, amount}; wait {ms}. Key names: letters, digits, " +
            "F1-F12, ESC, ENTER, SPACE, TAB, BKSP, DEL, UP/DOWN/LEFT/RIGHT, SHIFT, CTRL, ALT, HOME, END, " +
            "PAGEUP, PAGEDOWN, … (case-insensitive). A key may be a combo joined with +, e.g. " +
            "ctrl+c, alt+enter, ctrl+shift+esc: its keys are pressed in order and released in " +
            "reverse (down/up press or release them all). x/y are game-screen pixels (screenWidth x " +
            "screenHeight in the result): scale take_screenshot coordinates by screenWidth / its " +
            "originalWidth (same for height). Up to $MAX_INPUT_STEPS steps and ${MAX_INPUT_WAIT_MS / 1000} s of " +
            "waits/holds/typing per call. Keys or buttons still held when the call ends are released.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("actions", "array", "Steps to run in order, e.g. [{\"type\":\"key\",\"key\":\"esc\"}, {\"type\":\"key\",\"key\":\"alt+enter\"}, {\"type\":\"click\",\"x\":640,\"y\":360}].") {
                    put("items", buildJsonObject { put("type", "object") })
                }
            },
            required = listOf("actions"),
        ),
        toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false),
    ) { request ->
        runTool("send_game_input") {
            val actions = request.params.arguments?.get("actions") as? JsonArray
                ?: throw ToolArgumentException("'actions' must be an array of step objects")
            val steps = parseInputSteps(actions)
            if (PluviaApp.xEnvironment == null) return@runTool toolError("No game is running")
            if (!ensureApproved()) {
                return@runTool toolError("Game input was denied on the device (or not answered within 60 s). Nothing was sent.")
            }
            // Re-read after the prompt: the game may have exited while it was open.
            val xServer = PluviaApp.xServerView?.getxServer()
            if (PluviaApp.xEnvironment == null || xServer == null) return@runTool toolError("No game is running")

            val untyped = runSteps(xServer, steps)
            Timber.tag(TAG).i("send_game_input: %d steps", steps.size)
            buildJsonObject {
                put("stepsRun", steps.size)
                put("screenWidth", xServer.screenInfo.width.toInt())
                put("screenHeight", xServer.screenInfo.height.toInt())
                if (untyped.isNotEmpty()) {
                    put("untypedCharacters", buildJsonArray { untyped.distinct().forEach { add(JsonPrimitive(it)) } })
                }
            }
        }
    }
}
