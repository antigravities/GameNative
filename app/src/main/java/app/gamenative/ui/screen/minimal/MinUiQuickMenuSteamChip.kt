package app.gamenative.ui.screen.minimal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.gamenative.ui.component.LocalImmersiveInputBypass
import app.gamenative.ui.component.focusRing

/**
 * "● Offline" chip for the quick menu header in minimal builds; pressing it reconnects
 * ("● Connecting" meanwhile). Empty while Steam is connected. Styled like the quick menu's
 * close button rather than MinUI, since it sits inside the material quick menu.
 */
@Composable
fun MinUiQuickMenuSteamChip(modifier: Modifier = Modifier) {
    if (!MinUiSteamConnection.isOffline) return
    val connecting = MinUiSteamConnection.isConnecting
    val interactionSource = remember { MutableInteractionSource() }
    val inputBypass = LocalImmersiveInputBypass.current
    val isFocused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(50)
    val tint = if (connecting) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error

    Row(
        modifier = modifier
            .padding(end = 6.dp)
            .height(32.dp)
            .clip(shape)
            .background(tint.copy(alpha = if (isFocused) 0.24f else 0.12f))
            .focusRing(interactionSource, shape, width = 2.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = !connecting,
                onClick = MinUiSteamConnection::retry,
            )
            .then(
                if (inputBypass.active) Modifier else Modifier.focusable(interactionSource = interactionSource),
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .background(if (connecting) Color(0xFFFFB02E) else Color(0xFFFF5A4F), CircleShape),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = if (connecting) "Connecting" else "Offline",
            style = MaterialTheme.typography.labelLarge,
            color = tint,
        )
    }
}
