package app.gamenative.ui.screen.minimal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gamenative.ui.screen.settings.readTail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** [checked] with [index] flipped; unchanged when that would leave nothing checked and [allowEmpty] is false. */
internal fun toggleChecked(checked: Set<Int>, index: Int, allowEmpty: Boolean): Set<Int> {
    if (index !in checked) return checked + index
    val rest = checked - index
    return if (rest.isEmpty() && !allowEmpty) checked else rest
}

/**
 * A MinUI list of checkboxes. A (or tapping the selected row) toggles and reports the new set to
 * [onChange] straight away; B / back closes.
 */
@Composable
fun MinUiChecklist(
    title: String,
    items: List<String>,
    initial: Set<Int>,
    onChange: (Set<Int>) -> Unit,
    onDismiss: () -> Unit,
    allowEmpty: Boolean = true,
) {
    val m = rememberMinUiMetrics()
    var checked by remember { mutableStateOf(initial) }
    var pageSize by remember { mutableStateOf(6) }
    var state by remember(items.size) { mutableStateOf(MinUiListState(size = items.size, pageSize = pageSize)) }
    LaunchedEffect(pageSize) { state = state.resized(items.size, pageSize) }
    val toggle: (Int) -> Unit = { index ->
        if (index in items.indices) {
            val next = toggleChecked(checked, index, allowEmpty)
            if (next != checked) {
                checked = next
                onChange(next)
            }
        }
    }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackHandler(onBack = onDismiss)
    MinUiScrim(
        modifier = Modifier
            .focusRequester(focus)
            .minUiKeys(
                onUp = { state = state.moveBy(-1) },
                onDown = { state = state.moveBy(1) },
                onPageUp = { state = state.pageBy(-1) },
                onPageDown = { state = state.pageBy(1) },
                onA = { toggle(state.selected) },
                onB = onDismiss,
                onStart = onDismiss,
            )
            .focusable(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MinUiTopBar(title = title)
            MinUiList(
                items = items.indices.toList(),
                state = state,
                label = { items[it] },
                leading = { index -> checkboxGlyph(index in checked) },
                onSelectedChange = { state = state.copy(selected = it) },
                onActivate = toggle,
                onPageSize = { pageSize = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            MinUiHintBar(
                left = listOf(MinUiHint("B", "BACK", onDismiss)),
                right = listOf(MinUiHint("A", "TOGGLE") { toggle(state.selected) }),
                modifier = Modifier.height(m.rowHeight),
            )
        }
    }
}

/** An outlined square in the row's colour, filled when [checked]. */
private fun checkboxGlyph(checked: Boolean): @Composable (Color, Dp) -> Unit = { color, size ->
    Box(
        Modifier
            .size(size * 0.8f)
            .border(2.dp, color, RoundedCornerShape(4.dp))
            .padding(size * 0.2f),
    ) {
        if (checked) Box(Modifier.fillMaxSize().background(color, RoundedCornerShape(2.dp)))
    }
}

/** Shows the end of a log [file]: up/down scroll, L1/R1 page, X saves a copy, B / back closes. */
@Composable
fun MinUiLogViewer(file: File, onSave: () -> Unit, onDismiss: () -> Unit) {
    val m = rememberMinUiMetrics()
    val lines by produceState<List<String>?>(initialValue = null, file) {
        value = withContext(Dispatchers.IO) { readTail(file).lines() }
    }
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val step = with(LocalDensity.current) { m.rowHeight.toPx() }
    val scrollBy: (Float) -> Unit = { delta -> scope.launch { scroll.animateScrollBy(delta) } }
    val page: () -> Float = { scroll.layoutInfo.viewportSize.height * 0.9f }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackHandler(onBack = onDismiss)
    MinUiScrim(
        modifier = Modifier
            .focusRequester(focus)
            .minUiKeys(
                onUp = { scrollBy(-step) },
                onDown = { scrollBy(step) },
                onPageUp = { scrollBy(-page()) },
                onPageDown = { scrollBy(page()) },
                onA = {},
                onB = onDismiss,
                onX = onSave,
                onStart = {},
            )
            .focusable(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MinUiTopBar(title = file.name)
            val shown = lines
            if (shown == null) {
                MinUiMessage("Loading…", Modifier.weight(1f).fillMaxWidth())
            } else {
                LazyColumn(
                    state = scroll,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = m.gutter),
                ) {
                    items(count = shown.size) { index ->
                        Text(
                            text = shown[index],
                            color = MinUiColors.Text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = m.smallText * 0.75f,
                            lineHeight = m.smallText,
                        )
                    }
                }
            }
            MinUiHintBar(
                left = listOf(MinUiHint("B", "BACK", onDismiss)),
                right = listOf(MinUiHint("X", "SAVE", onSave)),
                modifier = Modifier.height(m.rowHeight),
            )
        }
    }
}
