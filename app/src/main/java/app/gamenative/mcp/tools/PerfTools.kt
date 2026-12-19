package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.PluviaApp
import app.gamenative.powercontrol.PowerManager
import app.gamenative.powercontrol.metrics.Bottleneck
import app.gamenative.powercontrol.metrics.GpuFrameTime
import app.gamenative.powercontrol.metrics.MetricsSnapshot
import app.gamenative.powercontrol.metrics.PerformanceMetricsCollector
import app.gamenative.powercontrol.metrics.ThermalHeadroom
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private const val DEFAULT_MAX_SAMPLES = 240L
private const val MAX_SAMPLES = 1200L
private const val FIRST_SAMPLE_WAIT_MS = 3_000L
private const val FIRST_SAMPLE_POLL_MS = 250L
private const val PINNED_CORE_MIN = 90
private const val OTHER_CORES_IDLE_MAX = 40.0

/** Per-core view: busiest core, median of the rest, and whether one core is pinned alone. */
private data class CoreView(val max: Int?, val busiestCore: Int?, val medianOthers: Double?, val singleCorePinned: Boolean)

private fun coreView(loads: List<Int?>?): CoreView {
    val indexed = loads.orEmpty().withIndex().mapNotNull { (i, v) -> v?.let { i to it } }
    if (indexed.isEmpty()) return CoreView(null, null, null, false)
    val (busiest, max) = indexed.maxBy { it.second }
    val others = indexed.filter { it.first != busiest }.map { it.second }.sorted()
    val median = when {
        others.isEmpty() -> null
        others.size % 2 == 1 -> others[others.size / 2].toDouble()
        else -> (others[others.size / 2 - 1] + others[others.size / 2]) / 2.0
    }
    val pinned = max >= PINNED_CORE_MIN && median != null && median <= OTHER_CORES_IDLE_MAX
    return CoreView(max, busiest, median, pinned)
}

private fun JsonObjectBuilder.putSnapshot(s: MetricsSnapshot) {
    put("timestampMs", s.timestampMs)
    put("fps", s.fps)
    put("frameTimeP50Ms", s.frameTimeP50Ms)
    put("frameTimeP95Ms", s.frameTimeP95Ms)
    put("frameTimeMaxMs", s.frameTimeMaxMs)
    put("slowFrameCount", s.slowFrameCount)
    put("totalFrameCount", s.totalFrameCount)
    put("cpuUsagePercent", s.cpuUsagePercent)
    put("cpuUsageSource", s.cpuUsageSource.name)
    put("gpuUsagePercent", s.gpuUsagePercent)
    put("gpuClockMhz", s.gpuClockMhz)
    put("cpuTempC", s.cpuTempC)
    put("gpuTempC", s.gpuTempC)
    put("thermalHeadroom", s.thermalHeadroom)
    put("repeatedFrameCount", s.repeatedFrameCount)
}

private fun JsonObjectBuilder.putBottleneck(b: Bottleneck?) {
    if (b == null) return
    putJsonObject("bottleneck") {
        put("verdict", b.key())
        put("label", b.label())
        putJsonArray("parts") { b.parts.forEach { add(JsonPrimitive(it.key)) } }
    }
}

private fun JsonObjectBuilder.putCores(loads: List<Int?>?) {
    val view = coreView(loads)
    putJsonObject("cores") {
        put("loads", loads?.let { list -> JsonArray(list.map { JsonPrimitive(it) }) } ?: JsonNull)
        put("max", view.max)
        put("busiestCore", view.busiestCore)
        put("medianOthers", view.medianOthers)
        put("singleCorePinned", view.singleCorePinned)
    }
}

/** Reads the session JSONL from [since], keeping the last [maxSamples] lines, plus a summary. */
private fun readHistory(path: String, since: Long, maxSamples: Int): JsonObject {
    val kept = ArrayDeque<JsonObject>(maxSamples)
    var matched = 0
    var fpsSum = 0.0
    var fpsMin = Double.MAX_VALUE
    var p95Sum = 0.0
    var pinnedCount = 0
    val verdicts = LinkedHashMap<String, Int>()
    File(path).useLines { lines ->
        lines.forEach { line ->
            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@forEach
            val ts = obj["timestampMs"]?.jsonPrimitive?.longOrNull ?: return@forEach
            if (ts < since) return@forEach
            matched++
            obj["fps"]?.jsonPrimitive?.doubleOrNull?.let { fpsSum += it; fpsMin = minOf(fpsMin, it) }
            obj["frameTimeP95Ms"]?.jsonPrimitive?.doubleOrNull?.let { p95Sum += it }
            obj["bottleneck"]?.jsonPrimitive?.content?.let { verdicts[it] = (verdicts[it] ?: 0) + 1 }
            val loads = runCatching { obj["coreLoads"]?.jsonArray?.map { it.jsonPrimitive.intOrNull } }.getOrNull()
            if (coreView(loads).singleCorePinned) pinnedCount++
            if (kept.size == maxSamples) kept.removeFirst()
            kept.addLast(obj)
        }
    }
    return buildJsonObject {
        putJsonObject("summary") {
            put("samples", matched)
            if (matched > 0) {
                put("avgFps", fpsSum / matched)
                put("minFps", fpsMin)
                put("avgFrameTimeP95Ms", p95Sum / matched)
                putJsonObject("bottleneckCounts") { verdicts.forEach { (k, v) -> put(k, v) } }
                put("singleCorePinnedSamples", pinnedCount)
            }
        }
        put("truncated", matched > kept.size)
        put("samples", JsonArray(kept.toList()))
    }
}

