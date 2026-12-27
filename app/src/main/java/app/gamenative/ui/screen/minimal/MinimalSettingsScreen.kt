package app.gamenative.ui.screen.minimal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import java.io.File

/** The settings pages; [parent] is where B goes (null = leave settings). */
internal enum class SettingsPage(val title: String, val parent: SettingsPage?) {
    ROOT("Settings", null),
    EMULATION("Emulation", ROOT),
    PERFORMANCE("Performance", ROOT),
    INTERFACE("Interface", ROOT),
    DOWNLOADS("Downloads", ROOT),
    ACCOUNTS("Accounts", ROOT),
    DEBUG("Debug", ROOT),
    ABOUT("About", ROOT),
    COMPAT("Compat service", EMULATION),
}

/** One settings row: [value] is dim on the right, [description] shows below the list while selected. */
internal data class MinUiSettingRow(
    val title: String,
    val value: String? = null,
    val description: String? = null,
    val enabled: Boolean = true,
    val onActivate: () -> Unit,
)

/** What is open on top of the settings list. */
internal sealed interface SettingsOverlay {
    class Pick(val title: String, val items: List<String>, val selected: Int, val onPick: (Int) -> Unit) : SettingsOverlay
    class Confirm(
        val message: String,
        val confirmLabel: String,
        val note: String? = null,
        val onConfirm: () -> Unit,
    ) : SettingsOverlay
    class Checklist(
        val title: String,
        val items: List<String>,
        val checked: Set<Int>,
        val allowEmpty: Boolean,
        val onChange: (Set<Int>) -> Unit,
    ) : SettingsOverlay
    class TextEntry(
        val title: String,
        val label: String,
        val initial: String,
        val secret: Boolean = false,
        val onDone: (String) -> Unit,
    ) : SettingsOverlay
    class Info(val title: String, val text: String) : SettingsOverlay
    class Log(val file: File, val onSave: () -> Unit) : SettingsOverlay
    class Busy(val message: String) : SettingsOverlay

    /** One of the app's existing Material dialogs; [content] gets the close callback. */
    class Tool(val content: @Composable (onDismiss: () -> Unit) -> Unit) : SettingsOverlay
}

/** Lets the rows open overlays. */
internal class SettingsOverlayHost {
    var current by mutableStateOf<SettingsOverlay?>(null)
        private set

    fun show(overlay: SettingsOverlay) {
        current = overlay
    }

    fun close() {
        current = null
    }
}

