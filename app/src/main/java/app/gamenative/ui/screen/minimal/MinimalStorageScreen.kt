package app.gamenative.ui.screen.minimal

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import app.gamenative.R
import app.gamenative.data.GameSource
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.ContainerStorageManager
import app.gamenative.utils.ContainerStorageManager.Entry
import app.gamenative.utils.ContainerStorageManager.MoveTarget
import app.gamenative.utils.ContainerStorageManager.StorageLocation
import app.gamenative.utils.ContainerStorageManager.VolumeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** One storage-manager row plus where its game files live (for the SD glyph and the move actions). */
private data class StorageRow(val entry: Entry, val location: StorageLocation)

private data class StorageScan(
    val rows: List<StorageRow>,
    val internal: VolumeInfo?,
    val external: VolumeInfo?,
)

private sealed interface StorageOverlay {
    data class Actions(val row: StorageRow) : StorageOverlay
    data class Confirm(val message: String, val confirmLabel: String, val onConfirm: () -> Unit) : StorageOverlay
    data class Busy(val message: String) : StorageOverlay
    data class Moving(val name: String, val toSdCard: Boolean, val progress: Float = 0f) : StorageOverlay
}

private suspend fun scanStorage(context: Context): StorageScan = withContext(Dispatchers.IO) {
    val entries = ContainerStorageManager.loadEntries(context)
    StorageScan(
        rows = entries.map { StorageRow(it, ContainerStorageManager.getStorageLocation(context, it)) },
        internal = ContainerStorageManager.getInternalVolumeInfo(context),
        external = ContainerStorageManager.getExternalVolumeInfo(context),
    )
}

/** The game moves are the same calls as the regular storage manager; mirrors its private canMoveGame. */
private fun movableIfCardWereOn(row: StorageRow): Boolean {
    val e = row.entry
    return row.location == StorageLocation.INTERNAL &&
        (e.status == ContainerStorageManager.Status.READY || e.status == ContainerStorageManager.Status.NO_CONTAINER) &&
        e.gameSource != null && e.gameSource != GameSource.CUSTOM_GAME &&
        !e.installPath.isNullOrBlank()
}

private fun Entry.name(context: Context): String =
    displayName.ifBlank { context.getString(R.string.container_storage_unknown_container) }

/**
 * Minimal UI storage manager: free space on internal storage and the SD card at the top (fixed),
 * then every game / container from the regular storage manager's scan, biggest first, with game
 * files and container size in two columns. A opens move / remove / uninstall for the selection,
 * B closes. Full-screen overlay; render it as a sibling of the caller's key-handling root.
 */
