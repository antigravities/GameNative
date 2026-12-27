package app.gamenative.powercontrol.metrics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File

/** Memory and battery readings that help tell why a session died; null where the device doesn't give a value. */
data class DeviceVitals(
    val memAvailableMb: Long? = null,
    val swapFreeMb: Long? = null,
    val batteryPercent: Int? = null,
    val batteryTempC: Int? = null,
    val batteryMv: Int? = null,
    /** As the device reports it: the sign for charging and discharging isn't the same everywhere. */
    val batteryMa: Long? = null,
) {
    companion object {
        fun read(context: Context): DeviceVitals {
            val memory = runCatching { parseMeminfo(File("/proc/meminfo").readLines()) }.getOrDefault(emptyMap())
            // The system keeps the last battery broadcast, so there's nothing to wait for or unregister.
            val battery = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val microAmps = runCatching {
                batteryManager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            }.getOrNull()
            return DeviceVitals(
                memAvailableMb = memory["MemAvailable"]?.let { it / 1024 },
                swapFreeMb = memory["SwapFree"]?.let { it / 1024 },
                batteryPercent = battery?.let {
                    val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) level * 100 / scale else null
                },
                batteryTempC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.takeIf { it > 0 }?.let { it / 10 },
                batteryMv = battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)?.takeIf { it > 0 },
                batteryMa = microAmps?.takeIf { it != Long.MIN_VALUE }?.let { it / 1000 },
            )
        }

        /** The kB values of /proc/meminfo by name. */
        internal fun parseMeminfo(lines: List<String>): Map<String, Long> = lines.mapNotNull { line ->
            val value = line.substringAfter(':', "").trim().removeSuffix(" kB").toLongOrNull() ?: return@mapNotNull null
            line.substringBefore(':') to value
        }.toMap()
    }
}
