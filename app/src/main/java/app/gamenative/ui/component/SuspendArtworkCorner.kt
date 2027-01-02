package app.gamenative.ui.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.gamenative.R
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.GameSessionTimer
import com.skydoves.landscapist.ImageOptions
import com.skydoves.landscapist.coil.CoilImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Full-screen darkening veil behind the Quick Menu and the [ManualResumeOverlay], with the game's logo
 * (bottom-right) and the session/total play-time counter (top-right). Without [dimmed] it's invisible, for
 * menu tabs that need the game's picture as it is. [content] is centered.
 */
@Composable
fun SuspendBackdrop(
    dimmed: Boolean = true,
    immersive: Boolean = false,
    onClick: () -> Unit = {},
    content: @Composable BoxScope.() -> Unit = {},
) {
    val veilAlpha by animateFloatAsState(targetValue = if (dimmed) 0.5f else 0f, label = "suspendVeil")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind { drawRect(Color.Black, alpha = veilAlpha) }
            .then(
                // Immersive only: .clickable() adds a screen-sized focus target that
                // Compose's directional focus search can land on, silently closing the
                // menu on the next DPAD_CENTER. Flat mode keeps master's clickable.
                if (immersive) {
                    Modifier.pointerInput(Unit) { detectTapGestures { onClick() } }
                } else {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClick,
                    )
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
        if (dimmed) {
            InGameTimeCounter(modifier = Modifier.align(Alignment.TopEnd))
            SuspendArtworkCorner(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp, end = 16.dp),
            )
        }
    }
}

/**
 * Resume button shown while the game stays suspended after the Quick Menu closed (manual suspend policy).
 * The backdrop eats stray touches meant for the paused game.
 */
@Composable
fun ManualResumeOverlay(onResume: () -> Unit, immersive: Boolean = false) {
    val resumeButtonFocusRequester = remember { FocusRequester() }
    if (immersive) {
        LaunchedEffect(Unit) {
            runCatching { resumeButtonFocusRequester.requestFocus() }
        }
    }
    SuspendBackdrop {
        Box(
            modifier = Modifier
                .size(72.dp)
                .background(color = Color.White, shape = CircleShape)
                .then(
                    if (immersive) {
                        Modifier
                            .focusRequester(resumeButtonFocusRequester)
                            .focusable()
                    } else {
                        Modifier
                    },
                )
                .clickable(onClick = onResume),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = stringResource(R.string.resume_game),
                tint = Color.Black,
                modifier = Modifier.size(40.dp),
            )
        }
    }
}

private class GameArtwork(val logoUrl: String, val name: String)

/**
 * The running game's logo, or its title when it has none. It looks the game up by itself: XServerScreen and
 * QuickMenu are too big to take more locals or parameters safely.
 */
@Composable
private fun SuspendArtworkCorner(modifier: Modifier = Modifier) {
    val appId = GameSessionTimer.activeAppId ?: return
    val artwork by produceState<GameArtwork?>(null, appId) {
        value = withContext(Dispatchers.IO) {
            runCatching { GameArtwork(ContainerUtils.resolveGameLogoUrl(appId), ContainerUtils.resolveGameName(appId)) }
                .onFailure { Timber.w(it, "No logo or name for %s", appId) }
                .getOrNull()
        }
    }
    val game = artwork ?: return
    val title: @Composable () -> Unit = {
        Text(
            text = game.name,
            modifier = Modifier.widthIn(max = 220.dp),
            color = Color.White.copy(alpha = 0.85f),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
        )
    }
    Box(modifier = modifier) {
        if (game.logoUrl.isEmpty()) {
            title()
        } else {
            CoilImage(
                modifier = Modifier
                    .heightIn(max = 72.dp)
                    .widthIn(max = 220.dp),
                imageModel = { game.logoUrl },
                imageOptions = ImageOptions(
                    contentScale = ContentScale.Fit,
                    alignment = Alignment.BottomEnd,
                    contentDescription = game.name,
                ),
                loading = {},
                failure = { title() },
            )
        }
    }
}

/**
 * Small floating overlay showing how long the user has actively been in-game this session and
 * in total (lifetime). Reads [GameSessionTimer] directly and re-reads once a second so the value
 * updates. Visibility is controlled by its caller ([SuspendBackdrop]); while suspended the timer
 * is frozen so the displayed value simply holds.
 */
@Composable
private fun InGameTimeCounter(modifier: Modifier = Modifier) {
    // A counter bumped once per second to recompose the displayed strings.
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            tick++
            delay(1000L)
        }
    }

    // Reference `tick` so this recomposes on each tick.
    @Suppress("UNUSED_EXPRESSION") tick
    val sessionText = formatPlayTime(GameSessionTimer.currentSessionMs())
    val totalText = formatPlayTime(GameSessionTimer.totalMs())

    Surface(
        modifier = modifier
            .statusBarsPadding()
            .padding(top = 16.dp, end = 16.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        tonalElevation = 2.dp,
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.End,
        ) {
            PlayTimeRow(
                label = stringResource(R.string.quick_menu_session_time),
                value = sessionText,
            )
            Spacer(modifier = Modifier.height(2.dp))
            PlayTimeRow(
                label = stringResource(R.string.quick_menu_total_time),
                value = totalText,
            )
        }
    }
}

@Composable
private fun PlayTimeRow(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Rounds to the nearest minute, then formats as `Xm` under an hour, `Hh MMm` otherwise. */
private fun formatPlayTime(ms: Long): String {
    val totalMinutes = ((ms + 30_000L) / 60_000L).coerceAtLeast(0L)  // round to nearest minute
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return if (hours > 0L) {
        "%dh %02dm".format(hours, minutes)   // e.g. 3h 04m
    } else {
        "%dm".format(minutes)                // e.g. 12m
    }
}