@Composable
fun MinimalStorageScreen(onClose: () -> Unit) {
    val m = rememberMinUiMetrics()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var scan by remember { mutableStateOf<StorageScan?>(null) }
    var overlay by remember { mutableStateOf<StorageOverlay?>(null) }
    var pageSize by remember { mutableStateOf(6) }
    var listState by remember { mutableStateOf(MinUiListState(pageSize = pageSize)) }

    fun reload() {
        scope.launch {
            val result = try {
                scanStorage(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Minimal: storage scan failed")
                StorageScan(emptyList(), null, null)
            }
            scan = result
            listState = listState.resized(result.rows.size, pageSize)
        }
    }
    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(pageSize) { listState = listState.resized(scan?.rows?.size ?: 0, pageSize) }

    val rows = scan?.rows.orEmpty()
    val selected = rows.getOrNull(listState.selected)

    // A move can take a while on a slow card; don't let the screen sleep in the middle of it.
    KeepScreenOnWhile(overlay is StorageOverlay.Moving)

    /** Run [block] behind a busy screen, then rescan so sizes and locations are current. */
    fun runBusy(message: String, block: suspend () -> Unit) {
        overlay = StorageOverlay.Busy(message)
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Minimal: '$message' failed")
                SnackbarManager.show(e.message ?: "Something went wrong")
            } finally {
                overlay = null
                reload()
            }
        }
    }

    fun move(row: StorageRow, toSdCard: Boolean) {
        val name = row.entry.name(context)
        val where = if (toSdCard) "the SD card" else "internal storage"
        overlay = StorageOverlay.Confirm("Move $name to $where?\nKeep the app open until it's done.", "MOVE") {
            overlay = StorageOverlay.Moving(name, toSdCard)
            scope.launch {
                val target = if (toSdCard) MoveTarget.EXTERNAL else MoveTarget.INTERNAL
                val result = try {
                    ContainerStorageManager.moveGame(context, row.entry, target) { _, fileProgress, movedFiles, totalFiles ->
                        if (totalFiles > 0) {
                            val p = ((movedFiles + fileProgress) / totalFiles).coerceIn(0f, 1f)
                            (overlay as? StorageOverlay.Moving)?.let { overlay = it.copy(progress = p) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
                overlay = null
                result.onSuccess { SnackbarManager.show("Moved $name to $where") }
                    .onFailure {
                        Timber.w(it, "Minimal: moving ${row.entry.containerId} failed")
                        SnackbarManager.show("Couldn't move $name: ${it.message ?: "unknown error"}")
                    }
                reload()
            }
        }
    }

    fun removeContainer(row: StorageRow) {
        val name = row.entry.name(context)
        overlay = StorageOverlay.Confirm(
            context.getString(R.string.container_storage_remove_message, name),
            "REMOVE",
        ) {
            runBusy("Removing container…") {
                val ok = ContainerStorageManager.removeContainer(context, row.entry.containerId)
                SnackbarManager.show(
                    if (ok) context.getString(R.string.container_storage_remove_success, name)
                    else context.getString(R.string.container_storage_remove_failed),
                )
            }
        }
    }

    fun uninstall(row: StorageRow) {
        val name = row.entry.name(context)
        overlay = StorageOverlay.Confirm(
            context.getString(R.string.container_storage_uninstall_message, name),
            "UNINSTALL",
        ) {
            runBusy("Uninstalling…") {
                ContainerStorageManager.uninstallGameAndContainer(context, row.entry).getOrThrow()
                SnackbarManager.show(context.getString(R.string.library_uninstall_success, name))
            }
        }
    }

    /** The selected row's actions, in the same order as the regular storage manager's buttons. */
    fun actionsFor(row: StorageRow): List<Pair<String, () -> Unit>> = buildList {
        val e = row.entry
        when {
            ContainerStorageManager.canMoveToExternal(context, e) -> add("Move to SD card" to { move(row, toSdCard = true) })
            movableIfCardWereOn(row) -> add(
                "Move to SD card" to {
                    overlay = null
                    SnackbarManager.show(context.getString(R.string.container_storage_move_external_disabled))
                },
            )
        }
        if (ContainerStorageManager.canMoveToInternal(context, e)) add("Move to internal storage" to { move(row, toSdCard = false) })
        if (e.canUninstallGame) add("Uninstall game" to { uninstall(row) })
        if (e.hasContainer) add("Remove container" to { removeContainer(row) })
    }

    val onA: () -> Unit = {
        selected?.let { row ->
            if (actionsFor(row).isEmpty()) {
                SnackbarManager.show("Nothing to do for ${row.entry.name(context)}")
            } else {
                overlay = StorageOverlay.Actions(row)
            }
        }
    }

    BackHandler(enabled = overlay == null, onBack = onClose)
    val focus = remember { FocusRequester() }
    LaunchedEffect(overlay == null) { if (overlay == null) focus.requestFocus() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MinUiColors.Background)
            // Swallow taps on empty space so the library underneath doesn't react.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focus)
                .minUiKeys(
                    onUp = { listState = listState.moveBy(-1) },
                    onDown = { listState = listState.moveBy(1) },
                    onPageUp = { listState = listState.pageBy(-1) },
                    onPageDown = { listState = listState.pageBy(1) },
                    onA = onA,
                    onB = onClose,
                    onStart = onClose,
                )
                .focusable(),
        ) {
            MinUiTopBar(title = "Storage")
            val current = scan
            if (current == null) {
                MinUiMessage("Scanning storage…", Modifier.weight(1f).fillMaxWidth())
            } else {
                // Fixed part: volumes and the column headings. Only the list below scrolls.
                Column(modifier = Modifier.padding(horizontal = m.gutter * 1.3f)) {
                    current.internal?.let { VolumeLine("Internal", it) }
                    current.external?.let { VolumeLine("SD card", it) }
                }
                val col = m.rowHeight * 1.7f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = m.gutter * 1.35f, end = m.gutter * 1.0f, top = m.gutter * 0.4f),
                ) {
                    ColumnHeading("GAME", Modifier.weight(1f), TextAlign.Start)
                    ColumnHeading("FILES", Modifier.width(col), TextAlign.End)
                    ColumnHeading("CONTAINER", Modifier.width(col), TextAlign.End)
                }
                Box(
                    modifier = Modifier
                        .padding(horizontal = m.gutter * 0.6f)
                        .fillMaxWidth()
                        .height(m.gutter * 0.08f)
                        .background(MinUiColors.HintPill),
                )
                if (rows.isEmpty()) {
                    MinUiMessage(context.getString(R.string.container_storage_empty), Modifier.weight(1f).fillMaxWidth())
                } else {
                    MinUiList(
                        items = rows,
                        state = listState,
                        label = { it.entry.name(context) },
                        onSelectedChange = { listState = listState.copy(selected = it) },
                        onActivate = { onA() },
                        dimmed = { it.entry.status != ContainerStorageManager.Status.READY && it.entry.status != ContainerStorageManager.Status.NO_CONTAINER },
                        onPageSize = { pageSize = it },
                        leading = { row ->
                            if (row.location == StorageLocation.EXTERNAL) {
                                { color, size -> MinUiSdCardGlyph(color, size) }
                            } else {
                                null
                            }
                        },
                        trailingContent = { row ->
                            {
                                SizeCell(row.entry.gameInstallSizeBytes, col)
                                SizeCell(row.entry.containerSizeBytes.takeIf { row.entry.hasContainer }, col)
                            }
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(m.rowHeight)) {
                MinUiHintBar(
                    left = listOf(MinUiHint("B", "BACK", onClose)),
                    right = if (selected == null) emptyList() else listOf(MinUiHint("A", "ACTIONS", onA)),
                    modifier = Modifier.fillMaxHeight(),
                )
            }
        }

        when (val o = overlay) {
            null -> Unit
            is StorageOverlay.Actions -> MinUiMenu(
                title = o.row.entry.name(context),
                items = actionsFor(o.row),
                onDismiss = { overlay = null },
            )
            is StorageOverlay.Confirm -> MinUiConfirm(
                message = o.message,
                confirmLabel = o.confirmLabel,
                onConfirm = o.onConfirm,
                onDismiss = { overlay = null },
            )
            is StorageOverlay.Busy -> MinUiBusy(o.message)
            is StorageOverlay.Moving -> MinUiBusy(
                "Moving ${o.name} to ${if (o.toSdCard) "the SD card" else "internal storage"}…",
                progress = o.progress,
            )
        }
    }
}

/** "Internal   38.2 GB free · 68% used" over a thin usage bar. */
@Composable
private fun VolumeLine(label: String, info: VolumeInfo) {
    val m = rememberMinUiMetrics()
    val context = LocalContext.current
    val used = if (info.totalBytes > 0) (info.totalBytes - info.freeBytes).toFloat() / info.totalBytes else 0f
    val percent = (used.coerceIn(0f, 1f) * 100).toInt()
    Column(modifier = Modifier.fillMaxWidth().padding(top = m.gutter * 0.25f)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(label, color = MinUiColors.Text, fontFamily = MinUiFont, fontSize = m.smallText, modifier = Modifier.weight(1f))
            Text(
                "${Formatter.formatShortFileSize(context, info.freeBytes)} free · $percent% used",
                color = MinUiColors.Dim,
                fontFamily = MinUiFont,
                fontSize = m.smallText,
                maxLines = 1,
            )
        }
        val shape = RoundedCornerShape(50)
        Box(
            modifier = Modifier
                .padding(top = m.gutter * 0.2f, bottom = m.gutter * 0.1f)
                .fillMaxWidth()
                .height(m.gutter * 0.3f)
                .background(MinUiColors.HintPill, shape),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(used.coerceIn(0f, 1f)).background(MinUiColors.Text, shape))
        }
    }
}

@Composable
private fun ColumnHeading(text: String, modifier: Modifier, align: TextAlign) {
    val m = rememberMinUiMetrics()
    Text(
        text = text,
        color = MinUiColors.Dim,
        fontFamily = MinUiFont,
        fontSize = m.smallText * 0.8f,
        textAlign = align,
        maxLines = 1,
        modifier = modifier,
    )
}

/** Right-aligned dim size, or a dash when there's nothing (no game files / no container). */
@Composable
private fun SizeCell(bytes: Long?, width: Dp) {
    val m = rememberMinUiMetrics()
    val context = LocalContext.current
    Text(
        text = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "—",
        color = MinUiColors.Dim,
        fontFamily = MinUiFont,
        fontSize = m.smallText,
        textAlign = TextAlign.End,
        maxLines = 1,
        modifier = Modifier.width(width).padding(end = m.gutter * 0.4f),
    )
}
