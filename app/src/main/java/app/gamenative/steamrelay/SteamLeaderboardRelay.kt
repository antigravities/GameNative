package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import app.gamenative.service.handler.LeaderboardHandler
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends
import `in`.dragonbra.javasteam.types.SteamID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** [id] is 0 if there's no such leaderboard. */
data class LeaderboardInfo(val id: Int, val entryCount: Int, val sortMethod: Int, val displayType: Int)

data class LeaderboardRow(val steamId: Long, val rank: Int, val score: Int, val details: List<Int>)

data class LeaderboardRows(val entryCount: Int, val rows: List<LeaderboardRow>)

data class ScoreAnswer(val success: Boolean, val changed: Boolean, val rankNew: Int, val rankPrevious: Int, val entryCount: Int)

/** The Steam calls behind [SteamLeaderboardRelay]. */
interface SteamLeaderboardApi {
    /** The account's SteamID64. */
    fun me(): Long
    suspend fun find(appId: Int, name: String, create: Boolean, sortMethod: Int, displayType: Int): LeaderboardInfo
    suspend fun entries(appId: Int, leaderboardId: Int, request: Int, start: Int, end: Int, users: List<Long>): LeaderboardRows
    suspend fun setScore(appId: Int, leaderboardId: Int, method: Int, score: Int, details: List<Int>): ScoreAnswer

    /** Asks Steam for the names of these accounts, [name] has them once they arrive. */
    fun requestNames(steamIds: List<Long>)
    fun name(steamId: Long): String?
}

/** Real leaderboards for games running on the Steam emulator, and the names of the players on them. */
class SteamLeaderboardRelay(
    private val steam: SteamLeaderboardApi,
    private val nameWaitMs: Long = 4_000L,
) {
    fun me(): Long = steam.me()

    suspend fun find(appId: Int, name: String, create: Boolean, sortMethod: Int, displayType: Int) =
        steam.find(appId, name, create, sortMethod, displayType)

    /** [me] adds the account to [users]: the emulator may know it by another id. */
    suspend fun entries(
        appId: Int,
        leaderboardId: Int,
        request: Int,
        start: Int,
        end: Int,
        users: List<Long>,
        me: Boolean,
    ): LeaderboardRows {
        val wanted = if (request == USERS) (if (me) listOf(steam.me()) else emptyList()) + users.take(MAX_USERS) else emptyList()
        return steam.entries(appId, leaderboardId, request, start, end, wanted.distinct())
    }

    suspend fun setScore(appId: Int, leaderboardId: Int, method: Int, score: Int, details: List<Int>) =
        steam.setScore(appId, leaderboardId, method, score, details.take(MAX_DETAILS))

    /** Names of any accounts, friends or not. The ones Steam doesn't send in time are left out. */
    suspend fun names(steamIds: List<Long>): Map<Long, String> {
        val wanted = steamIds.filter { it != 0L }.distinct().take(MAX_NAMES)
        val missing = wanted.filter { steam.name(it) == null }
        if (missing.isNotEmpty()) {
            missing.chunked(100).forEach { steam.requestNames(it) }
            // Steam sends them one by one, and there's nothing to wait on but JavaSteam's list of them
            withTimeoutOrNull(nameWaitMs) {
                while (missing.any { steam.name(it) == null }) delay(NAME_CHECK_MS)
            }
        }
        return wanted.mapNotNull { id -> steam.name(id)?.let { id to it } }.toMap()
    }

    private companion object {
        const val USERS = 3 // ELeaderboardDataRequest
        const val MAX_USERS = 100
        const val MAX_DETAILS = 64 // k_cLeaderboardDetailsMax
        const val MAX_NAMES = 500
        const val NAME_CHECK_MS = 100L
    }
}

/** Asks Steam over the app's own login. */
class JavaSteamLeaderboardApi : SteamLeaderboardApi {

    private fun client() = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
        ?: throw NoSteamAnswerException("not logged in to Steam")

    private fun handler() = client().getHandler(LeaderboardHandler::class.java) ?: throw NoSteamAnswerException("no leaderboard handler")

    private fun <T> T?.orNoAnswer(): T = this ?: throw NoSteamAnswerException("Steam didn't answer in time")

    override fun me(): Long = client().steamID?.convertToUInt64() ?: throw NoSteamAnswerException("not logged in to Steam")

    override suspend fun find(appId: Int, name: String, create: Boolean, sortMethod: Int, displayType: Int): LeaderboardInfo {
        val answer = handler().find(appId, name, create, sortMethod, displayType, TIMEOUT_MS).orNoAnswer()
        if (answer.eresult != EResult.OK.code() || answer.leaderboardId == 0) return LeaderboardInfo(0, 0, sortMethod, displayType)
        return LeaderboardInfo(
            answer.leaderboardId,
            answer.leaderboardEntryCount,
            answer.leaderboardSortMethod,
            answer.leaderboardDisplayType,
        )
    }

    override suspend fun entries(
        appId: Int,
        leaderboardId: Int,
        request: Int,
        start: Int,
        end: Int,
        users: List<Long>,
    ): LeaderboardRows {
        val answer = handler().entries(appId, leaderboardId, request, start, end, users, TIMEOUT_MS).orNoAnswer()
        if (answer.eresult != EResult.OK.code()) return LeaderboardRows(0, emptyList())
        return LeaderboardRows(
            answer.leaderboardEntryCount,
            answer.entriesList.map {
                LeaderboardRow(it.steamIdUser, it.globalRank, it.score, LeaderboardHandler.unpackDetails(it.details))
            },
        )
    }

    override suspend fun setScore(appId: Int, leaderboardId: Int, method: Int, score: Int, details: List<Int>): ScoreAnswer {
        val answer = handler().setScore(appId, leaderboardId, method, score, details, TIMEOUT_MS).orNoAnswer()
        return ScoreAnswer(
            answer.eresult == EResult.OK.code(),
            answer.scoreChanged,
            answer.globalRankNew,
            answer.globalRankPrevious,
            answer.leaderboardEntryCount,
        )
    }

    private fun friends() = client().getHandler(SteamFriends::class.java)

    override fun requestNames(steamIds: List<Long>) {
        friends()?.requestFriendInfo(steamIds.map { SteamID(it) })
    }

    override fun name(steamId: Long): String? =
        friends()?.getFriendPersonaName(SteamID(steamId))?.takeIf { it.isNotBlank() && it != "[unknown]" }

    private companion object {
        // The emulator gives up after 15 s, and the names come after the rows.
        const val TIMEOUT_MS = 10_000L
    }
}
