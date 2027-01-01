package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import app.gamenative.service.handler.GlobalStatsHandler
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPlayerSteamclient.CPlayer_GetGameAchievements_Request
import `in`.dragonbra.javasteam.rpc.service.Player
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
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

/**
 * A stat added up over all players. [type] is like [PlayerStat.type], and the values are 64 raw bits that are a double
 * unless it's 1. [days] starts with today.
 */
data class GlobalStat(val name: String, val type: Int, val total: Long, val days: List<Long>)

/** [result] is an EResult. */
data class GlobalStats(val result: Int, val stats: List<GlobalStat>)

/** What Steam sends about all players: values by day and stat id. Day 0 is all time, the others count up to [today]. */
data class RawGlobalStats(val result: Int, val today: Int, val days: Map<Int, Map<Int, Long>>)

/** What Steam sends about a player: values by stat id, and unlock times by stat id and bit. */
data class RawPlayerStats(val result: Int, val schema: KeyValue?, val values: Map<Int, Int>, val unlockTimes: Map<Int, List<Int>>)

/** The Steam calls behind [SteamUserStatsRelay]. */
interface SteamUserStatsApi {
    /** The account's SteamID64. */
    fun me(): Long
    suspend fun stats(appId: Int, steamId: Long): RawPlayerStats
    suspend fun playerCount(appId: Int): PlayerCount
    suspend fun globalStats(appId: Int, historyDays: Int): RawGlobalStats

    /** How many percent of the players have each achievement. */
    suspend fun achievementPercentages(appId: Int): Map<String, Float>
}

/** Stats and achievements of other players, and numbers over everyone who plays the game. Only reads. */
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

    suspend fun achievementPercentages(appId: Int): Map<String, Float> = steam.achievementPercentages(appId)

    /** Only has the stats that Steam adds up, which is the developer's choice. */
    suspend fun globalStats(appId: Int, historyDays: Int): GlobalStats {
        val history = historyDays.coerceIn(0, MAX_HISTORY_DAYS)
        val answer = steam.globalStats(appId, history)
        if (answer.result != EResult.OK.code()) return GlobalStats(answer.result, emptyList())
        val known = answer.days.values.flatMapTo(HashSet()) { it.keys }
        if (known.isEmpty()) return GlobalStats(answer.result, emptyList())
        // the names are only in the schema, which comes with the account's stats
        val schema = steam.stats(appId, steam.me()).schema ?: throw NoSteamAnswerException("no stats schema from Steam")
        fun value(day: Int, stat: Int) = answer.days[day]?.get(stat) ?: 0L
        val stats = schema["stats"].children.mapNotNull { entry ->
            val id = entry.name?.toIntOrNull()?.takeIf { it in known } ?: return@mapNotNull null
            val type = statType(entry["type"].value ?: entry["type_int"].value).takeIf { it in INT..AVGRATE } ?: return@mapNotNull null
            val name = entry["name"].value?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            GlobalStat(name, type, value(0, id), List(history) { value(answer.today - it, id) })
        }
        return GlobalStats(answer.result, stats)
    }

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

        const val MAX_HISTORY_DAYS = 60 // Steam's limit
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

    override suspend fun globalStats(appId: Int, historyDays: Int): RawGlobalStats {
        val handler = client().getHandler(GlobalStatsHandler::class.java) ?: throw NoSteamAnswerException("no global stats handler")
        val answer = handler.get(appId, historyDays, TIMEOUT_MS) ?: throw NoSteamAnswerException("Steam didn't answer in time")
        return RawGlobalStats(
            result = answer.eresult,
            today = answer.dayCurrent,
            days = answer.daysList.associate { day -> day.dayId to day.statsList.associate { it.statId to it.data } },
        )
    }

    override suspend fun achievementPercentages(appId: Int): Map<String, Float> {
        val messages = client().getHandler(SteamUnifiedMessages::class.java) ?: throw NoSteamAnswerException("no unified messages")
        val request = CPlayer_GetGameAchievements_Request.newBuilder().setAppid(appId).setLanguage("english").build()
        val answer = messages.createService(Player::class.java).getGameAchievements(request).answer(TIMEOUT_MS)
        if (answer.result != EResult.OK) throw SteamErrorException(answer.result.code())
        return answer.body.achievementsList.associate { it.internalName to (it.playerPercentUnlocked.toFloatOrNull() ?: 0f) }
    }

    private companion object {
        // The emulator gives up after 25 s, and one request can take two calls.
        const val TIMEOUT_MS = 10_000L
    }
}
