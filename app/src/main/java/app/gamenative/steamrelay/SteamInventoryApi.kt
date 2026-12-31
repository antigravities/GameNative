package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import app.gamenative.utils.Net
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_AddItem_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_CombineItemStacks_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_ConsumeItem_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_ConsumePlaytime_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_ExchangeItem_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetEligiblePromoItemDefIDs_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetInventory_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetItemDefMeta_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_Response
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_SplitItemStack_Request
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.callback.ServiceMethodResponse
import `in`.dragonbra.javasteam.types.AsyncJobSingle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** Part of a stack: which item, and how many of it. */
data class ItemUse(val itemId: ULong, val quantity: Int)

/** What Steam said: its EResult code, the items as Steam's JSON array (null when it sent none) and the ids that are gone. */
data class SteamInventoryAnswer(val result: Int, val itemJson: String?, val removed: List<ULong> = emptyList())

/** Steam didn't answer: not logged in, or the reply never came. Whether a change went through is unknown. */
class NoSteamAnswerException(message: String) : Exception(message)

/** The Steam calls behind [SteamInventoryRelay]. Each one asks Steam once and never retries. */
interface SteamInventoryApi {
    suspend fun items(appId: Int, timeoutMs: Long): SteamInventoryAnswer
    suspend fun consumePlaytime(appId: Int, generator: ULong): SteamInventoryAnswer
    suspend fun exchange(appId: Int, outputDef: ULong, materials: List<ItemUse>): SteamInventoryAnswer
    suspend fun consume(appId: Int, item: ItemUse): SteamInventoryAnswer
    suspend fun split(appId: Int, source: ItemUse): SteamInventoryAnswer
    suspend fun combine(appId: Int, source: ItemUse, dest: ULong): SteamInventoryAnswer
    suspend fun addPromo(appId: Int, defs: List<ULong>): SteamInventoryAnswer

    /** The promo items this account could get, or Steam's error as an answer. */
    suspend fun eligiblePromos(appId: Int): Result<List<ULong>>

    /** The game's item definitions as Steam's JSON array. */
    suspend fun definitions(appId: Int): String
}

/** Talks to Steam over the app's own login. */
class JavaSteamInventoryApi : SteamInventoryApi {

    private fun session(): Pair<InventoryUnifiedService, Long> {
        val client = SteamService.instance?.steamClient
        val steamId = client?.steamID?.convertToUInt64()
        val messages = client?.getHandler<SteamUnifiedMessages>()
        if (!SteamService.isLoggedIn || steamId == null || messages == null) throw NoSteamAnswerException("not logged in to Steam")
        return messages.createService(InventoryUnifiedService::class.java) to steamId
    }

    /** JavaSteam cancels the future when a job times out, which must not look like our own coroutine being cancelled. */
    private suspend fun <T : ServiceMethodResponse<*>> AsyncJobSingle<T>.answer(timeoutMs: Long = TIMEOUT_MS): T {
        timeout = timeoutMs
        return try {
            toFuture().await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw NoSteamAnswerException("Steam didn't answer in time")
        } catch (e: Exception) {
            throw NoSteamAnswerException("Steam call failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun ServiceMethodResponse<CInventory_Response.Builder>.toAnswer() = SteamInventoryAnswer(
        result = result.code(),
        itemJson = body.itemJson.takeIf { it.isNotEmpty() },
        removed = body.removeditemidsList.map { it.toULong() },
    )

    override suspend fun items(appId: Int, timeoutMs: Long): SteamInventoryAnswer {
        val (service, steamId) = session()
        return service.getInventory(CInventory_GetInventory_Request.newBuilder().setAppid(appId).setSteamid(steamId).build())
            .answer(timeoutMs).toAnswer()
    }

    override suspend fun consumePlaytime(appId: Int, generator: ULong): SteamInventoryAnswer {
        val (service, _) = session()
        return service.consumePlaytime(
            CInventory_ConsumePlaytime_Request.newBuilder().setAppid(appId).setItemdefid(generator.toLong()).build(),
        ).answer().toAnswer()
    }

    override suspend fun exchange(appId: Int, outputDef: ULong, materials: List<ItemUse>): SteamInventoryAnswer {
        val (service, steamId) = session()
        val request = CInventory_ExchangeItem_Request.newBuilder().setAppid(appId).setSteamid(steamId).setOutputitemdefid(outputDef.toLong())
        materials.forEach { request.addMaterialsitemid(it.itemId.toLong()).addMaterialsquantity(it.quantity) }
        return service.exchangeItem(request.build()).answer().toAnswer()
    }

    override suspend fun consume(appId: Int, item: ItemUse): SteamInventoryAnswer {
        val (service, steamId) = session()
        return service.consumeItem(
            CInventory_ConsumeItem_Request.newBuilder()
                .setAppid(appId).setSteamid(steamId).setItemid(item.itemId.toLong()).setQuantity(item.quantity).build(),
        ).answer().toAnswer()
    }

    override suspend fun split(appId: Int, source: ItemUse): SteamInventoryAnswer {
        val (service, steamId) = session()
        return service.splitItemStack(
            CInventory_SplitItemStack_Request.newBuilder()
                .setAppid(appId).setSteamid(steamId).setItemid(source.itemId.toLong()).setQuantity(source.quantity).build(),
        ).answer().toAnswer()
    }

    override suspend fun combine(appId: Int, source: ItemUse, dest: ULong): SteamInventoryAnswer {
        val (service, steamId) = session()
        return service.combineItemStacks(
            CInventory_CombineItemStacks_Request.newBuilder()
                .setAppid(appId).setSteamid(steamId)
                .setFromitemid(source.itemId.toLong()).setDestitemid(dest.toLong()).setQuantity(source.quantity).build(),
        ).answer().toAnswer()
    }

    override suspend fun addPromo(appId: Int, defs: List<ULong>): SteamInventoryAnswer {
        val (service, steamId) = session()
        val request = CInventory_AddItem_Request.newBuilder().setAppid(appId).setSteamid(steamId)
        defs.forEach { request.addItemdefid(it.toLong()) }
        return service.addPromoItem(request.build()).answer().toAnswer()
    }

    override suspend fun eligiblePromos(appId: Int): Result<List<ULong>> {
        val (service, steamId) = session()
        val response = service.getEligiblePromoItemDefIDs(
            CInventory_GetEligiblePromoItemDefIDs_Request.newBuilder().setAppid(appId).setSteamid(steamId).build(),
        ).answer()
        if (response.result != EResult.OK) return Result.failure(SteamErrorException(response.result.code()))
        return Result.success(response.body.itemdefidsList.map { it.toULong() })
    }

    // Steam hands out a digest over the login, the definitions themselves are a public download.
    override suspend fun definitions(appId: Int): String {
        val (service, _) = session()
        val meta = service.getItemDefMeta(CInventory_GetItemDefMeta_Request.newBuilder().setAppid(appId).build()).answer()
        if (meta.result != EResult.OK) throw SteamErrorException(meta.result.code())
        if (meta.body.digest.isEmpty()) return "[]"
        val url = "https://api.steampowered.com/IGameInventory/GetItemDefArchive/v1/".toHttpUrl().newBuilder()
            .addQueryParameter("appid", appId.toString())
            .addQueryParameter("digest", meta.body.digest)
            .build()
        return withContext(Dispatchers.IO) {
            Net.http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw NoSteamAnswerException("item definitions: HTTP ${response.code}")
                response.body!!.string().trimEnd('\u0000') // the archive ends in a NUL
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}

/** Steam answered a side call with an error. */
class SteamErrorException(val result: Int) : Exception("Steam said EResult $result")
