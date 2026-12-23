package app.gamenative.utils

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.PrefManager
import app.gamenative.data.GameSource
import app.gamenative.ui.util.ContainerConfigTransfer
import app.gamenative.inputcontrols.ControlProfileService
import com.winlator.container.Container
import com.winlator.inputcontrols.InputControlsManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * A user-chosen compatibility service (Settings > Emulation) checked before GameNative's for known
 * configs. Reports are per device and keyed by Steam appid:
 * `/api/apps`, `/api/app/<appid>`, `/api/devices`.
 */
object CustomCompatService {
    private const val TAG = "CustomCompatService"
    private const val INDEX_TTL_MS = 10 * 60 * 1000L

    /** Container extras holding the chosen report's comment, shown once on the next launch. */
    const val EXTRA_NOTE = "knownConfigNote"
    const val EXTRA_NOTE_DEVICE = "knownConfigNoteDevice"
    const val EXTRA_NOTE_SHOWN = "knownConfigNoteShown"

    // Container creation waits on this synchronously, so keep it short.
    private val http by lazy { Net.http.newBuilder().callTimeout(10, TimeUnit.SECONDS).build() }

    data class Device(
        val id: Int,
        val name: String,
        val manufacturer: String,
        val model: String,
        val gpu: String,
    ) {
        val label: String get() = listOf(name, "$manufacturer $model".trim()).filter { it.isNotBlank() }.joinToString(" — ")
    }

    data class Report(
        val id: Int,
        val current: Boolean,
        val comment: String?,
        val deviceId: Int,
        val deviceName: String,
        val deviceGpu: String,
        val emulatorName: String,
        val config: String?,
        val controllerConfig: Any?,
    )

    data class KnownConfig(
        val bestConfig: JsonObject,
        val controllerConfig: JSONObject?,
        val report: Report,
    )

    internal data class AppsIndex(
        val fetchedAt: Long,
        val devicesByApp: Map<Int, Set<Int>>,
        /** appid -> deviceId -> rating (1 broken, 2 boots, 3 playable, 4 perfect). */
        val ratingsByApp: Map<Int, Map<Int, Int>> = emptyMap(),
    )

    private val indexCache = ConcurrentHashMap<String, AppsIndex>()
    private val configCache = ConcurrentHashMap<String, KnownConfig>()

    /** Keys from a container export that aren't container settings. */
    private val NON_CONFIG_KEYS = listOf("id", "name", "installPath", "drives", "sessionMetadata", "configSource")

    fun normalizeBase(url: String): String = url.trim().trimEnd('/')

    val isConfigured: Boolean
        get() = normalizeBase(PrefManager.customCompatServiceUrl).isNotEmpty() && PrefManager.customCompatDeviceId > 0

    /** Part of [BestConfigService]'s cache key, so a settings change isn't masked by a cached answer. */
    fun cacheKeyPart(): String =
        if (isConfigured) "${normalizeBase(PrefManager.customCompatServiceUrl)}#${PrefManager.customCompatDeviceId}" else ""

    fun clearCaches() {
        indexCache.clear()
        configCache.clear()
    }

