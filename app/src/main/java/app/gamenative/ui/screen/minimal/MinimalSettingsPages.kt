package app.gamenative.ui.screen.minimal

import android.content.Context
import android.net.Uri
import android.os.storage.StorageManager
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import app.gamenative.Constants
import app.gamenative.CrashHandler
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.mcp.McpClientTokens
import app.gamenative.mcp.McpServerService
import app.gamenative.service.SteamService
import app.gamenative.service.rockstar.RockstarAuthManager
import app.gamenative.service.store.StoreAdapters
import app.gamenative.service.store.StoreGames
import app.gamenative.ui.component.ACHIEVEMENT_NOTIFICATION_POSITION
import app.gamenative.ui.component.dialog.Box64PresetsDialog
import app.gamenative.ui.component.dialog.ContainerConfigDialog
import app.gamenative.ui.component.dialog.FEXCorePresetsDialog
import app.gamenative.ui.enums.Orientation
import app.gamenative.ui.screen.settings.ContentsManagerDialog
import app.gamenative.ui.screen.settings.DriverManagerDialog
import app.gamenative.ui.screen.settings.SteamRegions
import app.gamenative.ui.screen.settings.WineProtonManagerDialog
import app.gamenative.ui.screen.settings.rememberSteamControllerToggle
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.BestConfigService
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomCompatService
import app.gamenative.utils.IconSwitcher
import app.gamenative.utils.LocaleHelper
import app.gamenative.utils.StorageUtils
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.winlator.core.AppUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.util.Date
import java.util.EnumSet
import com.winlator.PrefManager as WinlatorPrefManager

/*
 * The rows of each settings page. Rows keep their value in local state seeded from PrefManager
 * and write through; preference writes are asynchronous, so nothing is read back after a write.
 */

@Composable
internal fun settingsRows(
    page: SettingsPage,
    host: SettingsOverlayHost,
    open: (SettingsPage) -> Unit,
): List<MinUiSettingRow> {
    // Shared by the Emulation row and the page behind it.
    val compat = remember { CompatSettings() }
    return when (page) {
        SettingsPage.ROOT ->
            SettingsPage.entries.filter { it.parent == SettingsPage.ROOT }.map { MinUiSettingRow(it.title) { open(it) } }
        SettingsPage.EMULATION -> emulationRows(host, compat, open)
        SettingsPage.PERFORMANCE -> performanceRows()
        SettingsPage.INTERFACE -> interfaceRows(host)
        SettingsPage.DOWNLOADS -> downloadRows(host)
        SettingsPage.ACCOUNTS -> accountRows(host)
        SettingsPage.DEBUG -> debugRows(host)
        SettingsPage.ABOUT -> aboutRows(host)
        SettingsPage.COMPAT -> compatRows(host, compat)
    }
}

private fun onOff(on: Boolean) = if (on) "On" else "Off"

@Composable
private fun toggleRow(
    @StringRes title: Int,
    @StringRes description: Int?,
    read: () -> Boolean,
    write: (Boolean) -> Unit,
): MinUiSettingRow {
    var on by remember { mutableStateOf(read()) }
    return MinUiSettingRow(stringResource(title), onOff(on), description?.let { stringResource(it) }) {
        on = !on
        write(on)
    }
}

/** A row that opens a list of [labels] with [selected] preselected. */
private fun pickRow(
    host: SettingsOverlayHost,
    title: String,
    labels: List<String>,
    selected: Int,
    description: String? = null,
    onPick: (Int) -> Unit,
) = MinUiSettingRow(title, labels.getOrNull(selected), description) {
    host.show(SettingsOverlay.Pick(title, labels, selected, onPick))
}

@Composable
private fun toolRow(
    host: SettingsOverlayHost,
    @StringRes title: Int,
    @StringRes description: Int,
    content: @Composable (onDismiss: () -> Unit) -> Unit,
) = MinUiSettingRow(stringResource(title), description = stringResource(description)) {
    host.show(SettingsOverlay.Tool(content))
}

private val ORIENTATION_CHOICES = listOf(
    Orientation.LANDSCAPE to "Landscape",
    Orientation.REVERSE_LANDSCAPE to "Reverse landscape",
)

