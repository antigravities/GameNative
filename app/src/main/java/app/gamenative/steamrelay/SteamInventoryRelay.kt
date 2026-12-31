package app.gamenative.steamrelay

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber

/** Steam's answer to an inventory call, the way the emulator gets it. [result] is Steam's EResult. */
data class InventoryReply(val result: Int, val items: JsonArray, val removed: List<ULong>)

/**
 * ISteamInventory for games running on the Steam emulator, using the real account. Works for any game: nothing in here
 * knows about a particular one.
 *
 * Changes run one at a time and are never sent twice. When Steam's answer to one that uses up items gets lost, the
 * inventory is read again to see whether it went through.
 */
class SteamInventoryRelay(
    private val steam: SteamInventoryApi,
    private val checkDelayMs: Long = 2_000L,
) {
    @Volatile
    private var closed = false

    /** The game exited: changes that haven't been sent to Steam yet never will be. One that was sent runs to its end. */
    fun close() {
        closed = true
    }

    suspend fun definitions(appId: Int): String = steam.definitions(appId)

    suspend fun items(appId: Int): InventoryReply = items(appId, 20_000L)

    private suspend fun items(appId: Int, timeoutMs: Long): InventoryReply {
        val answer = steam.items(appId, timeoutMs)
        // Steam sends "[]" for an empty inventory. No list at all isn't the same thing: games delete saved items over it.
        if (answer.result == OK && answer.itemJson == null) throw NoSteamAnswerException("Steam answered without an item list")
        return answer.toReply()
    }

    /** TriggerItemDrop: turns playtime into a drop if Steam thinks one is due. No items = nothing due. */
    suspend fun claimDrop(appId: Int, generator: ULong): InventoryReply = changes.withLock {
        dispatch("app $appId drop $generator") { steam.consumePlaytime(appId, generator).toReply() }
    }

    suspend fun exchange(appId: Int, outputDef: ULong, materials: List<ItemUse>): InventoryReply =
        useItems(
            appId,
            "exchange for $outputDef",
            materials,
            // The definition can't be checked: outputDef may be a generator, which gives an item with another one.
            happened = { old, now -> now.any { (id, quantity) -> quantity > (old[id] ?: 0L) } },
        ) { steam.exchange(appId, outputDef, materials) }

    suspend fun consume(appId: Int, item: ItemUse): InventoryReply =
        // being gone is all the game wanted
        useItems(appId, "consume ${item.itemId}", listOf(item), happened = { _, _ -> true }) { steam.consume(appId, item) }

    /** Moves part of a stack onto [dest], or onto a new stack when that's null. */
    suspend fun transfer(appId: Int, source: ItemUse, dest: ULong?): InventoryReply =
        useItems(
            appId,
            "transfer from ${source.itemId}",
            listOf(source),
            happened = { old, now ->
                if (dest == null) {
                    now.any { (id, quantity) -> id !in old && quantity == source.quantity.toLong() }
                } else {
                    (now[dest] ?: 0L) - (old[dest] ?: 0L) >= source.quantity
                }
            },
        ) { if (dest == null) steam.split(appId, source) else steam.combine(appId, source, dest) }

    /** AddPromoItem(s), or GrantPromoItems when [defs] is empty (= whatever the account is eligible for). */
    suspend fun promo(appId: Int, defs: List<ULong>): InventoryReply = changes.withLock {
        val wanted = defs.ifEmpty {
            steam.eligiblePromos(appId).getOrElse { e ->
                return@withLock InventoryReply((e as? SteamErrorException)?.result ?: throw e, JsonArray(emptyList()), emptyList())
            }
        }
        // not being eligible for any is still a success
        if (wanted.isEmpty()) return@withLock InventoryReply(OK, JsonArray(emptyList()), emptyList())
        dispatch("app $appId promo $wanted") { steam.addPromo(appId, wanted).toReply() }
    }

    /**
     * Runs a change that Steam gets asked for in [block]. From there on the answer has to be read and logged even if the
     * game is gone by then. Everything before it (waiting for another change, reading the inventory) can still be
     * cancelled, so a change that was only waiting when the game exits never happens.
     */
    private suspend fun dispatch(what: String, block: suspend () -> InventoryReply): InventoryReply {
        currentCoroutineContext().ensureActive()
        if (closed) throw NoSteamAnswerException("the game exited")
        return withContext(NonCancellable) {
            block().also { Timber.tag(TAG).i("%s: result %d, items %s, removed %s", what, it.result, it.items, it.removed) }
        }
    }

    /** [happened] tells from the quantities before and after whether the change did what it was for, beyond using up [used]. */
    private suspend fun useItems(
        appId: Int,
        what: String,
        used: List<ItemUse>,
        happened: (old: Map<ULong, Long>, now: Map<ULong, Long>) -> Boolean,
        send: suspend () -> SteamInventoryAnswer,
    ): InventoryReply = changes.withLock {
        val before = items(appId, 10_000L)
        if (before.result != OK) return@withLock before // nothing was used up yet
        dispatch("app $appId $what") { sendAndCheck(appId, what, before, used, happened, send) }
    }

    private suspend fun sendAndCheck(
        appId: Int,
        what: String,
        before: InventoryReply,
        used: List<ItemUse>,
        happened: (old: Map<ULong, Long>, now: Map<ULong, Long>) -> Boolean,
        send: suspend () -> SteamInventoryAnswer,
    ): InventoryReply {
        try {
            return send().toReply()
        } catch (e: Exception) { // an answer that can't be read says as little as none
            Timber.tag(TAG).w("app %d %s: no answer (%s), checking whether it went through", appId, what, e.message)
        }

        repeat(CHECKS) {
            delay(checkDelayMs)
            val after = try {
                items(appId, 5_000L)
            } catch (e: Exception) {
                Timber.tag(TAG).w("app %d check failed: %s", appId, e.message)
                null
            }
            if (after?.result == OK) outcomeOf(before, after, used, happened)?.let { return it }
        }
        return InventoryReply(TIMEOUT, JsonArray(emptyList()), emptyList())
    }

    companion object {
        private const val TAG = "SteamRelay"
        private const val CHECKS = 3

        // Shared by all relays: a change from the last launch can still be running when the next one starts.
        private val changes = Mutex()
        const val OK = 1
        const val TIMEOUT = 16

        /**
         * What changed between two inventories if [used] was used up in between and [happened] agrees, else null.
         * Items can also leave the account another way (the market, a trade), so them being gone isn't enough.
         */
        internal fun outcomeOf(
            before: InventoryReply,
            after: InventoryReply,
            used: List<ItemUse>,
            happened: (old: Map<ULong, Long>, now: Map<ULong, Long>) -> Boolean,
        ): InventoryReply? {
            val old = before.quantities()
            val now = after.quantities()
            val gone = used.groupBy { it.itemId }.all { (id, uses) -> (old[id] ?: 0L) - (now[id] ?: 0L) >= uses.sumOf { it.quantity.toLong() } }
            if (!gone || !happened(old, now)) return null
            return InventoryReply(
                result = OK,
                items = JsonArray(after.items.filter { val id = it.jsonObject.id(); old[id] != now[id] }),
                removed = old.keys.filter { it !in now },
            )
        }

        private fun InventoryReply.quantities(): Map<ULong, Long> =
            items.associate { it.jsonObject.id() to it.jsonObject.getValue("quantity").jsonPrimitive.content.toLong() }

        // Steam mixes strings and numbers
        private fun JsonObject.id(): ULong = getValue("itemid").jsonPrimitive.content.toULong()

        private fun SteamInventoryAnswer.toReply() = InventoryReply(
            result = result,
            items = itemJson?.let { Json.parseToJsonElement(it).jsonArray } ?: JsonArray(emptyList()),
            removed = removed,
        )
    }
}