/** Live performance metrics, bottleneck verdict and per-core load of the running game. */
fun Server.registerPerfTools(context: Context) {
    addTool(
        name = "get_performance",
        title = "Get performance metrics",
        description = "While a game runs: the latest 500 ms metrics sample (fps, frame times, CPU/GPU " +
            "load, GPU clock in MHz, temps, thermal headroom), the app's bottleneck verdict (cpu, gpu, thermal, capped, " +
            "none, or cpu/gpu+thermal) and per-core CPU load. cores.singleCorePinned is true when the " +
            "busiest core is >= $PINNED_CORE_MIN% while the other cores' median is <= ${OTHER_CORES_IDLE_MAX.toInt()}%: " +
            "usually one game thread saturating FEX/Box64. A gpuClockMhz under get_device_info's " +
            "gpu.clock.topMhz while GPU load is high means the governor or a cap is holding the clock down. Pass since (epoch ms, 0 = whole session) " +
            "to also get the session's samples from then on (2 per second) and a summary. On the " +
            "minimal build the collector starts on the first call if it wasn't running; call again " +
            "after a few seconds.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("since", "integer", "Also return samples with timestampMs >= since (epoch ms; 0 = whole session).")
                prop("maxSamples", "integer", "Most recent samples to return with since (default $DEFAULT_MAX_SAMPLES, max $MAX_SAMPLES).")
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        runTool("get_performance") {
            if (PluviaApp.xEnvironment == null) return@runTool toolError("No game is running")
            val since = request.longArg("since")
            val maxSamples = (request.longArg("maxSamples") ?: DEFAULT_MAX_SAMPLES).coerceIn(1, MAX_SAMPLES).toInt()

            var collectorStarted = false
            if (!PerformanceMetricsCollector.isRunning) {
                PowerManager.externalMetricsDemand = true
                PowerManager.ensureMetricsCollector()
                collectorStarted = PerformanceMetricsCollector.isRunning
                var waited = 0L
                while (PowerManager.latestMetrics == null && waited < FIRST_SAMPLE_WAIT_MS) {
                    delay(FIRST_SAMPLE_POLL_MS)
                    waited += FIRST_SAMPLE_POLL_MS
                }
            }
            val snapshot = PowerManager.latestMetrics
                ?: return@runTool buildJsonObject {
                    put("collectorRunning", PerformanceMetricsCollector.isRunning)
                    put("collectorStarted", collectorStarted)
                    put(
                        "note",
                        if (PerformanceMetricsCollector.isRunning) {
                            "No sample yet; call again in a few seconds."
                        } else {
                            "The metrics collector isn't running yet (the game may still be starting); call again in a few seconds."
                        },
                    )
                }

            buildJsonObject {
                put("collectorStarted", collectorStarted)
                putJsonObject("latest") {
                    putSnapshot(snapshot)
                    putBottleneck(PerformanceMetricsCollector.latestBottleneck)
                    putCores(PerformanceMetricsCollector.latestCoreLoads)
                }
                putJsonObject("context") {
                    put("fpsCap", PowerManager.targetFps)
                    put("refreshHz", PowerManager.panelRefreshHz.takeIf { it > 0 }?.toFloat() ?: PerformanceMetricsCollector.refreshRateHz)
                    put("gpuFrameMs", GpuFrameTime.current())
                    put("thermalStatus", ThermalHeadroom.latestStatus)
                    putJsonArray("pinnedGameCores") { PowerManager.pinnedGameCores.forEach { add(JsonPrimitive(it)) } }
                }
                if (since != null) {
                    val path = PerformanceMetricsCollector.sessionLogPath
                    if (path == null || !File(path).isFile) {
                        put("history", "unavailable: the collector isn't logging this session")
                    } else {
                        put("history", readHistory(path, since, maxSamples))
                    }
                }
            }
        }
    }
}
