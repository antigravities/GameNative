package app.gamenative.inputcontrols

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import app.gamenative.PluviaApp
import com.winlator.container.Container
import com.winlator.inputcontrols.Binding
import com.winlator.inputcontrols.BindingCombo
import com.winlator.inputcontrols.ControlsProfile
import com.winlator.inputcontrols.ExternalController
import com.winlator.inputcontrols.ExternalControllerBinding
import com.winlator.inputcontrols.InputControlsManager

/**
 * Physical controller bindings standing in for the Steam Input templates the real client would use.
 * The Steam emulator only feeds Steam Input actions to games that ask for them, so a keyboard/mouse
 * template does nothing there; these write the same idea into the game's own control profile instead.
 * The gamepad templates (FPS, joystick, gamepad with camera) map a regular pad straight to XInput,
 * which the default bindings already do, so they have no preset.
 */
object SteamTemplateControls {
    enum class Preset {
        /** No template at all, so the game expects a mouse: left stick moves it, A/B click. */
        MOUSE,
        /** Valve's "Keyboard (WASD) and Mouse" template, as it maps a regular pad. */
        WASD,
    }

    /** The preset for an app's steamcontrollertemplateindex, or null when the default bindings already match. */
    fun presetFor(templateIndex: Int): Preset? = when (templateIndex) {
        0 -> Preset.MOUSE
        6 -> Preset.WASD
        else -> null
    }

    private fun stick(axis: Int, sign: Int) = ExternalControllerBinding.getKeyCodeForAxis(axis, sign.toByte())

    private val LEFT_UP = stick(MotionEvent.AXIS_Y, -1)
    private val LEFT_DOWN = stick(MotionEvent.AXIS_Y, 1)
    private val LEFT_LEFT = stick(MotionEvent.AXIS_X, -1)
    private val LEFT_RIGHT = stick(MotionEvent.AXIS_X, 1)
    private val RIGHT_UP = stick(MotionEvent.AXIS_RZ, -1)
    private val RIGHT_DOWN = stick(MotionEvent.AXIS_RZ, 1)
    private val RIGHT_LEFT = stick(MotionEvent.AXIS_Z, -1)
    private val RIGHT_RIGHT = stick(MotionEvent.AXIS_Z, 1)

    /** The Retroid Pocket Classic has a dpad but no sticks, same model match as its game fixes. */
    private fun isRetroidPocketClassic(): Boolean =
        android.os.Build.MODEL.orEmpty().lowercase().filter { it.isLetterOrDigit() }.contains("retroidpocketclassic")

    private val LEFT_STICK_TO_DPAD = mapOf(
        LEFT_UP to KeyEvent.KEYCODE_DPAD_UP,
        LEFT_DOWN to KeyEvent.KEYCODE_DPAD_DOWN,
        LEFT_LEFT to KeyEvent.KEYCODE_DPAD_LEFT,
        LEFT_RIGHT to KeyEvent.KEYCODE_DPAD_RIGHT,
    )

    /** [presetBindings], with the dpad doing what the left stick does on devices that have no sticks. */
    private fun bindingsFor(preset: Preset): Map<Int, Binding> {
        val bindings = presetBindings(preset)
        if (!isRetroidPocketClassic()) return bindings
        return bindings + LEFT_STICK_TO_DPAD.mapNotNull { (stick, dpad) -> bindings[stick]?.let { dpad to it } }
    }

