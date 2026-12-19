package app.gamenative.mcp

import app.gamenative.mcp.tools.InputStep
import app.gamenative.mcp.tools.MAX_INPUT_STEPS
import app.gamenative.mcp.tools.MAX_INPUT_WAIT_MS
import app.gamenative.mcp.tools.MouseButton
import app.gamenative.mcp.tools.PressAction
import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.parseInputSteps
import app.gamenative.mcp.tools.parseKeyName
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
}
