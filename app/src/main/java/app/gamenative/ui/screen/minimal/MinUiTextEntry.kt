package app.gamenative.ui.screen.minimal

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/**
 * A MinUI screen with one text field (soft keyboard opens on show). The A button / A pill / the
 * keyboard's Done calls [onDone] with the text, which may be empty; B / back calls [onCancel],
 * also with the text so far. Enter and the dpad still type and move the cursor, so only the
 * gamepad A/B buttons act here.
 */
@Composable
fun MinUiTextEntry(
    title: String,
    label: String,
    onDone: (String) -> Unit,
    onCancel: (String) -> Unit,
    initial: String = "",
    maxLength: Int = 500,
    doneLabel: String = "CONTINUE",
    keyboardType: KeyboardType = KeyboardType.Unspecified,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.Sentences,
    /** Masks the text, for keys and passwords. */
    secret: Boolean = false,
) {
    val m = rememberMinUiMetrics()
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
    val done = {
        keyboard?.hide()
        onDone(text)
    }
    val onBack = {
        keyboard?.hide()
        onCancel(text)
    }
    BackHandler(onBack = onBack)
    MinUiScrim {
        Column(modifier = Modifier.fillMaxSize()) {
            MinUiTopBar(title = title)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = m.gutter, vertical = m.gutter * 0.5f),
            ) {
                Text(text = label, color = MinUiColors.Dim, fontFamily = MinUiFont, fontSize = m.smallText)
                Box(
                    modifier = Modifier
                        .padding(top = m.gutter * 0.3f)
                        .fillMaxWidth()
                        .heightIn(min = m.rowHeight * 2)
                        .border(1.dp, MinUiColors.Dim, RoundedCornerShape(8.dp))
                        .padding(m.gutter * 0.4f),
                ) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it.take(maxLength) },
                        textStyle = TextStyle(color = MinUiColors.Text, fontFamily = MinUiFont, fontSize = m.text),
                        cursorBrush = SolidColor(MinUiColors.Text),
                        keyboardOptions = KeyboardOptions(
                            capitalization = capitalization,
                            keyboardType = keyboardType,
                            imeAction = ImeAction.Done,
                        ),
                        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardActions = KeyboardActions(onDone = { done() }),
                        maxLines = 6,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus)
                            .onPreviewKeyEvent { event ->
                                val native = event.nativeKeyEvent
                                val handler: (() -> Unit)? = when (native.keyCode) {
                                    KeyEvent.KEYCODE_BUTTON_A -> done
                                    KeyEvent.KEYCODE_BUTTON_B -> onBack
                                    else -> null
                                }
                                if (handler == null) return@onPreviewKeyEvent false
                                if (native.action == KeyEvent.ACTION_DOWN) handler()
                                true
                            },
                    )
                }
                Text(
                    text = "${text.length} / $maxLength",
                    color = MinUiColors.Dim,
                    fontFamily = MinUiFont,
                    fontSize = m.smallText,
                    modifier = Modifier.padding(top = m.gutter * 0.2f),
                )
            }
            MinUiHintBar(
                left = listOf(MinUiHint("B", "BACK", onBack)),
                right = listOf(MinUiHint("A", doneLabel) { done() }),
                modifier = Modifier.height(m.rowHeight),
            )
        }
    }
}
