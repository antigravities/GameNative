package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.SteamUserStats
import `in`.dragonbra.javasteam.types.KeyValue
import `in`.dragonbra.javasteam.types.SteamID

/** [type] is an ESteamUserStatType: 1 for a whole number, 2 and 3 for a float. [raw] is its 32 bits either way. */
data class PlayerStat(val name: String, val type: Int, val raw: Int)

/** [time] is when it was unlocked, 0 if Steam doesn't know. */
data class PlayerAchievement(val name: String, val time: Int)

/** [result] is an EResult. Without an OK Steam has nothing to show, for example because the profile is private. */
data class PlayerStats(val result: Int, val stats: List<PlayerStat>, val unlocked: List<PlayerAchievement>)

/** [result] is an EResult. */
data class PlayerCount(val result: Int, val players: Int)

/** What Steam sends about a player: values by stat id, and unlock times by stat id and bit. */
data class RawPlayerStats(val result: Int, val schema: KeyValue?, val values: Map<Int, Int>, val unlockTimes: Map<Int, List<Int>>)

/** The Steam calls behind [SteamUserStatsRelay]. */
interface SteamUserStatsApi {
    /** The account's SteamID64. */
    fun me(): Long
    suspend fun stats(appId: Int, steamId: Long): RawPlayerStats
    suspend fun playerCount(appId: Int): PlayerCount
}

/** Stats and achievements of other players, and how many people play the game right now. Only reads. */
class SteamUserStatsRelay(private val steam: SteamUserStatsApi) {

    suspend fun stats(appId: Int, user: String): PlayerStats {
        val id = user.toULongOrNull()?.toLong()
        require(id != null && SteamID(id).isIndividualAccount) { "not a player's id" }
        val answer = steam.stats(appId, id)
        if (answer.result != EResult.OK.code()) return PlayerStats(answer.result, emptyList(), emptyList())
        // the names are only in the schema, and the account's answer has the same one
        val schema = answer.schema ?: steam.stats(appId, steam.me()).schema
            ?: throw NoSteamAnswerException("no stats schema from Steam")
        return read(schema, answer)
    }

    suspend fun playerCount(appId: Int): PlayerCount = steam.playerCount(appId)

    private fun read(schema: KeyValue, answer: RawPlayerStats): PlayerStats {
        val stats = mutableListOf<PlayerStat>()
        val unlocked = mutableListOf<PlayerAchievement>()
        for (entry in schema["stats"].children) {
            val id = entry.name?.toIntOrNull() ?: continue
            when (val type = statType(entry["type"].value ?: entry["type_int"].value)) {
                INT, FLOAT, AVGRATE -> {
                    val name = entry["name"].value?.takeIf { it.isNotEmpty() } ?: continue
                    stats += PlayerStat(name, type, answer.values[id] ?: default(type, entry["default"].value))
                }
                ACHIEVEMENTS, GROUP_ACHIEVEMENTS -> {
                    val bits = answer.values[id] ?: 0
                    for (achievement in entry["bits"].children) {
                        val bit = achievement.name?.toIntOrNull()?.takeIf { it in 0..31 } ?: continue
                        val name = achievement["name"].value?.takeIf { it.isNotEmpty() } ?: continue
                        if (bits ushr bit and 1 == 0) continue
                        unlocked += PlayerAchievement(name, answer.unlockTimes[id]?.getOrNull(bit) ?: 0)
                    }
                }
            }
        }
        return PlayerStats(answer.result, stats, unlocked)
    }

    // the schema has it as a number or as a word
    private fun statType(type: String?): Int = type?.toIntOrNull() ?: when (type?.uppercase()) {
        "INT" -> INT
        "FLOAT" -> FLOAT
        "AVGRATE" -> AVGRATE
        "ACHIEVEMENTS" -> ACHIEVEMENTS
        "GROUPACHIEVEMENTS" -> GROUP_ACHIEVEMENTS
        else -> 0
    }

    private fun default(type: Int, value: String?): Int =
        if (type == INT) value?.toIntOrNull() ?: 0 else (value?.toFloatOrNull() ?: 0f).toRawBits()

    private companion object {
        // ESteamUserStatType
        const val INT = 1
        const val FLOAT = 2
        const val AVGRATE = 3
        const val ACHIEVEMENTS = 4
        const val GROUP_ACHIEVEMENTS = 5
    }
}

/** Asks Steam over the app's own login. */
class JavaSteamUserStatsApi : SteamUserStatsApi {

    private fun client() = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
        ?: throw NoSteamAnswerException("not logged in to Steam")

    private fun handler() = client().getHandler(SteamUserStats::class.java) ?: throw NoSteamAnswerException("no stats handler")

    override fun me(): Long = client().steamID?.convertToUInt64() ?: throw NoSteamAnswerException("not logged in to Steam")

    override suspend fun stats(appId: Int, steamId: Long): RawPlayerStats {
        val answer = handler().getUserStats(appId, SteamID(steamId)).answer(TIMEOUT_MS)
        return RawPlayerStats(
            result = answer.result.code(),
            schema = answer.schemaKeyValues.takeIf { it["stats"] != KeyValue.INVALID },
            values = answer.stats.associate { it.statId to it.statValue },
            unlockTimes = answer.achievementBlocks.associate { it.achievementId to it.unlockTime },
        )
    }

    override suspend fun playerCount(appId: Int): PlayerCount {
        val answer = handler().getNumberOfCurrentPlayers(appId).answer(TIMEOUT_MS)
        return PlayerCount(answer.result.code(), answer.numPlayers)
    }

    private companion object {
        // The emulator gives up after 25 s, and one request can take two calls.
        const val TIMEOUT_MS = 10_000L
    }
}
