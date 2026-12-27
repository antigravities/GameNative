package app.gamenative.ui.screen.minimal

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.collectAsState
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
import app.gamenative.service.SteamService
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.ContainerStorageManager
import app.gamenative.utils.ContainerStorageManager.Entry
import app.gamenative.utils.ContainerStorageManager.StorageLocation
import app.gamenative.utils.ContainerStorageManager.VolumeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * One storage-manager row plus where its game files live (for the SD glyph and the move actions)
 * and, for a usable container, what archiving needs to know about it.
 */
private data class StorageRow(
    val entry: Entry,
    val location: StorageLocation,
    val archive: ArchiveCandidate?,
    /** Steam app id, for hiding hidden games; null for other stores. */
    val steamId: Int?,
)

private val StorageRow.archived: Boolean get() = archive?.archived == true

private val StorageRow.locked: Boolean get() = archive?.locked == true

/** Cloud game with a live container that isn't locked: can be archived. */
private val StorageRow.archivable: Boolean get() = archive?.let { it.cloud && !it.archived && !it.locked } == true

private data class StorageScan(
    val rows: List<StorageRow>,
    val internal: VolumeInfo?,
    val external: VolumeInfo?,
)

private sealed interface StorageOverlay {
    data class Actions(val row: StorageRow) : StorageOverlay
    data class Confirm(
        val message: String,
        val confirmLabel: String,
        val note: String? = null,
        val onConfirm: () -> Unit,
    ) : StorageOverlay
    data class Busy(val message: String) : StorageOverlay
    data class Moving(val name: String, val toSdCard: Boolean, val progress: Float = 0f) : StorageOverlay
    data object ArchiveMenu : StorageOverlay

    /** Archiving game [index] (0-based) of [total]; [stopping] once B asked to stop after it. */
    data class Archiving(val name: String, val index: Int, val total: Int, val stopping: Boolean = false) : StorageOverlay
}

/** The Steam app id behind [e], or null when it isn't a Steam game. */
private fun steamGameId(e: Entry): Int? {
    val id = ContainerStorageManager.normalizeContainerId(e.containerId)
    return ContainerStorageManager.extractGameId(id)
        ?.takeIf { (e.gameSource ?: ContainerStorageManager.detectGameSource(id)) == GameSource.STEAM }
}

/** Archive facts for a container that's in a usable state; Steam is the only store with cloud saves here. */
private fun archiveCandidate(context: Context, e: Entry, playHistory: Map<String, Long>): ArchiveCandidate? {
    if (!e.hasContainer || e.status != ContainerStorageManager.Status.READY) return null
    val id = ContainerStorageManager.normalizeContainerId(e.containerId)
    val steamId = steamGameId(e)
    return ArchiveCandidate(
        gameId = steamId ?: -1,
        name = e.name(context),
        cloud = steamId != null && MinimalArchive.isCloudGame(steamId),
        archived = steamId != null && MinimalArchive.isArchived(context, steamId),
        lastPlayed = playHistory[id] ?: 0L,
        containerBytes = e.containerSizeBytes,
    )
}

private suspend fun scanStorage(context: Context, playHistory: Map<String, Long>): StorageScan = withContext(Dispatchers.IO) {
    val entries = ContainerStorageManager.loadEntries(context)
    StorageScan(
        rows = entries.map {
            StorageRow(
                it,
                ContainerStorageManager.getStorageLocation(context, it),
                archiveCandidate(context, it, playHistory),
                steamGameId(it),
            )
        },
        internal = ContainerStorageManager.getInternalVolumeInfo(context),
        external = ContainerStorageManager.getExternalVolumeInfo(context),
    )
}

/** Internal and a movable game, but the SD card setting is off (offered anyway so the snackbar can explain). */
private fun movableIfCardWereOn(row: StorageRow): Boolean =
    row.location == StorageLocation.INTERNAL && ContainerStorageManager.canMoveGame(row.entry)

private fun Entry.name(context: Context): String =
    displayName.ifBlank { context.getString(R.string.container_storage_unknown_container) }

/**
 * Minimal UI storage manager: free space on internal storage and the SD card at the top (fixed),
 * then every game / container from the regular storage manager's scan, biggest first, with game
 * files and container size in two columns. A opens move / remove / uninstall / archive / lock for
 * the selection (a padlock marks games locked against archiving), START archives several cloud
 * games' containers at once, B closes. Full-screen overlay; render it as a sibling of the
 * caller's key-handling root.
 * [loadPlayHistory] gives the last launch per app id ("STEAM_123"), for "not played in…".
 */
