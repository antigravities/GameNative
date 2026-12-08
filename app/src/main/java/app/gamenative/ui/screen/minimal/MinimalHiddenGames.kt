package app.gamenative.ui.screen.minimal

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.gamenative.PrefManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * modernMinimal hidden games. Hidden games are left out of every Minimal UI list until the unhide
 * code is entered (SELECT twice on the library, then [CODE]); they're hidden again ([relock]) as
 * soon as the screen turns off or the app goes to the background.
 */
object MinimalHiddenGames {
    enum class Input { L, R, A, B, OTHER }

    /** The unhide code: L R L R B B A B. */
    val CODE = listOf(Input.L, Input.R, Input.L, Input.R, Input.B, Input.B, Input.A, Input.B)

    /** Combo text shown to the user. */
    const val CODE_TEXT = "L R L R B B A B"

    fun matches(inputs: List<Input>): Boolean = inputs == CODE

    private val _hiddenIds = MutableStateFlow<Set<Int>>(emptySet())
    val hiddenIds: StateFlow<Set<Int>> = _hiddenIds.asStateFlow()

    private val _revealed = MutableStateFlow(false)

    /** True after the unhide code was entered, until the next [relock]. Never persisted. */
    val revealed: StateFlow<Boolean> = _revealed.asStateFlow()

    fun hide(appId: Int) = save { it + appId }

    fun unhide(appId: Int) = save { it - appId }

    private fun save(change: (Set<Int>) -> Set<Int>) {
        _hiddenIds.update(change)
        PrefManager.minimalHiddenAppIds = _hiddenIds.value
    }

    fun reveal() {
        _revealed.value = true
    }

    fun relock() {
        if (_revealed.value) Timber.d("Minimal: hiding hidden games again")
        _revealed.value = false
    }

    // --- Relock on background / screen off -----------------------------------------------------

    private const val PICKER_GRACE_MS = 120_000L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var startedActivities = 0

    /** Uptime when a file picker was opened (it backgrounds us, but shouldn't relock), or null. */
    private var pickerOpenedAt: Long? = null

    private val pickerTimeout = Runnable {
        pickerOpenedAt = null
        // Still in the background once the grace period ran out: treat it as leaving the app.
        if (startedActivities == 0) relock()
    }

    private fun pickerPending(): Boolean =
        pickerOpenedAt?.let { SystemClock.uptimeMillis() - it < PICKER_GRACE_MS } == true

    /** Call right before launching a system file picker, so leaving for it doesn't relock. */
    fun pickerOpened() {
        pickerOpenedAt = SystemClock.uptimeMillis()
        main.removeCallbacks(pickerTimeout)
        main.postDelayed(pickerTimeout, PICKER_GRACE_MS)
    }

    /** Call from the picker's result callback (it also runs when the picker is cancelled). */
    fun pickerClosed() {
        pickerOpenedAt = null
        main.removeCallbacks(pickerTimeout)
    }

    /** Loads the hidden set and starts relocking on background / screen off. Call once, after PrefManager.init. */
    fun install(app: Application) {
        _hiddenIds.value = PrefManager.minimalHiddenAppIds
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0 && !activity.isChangingConfigurations && !pickerPending()) relock()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // Screen off always relocks, file picker or not.
        ContextCompat.registerReceiver(
            app,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = relock()
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            // System broadcasts still reach a not-exported receiver.
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