@Composable
private fun emulationRows(
    host: SettingsOverlayHost,
    compat: CompatSettings,
    open: (SettingsPage) -> Unit,
): List<MinUiSettingRow> {
    var orientations by remember { mutableStateOf<Set<Orientation>>(PrefManager.allowedOrientation) }
    var fexUpload by remember { mutableStateOf(PrefManager.fexCodeMapUploadEnabled) }
    var fexCache by remember { mutableStateOf(PrefManager.fexCodeCacheUseEnabled) }
    val orientationTitle = stringResource(R.string.settings_emulation_orientations_title)

    return listOf(
        MinUiSettingRow(
            title = orientationTitle,
            value = ORIENTATION_CHOICES.filter { it.first in orientations }.let { on ->
                if (on.size == ORIENTATION_CHOICES.size) "Both" else on.firstOrNull()?.second
            },
            description = stringResource(R.string.settings_emulation_orientations_subtitle),
        ) {
            host.show(
                SettingsOverlay.Checklist(
                    title = orientationTitle,
                    items = ORIENTATION_CHOICES.map { it.second },
                    checked = ORIENTATION_CHOICES.indices.filter { ORIENTATION_CHOICES[it].first in orientations }.toSet(),
                    allowEmpty = false,
                ) { checked ->
                    // Orientations this list doesn't offer are left as they were.
                    orientations = orientations - ORIENTATION_CHOICES.map { it.first }.toSet() +
                        checked.map { ORIENTATION_CHOICES[it].first }
                    PrefManager.allowedOrientation = EnumSet.copyOf(orientations)
                },
            )
        },
        toolRow(host, R.string.settings_emulation_default_config_title, R.string.settings_emulation_default_config_subtitle) { close ->
            ContainerConfigDialog(
                visible = true,
                title = stringResource(R.string.settings_emulation_default_config_dialog_title),
                default = true,
                initialConfig = remember { ContainerUtils.getDefaultContainerData() },
                onDismissRequest = close,
                onSave = {
                    close()
                    ContainerUtils.setDefaultContainerData(it)
                },
            )
        },
        toggleRow(
            R.string.settings_emulation_auto_apply_known_config_title,
            R.string.settings_emulation_auto_apply_known_config_subtitle,
            { PrefManager.autoApplyKnownConfig },
        ) { PrefManager.autoApplyKnownConfig = it },
        MinUiSettingRow(
            title = stringResource(R.string.custom_compat_title),
            value = onOff(compat.configured),
            description = if (compat.configured) "${compat.url} — ${compat.deviceLabel}" else stringResource(R.string.custom_compat_off),
        ) { open(SettingsPage.COMPAT) },
        MinUiSettingRow(
            title = stringResource(R.string.settings_emulation_fex_code_map_upload_title),
            value = onOff(fexUpload),
            description = stringResource(R.string.settings_emulation_fex_code_map_upload_subtitle),
        ) {
            fexUpload = !fexUpload
            PrefManager.fexCodeMapUploadEnabled = fexUpload
            if (!fexUpload) fexCache = false // PrefManager turns it off too
        },
        MinUiSettingRow(
            title = stringResource(R.string.settings_emulation_fex_code_cache_use_title),
            value = onOff(fexCache),
            description = stringResource(R.string.settings_emulation_fex_code_cache_use_subtitle),
            enabled = fexUpload,
        ) {
            fexCache = !fexCache
            PrefManager.fexCodeCacheUseEnabled = fexCache
        },
        toolRow(host, R.string.settings_emulation_box64_presets_title, R.string.settings_emulation_box64_presets_subtitle) { close ->
            Box64PresetsDialog(visible = true, onDismissRequest = close)
        },
        toolRow(host, R.string.fexcore_presets, R.string.fexcore_presets_description) { close ->
            FEXCorePresetsDialog(visible = true, onDismissRequest = close)
        },
        toolRow(host, R.string.settings_emulation_driver_manager_title, R.string.settings_emulation_driver_manager_subtitle) { close ->
            DriverManagerDialog(open = true, onDismiss = close)
        },
        toolRow(host, R.string.settings_emulation_contents_manager_title, R.string.settings_emulation_contents_manager_subtitle) { close ->
            ContentsManagerDialog(open = true, onDismiss = close)
        },
        toolRow(
            host,
            R.string.settings_emulation_wine_proton_manager_title,
            R.string.settings_emulation_wine_proton_manager_subtitle,
        ) { close ->
            WineProtonManagerDialog(open = true, onDismiss = close)
        },
    )
}

