package app.gamenative.ui.screen.settings

import android.content.Context
import kotlinx.serialization.json.Json

/** Steam download regions as (cell id, name) pairs, in display order. */
internal object SteamRegions {
    fun load(context: Context): List<Pair<Int, String>> {
        val jsonString = context.assets.open("steam_regions.json").bufferedReader().use { it.readText() }
        return sorted(Json.decodeFromString<Map<String, String>>(jsonString).mapKeys { it.key.toInt() })
    }

    /** 'Automatic' (id 0) first, then the rest alphabetically. */
    fun sorted(regions: Map<Int, String>): List<Pair<Int, String>> {
        val (autoEntries, otherEntries) = regions.toList().partition { it.first == 0 }
        return autoEntries + otherEntries.sortedBy { it.second }
    }
}
