package app.gamenative.ui.screen.minimal

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.style.TextAlign
import app.gamenative.ui.screen.minimal.MinimalHiddenGames.Input

/** Keys that keep their usual system meaning in these dialogs (back is handled by BackHandler). */
private val PASS_THROUGH = setOf(
    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_HOME,
    KeyEvent.KEYCODE_POWER,
    KeyEvent.KEYCODE_VOLUME_UP,
    KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_VOLUME_MUTE,
)

private fun codeInput(keyCode: Int): Input = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BUTTON_L1 -> Input.L
    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_R1 -> Input.R
    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> Input.A
    KeyEvent.KEYCODE_BUTTON_B -> Input.B
    else -> Input.OTHER
}

/**
 * "Please enter the unhide code": every button press is one step of the code (dots show how many
 * so far, not whether they're right). After [MinimalHiddenGames.CODE]'s length, [onUnlock] if it
 * matched, otherwise [onDismiss]. Back cancels. Render as a sibling of the screen's key root.
 */
@Composable
fun MinUiUnhideCode(onUnlock: () -> Unit, onDismiss: () -> Unit) {
    val m = rememberMinUiMetrics()
    val length = MinimalHiddenGames.CODE.size
    var inputs by remember { mutableStateOf(emptyList<Input>()) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackHandler(onBack = onDismiss)
    MinUiScrim(
        modifier = Modifier
            .focusRequester(focus)
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (native.keyCode in PASS_THROUGH) return@onPreviewKeyEvent false
                // One step per press: ignore key-ups and auto-repeat, but still swallow them.
                if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0 && inputs.size < length) {
                    val next = inputs + codeInput(native.keyCode)
                    inputs = next
                    if (next.size == length) {
                        if (MinimalHiddenGames.matches(next)) onUnlock() else onDismiss()
                    }
                }
                true
            }
            .focusable(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MinUiTopBar()
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Please enter the unhide code",
                    color = MinUiColors.Text,
                    fontFamily = MinUiFont,
                    fontSize = m.smallText,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(m.gutter))
                Row(horizontalArrangement = Arrangement.spacedBy(m.gutter * 0.4f)) {
                    repeat(length) { i ->
                        Box(
                            Modifier
                                .size(m.gutter * 0.5f)
                                .background(if (i < inputs.size) MinUiColors.Text else MinUiColors.HintPill, CircleShape),
                        )
                    }
                }
            }
            Spacer(Modifier.height(m.rowHeight))
        }
    }
}

/**
 * Shown the first time a game is hidden: explains how to see hidden games again. Only Y (or its
 * pill) confirms; any other button, back, or the B pill cancels.
 */
@Composable
fun MinUiHideIntro(name: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val m = rememberMinUiMetrics()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackHandler(onBack = onCancel)
    MinUiScrim(
        modifier = Modifier
            .focusRequester(focus)
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (native.keyCode in PASS_THROUGH) return@onPreviewKeyEvent false
                if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                    if (native.keyCode == KeyEvent.KEYCODE_BUTTON_Y) onConfirm() else onCancel()
                }
                true
            }
            .focusable(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MinUiTopBar(title = "Hide $name")
            MinUiMessage(
                "Hidden games only show up after pressing SELECT twice and entering " +
                    "${MinimalHiddenGames.CODE_TEXT}.\n\n" +
                    "To unhide a game, show hidden games, select it, then START → Unhide game.",
                Modifier.weight(1f).fillMaxWidth(),
                note = "Hidden games are hidden again when the screen locks or GameNative goes to the background.",
            )
            MinUiHintBar(
                left = listOf(MinUiHint("B", "CANCEL", onCancel)),
                right = listOf(MinUiHint("Y", "CONFIRM", onConfirm)),
                modifier = Modifier.height(m.rowHeight),
            )
        }
    }
}
