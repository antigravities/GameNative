package app.gamenative.mcp

import android.view.KeyEvent
import app.gamenative.mcp.tools.CONTROLLER_INPUTS
import app.gamenative.mcp.tools.DEFAULT_PAD_HOLD_MS
import app.gamenative.mcp.tools.InputStep
import app.gamenative.mcp.tools.MAX_INPUT_STEPS
import app.gamenative.mcp.tools.MAX_INPUT_WAIT_MS
import app.gamenative.mcp.tools.MouseButton
import app.gamenative.mcp.tools.PAD_RELEASE_MS
import app.gamenative.mcp.tools.PadButton
import app.gamenative.mcp.tools.PressAction
import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.parseInputSteps
import app.gamenative.mcp.tools.parseKeyName
import app.gamenative.mcp.tools.plainPadButton
import app.gamenative.mcp.tools.setButton
import app.gamenative.mcp.tools.stepWaitMs
import app.gamenative.mcp.tools.stickPosition
import com.winlator.inputcontrols.GamepadState
import com.winlator.xserver.XKeycode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InputToolsTest {
    private fun steps(json: String) = parseInputSteps(Json.parseToJsonElement(json) as JsonArray)

    @Test fun keyNamesIgnoreCaseAndPrefix() {
        assertEquals(XKeycode.KEY_W, parseKeyName("w"))
        assertEquals(XKeycode.KEY_W, parseKeyName("KEY_W"))
        assertEquals(XKeycode.KEY_F5, parseKeyName("f5"))
        assertEquals(XKeycode.KEY_UP, parseKeyName("Up"))
        assertEquals(XKeycode.KEY_1, parseKeyName("1"))
    }

    @Test fun keyAliases() {
        assertEquals(XKeycode.KEY_ESC, parseKeyName("Escape"))
        assertEquals(XKeycode.KEY_BKSP, parseKeyName("backspace"))
        assertEquals(XKeycode.KEY_DEL, parseKeyName("delete"))
        assertEquals(XKeycode.KEY_ENTER, parseKeyName("return"))
        assertEquals(XKeycode.KEY_PRIOR, parseKeyName("page up"))
        assertEquals(XKeycode.KEY_NEXT, parseKeyName("PageDown"))
        assertEquals(XKeycode.KEY_CTRL_L, parseKeyName("ctrl"))
        assertEquals(XKeycode.KEY_SHIFT_L, parseKeyName("shift"))
        assertEquals(XKeycode.KEY_ALT_L, parseKeyName("alt"))
    }

    @Test fun unknownAndMarkerKeysRejected() {
        assertNull(parseKeyName("hyper"))
        assertNull(parseKeyName(""))
        assertNull(parseKeyName("NONE"))
        assertNull(parseKeyName("MAX"))
    }

    @Test fun parsesEveryStepType() {
        val s = steps(
            """[
              {"type":"key","key":"esc"},
              {"type":"key","key":"w","action":"down"},
              {"type":"text","text":"hi"},
              {"type":"move","x":10,"y":20},
              {"type":"move_relative","dx":-5},
              {"type":"click","button":"right","x":1,"y":2},
              {"type":"scroll","direction":"down","amount":3},
              {"type":"wait","ms":100}
            ]""",
        )
        assertEquals(InputStep.Key(listOf(XKeycode.KEY_ESC), PressAction.TAP, 50), s[0])
        assertEquals(InputStep.Key(listOf(XKeycode.KEY_W), PressAction.DOWN, 50), s[1])
        assertEquals(InputStep.Text("hi"), s[2])
        assertEquals(InputStep.Move(10, 20), s[3])
        assertEquals(InputStep.MoveRelative(-5, 0), s[4])
        assertEquals(InputStep.Click(MouseButton.RIGHT, PressAction.TAP, 1, 2, 50), s[5])
        assertEquals(InputStep.Scroll(up = false, amount = 3), s[6])
        assertEquals(InputStep.Wait(100), s[7])
    }

    @Test fun badStepNamesItsNumber() {
        val e = assertThrows(ToolArgumentException::class.java) {
            steps("""[{"type":"wait","ms":1},{"type":"key","key":"nope"}]""")
        }
        assertTrue(e.message!!.startsWith("Step 2"))
    }

    @Test fun keyCombos() {
        val s = steps(
            """[
              {"type":"key","key":"ctrl+shift+esc"},
              {"type":"key","key":" Alt + Enter ","action":"down"}
            ]""",
        )
        assertEquals(
            InputStep.Key(listOf(XKeycode.KEY_CTRL_L, XKeycode.KEY_SHIFT_L, XKeycode.KEY_ESC), PressAction.TAP, 50),
            s[0],
        )
        assertEquals(InputStep.Key(listOf(XKeycode.KEY_ALT_L, XKeycode.KEY_ENTER), PressAction.DOWN, 50), s[1])
    }

    @Test fun badCombosRejected() {
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"key","key":"ctrl+"}]""") }
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"key","key":"ctrl+foo"}]""") }
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"key","key":"ctrl+control"}]""") }
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"key","key":"a+b+c+d+e+f+g"}]""") }
    }

    @Test fun clickNeedsBothCoordinates() {
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"click","x":5}]""") }
    }

    @Test fun gamepadSteps() {
        val s = steps(
            """[
              {"type":"gamepad","button":"A"},
              {"type":"gamepad","button":"down + dpad_right","action":"down"},
              {"type":"stick","x":-1},
              {"type":"stick","stick":"right","x":0.5,"y":1,"holdMs":300},
              {"type":"stick","action":"up"}
            ]""",
        )
        assertEquals(InputStep.Pad(listOf(PadButton.A), PressAction.TAP, DEFAULT_PAD_HOLD_MS), s[0])
        assertEquals(InputStep.Pad(listOf(PadButton.DOWN, PadButton.RIGHT), PressAction.DOWN, DEFAULT_PAD_HOLD_MS), s[1])
        assertEquals(InputStep.Stick(false, -1f, 0f, PressAction.TAP, DEFAULT_PAD_HOLD_MS), s[2])
        assertEquals(InputStep.Stick(true, 0.5f, 1f, PressAction.TAP, 300), s[3])
        assertEquals(InputStep.Stick(false, 0f, 0f, PressAction.UP, DEFAULT_PAD_HOLD_MS), s[4])
        assertEquals(300 + PAD_RELEASE_MS, stepWaitMs(s[3]))
    }

    @Test fun badGamepadStepsRejected() {
        listOf(
            """{"type":"gamepad"}""",
            """{"type":"gamepad","button":"z"}""",
            """{"type":"gamepad","button":"a+"}""",
            """{"type":"gamepad","button":"lt+l2"}""",
            """{"type":"stick"}""",
            """{"type":"stick","x":1.5}""",
            """{"type":"stick","x":"1"}""",
            """{"type":"stick","stick":"middle","x":1}""",
        ).forEach { step -> assertThrows(step, ToolArgumentException::class.java) { steps("[$step]") } }
    }

    @Test fun everyPadButtonPressesAndReleases() {
        PadButton.entries.forEach { button ->
            val pad = GamepadState()
            fun touched() = pad.buttons.toInt() != 0 || pad.dpad.any { it } || pad.triggerL != 0f || pad.triggerR != 0f
            pad.setButton(button, true)
            assertTrue(button.id, touched())
            pad.setButton(button, false)
            assertTrue(button.id, !touched())
        }
    }

    @Test fun limits() {
        assertThrows(ToolArgumentException::class.java) { steps("[]") }
        val tooMany = (1..MAX_INPUT_STEPS + 1).joinToString(",", "[", "]") { """{"type":"wait","ms":0}""" }
        assertThrows(ToolArgumentException::class.java) { steps(tooMany) }
        assertThrows(ToolArgumentException::class.java) {
            steps("""[{"type":"wait","ms":${MAX_INPUT_WAIT_MS}},{"type":"key","key":"a"}]""")
        }
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"wait","ms":-1}]""") }
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"scroll","direction":"up","amount":0}]""") }
        assertThrows(ToolArgumentException::class.java) { steps("""[{"type":"move","x":"10","y":2}]""") }
    }

    @Test fun controllerStepsUseBindingNames() {
        val s = steps(
            """[{"type":"controller","input":"rb"},{"type":"controller","input":"left_stick_up+dpad_left","action":"down","holdMs":5}]""",
        )
        assertEquals(InputStep.Controller(listOf(KeyEvent.KEYCODE_BUTTON_R1), PressAction.TAP, DEFAULT_PAD_HOLD_MS), s[0])
        assertEquals(
            InputStep.Controller(
                listOf(CONTROLLER_INPUTS.getValue("left_stick_up"), KeyEvent.KEYCODE_DPAD_LEFT),
                PressAction.DOWN,
                5,
            ),
            s[1],
        )
        assertEquals(DEFAULT_PAD_HOLD_MS + PAD_RELEASE_MS, stepWaitMs(s[0]))
        listOf("""{"type":"controller"}""", """{"type":"controller","input":"q"}""", """{"type":"controller","input":"lb+l1"}""").forEach {
            assertThrows(ToolArgumentException::class.java) { steps("[$it]") }
        }
    }

    @Test fun controllerInputsWithoutBindings() {
        assertEquals(PadButton.RB, plainPadButton(KeyEvent.KEYCODE_BUTTON_R1))
        assertEquals(PadButton.LEFT, plainPadButton(KeyEvent.KEYCODE_DPAD_LEFT))
        assertNull(plainPadButton(CONTROLLER_INPUTS.getValue("left_stick_left")))
        assertNull(plainPadButton(KeyEvent.KEYCODE_BUTTON_C))
        val held = setOf(CONTROLLER_INPUTS.getValue("left_stick_up"), CONTROLLER_INPUTS.getValue("left_stick_right"))
        assertEquals(1f to -1f, stickPosition(held, right = false))
        assertEquals(0f to 0f, stickPosition(held, right = true))
    }
}
