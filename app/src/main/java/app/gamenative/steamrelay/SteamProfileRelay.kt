package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import app.gamenative.service.handler.SteamLevelHandler
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPlayerSteamclient.CPlayer_GetNicknameList_Request
import `in`.dragonbra.javasteam.rpc.service.Player
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
import `in`.dragonbra.javasteam.types.SteamID

/** The Steam calls behind [SteamProfileRelay]. Players are SteamID64s. */
interface SteamProfileApi {
    /** The account's SteamID64. */
    fun me(): Long

    /** Without the players Steam says nothing about. */
    suspend fun levels(steamIds: List<Long>): Map<Long, Int>

    /** Every nickname the account has given someone. */
    suspend fun nicknames(): Map<Long, String>
}

/** [mine] is null if Steam didn't say. */
data class SteamLevels(val mine: Int?, val others: Map<Long, Int>)

/** Steam levels, and the account's nicknames for other players. Only reads. */
class SteamProfileRelay(private val steam: SteamProfileApi) {

    /** The account's level always comes along: the emulator may know the account by another id. */
    suspend fun levels(steamIds: List<Long>): SteamLevels {
        require(steamIds.size <= MAX_PLAYERS && steamIds.all { SteamID(it).isIndividualAccount }) { "not a list of players" }
        val me = steam.me()
        val levels = steam.levels((steamIds + me).distinct())
        return SteamLevels(levels[me], levels.filterKeys { it in steamIds })
    }

    suspend fun nicknames(): Map<Long, String> = steam.nicknames().filterValues { it.isNotEmpty() }

    private companion object {
        const val MAX_PLAYERS = 200
    }
}

/** Asks Steam over the app's own login. */
class JavaSteamProfileApi : SteamProfileApi {

    private fun client() = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
        ?: throw NoSteamAnswerException("not logged in to Steam")

    override fun me(): Long = client().steamID?.convertToUInt64() ?: throw NoSteamAnswerException("not logged in to Steam")

    override suspend fun levels(steamIds: List<Long>): Map<Long, Int> {
        val handler = client().getHandler(SteamLevelHandler::class.java) ?: throw NoSteamAnswerException("no level handler")
        // Steam uses account ids here, the lower half of a player's id
        val answer = handler.get(steamIds.map { it.toInt() }, TIMEOUT_MS) ?: throw NoSteamAnswerException("Steam didn't answer in time")
        return steamIds.mapNotNull { id -> answer[id.toInt()]?.let { id to it } }.toMap()
    }

    override suspend fun nicknames(): Map<Long, String> {
        val messages = client().getHandler(SteamUnifiedMessages::class.java) ?: throw NoSteamAnswerException("no unified messages")
        val answer = messages.createService(Player::class.java)
            .getNicknameList(CPlayer_GetNicknameList_Request.newBuilder().build())
            .answer(TIMEOUT_MS)
        if (answer.result != EResult.OK) throw SteamErrorException(answer.result.code())
        return answer.body.nicknamesList.associate { FIRST_PLAYER + it.accountid.toUInt().toLong() to it.nickname }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L // the emulator gives up after 15 s

        /** The SteamID64 of a person with account id 0. */
        const val FIRST_PLAYER = 76561197960265728L
    }
}
