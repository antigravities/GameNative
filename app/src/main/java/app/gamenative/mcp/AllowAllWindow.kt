package app.gamenative.mcp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The time span during which MCP changes are allowed without asking. [now] is a monotonic clock in
 * ms that keeps counting while the device sleeps, so changing the time can't stretch it.
 */
class AllowAllWindow(private val now: () -> Long) {
    private val _until = MutableStateFlow<Long?>(null)

    /** When it ends on [now]'s clock, or null. May still hold a time that just passed; see [current]. */
    val until: StateFlow<Long?> = _until.asStateFlow()

    /** [until] while the window is open, else null. Also tells one window from the next. */
    fun current(): Long? = _until.value?.takeIf { now() < it }

    /** Ms left, 0 when closed. */
    fun remainingMs(): Long = current()?.let { (it - now()).coerceAtLeast(0L) } ?: 0L

    fun start() {
        _until.value = now() + DURATION_MS
    }

    fun end() {
        _until.value = null
    }

    companion object {
        const val DURATION_MINUTES = 15
        const val DURATION_MS = DURATION_MINUTES * 60_000L
    }
}
