package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.BuildConfig
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.data.MinimalCollectionSelection
import app.gamenative.data.SteamApp
import app.gamenative.mcp.McpApprovals
import app.gamenative.service.SteamService
import app.gamenative.steam.MinimalSelection
import app.gamenative.ui.screen.minimal.CompatRating
import app.gamenative.ui.screen.minimal.LAUNCHABLE_TYPES
import app.gamenative.ui.screen.minimal.MinimalGameActions
import app.gamenative.ui.screen.minimal.MinimalHiddenGames
import app.gamenative.ui.screen.minimal.buildMinimalLibrary
import app.gamenative.utils.CustomCompatService
import app.gamenative.utils.LocaleHelper
import app.gamenative.utils.StorageUtils
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import timber.log.Timber

private const val TAG = "McpDownloadTools"
private val STEAM_APP_ID = Regex("(?:STEAM_)?([0-9]+)")

private val installAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true)

/** "STEAM_123" or "123" -> 123. Throws for other stores and anything that isn't an app id. */
internal fun parseSteamAppId(appId: String): Int =
    STEAM_APP_ID.matchEntire(appId.trim())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        ?: throw ToolArgumentException("'$appId' is not a Steam app id (e.g. STEAM_123); only Steam games are supported")

/** What get_download_status reports as `state`. An active download wins over what's on disk. */
internal fun downloadState(active: Boolean, finishing: Boolean, installed: Boolean, resumable: Boolean): String = when {
    active && finishing -> "finishing"
    active -> "downloading"
    installed -> "installed"
    resumable -> "paused"
    else -> "not_installed"
}

/** Why [gameId] can't be installed right now, or null. Checked before the prompt and again after it. */
private fun installBlocker(gameId: Int): String? = when {
    PluviaApp.xEnvironment != null -> "A game is running; stop it first (see stop_game)."
    !SteamService.isConnected || !SteamService.isLoggedIn ->
        "GameNative isn't signed in to Steam right now. Open it on the device, wait for it to connect, then retry."
    PrefManager.downloadOnWifiOnly && !SteamService.hasWifiOrEthernet ->
        "Downloads are limited to Wi-Fi in GameNative's settings and the device isn't on Wi-Fi."
    SteamService.getAppDownloadInfo(gameId)?.isActive() == true ->
        "STEAM_$gameId is already downloading (see get_download_status)."
    SteamService.isAppInstalled(gameId) -> "STEAM_$gameId is already installed."
    else -> null
}

/** Why [app] (null: not in the app's library) isn't an installable game, or null. */
private fun libraryBlocker(gameId: Int, app: SteamApp?): String? = when {
    app == null || app.packageId == SteamService.INVALID_PKG_ID ->
        if (BuildConfig.MINIMAL_UI) {
            "STEAM_$gameId isn't in the library. This build only knows games in the Steam collection selected " +
                "on the device. If it was just added there, retry in a minute."
        } else {
            "STEAM_$gameId isn't in this account's library."
        }
    !app.receivedPICS -> "GameNative is still loading STEAM_$gameId's details from Steam; retry in a minute."
    app.type !in LAUNCHABLE_TYPES -> "STEAM_$gameId is not a game (type ${app.type.name})."
    else -> null
}

private fun downloadStatus(gameId: Int): JsonObject {
    // Read before the disk state, so a download finishing in between shows as installed.
    val info = SteamService.getAppDownloadInfo(gameId)?.takeIf { it.isActive() }
    val state = downloadState(
        active = info != null,
        finishing = info?.isPostInstallSyncing() == true,
        installed = SteamService.isAppInstalled(gameId),
        resumable = MinimalGameActions.isResumable(gameId),
    )
    return buildJsonObject {
        put("appId", "STEAM_$gameId")
        put("name", SteamService.getAppInfoOf(gameId)?.name)
        put("state", state)
        if (info != null) {
            val (done, total) = info.getBytesProgress()
            put("percent", (info.getProgress() * 100f).toInt().coerceIn(0, 100))
            put("bytesWritten", done)
            put("totalBytes", total)
            put("etaSeconds", info.getEstimatedTimeRemaining()?.let { it / 1000 })
            put("status", info.getCurrentStatusMessage().ifBlank { null })
        }
        if (state != "not_installed") put("installPath", SteamService.getAppDirPath(gameId))
    }
}

