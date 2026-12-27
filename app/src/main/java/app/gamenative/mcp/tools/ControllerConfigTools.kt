package app.gamenative.mcp.tools

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.inputcontrols.ControlProfileService
import app.gamenative.inputcontrols.SteamTemplateControls
import app.gamenative.mcp.McpApprovals
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.LocaleHelper
import com.winlator.container.Container
import com.winlator.inputcontrols.Binding
import com.winlator.inputcontrols.BindingCombo
import com.winlator.inputcontrols.ControlsProfile
import com.winlator.inputcontrols.ControlsProfile.StickDeadzoneMode
import com.winlator.inputcontrols.ControlsProfile.StickDigitalMode
import com.winlator.inputcontrols.ExternalControllerBinding
import com.winlator.inputcontrols.InputControlsManager
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

private const val TAG = "McpControllerConfig"
private const val WILDCARD_CONTROLLER = "*"
private const val DEFAULT_BINDING = "DEFAULT"
private const val KEYCODE_PREFIX = "keycode_"
private const val MIN_CURSOR_SPEED = 0.01f
private const val MAX_CURSOR_SPEED = 20f

private val controllerWriteAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

// Same axis and sign per direction as the bindings editor; the codes' own names have up and down swapped.
private fun stickCode(axis: Int, sign: Int): Int = ExternalControllerBinding.getKeyCodeForAxis(axis, sign.toByte())

/** Physical inputs by the name an agent uses -> the key code their binding is stored under. */
internal val CONTROLLER_INPUTS: Map<String, Int> = linkedMapOf(
    "a" to KeyEvent.KEYCODE_BUTTON_A,
    "b" to KeyEvent.KEYCODE_BUTTON_B,
    "x" to KeyEvent.KEYCODE_BUTTON_X,
    "y" to KeyEvent.KEYCODE_BUTTON_Y,
    "c" to KeyEvent.KEYCODE_BUTTON_C,
    "z" to KeyEvent.KEYCODE_BUTTON_Z,
    "lb" to KeyEvent.KEYCODE_BUTTON_L1,
    "rb" to KeyEvent.KEYCODE_BUTTON_R1,
    "lt" to KeyEvent.KEYCODE_BUTTON_L2,
    "rt" to KeyEvent.KEYCODE_BUTTON_R2,
    "l3" to KeyEvent.KEYCODE_BUTTON_THUMBL,
    "r3" to KeyEvent.KEYCODE_BUTTON_THUMBR,
    "start" to KeyEvent.KEYCODE_BUTTON_START,
    "back" to KeyEvent.KEYCODE_BUTTON_SELECT,
    "home" to KeyEvent.KEYCODE_BUTTON_MODE,
    "dpad_up" to KeyEvent.KEYCODE_DPAD_UP,
    "dpad_down" to KeyEvent.KEYCODE_DPAD_DOWN,
    "dpad_left" to KeyEvent.KEYCODE_DPAD_LEFT,
    "dpad_right" to KeyEvent.KEYCODE_DPAD_RIGHT,
    "left_stick_up" to stickCode(MotionEvent.AXIS_Y, -1),
    "left_stick_down" to stickCode(MotionEvent.AXIS_Y, 1),
    "left_stick_left" to stickCode(MotionEvent.AXIS_X, -1),
    "left_stick_right" to stickCode(MotionEvent.AXIS_X, 1),
    "right_stick_up" to stickCode(MotionEvent.AXIS_RZ, -1),
    "right_stick_down" to stickCode(MotionEvent.AXIS_RZ, 1),
    "right_stick_left" to stickCode(MotionEvent.AXIS_Z, -1),
    "right_stick_right" to stickCode(MotionEvent.AXIS_Z, 1),
)

private val INPUT_NAMES: Map<Int, String> = CONTROLLER_INPUTS.entries.associate { (name, code) -> code to name }