/** The custom compatibility service prefs; every save drops the cached reports and known configs. */
internal class CompatSettings {
    var url by mutableStateOf(PrefManager.customCompatServiceUrl)
        private set
    var apiKey by mutableStateOf(PrefManager.customCompatApiKey)
        private set
    var deviceId by mutableStateOf(PrefManager.customCompatDeviceId)
        private set
    var deviceLabel by mutableStateOf(PrefManager.customCompatDeviceLabel)
        private set

    val configured: Boolean get() = url.isNotBlank() && deviceId > 0

    fun save(url: String, device: CustomCompatService.Device?, apiKey: String) =
        store(url, device?.id ?: 0, device?.label.orEmpty(), apiKey)

    fun saveApiKey(apiKey: String) = store(url, deviceId, deviceLabel, apiKey)

    fun clear() = save("", null, "")

    private fun store(url: String, deviceId: Int, deviceLabel: String, apiKey: String) {
        this.url = url
        this.deviceId = deviceId
        this.deviceLabel = deviceLabel
        this.apiKey = apiKey.trim()
        PrefManager.customCompatServiceUrl = url
        PrefManager.customCompatApiKey = this.apiKey
        PrefManager.customCompatDeviceId = deviceId
        PrefManager.customCompatDeviceLabel = deviceLabel
        CustomCompatService.clearCaches()
        BestConfigService.clearCache()
    }
}

@Composable
private fun compatRows(host: SettingsOverlayHost, compat: CompatSettings): List<MinUiSettingRow> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val urlLabel = stringResource(R.string.custom_compat_url_label)
    val keyLabel = stringResource(R.string.custom_compat_api_key_label)
    val keyHint = stringResource(R.string.custom_compat_api_key_hint)
    val about = stringResource(R.string.custom_compat_description)

    /** Loads [base]'s devices and saves both once one is picked; backing out changes nothing. */
    fun pickDevice(base: String) {
        host.show(SettingsOverlay.Busy("Loading devices…"))
        scope.launch {
            val devices = CustomCompatService.fetchDevices(base)
            if (devices.isNullOrEmpty()) {
                host.close()
                SnackbarManager.show(
                    context.getString(if (devices == null) R.string.custom_compat_load_failed else R.string.custom_compat_no_devices),
                )
                return@launch
            }
            host.show(
                SettingsOverlay.Pick(
                    title = "Use reports from",
                    items = devices.map { it.label },
                    selected = if (base == compat.url) devices.indexOfFirst { it.id == compat.deviceId } else -1,
                ) { compat.save(base, devices[it], compat.apiKey) },
            )
        }
    }

    return listOf(
        MinUiSettingRow(urlLabel, if (compat.configured) "Set" else "Not set", compat.url.ifBlank { about }) {
            host.show(
                SettingsOverlay.TextEntry(urlLabel, "For example https://example.com/", compat.url) { text ->
                    val base = CustomCompatService.normalizeBase(text)
                    if (base.isNotEmpty()) pickDevice(base)
                },
            )
        },
        MinUiSettingRow(
            title = "Device",
            description = compat.deviceLabel.ifBlank { "Set the service URL first" },
            enabled = compat.configured,
        ) { pickDevice(compat.url) },
        MinUiSettingRow(
            title = keyLabel,
            value = if (compat.apiKey.isBlank()) "Not set" else "Set",
            description = keyHint,
            enabled = compat.configured,
        ) {
            host.show(SettingsOverlay.TextEntry(keyLabel, keyHint, compat.apiKey, secret = true) { compat.saveApiKey(it) })
        },
        MinUiSettingRow(stringResource(R.string.custom_compat_clear), enabled = compat.configured) {
            host.show(
                SettingsOverlay.Confirm(
                    "Turn off the custom compatibility service?",
                    "TURN OFF",
                    note = "The URL, device and API key are cleared.",
                ) { compat.clear() },
            )
        },
    )
}

