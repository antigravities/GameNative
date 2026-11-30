package app.gamenative.ui.screen.minimal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import app.gamenative.ui.enums.ConnectionState
import kotlinx.coroutines.delay

/**
 * Steam's connection as the minimal UI shows it, in place of the stock connection banner:
 * a top-bar pill in the launcher, "Reconnect to Steam" in the START menu, a short-lived pill
 * in-game and a chip in the quick menu. PluviaMain feeds it from MainViewModel's state, in
 * minimal builds only.
 */
object MinUiSteamConnection {
    /** Starts in "connected" so nothing shows until PluviaMain reports otherwise. */
    var state by mutableStateOf(ConnectionState.CONNECTED)
        private set

    // Plain field: swapping the callback shouldn't recompose anything.
    private var onRetry: () -> Unit = {}

    fun update(state: ConnectionState, retry: () -> Unit) {
        this.state = state
        onRetry = retry
    }

    /** Starts a reconnect (same as the banner's Retry). */
    fun retry() = onRetry()

    /** Signed in but not connected right now, whether it dropped, is retrying, or was left offline. */
    val isOffline: Boolean
        get() = state == ConnectionState.DISCONNECTED ||
            state == ConnectionState.CONNECTING ||
            state == ConnectionState.OFFLINE_MODE

    val isConnecting: Boolean
        get() = state == ConnectionState.CONNECTING
}

private val OfflineDot = Color(0xFFFF5A4F)
private val ConnectingDot = Color(0xFFFFB02E)

/** "● OFFLINE" / "● CONNECTING" pill for the top bar, sized like the clock pill. Empty when online. */
@Composable
fun MinUiSteamStatusPill(modifier: Modifier = Modifier) {
    val status = MinUiSteamConnection
    if (!status.isOffline) return
    StatusPill(
        text = if (status.isConnecting) "CONNECTING" else "OFFLINE",
        dot = if (status.isConnecting) ConnectingDot else OfflineDot,
        modifier = modifier,
    )
}

/**
 * In-game notice: when Steam drops while a game is running, a "● Steam offline" pill shows in
 * the bottom-right corner for a few seconds and fades. Nothing to dismiss or press.
 */
@Composable
fun MinUiSteamDroppedToast(modifier: Modifier = Modifier) {
    val status = MinUiSteamConnection
    var visible by remember { mutableStateOf(false) }
    // Keyed on the state so it fires on the drop itself, not on every recomposition while offline.
    // Reconnect attempts (CONNECTING) don't re-trigger it.
    LaunchedEffect(status.state) {
        if (status.state == ConnectionState.DISCONNECTED) {
            visible = true
            delay(3_000)
        }
        visible = false
    }
    val m = rememberMinUiMetrics()
    Box(modifier = modifier) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(m.gutter * 0.75f),
        ) {
            StatusPill(text = "Steam offline", dot = OfflineDot)
        }
    }
}

@Composable
private fun StatusPill(text: String, dot: Color, modifier: Modifier = Modifier) {
    val m = rememberMinUiMetrics()
    Row(
        modifier = modifier
            .height(m.hintHeight)
            .background(MinUiColors.HintPill, RoundedCornerShape(50))
            .padding(horizontal = m.hintHeight * 0.4f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(m.hintHeight * 0.26f)
                .background(dot, CircleShape),
        )
        Spacer(Modifier.width(m.hintHeight * 0.22f))
        Text(
            text = text,
            color = MinUiColors.Text,
            fontFamily = MinUiFont,
            fontSize = m.smallText,
            maxLines = 1,
        )
    }
}
