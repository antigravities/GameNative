package app.gamenative.mcp.tools

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import app.gamenative.BuildConfig
import app.gamenative.powercontrol.PowerManager
import app.gamenative.powercontrol.metrics.GpuClock
import app.gamenative.utils.PerfGpuClock
import com.winlator.core.GPUInformation
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Read-only tool describing the device: model strings, SoC, GPU, Android version, memory and storage. */
fun Server.registerDeviceTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "get_device_info",
        title = "Get device info",
        description = "Describes the device GameNative runs on. device has the raw android.os.Build " +
            "strings (manufacturer, brand, model, device, product, board, hardware) as a game fix or " +
            "device check would see them, plus socManufacturer/socModel on Android 12+. gpu has the " +
            "OpenGL ES renderer, vendor and version, plus clock in MHz: currentMhz, capMhz (the highest " +
            "clock currently allowed), topMhz (the highest the GPU can run), availableMhz steps, the " +
            "devfreq governor and the sysfs node read; null where the device doesn't let apps read it. " +
            "performanceControl names the app's performance driver (PServer, Samsung or none; null " +
            "before it is picked) and whether it can set the CPU governor, GPU clock, bus and per-cluster " +
            "CPU caps. android has the release, sdk level and security " +
            "patch. memory and storage are in bytes; storage covers the app's internal data partition. " +
            "app has GameNative's version and build type.",
        toolAnnotations = readOnly,
    ) {
        runTool("get_device_info") {
            buildJsonObject {
                putJsonObject("device") {
                    put("manufacturer", Build.MANUFACTURER)
                    put("brand", Build.BRAND)
                    put("model", Build.MODEL)
                    put("device", Build.DEVICE)
                    put("product", Build.PRODUCT)
                    put("board", Build.BOARD)
                    put("hardware", Build.HARDWARE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        put("socManufacturer", Build.SOC_MANUFACTURER)
                        put("socModel", Build.SOC_MODEL)
                    }
                    put("supportedAbis", JsonArray(Build.SUPPORTED_ABIS.map { JsonPrimitive(it) }))
                    put("cpuCores", Runtime.getRuntime().availableProcessors())
                }
                putJsonObject("gpu") {
                    put("renderer", runCatching { GPUInformation.getRenderer(appContext) }.getOrNull())
                    put("vendor", runCatching { GPUInformation.getVendor(appContext) }.getOrNull())
                    put("version", runCatching { GPUInformation.getVersion(appContext) }.getOrNull())
                    val curPath = PerfGpuClock.curPath
                    val currentMhz = runCatching { GpuClock.currentMhz() }.getOrNull() ?: PerfGpuClock.currentMhz()
                    if (curPath == null && currentMhz == null) {
                        put("clock", JsonNull)
                    } else {
                        putJsonObject("clock") {
                            put("currentMhz", currentMhz)
                            put("capMhz", runCatching { PerfGpuClock.readMhz(PerfGpuClock.maxPath(curPath)) }.getOrNull())
                            put("topMhz", runCatching { PerfGpuClock.topMhz(curPath) }.getOrNull())
                            val steps = runCatching { PerfGpuClock.availableMhz(curPath) }.getOrDefault(emptyList())
                            put("availableMhz", JsonArray(steps.map { JsonPrimitive(it) }))
                            put("governor", runCatching { PerfGpuClock.governor(curPath) }.getOrNull())
                            put("source", curPath)
                        }
                    }
                }
                putJsonObject("performanceControl") {
                    val info = PowerManager.driverInfo()
                    put("driver", info?.name)
                    put("cpuGovernor", info?.cpuGovernor)
                    put("gpu", info?.gpu)
                    put("bus", info?.bus)
                    put("perClusterCpu", info?.perCluster)
                }
                putJsonObject("android") {
                    put("release", Build.VERSION.RELEASE)
                    put("sdk", Build.VERSION.SDK_INT)
                    put("securityPatch", Build.VERSION.SECURITY_PATCH)
                    put("fingerprint", Build.FINGERPRINT)
                }
                putJsonObject("memory") {
                    val info = ActivityManager.MemoryInfo()
                    (appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
                    put("totalBytes", info.totalMem)
                    put("availableBytes", info.availMem)
                    put("lowMemory", info.lowMemory)
                }
                putJsonObject("storage") {
                    val stat = StatFs(Environment.getDataDirectory().path)
                    put("totalBytes", stat.totalBytes)
                    put("availableBytes", stat.availableBytes)
                }
                putJsonObject("app") {
                    put("versionName", BuildConfig.VERSION_NAME)
                    put("versionCode", BuildConfig.VERSION_CODE)
                    put("buildType", BuildConfig.BUILD_TYPE)
                }
            }
        }
    }
}