@Composable
private fun performanceRows(): List<MinUiSettingRow> = listOf(
    toggleRow(
        R.string.settings_performance_power_control_title,
        R.string.settings_performance_power_control_subtitle,
        { PrefManager.powerControlDefaultEnabled },
    ) { PrefManager.powerControlDefaultEnabled = it },
    toggleRow(
        R.string.settings_performance_shared_shader_cache_title,
        R.string.settings_performance_shared_shader_cache_subtitle,
        { PrefManager.sharedShaderCache },
    ) { PrefManager.sharedShaderCache = it },
)

/** Restarts once the asynchronous preference write has had time to reach disk. */
private fun restartAfterSaving(scope: CoroutineScope, host: SettingsOverlayHost, context: Context, message: String) {
    host.show(SettingsOverlay.Busy(message))
    scope.launch {
        delay(500)
        AppUtils.restartApplication(context)
    }
}

@Composable
private fun interfaceRows(host: SettingsOverlayHost): List<MinUiSettingRow> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val positionKeys = remember { ACHIEVEMENT_NOTIFICATION_POSITION.keys.toList() }
    val positionLabels = ACHIEVEMENT_NOTIFICATION_POSITION.values.map { stringResource(it) }
    var position by remember {
        mutableStateOf(
            positionKeys.indexOf(PrefManager.achievementNotificationPosition).takeIf { it >= 0 } ?: positionKeys.indexOf("bottom_right"),
        )
    }
    val hideStatusBar = remember { PrefManager.hideStatusBarWhenNotInGame }
    val (steamController, setSteamController) = rememberSteamControllerToggle()
    val languageCodes = remember { LocaleHelper.getSupportedLanguageCodes() }
    val languageNames = remember { LocaleHelper.getSupportedLanguageNames() }
    val language = remember { languageCodes.indexOf(PrefManager.appLanguage).coerceAtLeast(0) }
    var altIcon by remember { mutableStateOf(PrefManager.useAltLauncherIcon || PrefManager.useAltNotificationIcon) }

    return listOf(
        toggleRow(
            R.string.settings_achievement_show_notification,
            null,
            { PrefManager.achievementShowNotification },
        ) { PrefManager.achievementShowNotification = it },
        toggleRow(
            R.string.settings_achievement_play_sound,
            null,
            { PrefManager.achievementPlaySound },
        ) { PrefManager.achievementPlaySound = it },
        pickRow(host, stringResource(R.string.settings_achievement_notification_position), positionLabels, position) {
            position = it
            PrefManager.achievementNotificationPosition = positionKeys[it]
        },
        MinUiSettingRow(
            title = stringResource(R.string.settings_interface_hide_statusbar_title),
            value = onOff(hideStatusBar),
            description = stringResource(R.string.settings_interface_hide_statusbar_subtitle),
        ) {
            host.show(
                SettingsOverlay.Confirm(
                    "${if (hideStatusBar) "Show" else "Hide"} the status bar?\nGameNative has to restart.",
                    "RESTART",
                    note = "Downloads in progress will stop.",
                ) {
                    PrefManager.hideStatusBarWhenNotInGame = !hideStatusBar
                    restartAfterSaving(scope, host, context, context.getString(R.string.settings_saving_restarting))
                },
            )
        },
        toggleRow(
            R.string.settings_interface_swap_face_buttons_title,
            R.string.settings_interface_swap_face_buttons_subtitle,
            { PrefManager.swapFaceButtons },
        ) { PrefManager.swapFaceButtons = it },
        MinUiSettingRow(
            title = stringResource(R.string.settings_interface_steam_controller_title),
            value = onOff(steamController),
            description = stringResource(R.string.settings_interface_steam_controller_subtitle),
        ) { setSteamController(!steamController) },
        toggleRow(
            R.string.settings_interface_warn_before_exit_title,
            R.string.settings_interface_warn_before_exit_subtitle,
            { PrefManager.warnBeforeExit },
        ) { PrefManager.warnBeforeExit = it },
        toggleRow(
            R.string.settings_interface_verbose_boot_title,
            R.string.settings_interface_verbose_boot_subtitle,
            { PrefManager.verboseBootProgress },
        ) { PrefManager.verboseBootProgress = it },
        pickRow(host, stringResource(R.string.settings_language), languageNames, language) { picked ->
            if (languageCodes[picked] != PrefManager.appLanguage) {
                host.show(
                    SettingsOverlay.Confirm(
                        "Change the language to ${languageNames[picked]}?\nGameNative has to restart.",
                        "RESTART",
                        note = "Downloads in progress will stop.",
                    ) {
                        PrefManager.appLanguage = languageCodes[picked]
                        restartAfterSaving(scope, host, context, context.getString(R.string.settings_language_changing))
                    },
                )
            }
        },
        pickRow(
            host,
            stringResource(R.string.settings_interface_icon_style),
            listOf(stringResource(R.string.settings_theme_default), stringResource(R.string.settings_theme_alternate)),
            if (altIcon) 1 else 0,
        ) {
            altIcon = it == 1
            PrefManager.useAltLauncherIcon = altIcon
            PrefManager.useAltNotificationIcon = altIcon
            IconSwitcher.applyLauncherIcon(context, altIcon)
        },
    )
}

