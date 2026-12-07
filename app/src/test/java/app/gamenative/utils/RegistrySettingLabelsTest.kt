package app.gamenative.utils

import android.app.Application
import app.gamenative.R
import com.winlator.container.ContainerData
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RegistrySettingLabelsTest {

    private val base = ContainerData(renderer = "gl", videoMemorySize = "2048", csmt = true)

    @Test
    fun `unchanged config drops nothing`() {
        assertEquals(emptyList<Int>(), ContainerUtils.registrySettingLabels(base, base.copy()))
    }

    @Test
    fun `non-registry changes drop nothing`() {
        val changed = base.copy(screenSize = "1280x720", name = "Other")
        assertEquals(emptyList<Int>(), ContainerUtils.registrySettingLabels(base, changed))
    }

    @Test
    fun `lists only the changed registry settings`() {
        val changed = base.copy(renderer = "vulkan", videoMemorySize = "4096", screenSize = "1280x720")
        assertEquals(
            listOf(R.string.renderer, R.string.video_memory_size),
            ContainerUtils.registrySettingLabels(base, changed),
        )
    }

    @Test
    fun `boolean and override settings are listed`() {
        val changed = base.copy(csmt = false, strictShaderMath = !base.strictShaderMath, mouseWarpOverride = "force")
        assertEquals(
            listOf(R.string.enable_csmt, R.string.enable_strict_shader_math, R.string.mouse_warp_override),
            ContainerUtils.registrySettingLabels(base, changed),
        )
    }
}