    private fun presetBindings(preset: Preset): Map<Int, Binding> = when (preset) {
        Preset.MOUSE -> mapOf(
            LEFT_UP to Binding.MOUSE_MOVE_UP,
            LEFT_DOWN to Binding.MOUSE_MOVE_DOWN,
            LEFT_LEFT to Binding.MOUSE_MOVE_LEFT,
            LEFT_RIGHT to Binding.MOUSE_MOVE_RIGHT,
            KeyEvent.KEYCODE_BUTTON_A to Binding.MOUSE_LEFT_BUTTON,
            KeyEvent.KEYCODE_BUTTON_B to Binding.MOUSE_RIGHT_BUTTON,
        )
        // Taken from assets/steaminput/controller_xboxone_wasd.vdf.
        Preset.WASD -> mapOf(
            KeyEvent.KEYCODE_BUTTON_A to Binding.KEY_SPACE,
            KeyEvent.KEYCODE_BUTTON_B to Binding.KEY_E,
            KeyEvent.KEYCODE_BUTTON_X to Binding.KEY_R,
            KeyEvent.KEYCODE_BUTTON_Y to Binding.KEY_F,
            KeyEvent.KEYCODE_DPAD_UP to Binding.KEY_1,
            KeyEvent.KEYCODE_DPAD_RIGHT to Binding.KEY_2,
            KeyEvent.KEYCODE_DPAD_DOWN to Binding.KEY_3,
            KeyEvent.KEYCODE_DPAD_LEFT to Binding.KEY_4,
            LEFT_UP to Binding.KEY_W,
            LEFT_DOWN to Binding.KEY_S,
            LEFT_LEFT to Binding.KEY_A,
            LEFT_RIGHT to Binding.KEY_D,
            KeyEvent.KEYCODE_BUTTON_THUMBL to Binding.KEY_SHIFT_L,
            RIGHT_UP to Binding.MOUSE_MOVE_UP,
            RIGHT_DOWN to Binding.MOUSE_MOVE_DOWN,
            RIGHT_LEFT to Binding.MOUSE_MOVE_LEFT,
            RIGHT_RIGHT to Binding.MOUSE_MOVE_RIGHT,
            KeyEvent.KEYCODE_BUTTON_THUMBR to Binding.MOUSE_LEFT_BUTTON,
            KeyEvent.KEYCODE_BUTTON_L2 to Binding.MOUSE_RIGHT_BUTTON,
            KeyEvent.KEYCODE_BUTTON_R2 to Binding.MOUSE_LEFT_BUTTON,
            KeyEvent.KEYCODE_BUTTON_START to Binding.KEY_ESC,
            KeyEvent.KEYCODE_BUTTON_SELECT to Binding.KEY_TAB,
            KeyEvent.KEYCODE_BUTTON_L1 to Binding.MOUSE_SCROLL_DOWN,
            KeyEvent.KEYCODE_BUTTON_R1 to Binding.MOUSE_SCROLL_UP,
        )
    }

    /**
     * Writes [preset] into the container's own control profile, over the existing physical controller
     * bindings for the same inputs and leaving the rest alone. Returns false if the profile couldn't be
     * loaded or saved. Blocking, call off the main thread.
     */
    fun apply(context: Context, container: Container, preset: Preset): Boolean {
        val manager = PluviaApp.inputControlsManager ?: InputControlsManager(context)
        val profile = runCatching { ControlProfileService.ensureWorkingProfile(context, container, manager) }
            .onFailure { Log.e("gncontrol", "No working profile for ${container.id}", it) }
            .getOrNull() ?: return false
        val controller = wildcardController(context, profile)
        for ((keyCode, binding) in bindingsFor(preset)) {
            controller.getControllerBinding(keyCode)?.let(controller::removeControllerBinding)
            controller.addControllerBinding(
                ExternalControllerBinding().apply {
                    setKeyCode(keyCode)
                    setBindingCombo(BindingCombo.of(binding))
                },
            )
        }
        if (!profile.save()) return false
        container.putExtra("profileId", profile.id.toString())
        container.saveData()
        Log.d("gncontrol", "Applied $preset controls to ${container.id} in profile ${profile.id}")
        return true
    }

    /**
     * The profile's catch-all physical controller, created from the default profile's bindings (with the
     * Home button opening the menu) when it doesn't exist yet. Same starting point as the bindings editor.
     */
    fun wildcardController(context: Context, profile: ControlsProfile): ExternalController {
        profile.getController("*")?.let { return it }
        val controller = profile.addController("*")
        val defaultController = InputControlsManager(context).getProfile(0)?.getControllers()?.firstOrNull()
        defaultController?.getControllerBindings()?.forEach { binding ->
            controller.addControllerBinding(
                ExternalControllerBinding().apply {
                    setKeyCode(binding.getKeyCodeForAxis())
                    setBindingCombo(binding.getBindingCombo())
                },
            )
        }
        controller.getControllerBinding(KeyEvent.KEYCODE_BUTTON_MODE)?.let(controller::removeControllerBinding)
        controller.addControllerBinding(
            ExternalControllerBinding().apply {
                setKeyCode(KeyEvent.KEYCODE_BUTTON_MODE)
                setBinding(Binding.OPEN_NAVIGATION_MENU)
            },
        )
        return controller
    }
}