private val DOWNLOAD_SPEEDS = listOf(8, 16, 24, 32)
private val SAVE_BACKUP_COUNTS = listOf(0, 1, 3, 5, 10)

@Composable
private fun downloadRows(host: SettingsOverlayHost): List<MinUiSettingRow> {
    val context = LocalContext.current
    val speedLabels = listOf(
        stringResource(R.string.settings_download_slow),
        stringResource(R.string.settings_download_medium),
        stringResource(R.string.settings_download_fast),
        stringResource(R.string.settings_download_blazing),
    )
    var speed by remember { mutableStateOf(DOWNLOAD_SPEEDS.indexOf(PrefManager.downloadSpeed).takeIf { it >= 0 } ?: 2) }

    // Off the main thread: finding a USB drive may have to create the app's folder on it.
    val dirs by produceState(initialValue = emptyList<File>()) {
        value = withContext(Dispatchers.IO) { StorageUtils.getExternalInstallTargets(context) }
    }
    val externalLabel = stringResource(R.string.storage_external)
    val volumeLabels = remember(dirs) {
        val sm = context.getSystemService(StorageManager::class.java)
        dirs.map { StorageUtils.findStorageVolume(sm, it)?.getDescription(context) ?: externalLabel }
    }
    var useExternal by remember { mutableStateOf(PrefManager.useExternalStorage) }
    var volume by remember(dirs) {
        mutableStateOf(
            dirs.indexOfFirst {
                it.absolutePath == PrefManager.externalStoragePath ||
                    StorageUtils.publicInstallRoot(it)?.absolutePath == PrefManager.externalStoragePath
            }.coerceAtLeast(0),
        )
    }

    val regions = remember { SteamRegions.load(context) }
    var region by remember { mutableStateOf(regions.indexOfFirst { it.first == PrefManager.cellId }.coerceAtLeast(0)) }
    var backups by remember { mutableStateOf(SAVE_BACKUP_COUNTS.indexOf(PrefManager.saveBackupsToKeep).takeIf { it >= 0 } ?: 2) }

    val wifiOnly = toggleRow(
        R.string.settings_interface_wifi_only_title,
        R.string.settings_interface_wifi_only_subtitle,
        { PrefManager.downloadOnWifiOnly },
    ) { PrefManager.downloadOnWifiOnly = it }
    val speedRow = pickRow(
        host,
        stringResource(R.string.settings_download_speed),
        speedLabels,
        speed,
        stringResource(R.string.settings_download_heat_warning),
    ) {
        speed = it
        PrefManager.downloadSpeed = DOWNLOAD_SPEEDS[it]
    }
    val externalRow = MinUiSettingRow(
        title = stringResource(R.string.settings_interface_external_storage_title),
        value = onOff(useExternal),
        description = stringResource(
            if (dirs.isEmpty()) R.string.settings_interface_no_external_storage else R.string.settings_interface_external_storage_subtitle,
        ),
        enabled = dirs.isNotEmpty(),
    ) {
        useExternal = !useExternal
        PrefManager.useExternalStorage = useExternal
        if (useExternal) {
            volume = 0
            PrefManager.externalStoragePath = StorageUtils.preferredInstallRoot(dirs[0])
        }
    }
    val volumeRow = pickRow(host, stringResource(R.string.settings_interface_storage_volume_title), volumeLabels, volume) {
        volume = it
        PrefManager.externalStoragePath = StorageUtils.preferredInstallRoot(dirs[it])
    }
    val regionRow = pickRow(host, stringResource(R.string.settings_interface_download_server_title), regions.map { it.second }, region) {
        region = it
        val id = regions[it].first
        PrefManager.cellId = id
        PrefManager.cellIdManuallySet = id != 0
    }
    val backupsOff = stringResource(R.string.settings_save_backups_off)
    val backupsRow = pickRow(
        host,
        stringResource(R.string.settings_save_backups_to_keep),
        SAVE_BACKUP_COUNTS.map { if (it == 0) backupsOff else it.toString() },
        backups,
    ) {
        backups = it
        PrefManager.saveBackupsToKeep = SAVE_BACKUP_COUNTS[it]
    }
    return listOfNotNull(
        wifiOnly,
        speedRow,
        externalRow,
        volumeRow.takeIf { useExternal && dirs.isNotEmpty() },
        regionRow,
        backupsRow,
    )
}