    private fun getJson(url: String): JSONObject? {
        val request = Request.Builder().url(url).get().header("Accept", "application/json").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Timber.tag(TAG).w("GET $url failed - HTTP ${response.code}")
                return null
            }
            return JSONObject(response.body?.string() ?: return null)
        }
    }

    suspend fun fetchDevices(baseUrl: String): List<Device>? = withContext(Dispatchers.IO) {
        val base = normalizeBase(baseUrl)
        if (base.isEmpty()) return@withContext null
        try {
            val array = getJson("$base/api/devices")?.optJSONArray("devices") ?: return@withContext null
            (0 until array.length()).mapNotNull { i ->
                val d = array.optJSONObject(i) ?: return@mapNotNull null
                val id = d.optInt("id", 0).takeIf { it > 0 } ?: return@mapNotNull null
                Device(
                    id = id,
                    name = d.optString("name"),
                    manufacturer = d.optString("manufacturer"),
                    model = d.optString("model"),
                    gpu = d.optString("gpu"),
                )
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch devices from $base")
            null
        }
    }

    private fun appsIndex(base: String): AppsIndex? {
        indexCache[base]?.takeIf { System.currentTimeMillis() - it.fetchedAt < INDEX_TTL_MS }?.let { return it }
        val apps = getJson("$base/api/apps")?.optJSONArray("apps") ?: return null
        return parseAppsIndex(apps).also { indexCache[base] = it }
    }

    /** `/api/apps`'s `apps` array: which devices have reports per app, and each device's 1–4 rating. */
    internal fun parseAppsIndex(apps: JSONArray, fetchedAt: Long = System.currentTimeMillis()): AppsIndex {
        val devicesByApp = HashMap<Int, Set<Int>>()
        val ratingsByApp = HashMap<Int, Map<Int, Int>>()
        for (i in 0 until apps.length()) {
            val app = apps.optJSONObject(i) ?: continue
            val appId = app.optInt("appid", 0).takeIf { it > 0 } ?: continue
            val devices = app.optJSONArray("devices") ?: JSONArray()
            val ids = HashSet<Int>()
            val ratings = HashMap<Int, Int>()
            // Device ids whose rating came from a GameNative entry; those win over other emulators'.
            val fromGameNative = HashSet<Int>()
            for (j in 0 until devices.length()) {
                val entry = devices.optJSONObject(j) ?: continue
                val deviceId = entry.optJSONObject("device")?.optInt("id", 0)?.takeIf { it > 0 } ?: continue
                ids += deviceId
                val rating = entry.optInt("rating", 0).takeIf { it in 1..4 } ?: continue
                val isGameNative = entry.optJSONObject("emulator")?.optString("name")
                    ?.equals("GameNative", ignoreCase = true) == true
                if (deviceId in fromGameNative && !isGameNative) continue
                ratings[deviceId] = rating
                if (isGameNative) fromGameNative += deviceId
            }
            devicesByApp[appId] = ids
            if (ratings.isNotEmpty()) ratingsByApp[appId] = ratings
        }
        return AppsIndex(fetchedAt, devicesByApp, ratingsByApp)
    }

    /** appid -> 1–4 rating for the configured device; empty when not set up or unreachable. */
    suspend fun fetchDeviceRatings(): Map<Int, Int> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext emptyMap()
        val base = normalizeBase(PrefManager.customCompatServiceUrl)
        val deviceId = PrefManager.customCompatDeviceId
        try {
            val index = appsIndex(base) ?: return@withContext emptyMap()
            index.ratingsByApp.mapNotNull { (appId, byDevice) -> byDevice[deviceId]?.let { appId to it } }.toMap()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch ratings from $base")
            emptyMap()
        }
    }

    internal fun parseReports(appJson: JSONObject): List<Report> {
        val reports = appJson.optJSONArray("reports") ?: return emptyList()
        return (0 until reports.length()).mapNotNull { i ->
            val r = reports.optJSONObject(i) ?: return@mapNotNull null
            val device = r.optJSONObject("device")
            Report(
                id = r.optInt("id", 0),
                current = r.optBoolean("current", false),
                comment = r.optString("comment").takeIf { !r.isNull("comment") && it.isNotBlank() },
                deviceId = device?.optInt("id", 0) ?: 0,
                deviceName = device?.optString("name").orEmpty(),
                deviceGpu = device?.optString("gpu").orEmpty(),
                emulatorName = r.optJSONObject("emulator")?.optString("name").orEmpty(),
                config = r.opt("config").takeIf { !r.isNull("config") }?.toString(),
                controllerConfig = r.opt("controllerConfig").takeIf { !r.isNull("controllerConfig") },
            )
        }
    }

    /** The newest current GameNative report with a config for [deviceId]. */
    internal fun selectReport(reports: List<Report>, deviceId: Int): Report? =
        reports
            .filter {
                it.deviceId == deviceId &&
                    it.current &&
                    it.emulatorName.equals("GameNative", ignoreCase = true) &&
                    !it.config.isNullOrBlank()
            }
            .maxByOrNull { it.id }

    /** [Report.config] is a JSON document stored as a string; returns it without non-settings keys. */
    internal fun parseConfig(config: String): JsonObject {
        val parsed = Json.parseToJsonElement(config).jsonObject
        return JsonObject(parsed - NON_CONFIG_KEYS.toSet())
    }

    internal fun parseControllerConfig(value: Any?): JSONObject? = when (value) {
        null -> null
        is JSONObject -> value
        is String -> value.takeIf { it.isNotBlank() }?.let { JSONObject(it.removePrefix("\uFEFF")) }
        else -> null
    }

    /** The service's emulator id for GameNative. */
    const val EMULATOR_GAMENATIVE = 2

    /** A service and device are set and there's an API key to publish with. */
    val canPublish: Boolean
        get() = isConfigured && PrefManager.customCompatApiKey.isNotBlank()

    sealed interface PublishResult {
        data class Published(val id: Int) : PublishResult
        /** 401: key missing, mistyped, revoked, or its account lost access. */
        data object BadKey : PublishResult
        data class RateLimited(val retryAfterSec: Int?) : PublishResult
        data class Error(val message: String) : PublishResult
    }

    /** `POST /api/reports` body. [config] and [controllerConfig] are sent as the exact exported text. */
    internal fun buildReportBody(
        steamAppId: Int,
        deviceId: Int,
        rating: Int,
        comment: String?,
        config: String,
        controllerConfig: String?,
    ): JSONObject = JSONObject().apply {
        put("appid", steamAppId)
        put("device", deviceId)
        put("emulator", EMULATOR_GAMENATIVE)
        put("rating", rating)
        put("comment", comment?.trim()?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
        put("config", config)
        put("controllerConfig", controllerConfig ?: JSONObject.NULL)
    }

    /**
     * Publishes a report for [steamAppId]'s container: its config exactly as Export writes it, plus its
     * selected control profile when it has one.
     */
    suspend fun publishContainerReport(
        context: Context,
        steamAppId: Int,
        rating: Int,
        comment: String?,
    ): PublishResult {
        val (config, controller) = try {
            withContext(Dispatchers.IO) {
                val appId = "${GameSource.STEAM.name}_$steamAppId"
                val container = ContainerUtils.getOrCreateContainer(context, appId)
                val config = ContainerConfigTransfer.buildExportJson(container, appId)
                val controller = try {
                    val manager = PluviaApp.inputControlsManager ?: InputControlsManager(context)
                    ControlProfileService.exportContainerProfileJson(context, container, manager)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Couldn't export the control profile of $appId")
                    null
                }
                config to controller
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Couldn't read the container of app $steamAppId")
            return PublishResult.Error("Couldn't read the container: ${e.message ?: e.javaClass.simpleName}")
        }
        return publishReport(steamAppId, rating, comment, config, controller)
    }

    /** Publishes a report for the configured device. Never retries; the key is never logged. */
    suspend fun publishReport(
        steamAppId: Int,
        rating: Int,
        comment: String?,
        config: String,
        controllerConfig: String?,
    ): PublishResult = withContext(Dispatchers.IO) {
        val base = normalizeBase(PrefManager.customCompatServiceUrl)
        val key = PrefManager.customCompatApiKey
        if (!isConfigured || key.isBlank()) return@withContext PublishResult.BadKey
        val body = buildReportBody(steamAppId, PrefManager.customCompatDeviceId, rating, comment, config, controllerConfig)
        val request = Request.Builder()
            .url("$base/api/reports")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                when (response.code) {
                    201, 200 -> {
                        clearCaches()
                        val id = json?.optInt("id", 0) ?: 0
                        Timber.tag(TAG).i("Published report $id for app $steamAppId")
                        PublishResult.Published(id)
                    }
                    401 -> PublishResult.BadKey
                    429 -> PublishResult.RateLimited(response.header("Retry-After")?.trim()?.toIntOrNull())
                    else -> {
                        val message = json?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"
                        Timber.tag(TAG).w("Publishing report for app $steamAppId failed: $message")
                        PublishResult.Error(message)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Publishing report for app $steamAppId failed")
            PublishResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /** The selected device's known config for [steamAppId], or null when there's none (or it isn't set up). */
    suspend fun fetchKnownConfig(steamAppId: Int): KnownConfig? = withContext(Dispatchers.IO) {
        if (!isConfigured || steamAppId <= 0) return@withContext null
        val base = normalizeBase(PrefManager.customCompatServiceUrl)
        val deviceId = PrefManager.customCompatDeviceId
        val key = "$base#$deviceId#$steamAppId"
        configCache[key]?.let { return@withContext it }
        try {
            val index = appsIndex(base)
            if (index != null && index.devicesByApp[steamAppId]?.contains(deviceId) != true) {
                Timber.tag(TAG).d("No report for app $steamAppId on device $deviceId")
                return@withContext null
            }
            val appJson = getJson("$base/api/app/$steamAppId") ?: return@withContext null
            val report = selectReport(parseReports(appJson), deviceId) ?: run {
                Timber.tag(TAG).d("No current GameNative config for app $steamAppId on device $deviceId")
                return@withContext null
            }
            val controller = try {
                parseControllerConfig(report.controllerConfig)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Ignoring unreadable controllerConfig in report ${report.id}")
                null
            }
            val result = KnownConfig(parseConfig(report.config!!), controller, report)
            Timber.tag(TAG).i("Using report ${report.id} (${report.deviceName}) for app $steamAppId")
            configCache[key] = result
            result
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch known config for app $steamAppId")
            null
        }
    }

    /**
     * Records [comment] for the next launch, or clears a previous one when null. Does not save the container.
     */
    fun putReportNote(container: Container, comment: String?, deviceName: String?) {
        if (comment.isNullOrBlank()) {
            container.putExtra(EXTRA_NOTE, null)
            container.putExtra(EXTRA_NOTE_DEVICE, null)
            container.putExtra(EXTRA_NOTE_SHOWN, null)
        } else {
            container.putExtra(EXTRA_NOTE, comment)
            container.putExtra(EXTRA_NOTE_DEVICE, deviceName.orEmpty())
            container.putExtra(EXTRA_NOTE_SHOWN, "0")
        }
    }

    /** The note to show before this launch, marking it shown; null when there's none pending. */
    fun takePendingNote(container: Container): Pair<String, String>? {
        val note = container.getExtra(EXTRA_NOTE, "")
        if (note.isBlank() || container.getExtra(EXTRA_NOTE_SHOWN, "0") == "1") return null
        container.putExtra(EXTRA_NOTE_SHOWN, "1")
        container.saveData()
        return note to container.getExtra(EXTRA_NOTE_DEVICE, "")
    }

    /**
     * Follow-up once [response]'s config is on [container]: records (or clears) the report's note and
     * applies its control profile. Returns false only when a control profile was there but failed to apply.
     */
    fun afterKnownConfigApplied(
        context: Context,
        container: Container,
        response: BestConfigService.BestConfigResponse,
        gameName: String,
    ): Boolean {
        putReportNote(container, response.reportComment.takeIf { response.isCustom }, response.reportDeviceName)
        container.saveData()
        val icp = response.controllerConfig?.takeIf { response.isCustom } ?: return true
        return applyControllerConfig(context, container, icp, gameName)
    }

    /**
     * Installs [icp] as a library control profile named after the game (replacing an earlier one of
     * that name) and applies it to [container]. Returns false on failure.
     */
    fun applyControllerConfig(context: Context, container: Container, icp: JSONObject, gameName: String): Boolean =
        try {
            val manager = PluviaApp.inputControlsManager ?: InputControlsManager(context)
            val name = InputControlsManager.normalizeProfileName("$gameName (community)")
            manager.getProfiles(false)
                .filter { it.isListed && it.name.equals(name, ignoreCase = true) }
                .forEach { manager.removeProfile(it) }
            val json = JSONObject(icp.toString()).put("name", name)
            ControlProfileService.validate(json)
            val installed = ControlProfileService.installImported(manager, ControlProfileService.preview(json))
            ControlProfileService.applyProfile(context, container, manager, installed)
            Timber.tag(TAG).i("Applied community control profile '$name' to ${container.id}")
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to apply controller config to ${container.id}")
            false
        }
}
