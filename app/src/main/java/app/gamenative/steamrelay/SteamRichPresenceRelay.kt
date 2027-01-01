package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import app.gamenative.service.handler.RichPresenceHandler
import `in`.dragonbra.javasteam.types.SteamID

/** The Steam calls behind [SteamRichPresenceRelay]. */
interface SteamRichPresenceApi {
    /** Replaces everything the account has set in this game. */
    fun upload(appId: Int, values: Map<String, String>)

    /** Without the players who have nothing set. */
    suspend fun get(appId: Int, steamIds: List<Long>): Map<Long, Map<String, String>>
}

/** What the game shows the account's friends, and what their games show. */
class SteamRichPresenceRelay(private val steam: SteamRichPresenceApi) {

    private var current: Map<String, String> = emptyMap() // guarded by this object's lock, so uploads stay in order

    /** [values] replaces everything that was set before. */
    @Synchronized
    fun set(appId: Int, values: Map<String, String>) {
        require(values.size <= MAX_KEYS) { "too many keys" }
        require(values.all { (key, value) -> key.isNotEmpty() && key.length <= MAX_KEY && value.length <= MAX_VALUE }) { "too long" }
        current = values
        try {
            steam.upload(appId, values)
        } catch (_: NoSteamAnswerException) {
            // offline, [resend] does it when the app is back on Steam
        }
    }

    /** Steam forgets it whenever it thinks the game isn't being played: after a reconnect, or a long time suspended. */
    @Synchronized
    fun resend(appId: Int) {
        if (current.isEmpty()) return
        try {
            steam.upload(appId, current)
        } catch (_: NoSteamAnswerException) {
            // the next reconnect tries again
        }
    }

    suspend fun of(appId: Int, steamIds: List<Long>): Map<Long, Map<String, String>> {
        require(steamIds.size <= MAX_PLAYERS && steamIds.all { SteamID(it).isIndividualAccount }) { "not a list of players" }
        return if (steamIds.isEmpty()) emptyMap() else steam.get(appId, steamIds)
    }

    private companion object {
        // k_cchMaxRichPresenceKeys and the lengths next to it in the Steamworks headers
        const val MAX_KEYS = 30
        const val MAX_KEY = 64
        const val MAX_VALUE = 256

        const val MAX_PLAYERS = 200
    }
}

/** Asks Steam over the app's own login. */
class JavaSteamRichPresenceApi : SteamRichPresenceApi {

    private fun handler() = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
        ?.getHandler(RichPresenceHandler::class.java)
        ?: throw NoSteamAnswerException("not logged in to Steam")

    override fun upload(appId: Int, values: Map<String, String>) = handler().upload(appId, values)

    override suspend fun get(appId: Int, steamIds: List<Long>): Map<Long, Map<String, String>> =
        handler().get(appId, steamIds, TIMEOUT_MS) ?: throw NoSteamAnswerException("Steam didn't answer in time")

    private companion object {
        const val TIMEOUT_MS = 10_000L // the emulator gives up after 15 s
    }
}