@Composable
private fun accountRows(host: SettingsOverlayHost): List<MinUiSettingRow> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storeGames by StoreGames.all.collectAsState()
    val helperFailures by StoreGames.helperFailures.collectAsState()
    var accountsChanged by remember { mutableStateOf(0) }
    val signedOut = stringResource(R.string.settings_accounts_signed_out)

    val stores = remember(storeGames, helperFailures, accountsChanged) {
        StoreAdapters.all.mapNotNull { store ->
            val account = store.accountName(context)
            val available = StoreGames.availability(context, store.source) != StoreGames.Availability.UNAVAILABLE
            if (account != null || available) store to account else null
        }
    }
    val storeRows = stores.map { (store, account) ->
        val title = context.getString(R.string.settings_accounts_store_title, store.displayName)
        MinUiSettingRow(
            title = title,
            value = if (account != null) "Signed in" else "Sign in",
            description = account ?: signedOut,
        ) {
            if (account == null) {
                StoreGames.startSignIn(context, store.source)
            } else {
                host.show(
                    SettingsOverlay.Confirm("Sign out of ${store.displayName}?", "SIGN OUT") {
                        scope.launch {
                            StoreGames.signOut(context, store.source)
                            accountsChanged += 1
                        }
                    },
                )
            }
        }
    }

    var rockstarName by remember { mutableStateOf(RockstarAuthManager.nickname(context)) }
    return storeRows + listOf(
        MinUiSettingRow(
            title = stringResource(R.string.settings_accounts_rockstar_title),
            value = if (rockstarName != null) "Signed in" else null,
            description = rockstarName ?: signedOut,
            enabled = rockstarName != null,
        ) {
            host.show(
                SettingsOverlay.Confirm("Sign out of Rockstar?", "SIGN OUT") {
                    rockstarName = null
                    scope.launch { RockstarAuthManager.logout(context.applicationContext) }
                },
            )
        },
        toggleRow(
            R.string.settings_accounts_ubisoft_uploads_title,
            R.string.settings_accounts_ubisoft_uploads_subtitle,
            { PrefManager.ubisoftCloudSaveUploads },
        ) { PrefManager.ubisoftCloudSaveUploads = it },
    )
}

/** Writes to the document the user picked; [failure] is shown if that doesn't work. */
private fun saveDocument(scope: CoroutineScope, context: Context, uri: Uri, failure: String, bytes: () -> ByteArray) {
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                val output = checkNotNull(context.contentResolver.openOutputStream(uri)) { "No output stream" }
                output.use { it.write(bytes()) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Minimal settings: could not save the document")
            SnackbarManager.show(failure)
        }
    }
}