/** modernMinimal's settings: a list of categories, each opening a short list of rows. */
@Composable
fun MinimalSettingsScreen(onBack: () -> Unit) {
    val m = rememberMinUiMetrics()
    val host = remember { SettingsOverlayHost() }
    var page by rememberSaveable { mutableStateOf(SettingsPage.ROOT) }
    // Kept per page, so B returns to the row that was opened.
    val selections = remember { mutableStateMapOf<SettingsPage, Int>() }
    var pageSize by remember { mutableStateOf(6) }

    val rows = settingsRows(page, host, open = { page = it })
    val state = MinUiListState(selected = selections[page] ?: 0, pageSize = pageSize).resized(rows.size)
    val selected = rows.getOrNull(state.selected)
    var descriptionCut by remember(page, state.selected) { mutableStateOf(false) }

    val select: (MinUiListState) -> Unit = { selections[page] = it.selected }
    val activate: (Int) -> Unit = { index -> rows.getOrNull(index)?.takeIf { it.enabled }?.onActivate?.invoke() }
    val back: () -> Unit = {
        val parent = page.parent
        if (parent != null) page = parent else onBack()
    }
    val info: () -> Unit = {
        selected?.description?.let { host.show(SettingsOverlay.Info(selected.title, it)) }
    }

    val overlay = host.current
    BackHandler(enabled = overlay == null, onBack = back)
    val focus = remember { FocusRequester() }
    LaunchedEffect(overlay == null) { if (overlay == null) focus.requestFocus() }

    MinUiScrim {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focus)
                .minUiKeys(
                    onUp = { select(state.moveBy(-1)) },
                    onDown = { select(state.moveBy(1)) },
                    onPageUp = { select(state.pageBy(-1)) },
                    onPageDown = { select(state.pageBy(1)) },
                    onA = { activate(state.selected) },
                    onB = back,
                    onX = info,
                )
                .focusable(),
        ) {
            MinUiTopBar(title = page.title)
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                // A list per page, so one page's scroll position doesn't carry over to the next.
                key(page) {
                    MinUiList(
                        items = rows,
                        state = state,
                        label = { it.title },
                        trailing = { it.value },
                        dimmed = { !it.enabled },
                        onSelectedChange = { selections[page] = it },
                        onActivate = activate,
                        onPageSize = { pageSize = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            if (page != SettingsPage.ROOT) {
                Box(
                    modifier = Modifier
                        .padding(horizontal = m.gutter * 0.6f)
                        .padding(bottom = m.gutter * 0.3f)
                        .fillMaxWidth()
                        .height(m.gutter * 0.08f)
                        .background(MinUiColors.HintPill),
                )
                // Fixed height: moving between rows with and without a description must not resize the list.
                Box(modifier = Modifier.fillMaxWidth().height(m.rowHeight * 0.9f).padding(horizontal = m.gutter * 1.35f)) {
                    Text(
                        text = selected?.description.orEmpty(),
                        color = MinUiColors.Dim,
                        fontFamily = MinUiFont,
                        fontSize = m.smallText,
                        lineHeight = m.smallText * 1.3f,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { descriptionCut = it.hasVisualOverflow },
                    )
                }
            }
            MinUiHintBar(
                left = listOfNotNull(
                    MinUiHint("B", "BACK", back),
                    MinUiHint("X", "MORE INFO", info).takeIf { descriptionCut },
                ),
                right = listOfNotNull(
                    MinUiHint("A", if (page == SettingsPage.ROOT) "OPEN" else "SELECT") { activate(state.selected) }
                        .takeIf { selected?.enabled == true },
                ),
                modifier = Modifier.height(m.rowHeight),
            )
        }

        // Siblings of the list, so they get the keys first. Keyed so an overlay replacing another
        // of the same kind starts with fresh state.
        if (overlay != null) key(overlay) { SettingsOverlayContent(overlay, host) }
    }
}

@Composable
private fun SettingsOverlayContent(overlay: SettingsOverlay, host: SettingsOverlayHost) {
    val close: () -> Unit = { host.close() }
    when (overlay) {
        is SettingsOverlay.Pick -> MinUiMenu(
            title = overlay.title,
            items = overlay.items.mapIndexed { index, label ->
                label to {
                    host.close()
                    overlay.onPick(index)
                }
            },
            detail = { if (it == overlay.selected) "Current" else null },
            initialSelected = overlay.selected,
            onDismiss = close,
        )
        is SettingsOverlay.Confirm -> MinUiConfirm(
            message = overlay.message,
            confirmLabel = overlay.confirmLabel,
            note = overlay.note,
            onConfirm = {
                host.close()
                overlay.onConfirm()
            },
            onDismiss = close,
        )
        is SettingsOverlay.Checklist -> MinUiChecklist(
            title = overlay.title,
            items = overlay.items,
            initial = overlay.checked,
            allowEmpty = overlay.allowEmpty,
            onChange = overlay.onChange,
            onDismiss = close,
        )
        is SettingsOverlay.TextEntry -> MinUiTextEntry(
            title = overlay.title,
            label = overlay.label,
            initial = overlay.initial,
            doneLabel = "SAVE",
            keyboardType = if (overlay.secret) KeyboardType.Password else KeyboardType.Uri,
            capitalization = KeyboardCapitalization.None,
            secret = overlay.secret,
            onDone = {
                host.close()
                overlay.onDone(it)
            },
            onCancel = { host.close() },
        )
        is SettingsOverlay.Info -> MinUiMessageDialog(
            visible = true,
            title = overlay.title,
            message = overlay.text,
            confirmBtnText = "Close",
            onConfirmClick = close,
            onDismissRequest = close,
        )
        is SettingsOverlay.Log -> MinUiLogViewer(overlay.file, onSave = overlay.onSave, onDismiss = close)
        is SettingsOverlay.Busy -> MinUiBusy(overlay.message)
        is SettingsOverlay.Tool -> overlay.content(close)
    }
}
