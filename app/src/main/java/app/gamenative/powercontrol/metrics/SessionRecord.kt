package app.gamenative.powercontrol.metrics

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One game session read back from the log [PerformanceMetricsCollector] writes. [samples] are the ones from
 * the end of the session; the other values cover all of it.
 */
class SessionRecord(
    val game: String?,
    val startedMs: Long?,
    val bootCount: Int?,
    /** Set when the collector was stopped normally. */
    val endedMs: Long?,
    val lastSampleMs: Long?,
    val sampleCount: Int,
    /** Not the average: with only a few frames in a sample, e.g. while loading, its fps can be in the thousands. */
    val medianFps: Double?,
    val maxCpuTempC: Double?,
    val maxGpuTempC: Double?,
    val minMemAvailableMb: Double?,
    val samples: List<JsonObject>,
) {
    enum class Ending(val key: String) {
        RUNNING("running"),
        CLEAN("clean"),
        APP_DIED("app_died"),
        DEVICE_RESTARTED("device_restarted"),
        UNKNOWN("unknown"),
    }

    companion object {
        const val START_EVENT = "start"
        const val END_EVENT = "end"

        /** An app exit this long after the last sample can still belong to the session: sampling pauses in the background. */
        private const val EXIT_WINDOW_MS = 10 * 60 * 1000L
        private const val CLOCK_SLACK_MS = 5_000L

        /** Reads [file], keeping the samples of the last [keepMs]. Lines a power loss left broken are skipped. */
        fun read(file: File, keepMs: Long = 0L): SessionRecord {
            var game: String? = null
            var startedMs: Long? = null
            var bootCount: Int? = null
            var endedMs: Long? = null
            var lastSampleMs: Long? = null
            var count = 0
            val fps = ArrayList<Double>()
            var maxCpu: Double? = null
            var maxGpu: Double? = null
            var minMem: Double? = null
            val kept = ArrayDeque<Pair<Long, JsonObject>>()
            file.forEachLine { line ->
                val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@forEachLine
                when (obj["event"]?.jsonPrimitive?.contentOrNull) {
                    START_EVENT -> {
                        game = obj["game"]?.jsonPrimitive?.contentOrNull
                        startedMs = obj["atMs"]?.jsonPrimitive?.longOrNull
                        bootCount = obj["bootCount"]?.jsonPrimitive?.intOrNull
                    }
                    END_EVENT -> endedMs = obj["atMs"]?.jsonPrimitive?.longOrNull
                    else -> {
                        val at = obj["timestampMs"]?.jsonPrimitive?.longOrNull ?: return@forEachLine
                        fun number(key: String) = obj[key]?.jsonPrimitive?.doubleOrNull
                        lastSampleMs = at
                        count++
                        number("fps")?.let { fps += it }
                        number("cpuTempC")?.let { maxCpu = maxOf(maxCpu ?: it, it) }
                        number("gpuTempC")?.let { maxGpu = maxOf(maxGpu ?: it, it) }
                        number("memAvailableMb")?.let { minMem = minOf(minMem ?: it, it) }
                        if (keepMs > 0) {
                            kept.addLast(at to obj)
                            while (kept.first().first < at - keepMs) kept.removeFirst()
                        }
                    }
                }
            }
            return SessionRecord(
                game = game,
                startedMs = startedMs,
                bootCount = bootCount,
                endedMs = endedMs,
                lastSampleMs = lastSampleMs,
                sampleCount = count,
                medianFps = fps.takeIf { it.isNotEmpty() }?.sorted()?.let { it[it.size / 2] },
                maxCpuTempC = maxCpu,
                maxGpuTempC = maxGpu,
                minMemAvailableMb = minMem,
                samples = kept.map { it.second },
            )
        }

        /**
         * The app exit that ended a session, out of [exitTimesMs]. [bootedAtMs]: when the device last started, if that
         * was after the session began; the app can't have exited in this session after that.
         */
        fun matchingExit(lastSampleMs: Long, exitTimesMs: List<Long>, bootedAtMs: Long?): Long? =
            exitTimesMs
                .filter { it >= lastSampleMs - CLOCK_SLACK_MS && it <= lastSampleMs + EXIT_WINDOW_MS }
                .filter { bootedAtMs == null || it < bootedAtMs }
                .minOrNull()

        fun ending(running: Boolean, endedMs: Long?, hasExit: Boolean, bootCount: Int?, currentBootCount: Int?): Ending = when {
            running -> Ending.RUNNING
            endedMs != null -> Ending.CLEAN
            hasExit -> Ending.APP_DIED
            bootCount != null && currentBootCount != null && bootCount != currentBootCount -> Ending.DEVICE_RESTARTED
            else -> Ending.UNKNOWN
        }
    }
}