@OptIn(ExperimentalCoilApi::class)
@Composable
private fun debugRows(host: SettingsOverlayHost): List<MinUiSettingRow> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logSaveFailed = stringResource(R.string.toast_failed_log_save)

    val saveLogcat = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) saveDocument(scope, context, uri, logSaveFailed) { CrashHandler.getAppLogs(1000).toByteArray() }
    }
    // Which log is being saved; saveable because the file picker can outlive this activity.
    var savingLog by rememberSaveable { mutableStateOf<String?>(null) }
    val saveLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val path = savingLog
        if (uri != null && path != null) saveDocument(scope, context, uri, "Couldn't save the log") { File(path).readBytes() }
    }
    fun viewLog(file: File) = host.show(
        SettingsOverlay.Log(file) {
            savingLog = file.absolutePath
            saveLog.launch(file.name)
        },
    )

    val crashLog by produceState<File?>(initialValue = null) {
        value = withContext(Dispatchers.IO) {
            File(context.getExternalFilesDir(null), "crash_logs").listFiles()
                ?.filter { it.name.startsWith("pluvia_crash_") }
                ?.maxByOrNull { it.lastModified() }
        }
    }
    val wineLog by produceState<File?>(initialValue = null) {
        value = withContext(Dispatchers.IO) {
            File(context.getExternalFilesDir(null), "wine_logs/wine_debug.log").takeIf { it.exists() }
        }
    }

    val allChannels by produceState(initialValue = emptyList<String>()) {
        value = withContext(Dispatchers.IO) {
            val json = context.assets.open("wine_debug_channels.json").bufferedReader().use { it.readText() }
            Json.decodeFromString<List<String>>(json)
        }
    }
    var channels by remember { mutableStateOf(PrefManager.wineDebugChannels.split(",").filter { it.isNotBlank() }) }
    val channelsTitle = stringResource(R.string.settings_debug_wine_channels_title)

    val mcpUntil = McpServerService.runningUntil.longValue
    // Approvals happen while the server runs, so count again whenever it is switched.
    var mcpClients by remember(mcpUntil) { mutableStateOf(McpClientTokens.count()) }
    val mcpClearTitle = stringResource(R.string.settings_debug_mcp_tokens_clear_title)
    val mcpClearNote = stringResource(R.string.settings_debug_mcp_tokens_clear_text)

    return listOf(
        MinUiSettingRow(
            title = stringResource(R.string.settings_save_logcat_title),
            description = stringResource(R.string.settings_save_logcat_subtitle),
        ) { saveLogcat.launch("app_logs_${CrashHandler.timestamp}.txt") },
        MinUiSettingRow(
            title = channelsTitle,
            value = channels.size.toString(),
            description = if (channels.isEmpty()) stringResource(R.string.settings_debug_no_channels_selected) else channels.joinToString(","),
            enabled = allChannels.isNotEmpty(),
        ) {
            host.show(
                SettingsOverlay.Checklist(
                    title = channelsTitle,
                    items = allChannels,
                    checked = allChannels.indices.filter { allChannels[it] in channels }.toSet(),
                    allowEmpty = true,
                ) { checked ->
                    // Channels set some other way that aren't in the list stay on.
                    channels = channels.filter { it !in allChannels } + checked.sorted().map { allChannels[it] }
                    PrefManager.wineDebugChannels = channels.joinToString(",")
                },
            )
        },
        toggleRow(
            R.string.settings_debug_wine_logs_title,
            R.string.settings_debug_wine_logs_subtitle,
            { PrefManager.enableWineDebug },
        ) { PrefManager.enableWineDebug = it },
        toggleRow(
            R.string.settings_debug_box_logs_title,
            R.string.settings_debug_box_logs_subtitle,
            {
                WinlatorPrefManager.init(context)
                WinlatorPrefManager.getBoolean("enable_box86_64_logs", false)
            },
        ) { WinlatorPrefManager.putBoolean("enable_box86_64_logs", it) },
        MinUiSettingRow(
            title = stringResource(R.string.settings_debug_mcp_server_title),
            value = onOff(mcpUntil > 0L),
            description = if (mcpUntil > 0L) {
                val address = McpServerService.lanAddress() ?: "<device-ip>"
                "http://$address:${PrefManager.mcpServerPort}${McpServerService.MCP_PATH}\n" +
                    "Turns off at ${DateFormat.getTimeFormat(context).format(Date(mcpUntil))}"
            } else {
                stringResource(R.string.settings_debug_mcp_server_off)
            },
        ) { if (mcpUntil > 0L) McpServerService.disable(context) else McpServerService.enable(context) },
        MinUiSettingRow(
            title = stringResource(R.string.settings_debug_mcp_tokens_title),
            value = mcpClients.toString(),
            description = if (mcpClients > 0) {
                "Approved clients can connect without asking. Select to forget them."
            } else {
                stringResource(R.string.settings_debug_mcp_tokens_none)
            },
        ) {
            mcpClients = McpClientTokens.count()
            if (mcpClients > 0) {
                host.show(
                    SettingsOverlay.Confirm(mcpClearTitle, "CLEAR", note = mcpClearNote) {
                        McpClientTokens.clearAll()
                        mcpClients = 0
                    },
                )
            }
        },
        MinUiSettingRow(
            title = stringResource(R.string.settings_debug_view_crash_title),
            description = stringResource(
                if (crashLog != null) R.string.settings_debug_view_crash_subtitle else R.string.settings_debug_no_crash_logs,
            ),
            enabled = crashLog != null,
        ) { crashLog?.let(::viewLog) },
        MinUiSettingRow(
            title = stringResource(R.string.settings_debug_view_log_title),
            description = stringResource(
                if (wineLog != null) R.string.settings_debug_view_log_subtitle else R.string.settings_debug_no_wine_logs,
            ),
            enabled = wineLog != null,
        ) { wineLog?.let(::viewLog) },
        confirmRow(host, R.string.settings_debug_clear_prefs_title, R.string.settings_debug_clear_prefs_subtitle) {
            SteamService.logOut()
            (context as ComponentActivity).finishAffinity()
        },
        confirmRow(host, R.string.settings_debug_clear_db_title, R.string.settings_debug_clear_db_subtitle) {
            SteamService.stop()
            SteamService.clearDatabase()
            (context as ComponentActivity).finishAffinity()
        },
        confirmRow(host, R.string.settings_debug_clear_cache_title, R.string.settings_debug_clear_cache_subtitle) {
            context.imageLoader.diskCache?.clear()
            context.imageLoader.memoryCache?.clear()
        },
    )
}