/** The other names send_game_input takes for the same buttons. */
private val INPUT_ALIASES = mapOf(
    "l1" to "lb",
    "r1" to "rb",
    "l2" to "lt",
    "r2" to "rt",
    "select" to "back",
    "up" to "dpad_up",
    "down" to "dpad_down",
    "left" to "dpad_left",
    "right" to "dpad_right",
)

internal fun controllerInputName(keyCode: Int): String = INPUT_NAMES[keyCode] ?: "$KEYCODE_PREFIX$keyCode"

/** The key code for an input name, or for "keycode_N" (buttons without a name here). */
internal fun parseControllerInput(raw: String): Int {
    val name = raw.trim().lowercase()
    CONTROLLER_INPUTS[INPUT_ALIASES[name] ?: name]?.let { return it }
    if (name.startsWith(KEYCODE_PREFIX)) {
        name.removePrefix(KEYCODE_PREFIX).toIntOrNull()?.takeIf { it in 1..Short.MAX_VALUE.toInt() }?.let { return it }
    }
    throw ToolArgumentException(
        "Unknown controller input \"$raw\"; use ${CONTROLLER_INPUTS.keys.joinToString()} or ${KEYCODE_PREFIX}N",
    )
}

/** What an input should do from now on: [combo], or the default profile's binding when null. */
internal data class BindingChange(val keyCode: Int, val combo: BindingCombo?)

private fun parseBindingName(element: JsonElement, input: String): Binding {
    val name = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw ToolArgumentException("$input: a binding must be a name such as KEY_SPACE")
    return Binding.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
        ?: throw ToolArgumentException("$input: no binding \"$name\"; use one of ${Binding.entries.joinToString { it.name }}")
}

private fun parseBindingList(array: JsonArray, input: String): List<Binding> {
    if (array.isEmpty() || array.size > BindingCombo.MAX_BINDINGS) {
        throw ToolArgumentException("$input: give 1 to ${BindingCombo.MAX_BINDINGS} bindings, or \"NONE\" to make it do nothing")
    }
    val bindings = array.map { parseBindingName(it, input) }
    if (Binding.NONE in bindings && bindings.size > 1) throw ToolArgumentException("$input: NONE can't be combined with other bindings")
    if (bindings.toSet().size != bindings.size) throw ToolArgumentException("$input: the same binding is listed twice")
    return bindings
}

private fun parseCombo(element: JsonElement, input: String): BindingCombo? = when (element) {
    is JsonNull -> throw ToolArgumentException("$input: use \"NONE\" to make it do nothing or \"$DEFAULT_BINDING\" for its default binding")
    is JsonPrimitive ->
        if (element.isString && element.content.trim().equals(DEFAULT_BINDING, ignoreCase = true)) {
            null
        } else {
            BindingCombo.of(parseBindingName(element, input))
        }
    is JsonArray -> BindingCombo.fromBindings(parseBindingList(element, input))
    is JsonObject -> {
        element.requireOnly(input, "bindings", "mode", "sequenceDelayMs", "stickStrength")
        val bindings = parseBindingList(
            element["bindings"] as? JsonArray ?: throw ToolArgumentException("$input: 'bindings' must be an array of names"),
            input,
        )
        val mode = element.choice("mode", input, BindingCombo.Mode.entries) { it.jsonName } ?: BindingCombo.Mode.SIMULTANEOUS
        val delayMs = element["sequenceDelayMs"]?.let {
            (it as? JsonPrimitive)?.intOrNull
                ?.takeIf { ms -> ms in BindingCombo.MIN_SEQUENCE_DELAY_MS..BindingCombo.MAX_SEQUENCE_DELAY_MS }
                ?: throw ToolArgumentException(
                    "$input: sequenceDelayMs must be ${BindingCombo.MIN_SEQUENCE_DELAY_MS} to ${BindingCombo.MAX_SEQUENCE_DELAY_MS}",
                )
        } ?: BindingCombo.DEFAULT_SEQUENCE_DELAY_MS
        val strength = element.number("stickStrength", input, BindingCombo.MIN_STICK_STRENGTH, BindingCombo.MAX_STICK_STRENGTH)
            ?: BindingCombo.DEFAULT_STICK_STRENGTH
        BindingCombo.fromBindings(bindings, mode, delayMs).withStickStrength(strength)
    }
}

