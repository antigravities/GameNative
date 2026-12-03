package app.gamenative.ui.screen.minimal

import android.app.Activity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.gamenative.utils.BrightnessManager

/**
 * Minimal UI lets the screen time out by default. Callers that need it on (a running game, an
 * active download) hold it here; the window flag is set while at least one holder is active.
 * Counted so screens that overlap during navigation can't clear each other's hold.
 */
object MinUiKeepScreenOn {
    private var holders = 0

    fun acquire(activity: Activity) {
        holders++
        if (holders == 1) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun release(activity: Activity) {
        if (holders == 0) return
        holders--
        if (holders == 0) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

/** Keeps the screen on while this is in composition and [active] is true. */
@Composable
fun KeepScreenOnWhile(active: Boolean) {
    val context = LocalContext.current
    val activity = remember(context) { BrightnessManager.findActivity(context) }
    DisposableEffect(activity, active) {
        if (activity == null || !active) return@DisposableEffect onDispose { }
        MinUiKeepScreenOn.acquire(activity)
        onDispose { MinUiKeepScreenOn.release(activity) }
    }
}