/** A "clear something" row: asks first, where the regular settings want a long press. */
@Composable
private fun confirmRow(
    host: SettingsOverlayHost,
    @StringRes title: Int,
    @StringRes description: Int,
    action: () -> Unit,
): MinUiSettingRow {
    val name = stringResource(title)
    val detail = stringResource(description)
    return MinUiSettingRow(name, description = detail) {
        host.show(SettingsOverlay.Confirm("$name?", "CLEAR", note = detail, onConfirm = action))
    }
}

@Composable
private fun aboutRows(host: SettingsOverlayHost): List<MinUiSettingRow> {
    val uriHandler = LocalUriHandler.current
    val librariesTitle = stringResource(R.string.libraries_title)
    val librariesText = stringResource(R.string.libraries_message)
    // A handheld may have no browser at all.
    fun browse(url: String) {
        runCatching { uriHandler.openUri(url) }.onFailure {
            Timber.w(it, "Minimal settings: could not open $url")
            SnackbarManager.show("Couldn't open $url")
        }
    }
    return listOf(
        MinUiSettingRow(
            title = stringResource(R.string.settings_info_source_title),
            description = stringResource(R.string.settings_info_source_subtitle),
        ) { browse(Constants.Misc.GITHUB_LINK) },
        MinUiSettingRow(
            title = stringResource(R.string.settings_info_libraries_title),
            description = stringResource(R.string.settings_info_libraries_subtitle),
        ) { host.show(SettingsOverlay.Info(librariesTitle, librariesText)) },
        MinUiSettingRow(
            title = stringResource(R.string.settings_info_privacy_title),
            description = stringResource(R.string.settings_info_privacy_subtitle),
        ) { browse(Constants.Misc.PRIVACY_LINK) },
    )
}
