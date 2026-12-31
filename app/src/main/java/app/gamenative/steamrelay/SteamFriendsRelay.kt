package app.gamenative.steamrelay

import app.gamenative.Constants
import app.gamenative.service.SteamService
import app.gamenative.utils.Net
import `in`.dragonbra.javasteam.enums.EClientPersonaStateFlag
import `in`.dragonbra.javasteam.enums.EFriendRelationship
import `in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends
import `in`.dragonbra.javasteam.types.SteamID
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request

/** [state] is an EPersonaState, [gameId] is 0 when not in a game, [avatar] is the picture's hash or empty. */
data class RelayFriend(val steamId: Long, val name: String, val state: Int, val gameId: ULong, val avatar: String)

/** The Steam calls behind [SteamFriendsRelay]. */
interface SteamFriendsApi {
    /** The account's SteamID64. */
    fun me(): Long

    /** Null while Steam hasn't sent the list. */
    fun friends(): List<RelayFriend>?

    /** Null while it isn't known, empty if the account has no picture. */
    fun avatarHash(steamId: Long): String?

    /** Asks Steam about this account, [avatarHash] has the answer once it arrives. */
    fun requestInfo(steamId: Long)

    /** The full size jpg. */
    suspend fun download(avatarHash: String): ByteArray
}

/** The account's friends list, and anyone's profile picture. Only reads. */
class SteamFriendsRelay(
    private val steam: SteamFriendsApi,
    private val infoWaitMs: Long = 4_000L,
) {
    /** Never an empty list because Steam hasn't sent it yet: the game would think the account has no friends. */
    fun friends(): List<RelayFriend> = steam.friends() ?: throw NoSteamAnswerException("no friends list from Steam yet")

    /** Null if the account has no picture. [who] is a SteamID64 or "me": the emulator may know the account by another id. */
    suspend fun avatar(who: String): ByteArray? {
        val id = if (who == "me") steam.me() else who.toULongOrNull()?.toLong()
        require(id != null && SteamID(id).isIndividualAccount) { "not a player's id" }

        if (steam.avatarHash(id) == null) {
            steam.requestInfo(id)
            // there's nothing to wait on but JavaSteam's list
            withTimeoutOrNull(infoWaitMs) {
                while (steam.avatarHash(id) == null) delay(INFO_CHECK_MS)
            }
        }
        val hash = steam.avatarHash(id) ?: throw NoSteamAnswerException("no picture from Steam in time")
        return if (hash.isEmpty()) null else steam.download(hash)
    }

    private companion object {
        const val INFO_CHECK_MS = 100L
    }
}

/** What JavaSteam already keeps up to date over the app's login. */
class JavaSteamFriendsApi : SteamFriendsApi {

    private val http by lazy { Net.http.newBuilder().callTimeout(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS).build() }

    private fun client() = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
        ?: throw NoSteamAnswerException("not logged in to Steam")

    private fun handler() = client().getHandler(SteamFriends::class.java) ?: throw NoSteamAnswerException("no friends handler")

    override fun me(): Long = client().steamID?.convertToUInt64() ?: throw NoSteamAnswerException("not logged in to Steam")

    /** The [SteamService.friendsListVersion] that [requestGames] was done for. */
    @Volatile
    private var gamesRequestedFor: Int? = null

    override fun friends(): List<RelayFriend>? {
        val handler = handler()
        val version = SteamService.friendsListVersion ?: return null
        val friends = handler.friendsList.toList()
            // it has open requests and blocked accounts too
            .filter { it.isIndividualAccount && handler.getFriendRelationship(it) == EFriendRelationship.Friend }
        if (gamesRequestedFor != version) {
            gamesRequestedFor = version
            if (friends.isNotEmpty()) requestGames(handler, friends)
        }
        return friends
            .map {
                RelayFriend(
                    steamId = it.convertToUInt64(),
                    name = handler.getFriendPersonaName(it).orEmpty(),
                    state = handler.getFriendPersonaState(it).code(),
                    gameId = handler.getFriendGamePlayed(it).toUInt64().toULong(),
                    avatar = handler.getFriendAvatar(it)?.let(::hash).orEmpty(),
                )
            }
    }

    /**
     * JavaSteam asks about every friend by itself, but not for the game they're in. The answers come in later and end up in
     * its list, so the emulator gets them the next time it reads the list.
     */
    private fun requestGames(handler: SteamFriends, friends: List<SteamID>) =
        handler.requestFriendInfo(friends, EClientPersonaStateFlag.code(PERSONA_FLAGS))

    override fun avatarHash(steamId: Long): String? = handler().getFriendAvatar(SteamID(steamId))?.let(::hash)

    override fun requestInfo(steamId: Long) = handler().requestFriendInfo(SteamID(steamId))

    override suspend fun download(avatarHash: String): ByteArray = withContext(Dispatchers.IO) {
        val url = "${Constants.Persona.AVATAR_BASE_URL}${avatarHash.take(2)}/${avatarHash}_full.jpg"
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw NoSteamAnswerException("picture download failed with ${response.code}")
                response.body?.bytes() ?: throw NoSteamAnswerException("empty picture download")
            }
        } catch (e: IOException) {
            throw NoSteamAnswerException("picture download failed: ${e.message}")
        }
    }

    /** Empty for no picture, which Steam sends as nothing or as zeros. */
    private fun hash(bytes: ByteArray): String =
        if (bytes.all { it == 0.toByte() }) "" else bytes.joinToString("") { "%02x".format(it) }

    private companion object {
        // The emulator gives up after 15 s, and waiting for the hash comes on top.
        const val DOWNLOAD_TIMEOUT_S = 10L

        val PERSONA_FLAGS: EnumSet<EClientPersonaStateFlag> = EnumSet.of(
            EClientPersonaStateFlag.Status,
            EClientPersonaStateFlag.PlayerName,
            EClientPersonaStateFlag.Presence,
            EClientPersonaStateFlag.GameExtraInfo,
            EClientPersonaStateFlag.GameDataBlob,
        )
    }
}