/** Validates the 'bindings' argument: input name -> binding name, list of names, or an object. */
internal fun parseBindingChanges(bindings: JsonObject): List<BindingChange> {
    val changes = bindings.map { (name, value) -> BindingChange(parseControllerInput(name), parseCombo(value, name)) }
    val repeated = changes.groupBy { it.keyCode }.entries.firstOrNull { it.value.size > 1 }
    if (repeated != null) throw ToolArgumentException("${controllerInputName(repeated.key)} is listed more than once")
    return changes
}

private fun JsonObject.requireOnly(where: String, vararg allowed: String) {
    val unknown = keys.firstOrNull { it !in allowed } ?: return
    throw ToolArgumentException("$where: unknown setting \"$unknown\" (${allowed.joinToString()})")
}

private fun JsonObject.number(key: String, where: String, min: Float, max: Float): Float? {
    val element = this[key] ?: return null
    return (element as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull?.takeIf { it in min..max }
        ?: throw ToolArgumentException("$where: $key must be a number from $min to $max")
}

private fun <T> JsonObject.choice(key: String, where: String, options: List<T>, id: (T) -> String): T? {
    val element = this[key] ?: return null
    val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    return options.firstOrNull { id(it) == value }
        ?: throw ToolArgumentException("$where: $key must be ${options.joinToString(" or ") { id(it) }}")
}

/** Settings of one physical stick; null means leave it as it is. */
internal data class StickChange(
    val deadzone: Float? = null,
    val sensitivity: Float? = null,
    val deadzoneMode: StickDeadzoneMode? = null,
    val digitalMode: StickDigitalMode? = null,
)

internal fun parseStickChange(stick: JsonObject, name: String): StickChange {
    stick.requireOnly(name, "deadzone", "sensitivity", "deadzoneMode", "digitalMode")
    return StickChange(
        deadzone = stick.number("deadzone", name, ControlsProfile.MIN_STICK_DEADZONE, ControlsProfile.MAX_STICK_DEADZONE),
        sensitivity = stick.number("sensitivity", name, ControlsProfile.MIN_STICK_SENSITIVITY, ControlsProfile.MAX_STICK_SENSITIVITY),
        deadzoneMode = stick.choice("deadzoneMode", name, StickDeadzoneMode.entries) { it.jsonName },
        digitalMode = stick.choice("digitalMode", name, StickDigitalMode.entries) { it.jsonName },
    )
}

private class ControllerChange(
    val bindings: List<BindingChange>,
    val leftStick: StickChange,
    val rightStick: StickChange,
    val cursorSpeed: Float?,
)

/** One stick's settings, as the profile has them now. */
private data class StickSettings(
    val deadzone: Float,
    val sensitivity: Float,
    val deadzoneMode: StickDeadzoneMode,
    val digitalMode: StickDigitalMode,
)

private fun ControlsProfile.leftStick() =
    StickSettings(leftStickDeadzone, leftStickSensitivity, leftStickDeadzoneMode, leftStickDigitalMode)

private fun ControlsProfile.rightStick() =
    StickSettings(rightStickDeadzone, rightStickSensitivity, rightStickDeadzoneMode, rightStickDigitalMode)

/** A binding in the form set_controller_config takes. */
internal fun comboJson(combo: BindingCombo): JsonElement {
    val names = combo.bindings.map { JsonPrimitive(it.name) }
    return when {
        combo.isEmpty -> JsonPrimitive(Binding.NONE.name)
        combo.isSequence || combo.hasCustomStickStrength() -> buildJsonObject {
            put("bindings", JsonArray(names))
            if (combo.isSequence) {
                put("mode", combo.mode.jsonName)
                put("sequenceDelayMs", combo.sequenceDelayMs)
            }
            if (combo.hasCustomStickStrength()) put("stickStrength", combo.stickStrength)
        }
        names.size == 1 -> names.first()
        else -> JsonArray(names)
    }
}

/**
 * Whose controls to read or change. [live]: the game is running, so [container] and [manager] are
 * the ones the game screen uses; they and the profile may only be touched on the main thread.
 */
private class ControlsTarget(val container: Container, val manager: InputControlsManager, val live: Boolean) {
    /** The profile the game uses, or would use when launched. */
    fun profile(): ControlsProfile =
        ControlProfileService.selectedProfile(container, manager) ?: throw IllegalStateException("no control profile could be loaded")
}

/** The running game's controls, or those of [containerId]; both only when they're the same game. */
private fun controlsTarget(context: Context, containerId: String?): ControlsTarget {
    val running = PluviaApp.radialMenuCoordinator?.gameContainer
    val manager = PluviaApp.inputControlsManager
    if (running != null && manager != null && (containerId == null || containerId == running.id)) {
        return ControlsTarget(running, manager, live = true)
    }
    if (containerId == null) {
        throw ToolArgumentException("No Windows game is running; start one or pass a containerId (see list_installed_games)")
    }
    // Until the game screen has loaded its controls, a change to the container could be overwritten.
    if (running == null && PluviaApp.xEnvironment != null) throw ToolArgumentException("A game is starting; retry in a few seconds")
    val container = findContainer(context, containerId)
    if (container.runtime == Container.RUNTIME_WEBVIEW) throw ToolArgumentException("'$containerId' is a web game, these tools only cover Windows games")
    return ControlsTarget(container, InputControlsManager(context), live = false)
}

private suspend fun <T> ControlsTarget.access(block: ControlsTarget.() -> T): T =
    withContext(if (live) Dispatchers.Main.immediate else Dispatchers.IO) { block() }

private fun JsonObjectBuilder.putStick(name: String, stick: StickSettings) {
    putJsonObject(name) {
        put("deadzone", stick.deadzone)
        put("sensitivity", stick.sensitivity)
        put("deadzoneMode", stick.deadzoneMode.jsonName)
        put("digitalMode", stick.digitalMode.jsonName)
    }
}

private fun JsonObjectBuilder.putControls(target: ControlsTarget, profile: ControlsProfile) {
    val controllers = profile.controllers
    val wildcard = controllers.firstOrNull { it.id == WILDCARD_CONTROLLER }
    put("containerId", target.container.id)
    put("game", ContainerUtils.resolveGameName(target.container.id))
    put("running", target.live)
    put("profile", profile.name)
    put("profileId", profile.id)
    // False: a shared profile, which gets copied for this game on the first change.
    put("onlyForThisGame", !profile.isListed && profile.gameOwnerId == target.container.id)
    // False: no bindings, every input reaches the game as a normal gamepad's.
    put("hasBindings", wildcard != null)
    putJsonObject("bindings") {
        wildcard?.controllerBindings.orEmpty().forEach { put(controllerInputName(it.keyCodeForAxis), comboJson(it.bindingCombo)) }
    }
    val specific = controllers.filter { it.id != WILDCARD_CONTROLLER }
    if (specific.isNotEmpty()) {
        put("controllersWithTheirOwnBindings", buildJsonArray { specific.forEach { add(JsonPrimitive(it.name)) } })
    }
    put("stickSettingsOn", profile.isStickTuningConfigured)
    putStick("leftStick", profile.leftStick())
    putStick("rightStick", profile.rightStick())
    put("cursorSpeed", profile.cursorSpeed)
}

/** The bindings the editor's reset goes back to: the default profile's, with Home opening the menu. */
private class DefaultBindings(context: Context) {
    private val controller by lazy { InputControlsManager(context).getProfile(0)?.controllers?.firstOrNull() }

    fun combo(keyCode: Int): BindingCombo =
        if (keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            BindingCombo.of(Binding.OPEN_NAVIGATION_MENU)
        } else {
            controller?.getControllerBinding(keyCode)?.bindingCombo ?: BindingCombo.none()
        }
}

private fun BindingCombo.display(): String =
    if (hasCustomStickStrength()) "$this (${Math.round(stickStrength * 100)}%)" else toString()

/** One "input: before → after" line for everything [change] would really change. */
private fun changeLines(defaults: DefaultBindings, profile: ControlsProfile, change: ControllerChange): List<String> = buildList {
    val wildcard = profile.controllers.firstOrNull { it.id == WILDCARD_CONTROLLER }
    change.bindings.forEach { (keyCode, requested) ->
        // Without any bindings the default ones apply, and are written along with the change.
        val before = if (wildcard == null) defaults.combo(keyCode) else wildcard.getControllerBinding(keyCode)?.bindingCombo
        val after = requested ?: defaults.combo(keyCode)
        if (before != after) add("${controllerInputName(keyCode)}: ${before?.display() ?: "-"} → ${after.display()}")
    }
    fun stick(name: String, now: StickSettings, wanted: StickChange) {
        fun <T> line(setting: String, before: T, after: T?, show: (T) -> String = { it.toString() }) {
            // Until stick settings are on, the stored values aren't in effect, so writing the same one is a change.
            if (after != null && (after != before || !profile.isStickTuningConfigured)) {
                add("$name $setting: ${if (profile.isStickTuningConfigured) show(before) else "-"} → ${show(after)}")
            }
        }
        line("deadzone", now.deadzone, wanted.deadzone)
        line("sensitivity", now.sensitivity, wanted.sensitivity)
        line("deadzoneMode", now.deadzoneMode, wanted.deadzoneMode) { it.jsonName }
        line("digitalMode", now.digitalMode, wanted.digitalMode) { it.jsonName }
    }
    stick("leftStick", profile.leftStick(), change.leftStick)
    stick("rightStick", profile.rightStick(), change.rightStick)
    change.cursorSpeed?.let { if (it != profile.cursorSpeed) add("cursorSpeed: ${profile.cursorSpeed} → $it") }
}

/** Writes [change] to this game's own profile and, when it's running, uses it from now on. */
private fun ControlsTarget.write(context: Context, defaults: DefaultBindings, change: ControllerChange): ControlsProfile {
    val profile = ControlProfileService.ensureWorkingProfile(context, container, manager)
        ?: throw IllegalStateException("no control profile could be loaded")
    val controller = SteamTemplateControls.wildcardController(context, profile)
    change.bindings.forEach { (keyCode, requested) ->
        val combo = requested ?: defaults.combo(keyCode)
        controller.getControllerBinding(keyCode)?.let(controller::removeControllerBinding)
        controller.addControllerBinding(
            ExternalControllerBinding().apply {
                setKeyCode(keyCode)
                setBindingCombo(combo)
            },
        )
    }
    with(change.leftStick) {
        deadzone?.let(profile::setLeftStickDeadzone)
        sensitivity?.let(profile::setLeftStickSensitivity)
        deadzoneMode?.let(profile::setLeftStickDeadzoneMode)
        digitalMode?.let(profile::setLeftStickDigitalMode)
    }
    with(change.rightStick) {
        deadzone?.let(profile::setRightStickDeadzone)
        sensitivity?.let(profile::setRightStickSensitivity)
        deadzoneMode?.let(profile::setRightStickDeadzoneMode)
        digitalMode?.let(profile::setRightStickDigitalMode)
    }
    change.cursorSpeed?.let(profile::setCursorSpeed)

    val saved = profile.save()
    // Not saved: go back to what's on disk, so the game doesn't keep half a change.
    if (!saved) manager.reloadProfiles()
    val current = if (saved) profile else manager.getProfile(profile.id)
    if (live && current != null) {
        // Same as saving in the in-game bindings editor.
        PluviaApp.inputControlsView?.setProfilePreservingOverlayVisibility(current)
        PluviaApp.radialMenuCoordinator?.setProfile(current)
        if (change.cursorSpeed != null) PluviaApp.touchpadView?.setSensitivity(current.cursorSpeed)
    }
    if (!saved) throw IllegalStateException("the control profile couldn't be saved; see read_logcat")
    return profile
}

/** Tools to read and change what the physical controller's buttons and sticks do in a game. */
fun Server.registerControllerConfigTools(context: Context) {
    val appContext = context.applicationContext
    val containerIdDescription = "Container id, e.g. STEAM_123 (see list_installed_games). Default: the running game."

    addTool(
        name = "get_controller_config",
        title = "Get controller config",
        description = "Returns what the physical controller does in the running game, or in another one by containerId: " +
            "bindings by input, stick settings and mouse speed (cursorSpeed). An input that isn't in bindings " +
            "reaches the game as a normal gamepad's; so does everything when hasBindings is false. A stick " +
            "bound to a gamepad stick keeps its real direction, so the default left_stick_up with " +
            "GAMEPAD_LEFT_THUMB_DOWN is not upside down. The stick settings only apply when stickSettingsOn is " +
            "true. Controllers in controllersWithTheirOwnBindings ignore these bindings. On-screen controls and " +
            "Steam Controller layouts aren't included.",
        inputSchema = ToolSchema(
            properties = buildJsonObject { prop("containerId", "string", containerIdDescription) },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("get_controller_config") {
            controlsTarget(appContext, request.stringArg("containerId")?.takeIf { it.isNotBlank() }).access {
                buildJsonObject { putControls(this@access, profile()) }
            }
        }
    }

    addTool(
        name = "set_controller_config",
        title = "Set controller config",
        description = "Changes what the physical controller does in the running game, or in another one by containerId. " +
            "Give everything to change in one call: the user is shown the list on the device and must tap Allow " +
            "within 60 s, or nothing is changed. Everything not mentioned stays as it is. A running game uses " +
            "the change right away, and it's kept for this game only. Read get_controller_config first. " +
            "Binding names: KEY_ plus a key (KEY_A, KEY_1, KEY_F1, KEY_SPACE, KEY_ENTER, KEY_ESC, KEY_UP, KEY_CTRL_L, " +
            "KEY_SHIFT_L, KEY_ALT_L, KEY_KP_0, …); MOUSE_LEFT_BUTTON, MOUSE_RIGHT_BUTTON, MOUSE_MIDDLE_BUTTON, " +
            "MOUSE_MOVE_UP/DOWN/LEFT/RIGHT, MOUSE_SCROLL_UP/DOWN; GAMEPAD_BUTTON_A/B/X/Y/L1/R1/L2/R2/L3/R3/START/" +
            "SELECT, GAMEPAD_DPAD_UP/…, GAMEPAD_LEFT_THUMB_UP/…, GAMEPAD_RIGHT_THUMB_UP/…; OPEN_NAVIGATION_MENU, " +
            "SHOW_KEYBOARD, ALT_ENTER, OPEN_RADIAL_MENU, GYRO_MODIFIER; NONE makes the input do nothing. An unknown " +
            "name returns the full list. send_game_input's gamepad steps go straight to the game and skip these " +
            "bindings, so ask the user to try them on the real controller.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("containerId", "string", containerIdDescription)
                prop(
                    "bindings",
                    "object",
                    "What each input should do, by input: ${CONTROLLER_INPUTS.keys.joinToString()}, or ${KEYCODE_PREFIX}N for " +
                        "another Android key code. The value is a binding name, \"$DEFAULT_BINDING\" for the input's " +
                        "default gamepad binding, a list of up to ${BindingCombo.MAX_BINDINGS} names to press together, or an " +
                        "object {bindings: [names], mode: simultaneous|sequence, sequenceDelayMs, stickStrength}. " +
                        "stickStrength (${BindingCombo.MIN_STICK_STRENGTH} to ${BindingCombo.MAX_STICK_STRENGTH}) is how far a button " +
                        "pushes a gamepad stick. E.g. {\"a\": \"KEY_SPACE\", \"y\": [\"KEY_CTRL_L\", \"KEY_S\"], " +
                        "\"dpad_up\": \"GAMEPAD_LEFT_THUMB_UP\"}.",
                )
                val stick = "stick settings, any of deadzone (${ControlsProfile.MIN_STICK_DEADZONE} to ${ControlsProfile.MAX_STICK_DEADZONE}), " +
                    "sensitivity (${ControlsProfile.MIN_STICK_SENSITIVITY} to ${ControlsProfile.MAX_STICK_SENSITIVITY}), deadzoneMode " +
                    "(${StickDeadzoneMode.entries.joinToString("|") { it.jsonName }}) and digitalMode " +
                    "(${StickDigitalMode.entries.joinToString("|") { it.jsonName }})."
                prop(
                    "leftStick",
                    "object",
                    "Left $stick The first change to either stick turns the settings on for both, with a " +
                        "${ControlsProfile.DEFAULT_STICK_DEADZONE} deadzone unless you give another.",
                )
                prop("rightStick", "object", "Right $stick")
                prop(
                    "cursorSpeed",
                    "number",
                    "Mouse speed for inputs bound to MOUSE_MOVE_* and the touchpad, $MIN_CURSOR_SPEED to $MAX_CURSOR_SPEED (1 = normal).",
                )
            },
        ),
        toolAnnotations = controllerWriteAnnotations,
    ) { request ->
        runTool("set_controller_config") {
            val containerId = request.stringArg("containerId")?.takeIf { it.isNotBlank() }
            val arguments = request.params.arguments ?: JsonObject(emptyMap())
            fun objectArg(name: String): JsonObject = when (val value = arguments[name]) {
                null, is JsonNull -> JsonObject(emptyMap())
                is JsonObject -> value
                else -> throw ToolArgumentException("'$name' must be an object")
            }
            val change = ControllerChange(
                bindings = parseBindingChanges(objectArg("bindings")),
                leftStick = parseStickChange(objectArg("leftStick"), "leftStick"),
                rightStick = parseStickChange(objectArg("rightStick"), "rightStick"),
                cursorSpeed = arguments.number("cursorSpeed", "set_controller_config", MIN_CURSOR_SPEED, MAX_CURSOR_SPEED),
            )
            if (change.bindings.isEmpty() && change.cursorSpeed == null &&
                change.leftStick == StickChange() && change.rightStick == StickChange()
            ) {
                throw ToolArgumentException("Nothing to change; give bindings, leftStick, rightStick or cursorSpeed")
            }

            val defaults = DefaultBindings(appContext)
            val target = controlsTarget(appContext, containerId)
            // Kept across the prompt, so a game that's started meanwhile isn't changed instead.
            val targetId = target.container.id
            val lines = target.access { changeLines(defaults, profile(), change) }
            if (lines.isEmpty()) {
                return@runTool target.access {
                    buildJsonObject {
                        put("changed", false)
                        putControls(this@access, profile())
                    }
                }
            }

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val gameName = ContainerUtils.resolveGameName(targetId)
            val approved = McpApprovals.confirm(
                appContext,
                title = localized.getString(R.string.mcp_controls_change_title, gameName),
                text = localized.getString(R.string.mcp_controls_change_text, "$gameName ($targetId)", lines.joinToString("\n")),
                what = "set controls of $targetId",
                canAllowAll = true,
            )
            if (!approved) return@runTool toolError("The change was denied on the device (or not answered within 60 s). Nothing was changed.")

            // The game may have been closed or started, or its controls edited, while the prompt was open.
            val latest = controlsTarget(appContext, targetId)
            latest.access {
                if (changeLines(defaults, profile(), change) != lines) {
                    toolError("The controls changed on the device while waiting for approval; nothing was changed. Read them again and retry.")
                } else {
                    val profile = write(appContext, defaults, change)
                    Timber.tag(TAG).i("set_controller_config %s: %d changes, live=%s", targetId, lines.size, live)
                    buildJsonObject {
                        put("changed", true)
                        put("changes", buildJsonArray { lines.forEach { add(JsonPrimitive(it)) } })
                        putControls(this@access, profile)
                    }
                }
            }
        }
    }
}