/** The games of the Steam collection picked on the device, as the minimal library shows them. */
private suspend fun collectionGames(includeInstalled: Boolean): Any {
    val service = SteamService.instance ?: return toolError("GameNative's Steam service isn't running. Open GameNative on the device, then retry.")
    MinimalCollectionSelection.ensureLoaded()
    // Picks up recent edits for the next call; throttled to once a minute.
    SteamService.requestMinimalCollectionRefresh()
    val collection = when (val selection = MinimalCollectionSelection.selection.first()) {
        is MinimalSelection.Resolved -> selection.collection
        is MinimalSelection.NotSelected -> return toolError("No Steam collection is selected in GameNative.")
        is MinimalSelection.NotLoaded -> return toolError("The Steam collection hasn't loaded yet; retry in a minute.")
        is MinimalSelection.Missing -> return toolError("The selected Steam collection no longer exists.")
    }
    val rows = service.appDao.observeMinimalRows().first().filter { it.id in collection.appIds }
    val ids = rows.map { it.id }
    val library = buildMinimalLibrary(
        rows = rows,
        collectionIds = collection.appIds,
        installed = ids.filterTo(HashSet()) { SteamService.isAppInstalled(it) },
        downloading = SteamService.getActiveDownloads().filterValues { it.isActive() }
            .mapValues { (_, info) -> (info.getProgress() * 100f).toInt().coerceIn(0, 100) },
        paused = ids.filterTo(HashSet()) { MinimalGameActions.isResumable(it) },
        hidden = MinimalHiddenGames.hiddenIds.value,
        revealed = MinimalHiddenGames.revealed.value,
    )
    val ratings = CustomCompatService.fetchDeviceRatings()
    return buildJsonObject {
        put("collection", collection.name)
        put("collectionSize", library.collectionSize)
        put("installedCount", library.entries.count { it.installed })
        put("hiddenCount", library.hiddenCount)
        put("stillLoadingCount", library.pendingCount)
        putJsonArray("games") {
            library.entries.filter { includeInstalled || !it.installed }.forEach { game ->
                add(
                    buildJsonObject {
                        put("appId", "STEAM_${game.appId}")
                        put("name", game.name)
                        put(
                            "state",
                            downloadState(
                                active = game.downloadPercent != null,
                                finishing = false,
                                installed = game.installed,
                                resumable = game.paused,
                            ),
                        )
                        put("hidden", game.hidden)
                        put("rating", ratings[game.appId]?.let(CompatRating::fromRating)?.name?.lowercase())
                    },
                )
            }
        }
        // In the collection but unknown to the app: not owned by this account, or not synced yet.
        putJsonArray("unavailable") { (collection.appIds - ids.toSet()).sorted().forEach { add(JsonPrimitive("STEAM_$it")) } }
    }
}

