package app.gamenative.ui.screen.settings

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.steamcontroller.TritonBle
import app.gamenative.ui.util.SnackbarManager
import timber.log.Timber

/**
 * The Steam Controller switch: whether it is on, and a setter that asks for permission if needed.
 *
 * Steam Controller (2026 "Triton") support is opt-in: when on, every game launch connects to the controller
 * over BLE, which needs the runtime Bluetooth permissions (manifest entries alone don't grant them on API
 * 31+). Turning the switch on requests them and only sticks if they're granted — so the launch path can
 * never reach a Bluetooth call ungranted, and users without the hardware run exactly as before.
 */
@Composable
internal fun rememberSteamControllerToggle(): Pair<Boolean, (Boolean) -> Unit> {
    val context = LocalContext.current
    // Shown as on only if the permissions are ALSO still granted: the user can revoke "Nearby devices" in
    // Android settings at any time, and the launch path refuses to start the transport without them — a switch
    // that still reads "on" would be claiming a feature that silently can't run.
    var steamControllerEnabled by rememberSaveable {
        mutableStateOf(PrefManager.steamControllerEnabled && TritonBle.hasPermissions(context))
    }
    val setSteamControllerEnabled: (Boolean) -> Unit = { enabled ->
        steamControllerEnabled = enabled
        PrefManager.steamControllerEnabled = enabled
    }
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // NOT result.values.all { it }: a cancelled request (dialog dismissed, activity interrupted)
        // comes back as an EMPTY map, and all{} on an empty collection is true — which would switch the
        // feature on with nothing granted, the same "switch claims a feature that can't run" state the
        // conjunction above exists to prevent. Ask the system what is actually held.
        val granted = TritonBle.hasPermissions(context)
        setSteamControllerEnabled(granted)
        if (!granted) {
            // Android stops showing the dialog once a permission is permanently denied — requestPermissions
            // then returns "denied" instantly and tapping the switch again looks like it does nothing. In that
            // state the only route left is the app's own settings page, so say so and go there.
            val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<Activity>()
                .firstOrNull()
            val canAskAgain = activity != null && TritonBle.REQUIRED_PERMISSIONS.any {
                ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
            }
            if (canAskAgain) {
                SnackbarManager.show(context.getString(R.string.settings_interface_steam_controller_denied))
            } else {
                SnackbarManager.show(context.getString(R.string.settings_interface_steam_controller_denied_forever))
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        },
                    )
                }.onFailure { Timber.w(it, "Could not open app settings for the Bluetooth permission") }
            }
        }
    }
    return steamControllerEnabled to { enabled ->
        if (!enabled || TritonBle.hasPermissions(context)) {
            setSteamControllerEnabled(enabled)
        } else {
            bluetoothPermissionLauncher.launch(TritonBle.REQUIRED_PERMISSIONS)
        }
    }
}
