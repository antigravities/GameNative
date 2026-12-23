package app.gamenative.utils

import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CustomCompatServiceTest {
    private fun report(
        id: Int,
        current: Boolean,
        deviceId: Int,
        emulator: String,
        config: String?,
        comment: String? = null,
    ) = JSONObject()
        .put("id", id)
        .put("current", current)
        .put("rating", 4)
        .put("comment", comment ?: JSONObject.NULL)
        .put("device", JSONObject().put("id", deviceId).put("name", "Dev$deviceId").put("gpu", "Adreno A12"))
        .put("emulator", JSONObject().put("id", 1).put("name", emulator))
        .put("config", config ?: JSONObject.NULL)
        .put("controllerConfig", JSONObject.NULL)

    private val config = """{"id":3,"name":"x","containerVariant":"bionic","wineVersion":"proton-11.0-2-arm64ec-9","dxwrapper":"dxvk","installPath":"C:\\x"}"""

    private val app = JSONObject().put("appid", 3014860).put(
        "reports",
        org.json.JSONArray()
            .put(report(85, true, 3, "GameNative", config, comment = "Works great"))
            .put(report(23, false, 3, "GameNative", config))
            .put(report(90, true, 3, "DroidDeck", config))
            .put(report(15, true, 2, "DroidDeck", null))
            .put(report(6, false, 3, "GameNative", null)),
    )

    @Test
    fun picksNewestCurrentGameNativeReportForDevice() {
        val picked = CustomCompatService.selectReport(CustomCompatService.parseReports(app), 3)
        assertNotNull(picked)
        assertEquals(85, picked!!.id)
        assertEquals("Works great", picked.comment)
    }

    @Test
    fun noReportForDeviceWithoutGameNativeConfig() {
        assertNull(CustomCompatService.selectReport(CustomCompatService.parseReports(app), 2))
    }

    @Test
    fun nullCommentIsNull() {
        val reports = CustomCompatService.parseReports(app)
        assertNull(reports.first { it.id == 23 }.comment)
    }

    @Test
    fun configStringIsParsedWithoutNonSettingsKeys() {
        val parsed = CustomCompatService.parseConfig(config)
        assertEquals("bionic", parsed["containerVariant"]!!.jsonPrimitive.content)
        assertFalse(parsed.containsKey("id"))
        assertFalse(parsed.containsKey("name"))
        assertFalse(parsed.containsKey("installPath"))
    }

    private fun deviceEntry(deviceId: Int, rating: Int?, emulator: String? = null) = JSONObject()
        .put("device", JSONObject().put("id", deviceId))
        .apply { if (rating != null) put("rating", rating) }
        .apply { if (emulator != null) put("emulator", JSONObject().put("name", emulator)) }

    @Test
    fun appsIndexMapsRatingsPerDevice() {
        val apps = org.json.JSONArray()
            .put(
                JSONObject().put("appid", 10).put(
                    "devices",
                    org.json.JSONArray()
                        .put(deviceEntry(3, 4))
                        .put(deviceEntry(2, 1))
                        .put(deviceEntry(5, 7)) // out of range
                        .put(deviceEntry(6, null)), // no rating
                ),
            )
            .put(
                JSONObject().put("appid", 20).put(
                    "devices",
                    org.json.JSONArray()
                        .put(deviceEntry(3, 3, "GameNative"))
                        .put(deviceEntry(3, 1, "DroidDeck")),
                ),
            )
        val index = CustomCompatService.parseAppsIndex(apps)
        assertEquals(setOf(3, 2, 5, 6), index.devicesByApp[10])
        assertEquals(mapOf(3 to 4, 2 to 1), index.ratingsByApp[10])
        // A GameNative entry's rating wins over another emulator's for the same device.
        assertEquals(mapOf(3 to 3), index.ratingsByApp[20])
    }

    @Test
    fun controllerConfigAcceptsStringOrObject() {
        assertEquals("p", CustomCompatService.parseControllerConfig("""{"name":"p"}""")!!.getString("name"))
        assertEquals("p", CustomCompatService.parseControllerConfig(JSONObject().put("name", "p"))!!.getString("name"))
        assertNull(CustomCompatService.parseControllerConfig(""))
    }
}
