package app.gamenative.ui.screen.minimal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp

/** A game's rating for the user's device on their custom compat service. */
enum class CompatRating(val letter: String, val color: Color) {
    BROKEN("B", Color(0xFFD32F2F)),
    BOOTS("B", Color(0xFFF2A900)),
    PLAYABLE("P", Color(0xFF1E3A8A)),
    PERFECT("P", Color(0xFF2E7D32)),
    ;

    companion object {
        /** The service's 1–4 rating; null for anything else. */
        fun fromRating(rating: Int): CompatRating? = entries.getOrNull(rating - 1)
    }
}

/** Small coloured pill with the rating's letter, [size] tall (the row's text height). Keeps its own colours. */
@Composable
fun MinUiCompatPill(rating: CompatRating, size: Dp, modifier: Modifier = Modifier) {
    val fontSize = with(LocalDensity.current) { (size * 0.6f).toSp() }
    Box(
        modifier = modifier
            .height(size * 0.85f)
            .widthIn(min = size * 0.85f)
            .background(rating.color, RoundedCornerShape(50))
            .padding(horizontal = size * 0.18f),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = rating.letter,
            color = Color.White,
            fontFamily = MinUiFont,
            fontSize = fontSize,
            maxLines = 1,
            style = TextStyle(lineHeight = fontSize),
        )
    }
}
