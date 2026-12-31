package app.gamenative.steamrelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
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
    private val changes = Mutex()

    suspend fun definitions(appId: Int): String = steam.definitions(appId)

    suspend fun items(appId: Int): InventoryReply = items(appId, 20_000L)

    private suspend fun items(appId: Int, timeoutMs: Long): InventoryReply {
        val answer = steam.items(appId, timeoutMs)
        // Steam sends "[]" for an empty inventory. No list at all isn't the same thing: games delete saved items over it.
        if (answer.result == OK && answer.itemJson == null) throw NoSteamAnswerException("Steam answered without an item list")
        return answer.toReply()
    }

    /** TriggerItemDrop: turns playtime into a drop if Steam thinks one is due. No items = nothing due. */
    suspend fun claimDrop(appId: Int, generator: ULong): InventoryReply =
        change("app $appId drop $generator") { steam.consumePlaytime(appId, generator).toReply() }

    suspend fun exchange(appId: Int, outputDef: ULong, materials: List<ItemUse>): InventoryReply =
        useItems(appId, "exchange for $outputDef", materials) { steam.exchange(appId, outputDef, materials) }

    suspend fun consume(appId: Int, item: ItemUse): InventoryReply =
        useItems(appId, "consume ${item.itemId}", listOf(item)) { steam.consume(appId, item) }

    /** Moves part of a stack onto [dest], or onto a new stack when that's null. */
    suspend fun transfer(appId: Int, source: ItemUse, dest: ULong?): InventoryReply =
        useItems(appId, "transfer from ${source.itemId}", listOf(source)) {
            if (dest == null) steam.split(appId, source) else steam.combine(appId, source, dest)
        }

    /** AddPromoItem(s), or GrantPromoItems when [defs] is empty (= whatever the account is eligible for). */
    suspend fun promo(appId: Int, defs: List<ULong>): InventoryReply = change("app $appId promo") {
        val wanted = defs.ifEmpty {
            steam.eligiblePromos(appId).getOrElse { e ->
                return@change InventoryReply((e as? SteamErrorException)?.result ?: throw e, JsonArray(emptyList()), emptyList())
            }
        }
        // not being eligible for any is still a success
        if (wanted.isEmpty()) InventoryReply(OK, JsonArray(emptyList()), emptyList()) else steam.addPromo(appId, wanted).toReply()
    }

    // Once Steam was asked, the answer has to be read and logged even if the game is gone by then.
    private suspend fun change(what: String, block: suspend () -> InventoryReply): InventoryReply = withContext(NonCancellable) {
        changes.withLock {
            block().also { Timber.tag(TAG).i("%s: result %d, items %s, removed %s", what, it.result, it.items, it.removed) }
        }
    }

    private suspend fun useItems(
        appId: Int,
        what: String,
        used: List<ItemUse>,
        send: suspend () -> SteamInventoryAnswer,
    ): InventoryReply = change("app $appId $what") {
        val before = items(appId, 10_000L)
        if (before.result != OK) return@change before // nothing was used up yet

        try {
            return@change send().toReply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w("app %d %s: no answer (%s), checking whether it went through", appId, what, e.message)
        }

        repeat(CHECKS) {
            delay(checkDelayMs)
            val after = try {
                items(appId, 5_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w("app %d check failed: %s", appId, e.message)
                return@repeat
            }
            if (after.result == OK) outcomeOf(before, after, used)?.let { return@change it }
        }
        InventoryReply(TIMEOUT, JsonArray(emptyList()), emptyList())
    }

    companion object {
        private const val TAG = "SteamRelay"
        private const val CHECKS = 3
        const val OK = 1
        const val TIMEOUT = 16

        /** What changed between two inventories if [used] was used up in between, else null. */
        internal fun outcomeOf(before: InventoryReply, after: InventoryReply, used: List<ItemUse>): InventoryReply? {
            val old = before.quantities()
            val now = after.quantities()
            val gone = used.groupBy { it.itemId }.all { (id, uses) -> (old[id] ?: 0L) - (now[id] ?: 0L) >= uses.sumOf { it.quantity.toLong() } }
            if (!gone) return null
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
