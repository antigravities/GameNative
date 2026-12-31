package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamauthticket.SteamAuthTicket
import `in`.dragonbra.javasteam.steam.handlers.steamauthticket.TicketInfo
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/** A ticket Steam knows about until [cancel]. */
class SteamTicket(val bytes: ByteArray, val cancel: () -> Unit)

/** [ticket] is null unless [result], Steam's EResult, is OK. */
class EncryptedTicketAnswer(val result: Int, val ticket: ByteArray?)

/** The Steam calls behind [SteamTicketRelay]. */
interface SteamTicketApi {
    suspend fun session(appId: Int): SteamTicket
    suspend fun webApi(appId: Int, identity: String): SteamTicket
    suspend fun encrypted(appId: Int, userData: ByteArray): EncryptedTicketAnswer
}

/**
 * Real tickets of the account for games running on the Steam emulator, so a game's servers can check with Steam who is
 * playing: GetAuthSessionTicket, GetAuthTicketForWebApi and RequestEncryptedAppTicket.
 */
class SteamTicketRelay(
    private val steam: SteamTicketApi,
    private val limitRetryMs: Long = 15_000L,
    private val limitRetries: Int = 5,
) {
    private val live = LinkedHashMap<Int, SteamTicket>() // guarded by itself
    private var nextId = 0
    private var closed = false

    suspend fun session(appId: Int): Pair<Int, ByteArray> = keep(steam.session(appId))

    suspend fun webApi(appId: Int, identity: String): Pair<Int, ByteArray> = keep(steam.webApi(appId, identity))

    /**
     * Steam only makes about one a minute for a game and says LimitExceeded to the rest. The emulator waits longer than
     * that for its answer, so try again until it works.
     */
    suspend fun encrypted(appId: Int, userData: ByteArray): EncryptedTicketAnswer {
        repeat(limitRetries) {
            val answer = steam.encrypted(appId, userData)
            if (answer.result != EResult.LimitExceeded.code()) return answer
            delay(limitRetryMs)
        }
        return steam.encrypted(appId, userData)
    }

    /** False if there's no such ticket. */
    fun cancel(id: Int): Boolean {
        val ticket = synchronized(live) { live.remove(id) } ?: return false
        ticket.release()
        return true
    }

    /** The game exited: cancels what it didn't cancel itself. Talks to Steam, so not for the main thread. */
    fun close() {
        val left = synchronized(live) {
            closed = true
            live.values.toList().also { live.clear() }
        }
        left.forEach { it.release() }
    }

    private fun keep(ticket: SteamTicket): Pair<Int, ByteArray> {
        var dropped: SteamTicket? = null
        val id = synchronized(live) {
            if (closed) {
                dropped = ticket
                0
            } else {
                // a game that never cancels any shouldn't pile them up
                if (live.size >= MAX_LIVE) dropped = live.remove(live.keys.first())
                live[++nextId] = ticket
                nextId
            }
        }
        dropped?.release()
        if (id == 0) throw NoSteamAnswerException("the game exited")
        return id to ticket.bytes
    }

    private fun SteamTicket.release() {
        val ticket = this
        runCatching { ticket.cancel() }.onFailure { Timber.tag("SteamRelay").w(it, "could not cancel a ticket") }
    }

    internal companion object {
        const val MAX_LIVE = 16
    }
}

/** Gets tickets over the app's own login. */
class JavaSteamTicketApi : SteamTicketApi {

    override suspend fun session(appId: Int) = ticket { it.getAuthSessionTicket(appId) }

    override suspend fun webApi(appId: Int, identity: String) = ticket { it.getAuthTicketForWebApi(appId, identity) }

    private suspend fun ticket(make: (SteamAuthTicket) -> CompletableFuture<TicketInfo>): SteamTicket {
        val handler = SteamService.instance?.steamClient?.getHandler(SteamAuthTicket::class.java)
        if (!SteamService.isLoggedIn || handler == null) throw NoSteamAnswerException("not logged in to Steam")
        val info = try {
            withTimeout(TIMEOUT_MS) { make(handler).await() }
        } catch (e: CancellationException) { // also when it takes too long
            currentCoroutineContext().ensureActive()
            throw NoSteamAnswerException("Steam didn't answer in time")
        } catch (e: Exception) {
            throw NoSteamAnswerException("no ticket: ${e.message ?: e.javaClass.simpleName}")
        }
        return SteamTicket(info.ticket) { info.close() }
    }

    override suspend fun encrypted(appId: Int, userData: ByteArray): EncryptedTicketAnswer {
        val apps = SteamService.instance?.steamClient?.getHandler(SteamApps::class.java)
        if (!SteamService.isLoggedIn || apps == null) throw NoSteamAnswerException("not logged in to Steam")
        val answer = apps.requestEncryptedAppTicket(appId, userData.takeIf { it.isNotEmpty() }).answer(TIMEOUT_MS)
        val ticket = answer.encryptedAppTicket?.toByteArray()
        if (answer.result == EResult.OK && ticket == null) throw NoSteamAnswerException("Steam answered without a ticket")
        return EncryptedTicketAnswer(answer.result.code(), ticket.takeIf { answer.result == EResult.OK })
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
    }
}