@Composable
fun MinimalStorageScreen(loadPlayHistory: suspend () -> Map<String, Long>, onClose: () -> Unit) {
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
                scanStorage(context, loadPlayHistory())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Minimal: storage scan failed")
                StorageScan(emptyList(), null, null)
            }
            scan = result
        }
    }
    LaunchedEffect(Unit) { reload() }

    // Hidden games are left out (list, actions and bulk archive) unless they've been revealed.
    val hidden by MinimalHiddenGames.hiddenIds.collectAsState()
    val revealed by MinimalHiddenGames.revealed.collectAsState()
    val lockedIds by MinimalArchiveLock.lockedIds.collectAsState()
    val rows = remember(scan, hidden, revealed, lockedIds) {
        scan?.rows.orEmpty()
            .filterNot { !revealed && it.steamId != null && it.steamId in hidden }
            // Applied here and not in the scan, so locking a game shows without a rescan.
            .map { row -> row.copy(archive = row.archive?.copy(locked = row.steamId != null && row.steamId in lockedIds)) }
    }
    LaunchedEffect(rows.size, pageSize) { listState = listState.resized(rows.size, pageSize) }
    val selected = rows.getOrNull(listState.selected)

    // Hidden again (screen off / background): drop any per-game prompt that may be about one.
    LaunchedEffect(Unit) {
        MinimalHiddenGames.revealed.collect { shown ->
            if (!shown && (overlay is StorageOverlay.Actions || overlay is StorageOverlay.Confirm)) overlay = null
        }
    }

    // A move can take a while on a slow card, and archiving syncs each game first; don't let the
    // screen sleep in the middle of either.
    KeepScreenOnWhile(overlay is StorageOverlay.Moving || overlay is StorageOverlay.Archiving)

    /** Run [block] behind a busy screen, then rescan so sizes and locations are current. */
    fun runBusy(message: String, block: suspend () -> Unit) = launchMinUiBusy(
        scope,
        message,
        show = { overlay = StorageOverlay.Busy(message) },
        done = {
            overlay = null
            reload()
        },
        block = block,
    )

    fun move(row: StorageRow, toSdCard: Boolean) {
        val name = row.entry.name(context)
        overlay = StorageOverlay.Confirm(MinimalGameActions.moveConfirmMessage(name, toSdCard), "MOVE") {
            overlay = StorageOverlay.Moving(name, toSdCard)
            scope.launch {
                MinimalGameActions.moveGame(context, row.entry, name, toSdCard) { p ->
                    (overlay as? StorageOverlay.Moving)?.let { overlay = it.copy(progress = p) }
                }
                overlay = null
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
            runBusy("Uninstalling…") { MinimalGameActions.uninstall(context, row.entry, name) }
        }
    }

    // Set by B while archiving; checked between games so a game is never left half done.
    var stopArchiving by remember { mutableStateOf(false) }

    /** Archives [targets] one by one (sync first, skip on failure), then reports and rescans. */
    fun runArchive(targets: List<ArchiveCandidate>) {
        stopArchiving = false
        scope.launch {
            var freed = 0L
            var archived = 0
            val skipped = mutableListOf<String>()
            for ((i, t) in targets.withIndex()) {
                if (stopArchiving) break
                overlay = StorageOverlay.Archiving(t.name, i, targets.size)
                when (
                    val r = try {
                        MinimalArchive.archive(context, t.gameId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Minimal: archiving ${t.gameId} failed")
                        ArchiveResult.Skipped(e.message ?: "error")
                    }
                ) {
                    is ArchiveResult.Archived -> {
                        archived++
                        freed += r.bytesFreed
                    }
                    is ArchiveResult.Skipped -> skipped += "${t.name} (${r.reason})"
                }
            }
            overlay = null
            SnackbarManager.show(
                buildString {
                    append("Archived $archived, freed ${Formatter.formatShortFileSize(context, freed)}")
                    if (skipped.isNotEmpty()) append(". Skipped ${skipped.joinToString()}")
                },
            )
            reload()
        }
    }

    /** Asks first (with the internet warning); Steam must be connected for the pre-archive sync. */
    fun confirmArchive(targets: List<ArchiveCandidate>, window: ArchiveWindow?) {
        when {
            targets.isEmpty() -> {
                overlay = null
                SnackbarManager.show("Nothing to archive")
            }
            !SteamService.isConnected -> {
                overlay = null
                SnackbarManager.show("Connect to Steam to archive containers")
            }
            else -> overlay = StorageOverlay.Confirm(
                MinimalArchive.confirmMessage(context, targets, window),
                "ARCHIVE",
                note = MinimalArchive.CONFIRM_NOTE,
            ) { runArchive(targets) }
        }
    }

    /** Locks or unlocks a game's container against archiving; the game itself isn't touched. */
    fun setLocked(row: StorageRow, steamId: Int, lock: Boolean) {
        overlay = null
        val name = row.entry.name(context)
        if (lock) {
            MinimalArchiveLock.lock(steamId)
            SnackbarManager.show("$name won't be archived")
        } else {
            MinimalArchiveLock.unlock(steamId)
            SnackbarManager.show("$name can be archived again")
        }
    }

    /** The selected row's actions, in the same order as the regular storage manager's buttons. */
    fun actionsFor(row: StorageRow): List<Pair<String, () -> Unit>> = buildList {
        val e = row.entry
        when {
            ContainerStorageManager.canMoveToExternal(context, e) -> add("Move to SD card" to { move(row, toSdCard = true) })
            // Card setting off: offered anyway so the snackbar can say how to turn it on.
            movableIfCardWereOn(row) -> add(
                "Move to SD card" to {
                    overlay = null
                    MinimalGameActions.canUseSdCard(context)
                },
            )
        }
        if (ContainerStorageManager.canMoveToInternal(context, e)) add("Move to internal storage" to { move(row, toSdCard = false) })
        if (e.canUninstallGame) add("Uninstall game" to { uninstall(row) })
        if (row.archivable) add("Archive container" to { confirmArchive(listOfNotNull(row.archive), null) })
        // Archived games too, so one can be locked before it's next played and rebuilt.
        if (row.steamId != null && row.archive?.cloud == true) {
            add((if (row.locked) "Unlock archiving" else "Lock from archiving") to { setLocked(row, row.steamId, !row.locked) })
        }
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

    val onStart: () -> Unit = { if (scan != null) overlay = StorageOverlay.ArchiveMenu }

    BackHandler(enabled = overlay == null, onBack = onClose)
    val focus = remember { FocusRequester() }
    LaunchedEffect(overlay == null) { if (overlay == null) focus.requestFocus() }

    // The scrim swallows taps on empty space so the library underneath doesn't react.
    MinUiScrim {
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
                    onStart = onStart,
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
                            val sd = row.location == StorageLocation.EXTERNAL
                            if (sd || row.locked) {
                                { color, size ->
                                    if (sd) MinUiSdCardGlyph(color, size)
                                    if (sd && row.locked) Spacer(Modifier.width(m.gutter * 0.3f))
                                    if (row.locked) MinUiLockGlyph(color, size)
                                }
                            } else {
                                null
                            }
                        },
                        trailingContent = { row ->
                            {
                                SizeCell(row.entry.gameInstallSizeBytes, col)
                                if (row.archived) {
                                    StatusCell("ARCHIVED", col)
                                } else {
                                    SizeCell(row.entry.containerSizeBytes.takeIf { row.entry.hasContainer }, col)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(m.rowHeight)) {
                MinUiHintBar(
                    left = listOf(MinUiHint("B", "BACK", onClose)),
                    right = listOfNotNull(
                        MinUiHint("START", "ARCHIVE", onStart).takeIf { scan != null },
                        MinUiHint("A", "ACTIONS", onA).takeIf { selected != null },
                    ),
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
                note = o.note,
            )
            StorageOverlay.ArchiveMenu -> {
                val candidates = rows.mapNotNull { it.archive }
                val now = System.currentTimeMillis()
                val choices = ArchiveWindow.entries.map { it to archiveTargets(candidates, it, now) }
                val skipped = listOfNotNull(
                    nonCloudCount(candidates).takeIf { it > 0 }?.let { "$it non-cloud" },
                    lockedCount(candidates).takeIf { it > 0 }?.let { "$it locked" },
                )
                MinUiMenu(
                    title = if (skipped.isNotEmpty()) "Archive · ${skipped.joinToString()} skipped" else "Archive containers",
                    items = choices.map { (window, targets) -> window.label to { confirmArchive(targets, window) } },
                    detail = { i ->
                        choices.getOrNull(i)?.second?.let { t ->
                            "${t.size} · ${Formatter.formatShortFileSize(context, t.sumOf { it.containerBytes })}"
                        }
                    },
                    onDismiss = { overlay = null },
                )
            }
            is StorageOverlay.Archiving -> MinUiBusy(
                message = "Syncing ${o.name} with Steam Cloud…\n${o.index + 1} of ${o.total}" +
                    if (o.stopping) "\nStopping after this game" else "",
                progress = o.index.toFloat() / o.total,
                cancel = if (o.stopping) {
                    null
                } else {
                    MinUiHint("B", "STOP AFTER THIS GAME") {
                        stopArchiving = true
                        (overlay as? StorageOverlay.Archiving)?.let { overlay = it.copy(stopping = true) }
                    }
                },
            )
            is StorageOverlay.Busy -> MinUiBusy(o.message)
            is StorageOverlay.Moving -> MinUiBusy(MinimalGameActions.movingMessage(o.name, o.toSdCard), progress = o.progress)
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

/** Right-aligned dim word in a size column (e.g. ARCHIVED). */
@Composable
private fun StatusCell(text: String, width: Dp) {
    val m = rememberMinUiMetrics()
    Text(
        text = text,
        color = MinUiColors.Dim,
        fontFamily = MinUiFont,
        fontSize = m.smallText * 0.8f,
        textAlign = TextAlign.End,
        maxLines = 1,
        modifier = Modifier.width(width).padding(end = m.gutter * 0.4f),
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
