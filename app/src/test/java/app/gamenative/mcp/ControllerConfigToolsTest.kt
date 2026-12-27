package app.gamenative.mcp

import android.view.KeyEvent
import app.gamenative.mcp.tools.BindingDiff
import app.gamenative.mcp.tools.CONTROLLER_INPUTS
import app.gamenative.mcp.tools.PROMPT_ROW_CHARS
import app.gamenative.mcp.tools.StickChange
import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.bindingPromptLines
import app.gamenative.mcp.tools.comboJson
import app.gamenative.mcp.tools.controllerInputName
import app.gamenative.mcp.tools.parseBindingChanges
import app.gamenative.mcp.tools.parseControllerInput
import app.gamenative.mcp.tools.parseStickChange
import app.gamenative.mcp.tools.promptRows
import com.winlator.inputcontrols.Binding
import com.winlator.inputcontrols.BindingCombo
import com.winlator.inputcontrols.ControlsProfile.StickDeadzoneMode
import com.winlator.inputcontrols.ControlsProfile.StickDigitalMode
import com.winlator.inputcontrols.ExternalControllerBinding
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ControllerConfigToolsTest {
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun combo(value: String): BindingCombo? = parseBindingChanges(json("""{"a": $value}""")).single().combo

    private fun assertRejected(bindings: String) {
        assertThrows(ToolArgumentException::class.java) { parseBindingChanges(json(bindings)) }
    }

    @Test fun inputNamesRoundTrip() {
        CONTROLLER_INPUTS.forEach { (name, code) ->
            assertEquals(code, parseControllerInput(name))
            assertEquals(name, controllerInputName(code))
        }
        assertEquals("keycode_188", controllerInputName(188))
        assertEquals(188, parseControllerInput("keycode_188"))
    }

    @Test fun inputsAcceptSendGameInputNames() {
        assertEquals(KeyEvent.KEYCODE_BUTTON_L1, parseControllerInput("L1"))
        assertEquals(KeyEvent.KEYCODE_BUTTON_SELECT, parseControllerInput("select"))
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, parseControllerInput("up"))
    }

    @Test fun stickUpIsThePhysicalUp() {
        // The code called POSITIVE is what the handler looks up when the stick is pushed up.
        assertEquals(ExternalControllerBinding.AXIS_Y_POSITIVE.toInt(), CONTROLLER_INPUTS["left_stick_up"])
        assertEquals(ExternalControllerBinding.AXIS_RZ_NEGATIVE.toInt(), CONTROLLER_INPUTS["right_stick_down"])
        assertEquals(ExternalControllerBinding.AXIS_X_NEGATIVE.toInt(), CONTROLLER_INPUTS["left_stick_left"])
    }

    @Test fun badInputsAreRejected() {
        listOf("", "q", "keycode_", "keycode_0", "keycode_-1", "keycode_99999").forEach { name ->
            assertThrows(ToolArgumentException::class.java) { parseControllerInput(name) }
        }
    }

    @Test fun bindingsParse() {
        assertEquals(BindingCombo.of(Binding.KEY_SPACE), combo("\"key_space\""))
        assertEquals(BindingCombo.none(), combo("\"NONE\""))
        assertNull(combo("\"DEFAULT\""))
        assertEquals(listOf(Binding.KEY_CTRL_L, Binding.KEY_S), combo("""["KEY_S", "KEY_CTRL_L"]""")?.bindings)
        val sequence = combo("""{"bindings": ["KEY_A", "KEY_B"], "mode": "sequence", "sequenceDelayMs": 200}""")
        assertEquals(BindingCombo.fromBindings(listOf(Binding.KEY_A, Binding.KEY_B), BindingCombo.Mode.SEQUENCE, 200), sequence)
        assertEquals(0.5f, combo("""{"bindings": ["GAMEPAD_LEFT_THUMB_UP"], "stickStrength": 0.5}""")?.stickStrength)
    }

    @Test fun bindingsReadBackAsTheyWereGiven() {
        listOf(
            "\"KEY_SPACE\"",
            "\"NONE\"",
            """["KEY_CTRL_L","KEY_S"]""",
            """{"bindings":["KEY_A","KEY_B"],"mode":"sequence","sequenceDelayMs":200}""",
            """{"bindings":["GAMEPAD_LEFT_THUMB_UP"],"stickStrength":0.5}""",
        ).forEach { value -> assertEquals(value, comboJson(combo(value)!!).toString()) }
    }

    @Test fun badBindingsAreRejected() {
        assertRejected("""{"a": "KEY_NOPE"}""")
        assertRejected("""{"a": null}""")
        assertRejected("""{"a": 5}""")
        assertRejected("""{"a": []}""")
        assertRejected("""{"a": ["KEY_A", "KEY_A"]}""")
        assertRejected("""{"a": ["KEY_A", "NONE"]}""")
        assertRejected("""{"a": ["KEY_A", "KEY_B", "KEY_C", "KEY_D"]}""")
        assertRejected("""{"a": {"bindings": ["KEY_A"], "mode": "later"}}""")
        assertRejected("""{"a": {"bindings": ["KEY_A"], "sequenceDelayMs": 5}}""")
        assertRejected("""{"a": {"binding": "KEY_A"}}""")
        // The same button under two names.
        assertRejected("""{"lb": "KEY_A", "l1": "KEY_B"}""")
    }

    @Test fun stickSettingsParse() {
        assertEquals(StickChange(), parseStickChange(json("{}"), "leftStick"))
        assertEquals(
            StickChange(0.2f, 1.5f, StickDeadzoneMode.CIRCULAR, StickDigitalMode.EIGHT_WAY),
            parseStickChange(
                json("""{"deadzone": 0.2, "sensitivity": 1.5, "deadzoneMode": "circular", "digitalMode": "eight_way"}"""),
                "leftStick",
            ),
        )
        listOf("""{"deadzone": 2}""", """{"sensitivity": "1"}""", """{"digitalMode": "both"}""", """{"dead": 0.1}""").forEach { bad ->
            assertThrows(ToolArgumentException::class.java) { parseStickChange(json(bad), "leftStick") }
        }
    }

    private fun diff(input: String, before: Binding?, after: Binding, default: Binding = Binding.NONE, strength: Float = 1f) = BindingDiff(
        parseControllerInput(input),
        before?.let { BindingCombo.of(it) },
        BindingCombo.of(after).withStickStrength(strength),
        BindingCombo.of(default),
    )

    /** [bindings] are for up, left, down and right. */
    private fun directions(prefix: String, vararg bindings: Binding, strength: Float = 1f) =
        listOf("up", "left", "down", "right").zip(bindings).map { (direction, binding) ->
            diff("${prefix}_$direction", Binding.NONE, binding, strength = strength)
        }

    @Test fun promptOnlyShowsOldBindingsThatWereCustom() {
        val normal = diff("a", Binding.GAMEPAD_BUTTON_A, Binding.KEY_SPACE, default = Binding.GAMEPAD_BUTTON_A)
        val custom = diff("b", Binding.KEY_E, Binding.MOUSE_LEFT_BUTTON, default = Binding.GAMEPAD_BUTTON_B)
        val unbound = diff("c", null, Binding.NONE, default = Binding.GAMEPAD_BUTTON_X)
        assertEquals(
            listOf("a: SPACE", "b: MOUSE LEFT BUTTON (was E)", "c: nothing"),
            bindingPromptLines(listOf(normal, custom, unbound)),
        )
    }

    @Test fun promptPutsDirectionsOnOneLine() {
        val wasd = directions("dpad", Binding.KEY_W, Binding.KEY_A, Binding.KEY_S, Binding.KEY_D)
        assertEquals(listOf("d-pad: WASD"), bindingPromptLines(wasd))
        val mixed = directions("left_stick", Binding.KEY_I, Binding.KEY_J, Binding.KEY_K, Binding.KEY_L)
        assertEquals(listOf("left stick: ↑ I, ← J, ↓ K, → L"), bindingPromptLines(mixed))
        assertEquals(listOf("d-pad: ↑ W, → D"), bindingPromptLines(listOf(wasd[3], wasd[0])))
        val walk = directions(
            "dpad",
            Binding.GAMEPAD_LEFT_THUMB_UP,
            Binding.GAMEPAD_LEFT_THUMB_LEFT,
            Binding.GAMEPAD_LEFT_THUMB_DOWN,
            Binding.GAMEPAD_LEFT_THUMB_RIGHT,
            strength = 0.5f,
        )
        assertEquals(listOf("d-pad: gamepad left stick (50%)"), bindingPromptLines(walk))
        val custom = wasd.map { it.copy(before = BindingCombo.of(Binding.KEY_1)) }
        assertEquals(listOf("d-pad: WASD (was ↑ 1, ← 1, ↓ 1, → 1)"), bindingPromptLines(custom))
    }

    @Test fun upsideDownPairsOnlyCountForSticks() {
        // The default profile stores the sticks with up and down swapped; they still work the right way round.
        val swapped = arrayOf(
            Binding.GAMEPAD_LEFT_THUMB_DOWN,
            Binding.GAMEPAD_LEFT_THUMB_LEFT,
            Binding.GAMEPAD_LEFT_THUMB_UP,
            Binding.GAMEPAD_LEFT_THUMB_RIGHT,
        )
        assertEquals(listOf("right stick: gamepad left stick"), bindingPromptLines(directions("right_stick", *swapped)))
        assertEquals(
            listOf("d-pad: ↑ LEFT THUMB DOWN, ← LEFT THUMB LEFT, ↓ LEFT THUMB UP, → LEFT THUMB RIGHT"),
            bindingPromptLines(directions("dpad", *swapped)),
        )
    }

    @Test fun promptRowsCountWrappedLines() {
        assertEquals(0, promptRows(emptyList()))
        assertEquals(2, promptRows(listOf("a: SPACE", "b: E")))
        assertEquals(3, promptRows(listOf("x".repeat(PROMPT_ROW_CHARS), "x".repeat(PROMPT_ROW_CHARS + 1))))
    }
}
