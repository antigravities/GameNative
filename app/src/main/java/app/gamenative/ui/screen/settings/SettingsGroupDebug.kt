package app.gamenative.ui.screen.settings

import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.pluralStringResource
import app.gamenative.mcp.McpClientTokens
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import android.text.format.DateFormat
import app.gamenative.CrashHandler
import app.gamenative.mcp.McpServerService
import java.util.Date
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import app.gamenative.R
import app.gamenative.service.SteamService
import app.gamenative.ui.component.dialog.CrashLogDialog
import app.gamenative.ui.theme.settingsTileColors
import app.gamenative.ui.theme.settingsTileColorsDebug
import com.alorma.compose.settings.ui.SettingsGroup
import app.gamenative.ui.component.settings.SettingsMenuLink
import app.gamenative.ui.component.settings.SettingsSwitch
import app.gamenative.PrefManager
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.ui.theme.settingsTileColorsAlt
import com.winlator.PrefManager as WinlatorPrefManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import app.gamenative.ui.component.dialog.WineDebugChannelsDialog

@Suppress("UnnecessaryOptInAnnotation") // ExperimentalFoundationApi
@OptIn(ExperimentalCoilApi::class, ExperimentalFoundationApi::class)
@Composable
fun SettingsGroupDebug() {
    val context = LocalContext.current
    val isPreview = LocalInspectionMode.current
    if (!isPreview) {
        PrefManager.init(context)
        WinlatorPrefManager.init(context)
    }

    // Load Wine debug channels and prepare selection state
    var allWineChannels by remember { mutableStateOf<List<String>>(emptyList()) }
    var showChannelsDialog by remember { mutableStateOf(false) }
    var selectedWineChannels by remember { mutableStateOf(
        if (isPreview) emptyList() else PrefManager.wineDebugChannels.split(",")
    ) }
    LaunchedEffect(Unit) {
        // Read the list of channels from assets
        val json = context.assets.open("wine_debug_channels.json").bufferedReader().use { it.readText() }
        allWineChannels = Json.decodeFromString(json)
    }

    // Dialog for selecting channels
    WineDebugChannelsDialog(
        openDialog = showChannelsDialog,
        allChannels = allWineChannels,
        currentSelection = selectedWineChannels,
        onSave = { newSelection ->
            selectedWineChannels = newSelection
            if (!isPreview) {
                PrefManager.wineDebugChannels = newSelection.joinToString(",")
            }
            showChannelsDialog = false
        },
        onDismiss = { showChannelsDialog = false }
    )

    /* Crash Log stuff */
    var showLogcatDialog by rememberSaveable { mutableStateOf(false) }
    // states for debug toggles
    var enableWineDebugPref by rememberSaveable {
        mutableStateOf(if (isPreview) false else PrefManager.enableWineDebug)
    }
    var enableBox86Logs by rememberSaveable { mutableStateOf(
        if (isPreview) false else WinlatorPrefManager.getBoolean("enable_box86_64_logs", false)
    ) }
    var latestCrashFile: File? by rememberSaveable { mutableStateOf(null) }
    LaunchedEffect(Unit) {
        val crashDir = File(context.getExternalFilesDir(null), "crash_logs")
        latestCrashFile = crashDir.listFiles()
            ?.filter { it.name.startsWith("pluvia_crash_") }
            ?.maxByOrNull { it.lastModified() }
    }

    /* Save crash log */
    val saveResultContract = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { resultUri ->
        try {
            resultUri?.let { uri ->
                context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                    latestCrashFile?.inputStream()?.use { inputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
            }
        } catch (e: Exception) {
            SnackbarManager.show("Failed to save logcat to destination")
        }
    }

    /* Save log cat */
    val saveLogCat = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { resultUri ->
        try {
            resultUri?.let {
                val logs = CrashHandler.getAppLogs(1000)
                context.contentResolver.openOutputStream(resultUri)?.use { outputStream ->
                    outputStream.write(logs.toByteArray())
                }
            }
        } catch (e: Exception) {
            SnackbarManager.show(context.getString(R.string.toast_failed_log_save))
        }
    }

    if (showLogcatDialog && latestCrashFile != null) {
        val crashText by produceState("Loading...", latestCrashFile) {
            value = withContext(Dispatchers.IO) { readTail(latestCrashFile) }
        }
        CrashLogDialog(
            visible = true,
            fileName = latestCrashFile?.name ?: "No Filename",
            fileText = crashText,
            onSave = { latestCrashFile?.let { file -> saveResultContract.launch(file.name) } },
            onDismissRequest = { showLogcatDialog = false },
        )
    }

    /* Wine Debug Log export setup */
    var showWineLogDialog by rememberSaveable { mutableStateOf(false) }
    var latestWineLogFile: File? by rememberSaveable { mutableStateOf(null) }
    LaunchedEffect(Unit) {
        val wineLogDir = File(context.getExternalFilesDir(null), "wine_logs")
        wineLogDir.mkdirs()
        val wineLogFile = File(wineLogDir, "wine_debug.log")
        latestWineLogFile = if (wineLogFile.exists()) wineLogFile else null
    }
    val saveWineLogContract = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { resultUri ->
        try {
            resultUri?.let { uri ->
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    latestWineLogFile?.inputStream()?.use { input -> input.copyTo(output) }
                }
            }
        } catch (e: Exception) {
            SnackbarManager.show("Failed to save Wine log to destination")
        }
    }

    if (showWineLogDialog && latestWineLogFile != null) {
        val wineText by produceState("Loading...", latestWineLogFile) {
            value = withContext(Dispatchers.IO) { readTail(latestWineLogFile) }
        }
        CrashLogDialog(
            visible = true,
            fileName = latestWineLogFile?.name ?: "wine_debug.log",
            fileText = wineText,
            onSave = { latestWineLogFile?.let { file -> saveWineLogContract.launch(file.name) } },
            onDismissRequest = { showWineLogDialog = false },
        )
    }

    SettingsGroup() {
        SettingsMenuLink(
            colors = settingsTileColors(),
            title = { Text(text = stringResource(R.string.settings_save_logcat_title)) },
            subtitle = { Text(text = stringResource(R.string.settings_save_logcat_subtitle)) },
            onClick = { saveLogCat.launch("app_logs_${CrashHandler.timestamp}.txt") },
        )
        // Link to open channel selector
        SettingsMenuLink(
            colors = settingsTileColors(),
            title = { Text(text = stringResource(R.string.settings_debug_wine_channels_title)) },
            subtitle = {
                Text(
                    text = if (selectedWineChannels.isNotEmpty() && selectedWineChannels.any { it.isNotBlank() })
                        selectedWineChannels.filter { it.isNotBlank() }.joinToString(",")
                    else
                        stringResource(R.string.settings_debug_no_channels_selected)
                )
            },
            onClick = { showChannelsDialog = true },
        )
        SettingsSwitch(
            colors = settingsTileColorsAlt(),
            state = enableWineDebugPref,
            title = { Text(text = stringResource(R.string.settings_debug_wine_logs_title)) },
            subtitle = { Text(text = stringResource(R.string.settings_debug_wine_logs_subtitle)) },
            onCheckedChange = {
                enableWineDebugPref = it
                if (!isPreview) {
                    PrefManager.enableWineDebug = it
                }
            },
        )
        SettingsSwitch(
            colors = settingsTileColorsAlt(),
            state = enableBox86Logs,
            title = { Text(text = stringResource(R.string.settings_debug_box_logs_title)) },
            subtitle = { Text(text = stringResource(R.string.settings_debug_box_logs_subtitle)) },
            onCheckedChange = {
                enableBox86Logs = it
                if (!isPreview) {
                    WinlatorPrefManager.putBoolean("enable_box86_64_logs", it)
                }
            },
        )
        val mcpRunningUntil = if (isPreview) 0L else McpServerService.runningUntil.longValue
        SettingsSwitch(
            colors = settingsTileColorsAlt(),
            state = mcpRunningUntil > 0L,
            title = { Text(text = stringResource(R.string.settings_debug_mcp_server_title)) },
            subtitle = {
                Text(
                    text = if (mcpRunningUntil > 0L) {
                        val port = PrefManager.mcpServerPort
                        val host = McpServerService.lanAddress() ?: "<device-ip>"
                        stringResource(
                            R.string.settings_debug_mcp_server_on,
                            "http://$host:$port${McpServerService.MCP_PATH}",
                            "http://$host:$port${McpServerService.SSE_PATH}",
                            "ws://$host:$port${McpServerService.WS_PATH}",
                            DateFormat.getTimeFormat(context).format(Date(mcpRunningUntil)),
                        )
                    } else {
                        stringResource(R.string.settings_debug_mcp_server_off)
                    },
                )
            },
            onCheckedChange = {
                if (!isPreview) {
                    if (it) McpServerService.enable(context) else McpServerService.disable(context)
                }
            },
        )
        // Approved MCP clients keep a token that skips the connection prompt; this forgets them all.
        // Re-read when the server toggles, since approvals happen while it runs.
        var mcpTokenCount by remember(mcpRunningUntil) { mutableStateOf(if (isPreview) 0 else McpClientTokens.count()) }
        var showClearMcpTokens by remember { mutableStateOf(false) }
        SettingsMenuLink(
            colors = settingsTileColorsAlt(),
            title = { Text(text = stringResource(R.string.settings_debug_mcp_tokens_title)) },
            subtitle = {
                Text(
                    text = if (mcpTokenCount > 0) {
                        pluralStringResource(R.plurals.settings_debug_mcp_tokens_count, mcpTokenCount, mcpTokenCount)
                    } else {
                        stringResource(R.string.settings_debug_mcp_tokens_none)
                    },
                )
            },
            onClick = {
                mcpTokenCount = McpClientTokens.count()
                if (mcpTokenCount > 0) showClearMcpTokens = true
            },
        )
        if (showClearMcpTokens) {
            AlertDialog(
                onDismissRequest = { showClearMcpTokens = false },
                title = { Text(stringResource(R.string.settings_debug_mcp_tokens_clear_title)) },
                text = { Text(stringResource(R.string.settings_debug_mcp_tokens_clear_text)) },
                confirmButton = {
                    TextButton(onClick = {
                        McpClientTokens.clearAll()
                        mcpTokenCount = 0
                        showClearMcpTokens = false
                    }) { Text(stringResource(R.string.settings_debug_mcp_tokens_clear_confirm)) }
                },
                dismissButton = {
                    TextButton(onClick = { showClearMcpTokens = false }) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
        SettingsMenuLink(
            colors = settingsTileColors(),
            title = { Text(text = stringResource(R.string.settings_debug_view_crash_title)) },
            subtitle = {
                Text(
                    text = if (latestCrashFile != null)
                        stringResource(R.string.settings_debug_view_crash_subtitle)
                    else
                        stringResource(R.string.settings_debug_no_crash_logs)
                )
            },
            enabled = latestCrashFile != null,
            onClick = { showLogcatDialog = true },
        )

        SettingsMenuLink(
            colors = settingsTileColors(),
            title = { Text(text = stringResource(R.string.settings_debug_view_log_title)) },
            subtitle = {
                Text(
                    text = if (latestWineLogFile != null)
                        stringResource(R.string.settings_debug_view_log_subtitle)
                    else
                        stringResource(R.string.settings_debug_no_wine_logs)
                )
            },
            enabled = latestWineLogFile != null,
            onClick = { showWineLogDialog = true },
        )

        SettingsMenuLink(
            modifier = Modifier.combinedClickable(
                onLongClick = {
                    SteamService.logOut()
                    (context as ComponentActivity).finishAffinity()
                },
                onClick = {
                    SnackbarManager.show("Long click to activate")
                },
            ),
            colors = settingsTileColorsDebug(),
            title = { Text(text = stringResource(R.string.settings_debug_clear_prefs_title)) },
            subtitle = { Text(stringResource(R.string.settings_debug_clear_prefs_subtitle)) },
            onClick = {},
        )

        SettingsMenuLink(
            modifier = Modifier.combinedClickable(
                onLongClick = {
                    SteamService.stop()
                    SteamService.clearDatabase()
                    (context as ComponentActivity).finishAffinity()
                },
                onClick = {
                    SnackbarManager.show("Long click to activate")
                },
            ),
            colors = settingsTileColorsDebug(),
            title = { Text(text = stringResource(R.string.settings_debug_clear_db_title)) },
            subtitle = { Text(stringResource(R.string.settings_debug_clear_db_subtitle)) },
            onClick = {},
        )

        SettingsMenuLink(
            modifier = Modifier.combinedClickable(
                onLongClick = {
                    context.imageLoader.diskCache?.clear()
                    context.imageLoader.memoryCache?.clear()
                },
                onClick = {
                    SnackbarManager.show("Long click to activate")
                },
            ),
            colors = settingsTileColorsDebug(),
            title = { Text(text = stringResource(R.string.settings_debug_clear_cache_title)) },
            subtitle = { Text(text = stringResource(R.string.settings_debug_clear_cache_subtitle)) },
            onClick = {},
        )
    }
}

// readTail allocates ByteArray of this size, so must fit in Int
private const val MAX_LOG_DISPLAY_BYTES = 256 * 1024L // 256 KB

internal fun readTail(file: File?): String {
    check(MAX_LOG_DISPLAY_BYTES <= Int.MAX_VALUE) { "MAX_LOG_DISPLAY_BYTES exceeds Int.MAX_VALUE" }
    if (file == null || !file.exists()) return "File not found: ${file?.name ?: "null"}"
    return try {
        val len = file.length()
        if (len <= MAX_LOG_DISPLAY_BYTES) {
            file.readText(Charsets.UTF_8)
        } else {
            val start = maxOf(0L, len - MAX_LOG_DISPLAY_BYTES)
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val bytes = ByteArray((len - start).toInt())
                raf.readFully(bytes)
                val text = bytes.toString(Charsets.UTF_8)
                // drop partial first line
                val idx = text.indexOf('\n')
                val trimmed = if (idx >= 0) text.substring(idx + 1) else text
                "... (${(len + 1023) / 1024}KB, showing last ${MAX_LOG_DISPLAY_BYTES / 1024}KB) ...\n$trimmed"
            }
        }
    } catch (e: Exception) {
        "Failed to read file: ${e.message ?: e.javaClass.simpleName}"
    }
}