/** Tools to list and install Steam games and follow downloads (installs need approval on the device). */
fun Server.registerDownloadTools(context: Context) {
    val appContext = context.applicationContext

    // The regular build has no selected collection, and its library can be tens of thousands of games.
    if (BuildConfig.MINIMAL_UI) {
        addTool(
            name = "list_collection_games",
            title = "List collection games",
            description = "Lists the games of the Steam collection selected on the device that aren't installed " +
                "(includeInstalled adds the rest), ready for install_game. state is as in get_download_status. " +
                "rating is what the user's compatibility site has for this device: broken, boots, playable or " +
                "perfect; null means no report, or no site set up. Games the user hid are only counted " +
                "(hiddenCount), unless hidden games are unlocked on the device right now: then they're listed too, " +
                "with hidden true. unavailable lists collection entries the app has no info for: not owned, or not " +
                "synced yet. Also starts a collection refresh, so a game added just now may only show up when " +
                "called again a minute later.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    prop("includeInstalled", "boolean", "Also list installed games (default false).")
                },
            ),
            toolAnnotations = readOnly,
        ) { request ->
            runTool("list_collection_games") { collectionGames(request.boolArg("includeInstalled") ?: false) }
        }
    }

    addTool(
        name = "install_game",
        title = "Install game",
        description = "Downloads and installs a Steam game from the library, as the INSTALL button does: " +
            "current public build, default DLC, to the storage picked in GameNative's settings. A paused " +
            "install is resumed. The user must approve each install on the device (they see the name, size " +
            "and folder); no answer within 60 s means nothing is downloaded. Returns once the download has " +
            "started; poll get_download_status. Starting it pauses any other download until it's done. " +
            "GameNative must be signed in to Steam and no game may be running.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("appId", "string", "Steam app id, e.g. STEAM_123 or 123.")
            },
            required = listOf("appId"),
        ),
        toolAnnotations = installAnnotations,
    ) { request ->
        runTool("install_game") {
            val gameId = parseSteamAppId(
                request.stringArg("appId")?.takeIf { it.isNotBlank() } ?: throw ToolArgumentException("appId is required"),
            )
            installBlocker(gameId)?.let { return@runTool toolError(it) }
            val app = SteamService.getAppInfoOf(gameId)
            libraryBlocker(gameId, app)?.let {
                // Picks up a game that was just added to the collection. Throttled; no-op in the regular build.
                if (app == null) SteamService.requestMinimalCollectionRefresh()
                return@runTool toolError(it)
            }
            val name = app?.name?.ifBlank { null } ?: "STEAM_$gameId"
            val installPath = SteamService.getAppDirPath(gameId)
            val resuming = MinimalGameActions.isResumable(gameId)
            // A resume keeps the DLC and mode it was started with, and part of its size is on disk already.
            val plan = if (resuming) null else MinimalGameActions.planInstall(gameId)

            val localized = LocaleHelper.applyLanguage(appContext, PrefManager.appLanguage)
            val title: String
            val text: String
            if (plan == null) {
                title = localized.getString(R.string.mcp_install_resume_title, name)
                text = localized.getString(R.string.mcp_install_resume_text, "STEAM_$gameId", installPath)
            } else {
                if (plan.installBytes <= 0L) {
                    return@runTool toolError("Steam lists nothing to download for $name (STEAM_$gameId) on this account.")
                }
                val freeBytes = StorageUtils.getAvailableSpaceForUncreatedPath(installPath)
                if (freeBytes < plan.installBytes) {
                    return@runTool toolError(
                        "Not enough free space for $name: needs ${StorageUtils.formatBinarySize(plan.installBytes)}, " +
                            "${StorageUtils.formatBinarySize(freeBytes)} free at $installPath",
                    )
                }
                title = localized.getString(R.string.mcp_install_title, name)
                text = localized.getString(
                    R.string.mcp_install_text,
                    "STEAM_$gameId",
                    StorageUtils.formatBinarySize(plan.downloadBytes),
                    StorageUtils.formatBinarySize(plan.installBytes),
                    StorageUtils.formatBinarySize(freeBytes),
                    installPath,
                )
            }
            val approved = McpApprovals.confirm(appContext, title, text, what = "install STEAM_$gameId", canAllowAll = true)
            if (!approved) {
                return@runTool toolError("The install was denied on the device (or not answered within 60 s). Nothing was downloaded.")
            }
            // Things may have changed while the prompt was open, e.g. INSTALL pressed on the device.
            installBlocker(gameId)?.let { return@runTool toolError(it) }

            val info = if (plan == null) MinimalGameActions.resume(gameId) else MinimalGameActions.startInstall(gameId, plan)
            if (info == null) return@runTool toolError("The download of $name didn't start; see read_logcat.")
            Timber.tag(TAG).i("install_game STEAM_%d started (resumed=%s)", gameId, resuming)
            buildJsonObject {
                put("installing", "STEAM_$gameId")
                put("name", name)
                put("resumed", resuming)
                put("downloadBytes", plan?.downloadBytes)
                put("installBytes", plan?.installBytes)
                put("installPath", installPath)
                put("note", "Download started; poll get_download_status until state is installed.")
            }
        }
    }

    addTool(
        name = "get_download_status",
        title = "Get download status",
        description = "Reports the install state of one Steam game, or of every running and paused Steam " +
            "download when appId is left out. state is downloading, finishing (files are done, cloud saves " +
            "are syncing), paused (paused, queued behind another download, or stopped by an error; " +
            "install_game resumes it), installed or not_installed. Running downloads have percent, " +
            "bytesWritten and totalBytes (installed size, not transfer size), etaSeconds (null until " +
            "known) and the status text shown in the app.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("appId", "string", "Steam app id, e.g. STEAM_123 or 123. Leave out to list all downloads.")
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("get_download_status") {
            val appId = request.stringArg("appId")?.takeIf { it.isNotBlank() }
            if (appId != null) {
                downloadStatus(parseSteamAppId(appId))
            } else {
                val ids = SteamService.getActiveDownloads().keys + SteamService.getPartialDownloads()
                buildJsonArray { ids.sorted().forEach { add(downloadStatus(it)) } }
            }
        }
    }
}
