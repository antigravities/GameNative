package app.gamenative.steamrelay

import com.winlator.core.envvars.EnvVarRedaction
import com.winlator.core.envvars.EnvVars
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SteamRelayServerTest {

    /** An account with an inventory. [loseAnswers] = Steam does the change but the reply never arrives. */
    private class FakeSteam : SteamInventoryApi {
        val stacks = linkedMapOf(SHARDS to 3, 7uL to 1)
        val sent = mutableListOf<String>()
        var loseAnswers = false
        var ignoreChanges = false
        var loseItemsElsewhere = false
        var blockDrops: CompletableDeferred<Unit>? = null
        var itemJson: String? = null
        var itemsFail = false

        private fun json() = stacks.entries.joinToString(",", "[", "]") { """{"itemid":"${it.key}","itemdefid":"100","quantity":${it.value}}""" }

        private fun use(what: String, items: List<ItemUse>, made: ULong? = null, quantity: Int = 1): SteamInventoryAnswer {
            sent += what
            if (!ignoreChanges) {
                items.forEach { u -> stacks[u.itemId] = stacks.getValue(u.itemId) - u.quantity }
                stacks.values.removeAll { it <= 0 }
                if (made != null && !loseItemsElsewhere) stacks[made] = (stacks[made] ?: 0) + quantity
            }
            if (loseAnswers || ignoreChanges || loseItemsElsewhere) throw NoSteamAnswerException("lost")
            return SteamInventoryAnswer(1, """[{"itemid":"$made","itemdefid":"200","quantity":1}]""", items.map { it.itemId })
        }

        override suspend fun items(appId: Int, timeoutMs: Long): SteamInventoryAnswer {
            if (itemsFail) throw NoSteamAnswerException("offline")
            return SteamInventoryAnswer(1, if (itemJson == "none") null else json())
        }
        override suspend fun consumePlaytime(appId: Int, generator: ULong): SteamInventoryAnswer {
            sent += "drop $generator"
            blockDrops?.await()
            return SteamInventoryAnswer(1, "[]")
        }
        override suspend fun exchange(appId: Int, outputDef: ULong, materials: List<ItemUse>) = use("exchange $outputDef", materials, 99uL)
        override suspend fun consume(appId: Int, item: ItemUse) = use("consume", listOf(item))
        override suspend fun split(appId: Int, source: ItemUse) = use("split", listOf(source), 98uL, source.quantity)
        override suspend fun combine(appId: Int, source: ItemUse, dest: ULong) = use("combine $dest", listOf(source), dest, source.quantity)
        override suspend fun addPromo(appId: Int, defs: List<ULong>) = SteamInventoryAnswer(1, "[]").also { sent += "promo $defs" }
        override suspend fun eligiblePromos(appId: Int) = Result.success(listOf(5uL))
        override suspend fun definitions(appId: Int) = """[{"itemdefid":"100","name":"Shard"}]"""
    }

    private val steam = FakeSteam()
    private lateinit var session: SteamRelayServer.Session

    @Before
    fun start() {
        session = SteamRelayServer.start(APP, SteamInventoryRelay(steam, checkDelayMs = 1))!!
    }

    @After
    fun stop() = SteamRelayServer.stop()

    private fun request(path: String, body: String? = null, key: String = session.key): Pair<Int, String> {
        val connection = URL(session.url + path).openConnection() as HttpURLConnection
        connection.setRequestProperty("X-Hub-Key", key)
        if (body != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = connection.responseCode
        val stream = if (status < 400) connection.inputStream else connection.errorStream
        return status to stream?.bufferedReader()?.readText().orEmpty()
    }

    private fun json(answer: Pair<Int, String>): JsonObject {
        assertEquals(answer.second, 200, answer.first)
        return Json.parseToJsonElement(answer.second).jsonObject
    }

    private fun JsonObject.result() = getValue("result").jsonPrimitive.content.toInt()
    private fun JsonObject.itemIds() = getValue("items").jsonArray.map { it.jsonObject.getValue("itemid").jsonPrimitive.content }
    private fun JsonObject.removed() = getValue("removed").jsonArray.map { it.jsonPrimitive.content }

    private val exchange = """{"generate":[{"itemDef":200,"quantity":1}],"destroy":[{"itemId":"$SHARDS","quantity":3}]}"""

    @Test
    fun `needs the key`() {
        assertEquals(401, request("/api/capabilities", key = "nope").first)
        assertEquals(401, request("$INVENTORY/items", key = "").first)
        assertEquals(200, request("/api/capabilities").first)
    }

    @Test
    fun `every launch gets a new key`() {
        val old = session
        start()
        assertNotEquals(old.key, session.key)
        assertEquals(401, request("/api/capabilities", key = old.key).first)
    }

    @Test
    fun `says it does inventories`() {
        assertTrue("inventory" in json(request("/api/capabilities")).getValue("features").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `only answers for the running game`() {
        assertEquals(404, request("/api/apps/480/inventory/items").first)
        assertEquals(404, request("/api/apps/480/inventory/drops/1", "{}").first)
        assertTrue(steam.sent.isEmpty())
    }

    @Test
    fun `items keep their 64-bit ids`() {
        val reply = json(request("$INVENTORY/items"))
        assertEquals(1, reply.result())
        assertEquals(listOf("$SHARDS", "7"), reply.itemIds())
    }

    @Test
    fun `a missing item list is not an empty inventory`() {
        steam.itemJson = "none"
        assertEquals(503, request("$INVENTORY/items").first)
        steam.itemJson = null
        steam.itemsFail = true
        assertEquals(503, request("$INVENTORY/items").first)
    }

    @Test
    fun `drop and promo calls reach steam`() {
        assertEquals(1, json(request("$INVENTORY/drops/126021", "{}")).result())
        json(request("$INVENTORY/promo", """{"itemDefs":[1,2]}"""))
        json(request("$INVENTORY/promo", """{"itemDefs":[]}"""))
        assertEquals(listOf("drop 126021", "promo [1, 2]", "promo [5]"), steam.sent)
    }

    @Test
    fun `exchange returns the new item and what it used up`() {
        val reply = json(request("$INVENTORY/exchange", exchange))
        assertEquals(1, reply.result())
        assertEquals(listOf("99"), reply.itemIds())
        assertEquals(listOf("$SHARDS"), reply.removed())
    }

    @Test
    fun `a lost answer is looked up, not sent again`() {
        steam.loseAnswers = true
        val reply = json(request("$INVENTORY/exchange", exchange))
        assertEquals(1, reply.result())
        assertEquals(listOf("99"), reply.itemIds())
        assertEquals(listOf("$SHARDS"), reply.removed())
        assertEquals(listOf("exchange 200"), steam.sent)
    }

    @Test
    fun `lost answers to transfers are looked up too`() {
        steam.loseAnswers = true
        assertEquals(1, json(request("$INVENTORY/transfer", """{"source":"$SHARDS","quantity":2}""")).result())
        assertEquals(1, json(request("$INVENTORY/transfer", """{"source":"$SHARDS","quantity":1,"dest":"98"}""")).result())
        assertEquals(3, steam.stacks[98uL])
        assertEquals(listOf("split", "combine 98"), steam.sent)
    }

    @Test
    fun `materials that are gone without a new item don't count as an exchange`() {
        steam.loseItemsElsewhere = true
        val reply = json(request("$INVENTORY/exchange", exchange))
        assertEquals(SteamInventoryRelay.TIMEOUT, reply.result())
        assertTrue(reply.itemIds().isEmpty())
    }

    @Test
    fun `a change that is still waiting when the game exits never happens`() = runBlocking {
        val relay = SteamInventoryRelay(steam, checkDelayMs = 1)
        val block = CompletableDeferred<Unit>().also { steam.blockDrops = it }
        val sent = launch(Dispatchers.Default) { relay.claimDrop(APP, 1uL) }
        while (steam.sent.isEmpty()) delay(1)
        val waiting = launch(Dispatchers.Default) { relay.exchange(APP, 200uL, listOf(ItemUse(SHARDS, 3))) }
        delay(50)
        waiting.cancel()
        sent.cancel() // this one was sent, so it runs to the end
        block.complete(Unit)
        joinAll(sent, waiting)
        assertEquals(listOf("drop 1"), steam.sent)
        assertEquals(3, steam.stacks[SHARDS])
    }

    @Test
    fun `stopping the server drops requests that are still waiting`() = runBlocking {
        val block = CompletableDeferred<Unit>().also { steam.blockDrops = it }
        // the answers don't matter, the server is going away
        val sent = launch(Dispatchers.IO) { runCatching { request("$INVENTORY/drops/1", "{}") } }
        while (steam.sent.isEmpty()) delay(1)
        val waiting = launch(Dispatchers.IO) { runCatching { request("$INVENTORY/exchange", exchange) } }
        delay(200)
        SteamRelayServer.stop()
        block.complete(Unit)
        joinAll(sent, waiting)
        assertEquals(listOf("drop 1"), steam.sent)
        assertEquals(3, steam.stacks[SHARDS])
    }

    @Test
    fun `the next launch waits for a change from the last one`() = runBlocking {
        val block = CompletableDeferred<Unit>().also { steam.blockDrops = it }
        val old = launch(Dispatchers.Default) { SteamInventoryRelay(steam).claimDrop(APP, 1uL) }
        while (steam.sent.isEmpty()) delay(1)
        val new = launch(Dispatchers.Default) { SteamInventoryRelay(steam).exchange(APP, 200uL, listOf(ItemUse(SHARDS, 3))) }
        delay(50)
        assertEquals(listOf("drop 1"), steam.sent)
        block.complete(Unit)
        joinAll(old, new)
        assertEquals(listOf("drop 1", "exchange 200"), steam.sent)
    }

    @Test
    fun `a launch that was cancelled doesn't start or replace a server`() {
        assertNull(SteamRelayServer.start(480, SteamInventoryRelay(steam), cancelled = { true }))
        SteamRelayServer.stop(unless = { true })
        assertEquals(200, request("/api/capabilities").first)
    }

    @Test
    fun `the key is kept out of the logs`() {
        assertTrue(session.key !in EnvVarRedaction.redact(EnvVars().apply { session.env().forEach { (name, value) -> put(name, value) } }))
    }

    @Test
    fun `an exchange that never happened is a timeout`() {
        steam.ignoreChanges = true
        val reply = json(request("$INVENTORY/exchange", exchange))
        assertEquals(SteamInventoryRelay.TIMEOUT, reply.result())
        assertEquals(listOf("exchange 200"), steam.sent)
    }

    @Test
    fun `nothing is used up when the inventory can't be read first`() {
        steam.itemsFail = true
        assertEquals(503, request("$INVENTORY/exchange", exchange).first)
        assertTrue(steam.sent.isEmpty())
    }

    @Test
    fun `transfer splits without a destination`() {
        json(request("$INVENTORY/transfer", """{"source":"$SHARDS","quantity":1}"""))
        json(request("$INVENTORY/transfer", """{"source":"$SHARDS","quantity":1,"dest":"98"}"""))
        assertEquals(listOf("split", "combine 98"), steam.sent)
    }

    @Test
    fun `malformed requests never reach steam`() {
        val bad = listOf(
            "exchange" to "not json",
            "exchange" to "{}",
            "exchange" to """{"generate":[],"destroy":[]}""",
            "exchange" to """{"generate":[{"itemDef":200,"quantity":2}],"destroy":[{"itemId":"7","quantity":1}]}""",
            "consume" to """{"itemId":"7","quantity":0}""",
            "consume" to """{"itemId":"-1","quantity":1}""",
            "drops/x" to "{}",
        )
        bad.forEach { (path, body) -> assertEquals("$path $body", 400, request("$INVENTORY/$path", body).first) }
        assertTrue(steam.sent.isEmpty())
    }

    private companion object {
        const val APP = 4828800
        const val INVENTORY = "/api/apps/$APP/inventory"
        const val SHARDS = 282202064293950690uL
    }
}
