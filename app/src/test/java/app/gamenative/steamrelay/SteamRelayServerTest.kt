package app.gamenative.steamrelay

import app.gamenative.service.handler.LeaderboardHandler
import app.gamenative.service.handler.RichPresenceHandler
import com.winlator.core.envvars.EnvVarRedaction
import com.winlator.core.envvars.EnvVars
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetDetails_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetUserFiles_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_QueryFiles_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.PublishedFileDetails
import `in`.dragonbra.javasteam.types.KeyValue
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

    private class FakeTickets : SteamTicketApi {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        var limited = 0
        var fail = false

        private fun ticket(name: String): SteamTicket {
            if (fail) throw NoSteamAnswerException("offline")
            log += name
            return SteamTicket(byteArrayOf(20, 0, -1)) { log += "cancel $name" }
        }

        override suspend fun session(appId: Int) = ticket("session")
        override suspend fun webApi(appId: Int, identity: String) = ticket("web $identity")
        override suspend fun encrypted(appId: Int, userData: ByteArray): EncryptedTicketAnswer {
            log += "encrypted ${userData.toList()}"
            if (limited > 0) {
                limited--
                return EncryptedTicketAnswer(25, null)
            }
            return EncryptedTicketAnswer(1, byteArrayOf(8) + userData)
        }
    }

    private class FakeLeaderboards : SteamLeaderboardApi {
        val log = mutableListOf<String>()
        val names = java.util.concurrent.ConcurrentHashMap<Long, String>()

        override fun me() = ME
        override suspend fun find(appId: Int, name: String, create: Boolean, sortMethod: Int, displayType: Int): LeaderboardInfo {
            log += "find $name $create"
            return if (name == "none") LeaderboardInfo(0, 0, sortMethod, displayType) else LeaderboardInfo(77, 1000, 2, 1)
        }
        override suspend fun entries(appId: Int, leaderboardId: Int, request: Int, start: Int, end: Int, users: List<Long>): LeaderboardRows {
            log += "entries $leaderboardId $request $start $end $users"
            return LeaderboardRows(1000, listOf(LeaderboardRow(ME, 1, 50, listOf(1, -2)), LeaderboardRow(STRANGER, 2, 40, emptyList())))
        }
        override suspend fun setScore(appId: Int, leaderboardId: Int, method: Int, score: Int, details: List<Int>): ScoreAnswer {
            log += "score $leaderboardId $method $score $details"
            return ScoreAnswer(true, true, 3, 9, 1001)
        }
        override fun requestNames(steamIds: List<Long>) {
            log += "names $steamIds"
            steamIds.filter { it != SILENT }.forEach { names[it] = "player ${it % 100}" }
        }
        override fun name(steamId: Long) = names[steamId]
    }

    private class FakeFriends : SteamFriendsApi {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        val hashes = java.util.concurrent.ConcurrentHashMap(mapOf(ME to "aa11", STRANGER to ""))
        var list: List<RelayFriend>? = listOf(
            RelayFriend(STRANGER, "Änne", 3, 16843352848509960192uL, "aa11"),
            RelayFriend(SILENT, "Bob", 0, 0uL, ""),
        )

        override fun me() = ME
        override fun friends() = list
        override fun avatarHash(steamId: Long) = hashes[steamId]
        override fun requestInfo(steamId: Long) {
            log += "info $steamId"
            if (steamId != SILENT) hashes[steamId] = "bb22"
        }
        override suspend fun download(avatarHash: String) = byteArrayOf(-1, -40, 7).also { log += "download $avatarHash" }
    }

    private class FakeUserStats : SteamUserStatsApi {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        var schemaForOthers = true
        val schema = KeyValue("480").apply {
            children.add(
                KeyValue("stats").apply {
                    children.add(stat("1", "INT", "Wins", default = "5"))
                    children.add(stat("2", "2", "Distance", default = "1.5"))
                    children.add(stat("3", "1", "Debt"))
                    children.add(
                        stat("4", "4", null).apply {
                            children.add(
                                KeyValue("bits").apply {
                                    listOf("0" to "FIRST", "1" to "SECOND", "31" to "LAST").forEach { (bit, name) ->
                                        children.add(KeyValue(bit).apply { children.add(KeyValue("name", name)) })
                                    }
                                },
                            )
                        },
                    )
                },
            )
        }

        private fun stat(id: String, type: String, name: String?, default: String? = null) = KeyValue(id).apply {
            children.add(KeyValue("type", type))
            name?.let { children.add(KeyValue("name", it)) }
            default?.let { children.add(KeyValue("default", it)) }
        }

        override fun me() = ME
        override suspend fun stats(appId: Int, steamId: Long): RawPlayerStats {
            log += "stats $steamId"
            if (steamId == SILENT) return RawPlayerStats(2, null, emptyMap(), emptyMap())
            return RawPlayerStats(
                1,
                schema.takeIf { schemaForOthers || steamId == ME },
                mapOf(3 to -7, 4 to (1 or (1 shl 31))),
                mapOf(4 to listOf(1700000000)),
            )
        }
        override suspend fun playerCount(appId: Int) = PlayerCount(1, 109).also { log += "count $appId" }

        var globalResult = 1
        var globalDays = mapOf(
            0 to mapOf(1 to 260818144538L, 2 to 2.5.toRawBits(), 99 to 1L), // 99 isn't in the schema
            20819 to mapOf(1 to 7L),
            20817 to mapOf(1 to 5L, 2 to (-0.5).toRawBits()),
        )
        override suspend fun globalStats(appId: Int, historyDays: Int): RawGlobalStats {
            log += "global $historyDays"
            return RawGlobalStats(globalResult, 20819, globalDays)
        }
        override suspend fun achievementPercentages(appId: Int) = mapOf("FIRST" to 58.7f, "LAST" to 0f)
    }

    private class FakeRichPresence : SteamRichPresenceApi {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        var offline = false

        override fun upload(appId: Int, values: Map<String, String>) {
            if (offline) throw NoSteamAnswerException("offline")
            log += "upload $appId $values"
        }
        override suspend fun get(appId: Int, steamIds: List<Long>): Map<Long, Map<String, String>> {
            if (offline) throw NoSteamAnswerException("offline")
            log += "get $steamIds"
            return steamIds.filter { it == STRANGER }.associateWith { mapOf("status" to "Im Menü", "connect" to "+join \"a b\"") }
        }
    }

    private class FakeProfiles : SteamProfileApi {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        var known = mapOf(ME to 305, STRANGER to 12)

        override fun me() = ME
        override suspend fun levels(steamIds: List<Long>) = known.filterKeys { it in steamIds }.also { log += "levels $steamIds" }
        override suspend fun nicknames() = mapOf(STRANGER to "Häschen", SILENT to "")
    }

    private class FakeWorkshop : SteamWorkshopApi {
        val searches = java.util.Collections.synchronizedList(mutableListOf<CPublishedFile_QueryFiles_Request>())
        val lists = java.util.Collections.synchronizedList(mutableListOf<CPublishedFile_GetUserFiles_Request>())
        val detailCalls = java.util.Collections.synchronizedList(mutableListOf<CPublishedFile_GetDetails_Request>())
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        var brokenDownload = false
        val item: PublishedFileDetails = PublishedFileDetails.newBuilder()
            .setResult(1).setPublishedfileid(498624231).setCreator(STRANGER).setCreatorAppid(APP).setConsumerAppid(APP)
            .setHcontentFile(HANDLE.toLong()).setFilename("user_levels/a.xml").setFileSize(5_000_000_000).setTitle("Höhle")
            .setShortDescription("short").setTimeSubscribed(7).setNumCommentsPublic(-1).setLifetimeSubscriptions(9)
            .addTags(PublishedFileDetails.Tag.newBuilder().setTag("Contest"))
            .addTags(PublishedFileDetails.Tag.newBuilder().setTag("b").setDisplayName("B!"))
            .addChildren(PublishedFileDetails.Child.newBuilder().setPublishedfileid(2).setSortorder(2))
            .addChildren(PublishedFileDetails.Child.newBuilder().setPublishedfileid(1).setSortorder(1))
            .addPreviews(PublishedFileDetails.Preview.newBuilder().setYoutubevideoid("abc").setPreviewType(1))
            .setVoteData(PublishedFileDetails.VoteData.newBuilder().setVotesUp(3).setVotesDown(1).setScore(0.5f))
            .build()

        override fun me() = ME
        override suspend fun search(request: CPublishedFile_QueryFiles_Request) = WorkshopItems(1, 109, "next", listOf(item)).also { searches += request }
        override suspend fun userFiles(request: CPublishedFile_GetUserFiles_Request) = WorkshopItems(1, 0, "", emptyList()).also { lists += request }
        override suspend fun details(request: CPublishedFile_GetDetails_Request) = WorkshopItems(1, 1, "", listOf(item)).also { detailCalls += request }
        override suspend fun vote(itemId: Long) = WorkshopVote(up = itemId == 5L, down = false)
        var changeResult = 1
        override suspend fun setVote(itemId: Long, up: Boolean) = changeResult.also { log += "vote $itemId $up" }
        override suspend fun setSubscribed(appId: Int, itemId: Long, subscribed: Boolean) = changeResult.also { log += "subscribed $appId $itemId $subscribed" }
        override suspend fun setFavorite(appId: Int, itemId: Long, favorite: Boolean) = changeResult.also { log += "favorite $appId $itemId $favorite" }
        override suspend fun file(handle: Long): SharedFile {
            log += "file ${handle.toULong()}"
            return if (handle == HANDLE.toLong()) SharedFile(1, APP, STRANGER, "a.xml", 5, "http://x/y") else SharedFile(9, 0, 0, "", 0, "")
        }
        override suspend fun download(url: String, to: java.io.OutputStream) {
            log += "download $url"
            to.write(byteArrayOf(1, 2, 3))
            if (brokenDownload) throw NoSteamAnswerException("cut off")
            to.write(byteArrayOf(-1, 0))
        }
    }

    private class FakeMods : WorkshopMods {
        val ticked = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
        val later = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
        val removed = java.util.concurrent.CompletableFuture<Set<Long>>()
        val finish = kotlinx.coroutines.CompletableDeferred<Boolean>()

        override suspend fun isTicked(appId: Int, itemId: Long) = itemId in ticked
        override suspend fun tick(appId: Int, itemId: Long, ticked: Boolean) { if (ticked) this.ticked += itemId else this.ticked -= itemId }
        override suspend fun removeLater(appId: Int, itemId: Long, remove: Boolean) { if (remove) later += itemId else later -= itemId }
        override suspend fun removeMarked(appId: Int) { removed.complete(later.toSet()) }
        override suspend fun install(appId: Int, item: app.gamenative.workshop.WorkshopItem, onBytes: (Long) -> Unit): app.gamenative.workshop.WorkshopManager.InstalledItem? {
            onBytes(1000)
            if (!finish.await()) return null
            return app.gamenative.workshop.WorkshopManager.InstalledItem("C:\\mods\\${item.publishedFileId}", item.title, 12, "a.xml", 5, item.manifestId, item.timeUpdated)
        }
    }

    private val mods = FakeMods()
    private var keyboard: RelayKeyboard? = RelayKeyboard()
    private val steam = FakeSteam()
    private val richPresence = FakeRichPresence()
    private val profiles = FakeProfiles()
    private val workshop = FakeWorkshop()
    private val userStats = FakeUserStats()
    private val friends = FakeFriends()
    private val boards = FakeLeaderboards()
    private val tickets = FakeTickets()
    private val logFile = java.io.File.createTempFile("steam_relay", ".log")
    private lateinit var session: SteamRelayServer.Session

    @Before
    fun start() {
        session = SteamRelayServer.start(APP, SteamWorkshopRelay(workshop, mods), SteamInventoryRelay(steam, checkDelayMs = 1), SteamTicketRelay(tickets, limitRetryMs = 1, limitRetries = 2),
            SteamLeaderboardRelay(boards, nameWaitMs = 200), SteamFriendsRelay(friends, infoWaitMs = 200), SteamUserStatsRelay(userStats), SteamRichPresenceRelay(richPresence), SteamProfileRelay(profiles), SteamRelayLog(logFile), keyboard)!!
    }

    @After
    fun stop() {
        SteamRelayServer.stop()
        logFile.delete()
    }

    @Test
    fun `the log has the calls but no tickets or keys`() {
        request("/api/capabilities", key = "nope")
        request("$TICKETS/encrypted-ticket", """{"userData":"01FE"}""")
        request("$TICKETS/session-ticket", "{}")
        tickets.fail = true
        request("$TICKETS/session-ticket", "{}")
        val log = logFile.readText()
        assertTrue(log, "GET /api/capabilities -> 401, bad key" in log)
        assertTrue(log, Regex("POST $TICKETS/encrypted-ticket -> 200 after \\d+ ms, result 1, 3 bytes, for 2 bytes of game data").containsMatchIn(log))
        assertTrue(log, "ticket 1, 3 bytes" in log)
        assertTrue(log, "offline" in log)
        listOf(session.key, "nope", "1400ff", "0801fe").forEach { assertTrue(log, it !in log) }
    }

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
    fun `says what it does`() {
        assertEquals(
            listOf("inventory", "session-tickets", "webapi-tickets", "encrypted-tickets", "leaderboards", "personas", "friends",
                "user-stats", "current-players", "rich-presence", "steam-levels", "nicknames",
                "achievement-percentages", "global-stats", "workshop", "workshop-votes", "workshop-subscriptions", "keyboard"),
            json(request("/api/capabilities")).getValue("features").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `only answers for the running game`() {
        assertEquals(404, request("/api/apps/480/inventory/items").first)
        assertEquals(404, request("/api/apps/480/inventory/drops/1", "{}").first)
        assertTrue(steam.sent.isEmpty())
    }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    @Test
    fun `tickets are handed out and cancelled`() {
        val first = json(request("$TICKETS/session-ticket", "{}"))
        assertEquals("1400ff", first.text("ticket"))
        val second = json(request("$TICKETS/webapi-ticket", """{"identity":"shop"}"""))
        assertNotEquals(first.text("id"), second.text("id"))
        json(request("$TICKETS/session-ticket/${first.text("id")}/cancel", "{}"))
        assertEquals(listOf("session", "web shop", "cancel session"), tickets.log)

        tickets.fail = true
        assertEquals(503, request("$TICKETS/session-ticket", "{}").first)
        assertEquals(404, request("/api/apps/480/session-ticket", "{}").first)
    }

    @Test
    fun `old tickets make room for new ones, and the rest go when the game exits`() = runBlocking {
        val relay = SteamTicketRelay(tickets)
        repeat(SteamTicketRelay.MAX_LIVE + 1) { relay.session(APP) }
        assertEquals(1, tickets.log.count { it == "cancel session" })
        relay.close()
        assertEquals(SteamTicketRelay.MAX_LIVE + 1, tickets.log.count { it == "cancel session" })
    }

    @Test
    fun `encrypted tickets have the game's data in them and wait for steam's limit`() {
        tickets.limited = 2
        val reply = json(request("$TICKETS/encrypted-ticket", """{"userData":"01FE"}"""))
        assertEquals(1, reply.result())
        assertEquals("0801fe", reply.text("ticket"))
        assertEquals(3, tickets.log.size)

        tickets.limited = 9
        val refused = json(request("$TICKETS/encrypted-ticket", """{"userData":""}"""))
        assertEquals(25, refused.result())
        assertEquals("", refused.text("ticket"))
        assertEquals(400, request("$TICKETS/encrypted-ticket", """{"userData":"0x"}""").first)
    }

    @Test
    fun `leaderboards are found by name`() {
        val found = json(request("$TICKETS/leaderboards/find", """{"name":"Daily","create":true,"sortMethod":2,"displayType":1}"""))
        assertEquals("true 77 1000", listOf("found", "id", "entryCount").joinToString(" ") { found.text(it) })
        val missing = json(request("$TICKETS/leaderboards/find", """{"name":"none","create":false}"""))
        assertEquals("false", missing.text("found"))
        assertEquals(listOf("find Daily true", "find none false"), boards.log)
        assertEquals(400, request("$TICKETS/leaderboards/find", "{}").first)
        assertEquals(404, request("/api/apps/480/leaderboards/find", """{"name":"Daily"}""").first)
    }

    @Test
    fun `leaderboard rows come with names, and say which one is ours`() {
        val reply = json(request("$TICKETS/leaderboards/77/entries", """{"request":0,"start":1,"end":10}"""))
        val rows = reply.getValue("entries").jsonArray.map { it.jsonObject }
        assertEquals(listOf("true", "false"), rows.map { it.text("isMe") })
        assertEquals("$STRANGER", rows[1].text("steamId"))
        assertEquals(listOf("player 13", "player 14"), rows.map { it.text("name") })
        assertEquals("[1,-2]", rows[0].getValue("details").toString())
        assertEquals("entries 77 0 1 10 []", boards.log.first())
    }

    @Test
    fun `me stands for the real account when asking for certain users`() {
        json(request("$TICKETS/leaderboards/77/entries", """{"request":3,"start":0,"end":0,"users":[$STRANGER],"me":true}"""))
        assertEquals("entries 77 3 0 0 [$ME, $STRANGER]", boards.log.first())
    }

    @Test
    fun `scores are uploaded`() {
        val reply = json(request("$TICKETS/leaderboards/77/score", """{"method":1,"score":-5,"details":[7,8]}"""))
        assertEquals("true true 3 9 1001", listOf("success", "scoreChanged", "rankNew", "rankPrevious", "entryCount").joinToString(" ") { reply.text(it) })
        assertEquals(listOf("score 77 1 -5 [7, 8]"), boards.log)
        assertEquals(400, request("$TICKETS/leaderboards/77/score", """{"method":1}""").first)
    }

    @Test
    fun `names that don't arrive are left out, and known ones aren't asked for again`() {
        val body = """{"ids":[$STRANGER,$SILENT,0]}"""
        repeat(2) {
            val (status, text) = request("/api/personas", body)
            assertEquals(200, status)
            assertEquals("""[{"steamId":$STRANGER,"name":"player 14"}]""", text)
        }
        assertEquals(listOf("names [$STRANGER, $SILENT]", "names [$SILENT]"), boards.log)
    }

    @Test
    fun `score details survive the trip`() {
        val details = listOf(1, -2, Int.MAX_VALUE)
        assertEquals(details, LeaderboardHandler.unpackDetails(LeaderboardHandler.packDetails(details)))
        assertTrue(LeaderboardHandler.unpackDetails(LeaderboardHandler.packDetails(emptyList())).isEmpty())
    }

    @Test
    fun `the friends list says who is online and in what`() {
        val fields = listOf("steamId", "name", "state", "gameId", "avatar")
        val list = json(request("/api/friends")).getValue("friends").jsonArray.map { it.jsonObject }
        assertEquals("$STRANGER Änne 3 16843352848509960192 aa11", fields.joinToString(" ") { list[0].text(it) })
        assertEquals("$SILENT Bob 0 0 ", fields.joinToString(" ") { list[1].text(it) })
        assertEquals(401, request("/api/friends", key = "nope").first)
    }

    @Test
    fun `a friends list that isn't there yet is not an empty one`() {
        friends.list = null
        assertEquals(503, request("/api/friends").first)
        friends.list = emptyList()
        assertEquals("""{"friends":[]}""", request("/api/friends").second)
    }

    @Test
    fun `reading the friends list again and again is logged once`() {
        repeat(3) { request("/api/friends") }
        friends.list = emptyList()
        repeat(2) { request("/api/friends") }
        val lines = logFile.readLines().filter { "/api/friends" in it }
        assertEquals(lines.toString(), listOf("2 friends", "0 friends"), lines.map { it.substringAfterLast(", ") })
    }

    @Test
    fun `pictures of anyone`() {
        val picture = URL(session.url + "/api/avatars/me").openConnection().apply { setRequestProperty("X-Hub-Key", session.key) }
        assertEquals(listOf<Byte>(-1, -40, 7), picture.getInputStream().use { it.readBytes() }.toList())
        assertEquals("image/jpeg", picture.contentType)
        assertEquals(404, request("/api/avatars/$STRANGER").first) // no picture
        assertEquals(200, request("/api/avatars/${STRANGER + 100}").first) // Steam is asked first
        assertEquals(503, request("/api/avatars/$SILENT").first)
        assertEquals(listOf("download aa11", "info ${STRANGER + 100}", "download bb22", "info $SILENT"), friends.log)
        listOf("0", "x", "-1", "103582791429521412").forEach { assertEquals(it, 400, request("/api/avatars/$it").first) }
    }

    @Test
    fun `other players' stats have names, defaults and unlock times`() {
        val stats = json(request("/api/apps/$APP/users/$STRANGER/stats"))
        assertEquals(1, stats.result())
        assertEquals(
            listOf("Wins 1 5", "Distance 2 ${1.5f.toRawBits()}", "Debt 1 4294967289"),
            stats.getValue("stats").jsonArray.map { it.jsonObject }.map { "${it.text("name")} ${it.text("type")} ${it.text("raw")}" },
        )
        assertEquals(
            listOf("FIRST 1700000000", "LAST 0"),
            stats.getValue("achievements").jsonArray.map { it.jsonObject }.map { "${it.text("name")} ${it.text("time")}" },
        )
        assertEquals(listOf("stats $STRANGER"), userStats.log)
    }

    @Test
    fun `the schema comes from the account if it's missing`() {
        userStats.schemaForOthers = false
        assertEquals(3, json(request("/api/apps/$APP/users/$STRANGER/stats")).getValue("stats").jsonArray.size)
        assertEquals(listOf("stats $STRANGER", "stats $ME"), userStats.log)
    }

    @Test
    fun `a private profile is steam's answer, not an error`() {
        assertEquals("""{"result":2,"stats":[],"achievements":[]}""", request("/api/apps/$APP/users/$SILENT/stats").second)
        listOf("0", "x", "me").forEach { assertEquals(it, 400, request("/api/apps/$APP/users/$it/stats").first) }
        assertEquals(404, request("/api/apps/480/users/$STRANGER/stats").first)
    }

    @Test
    fun `the player count is steam's`() {
        assertEquals("""{"result":1,"players":109}""", request("/api/apps/$APP/players").second)
    }

    @Test
    fun `rich presence is replaced, and sent again when the game is announced again`() {
        val path = "/api/apps/$APP/rich-presence"
        SteamRelayServer.resendRichPresence(APP) // nothing set yet
        assertEquals("{}", request(path, """{"values":{"status":"Im Menü","connect":"secret"}}""").second)
        request(path, """{"values":{"status":"Spielt"}}""")
        SteamRelayServer.resendRichPresence(480)
        SteamRelayServer.resendRichPresence(APP)
        request(path, """{"values":{}}""")
        SteamRelayServer.resendRichPresence(APP)
        assertEquals(
            listOf("upload $APP {status=Im Menü, connect=secret}", "upload $APP {status=Spielt}", "upload $APP {status=Spielt}", "upload $APP {}"),
            richPresence.log,
        )
        val log = logFile.readText()
        assertTrue(log, "set status, connect" in log && "secret" !in log)
    }

    @Test
    fun `rich presence set while offline is sent later`() {
        richPresence.offline = true
        assertEquals(200, request("/api/apps/$APP/rich-presence", """{"values":{"status":"Spielt"}}""").first)
        richPresence.offline = false
        SteamRelayServer.resendRichPresence(APP)
        assertEquals(listOf("upload $APP {status=Spielt}"), richPresence.log)
    }

    @Test
    fun `friends' rich presence has only the ones with some`() {
        val path = "/api/apps/$APP/rich-presence/friends"
        val friend = json(request(path, """{"ids":[$STRANGER,$SILENT]}""")).getValue("friends").jsonArray.single().jsonObject
        assertEquals("$STRANGER", friend.text("steamId"))
        assertEquals(listOf("Im Menü", "+join \"a b\""), friend.getValue("values").jsonObject.values.map { it.jsonPrimitive.content })
        assertEquals("""{"friends":[]}""", request(path, """{"ids":[]}""").second)
        assertEquals(listOf("get [$STRANGER, $SILENT]"), richPresence.log)
        richPresence.offline = true
        assertEquals(503, request(path, """{"ids":[$STRANGER]}""").first)
    }

    @Test
    fun `rich presence that steam wouldn't take is refused`() {
        listOf(
            """{"values":{"":"x"}}""",
            """{"values":{"status":"${"x".repeat(257)}"}}""",
            """{"values":{${(1..31).joinToString { "\"k$it\":\"v\"" }}}}""",
            "{}",
        ).forEach { assertEquals(it, 400, request("/api/apps/$APP/rich-presence", it).first) }
        assertEquals(400, request("/api/apps/$APP/rich-presence/friends", """{"ids":[5]}""").first)
        assertEquals(404, request("/api/apps/480/rich-presence", """{"values":{}}""").first)
        assertTrue(richPresence.log.isEmpty())
    }

    @Test
    fun `rich presence survives steam's packing`() {
        val values = mapOf("status" to "Im Menü ✓", "connect" to "+join 1", "empty" to "")
        assertEquals(values, RichPresenceHandler.unpack(RichPresenceHandler.pack(values)))
        assertEquals("0052500001610062000808", RichPresenceHandler.pack(mapOf("a" to "b")).joinToString("") { "%02x".format(it) })
        assertTrue(RichPresenceHandler.unpack(byteArrayOf(0, 82)).isEmpty())
    }

    @Test
    fun `steam levels come with the account's, and without unknown players`() {
        assertEquals(
            """{"me":305,"levels":[{"steamId":$STRANGER,"level":12}]}""",
            request("/api/steam-levels", """{"ids":[$STRANGER,$SILENT]}""").second,
        )
        // only listed when it was asked for
        assertEquals("""{"me":305,"levels":[{"steamId":$ME,"level":305}]}""", request("/api/steam-levels", """{"ids":[$ME]}""").second)
        profiles.known = emptyMap()
        assertEquals("""{"me":null,"levels":[]}""", request("/api/steam-levels", """{"ids":[]}""").second)
        assertEquals(listOf("levels [$STRANGER, $SILENT, $ME]", "levels [$ME]", "levels [$ME]"), profiles.log)
        listOf("""{"ids":[5]}""", "{}").forEach { assertEquals(it, 400, request("/api/steam-levels", it).first) }
    }

    @Test
    fun `nicknames are the ones that were set`() {
        assertEquals("""{"nicknames":[{"steamId":$STRANGER,"nickname":"Häschen"}]}""", request("/api/nicknames").second)
    }

    @Test
    fun `global stats have a total and every day since today`() {
        val stats = json(request("/api/apps/$APP/global-stats?days=3"))
        assertEquals(1, stats.result())
        assertEquals(
            listOf(
                """{"name":"Wins","type":1,"total":"260818144538","days":["7","0","5"]}""",
                """{"name":"Distance","type":2,"total":"${2.5.toRawBits()}","days":["0","0","${(-0.5).toRawBits()}"]}""",
            ),
            stats.getValue("stats").jsonArray.map { it.toString() },
        )
        assertEquals(listOf("global 3", "stats $ME"), userStats.log)
    }

    @Test
    fun `global stats without any or with an error don't need the schema`() {
        userStats.globalDays = mapOf(0 to emptyMap(), 20819 to emptyMap())
        assertEquals("""{"result":1,"stats":[]}""", request("/api/apps/$APP/global-stats").second)
        userStats.globalResult = 2
        assertEquals("""{"result":2,"stats":[]}""", request("/api/apps/$APP/global-stats?days=1000").second)
        assertEquals(listOf("global 0", "global 60"), userStats.log)
        assertEquals(400, request("/api/apps/$APP/global-stats?days=x").first)
        assertEquals(404, request("/api/apps/480/global-stats").first)
    }

    @Test
    fun `achievement percentages are steam's`() {
        assertEquals(
            """{"achievements":[{"name":"FIRST","percent":58.7},{"name":"LAST","percent":0.0}]}""",
            request("/api/apps/$APP/achievement-percentages").second,
        )
    }

    @Test
    fun `workshop searches have the game's filters`() {
        val found = json(
            request(
                "/api/apps/$APP/workshop/query",
                """{"kind":"all","queryType":12,"fileType":17,"creatorAppId":$APP,"consumerAppId":0,"cursor":"*","searchText":"höhle","matchAnyTag":true,
                    "requiredTags":["a","b"],"excludedTags":["c"],"tagGroups":[["d","e"]],"requiredKvTags":[{"key":"k","value":"v"}],"trendDays":7,
                    "createdFrom":5,"createdTo":6,"longDescription":true,"children":true}""",
            ),
        )
        assertEquals(listOf("1", "109", "next"), listOf("result", "total", "nextCursor").map { found.text(it) })
        val asked = workshop.searches.single()
        assertEquals(listOf(12, 17, APP, APP, 50, 7), listOf(asked.queryType, asked.filetype, asked.creatorAppid, asked.appid, asked.numperpage, asked.days))
        assertEquals("* höhle", "${asked.cursor} ${asked.searchText}")
        assertEquals(listOf("a", "b") to listOf("c"), asked.requiredtagsList.toList() to asked.excludedtagsList.toList())
        assertEquals(listOf("d", "e"), asked.taggroupsList.single().tagsList.toList())
        assertEquals("k v", asked.requiredKvTagsList.single().let { "${it.key} ${it.value}" })
        assertEquals(5 to 6, asked.dateRangeCreated.timestampStart to asked.dateRangeCreated.timestampEnd)
        assertEquals(
            listOf(false, false, true, false, false),
            listOf(asked.matchAllTags, asked.returnShortDescription, asked.returnChildren, asked.hasDateRangeUpdated(), asked.hasPage()),
        )
    }

    @Test
    fun `workshop items keep everything`() {
        val item = json(request("/api/apps/$APP/workshop/query", """{"kind":"details","ids":[498624231]}""")).getValue("items").jsonArray.single().jsonObject
        assertEquals(listOf(498624231L), workshop.detailCalls.single().publishedfileidsList.toList())
        assertEquals("$HANDLE", item.text("file"))
        assertEquals("0", item.text("previewFile"))
        assertEquals(listOf("5000000000", "Höhle", "short", "7", "3", "0.5"), listOf("fileSize", "title", "description", "added", "votesUp", "score").map { item.text(it) })
        assertEquals("""[{"tag":"Contest","name":"Contest"},{"tag":"b","name":"B!"}]""", item.getValue("tags").toString())
        assertEquals("[1,2]", item.getValue("children").toString())
        assertEquals("""[{"url":"abc","fileName":"","type":1}]""", item.getValue("previews").toString())
        assertEquals("[0,0,0,9,0,0,0,0,0,0,0,0,0]", item.getValue("stats").toString())
    }

    @Test
    fun `workshop lists are the account's or another player's`() {
        val path = "/api/apps/$APP/workshop/query"
        request(path, """{"kind":"user","user":"me","list":"mysubscriptions","sort":"subscriptiondate","fileType":4294967295,"page":2}""")
        request(path, """{"kind":"user","user":"$STRANGER"}""")
        val (mine, other) = workshop.lists
        assertEquals("$ME mysubscriptions subscriptiondate -1 2", "${mine.steamid} ${mine.type} ${mine.sortmethod} ${mine.filetype} ${mine.page}")
        assertEquals("$STRANGER myfiles creationorder 0 1", "${other.steamid} ${other.type} ${other.sortmethod} ${other.filetype} ${other.page}")
        listOf("""{"kind":"user","user":"5"}""", """{"kind":"details","ids":[]}""", """{"kind":"x"}""", "{}").forEach { assertEquals(it, 400, request(path, it).first) }
        assertEquals(404, request("/api/apps/480/workshop/query", """{"kind":"all"}""").first)
    }

    @Test
    fun `workshop votes`() {
        assertEquals("""{"up":true,"down":false}""", request("/api/workshop/5/vote").second)
        assertEquals("""{"up":false,"down":false}""", request("/api/workshop/6/vote").second)
        assertEquals(400, request("/api/workshop/x/vote").first)
    }

    private val item = "/api/apps/$APP/workshop/498624231"

    private fun installed(state: String): JsonObject {
        repeat(200) {
            val now = json(request("$item/install"))
            if (now.text("state") == state) return now
            Thread.sleep(10)
        }
        throw AssertionError("never $state, it's ${request("$item/install").second}")
    }

    @Test
    fun `subscribing ticks and installs a mod`() {
        assertEquals("""{"state":"none"}""", request("$item/install").second)
        assertEquals("""{"result":1}""", request("$item/subscribe", "{}").second)
        assertEquals(setOf(498624231L) to emptySet<Long>(), mods.ticked.toSet() to mods.later.toSet())
        installed("working").let { assertTrue("$it", it.text("total") in listOf("0", "5000000000")) }
        mods.finish.complete(true)
        val done = installed("installed")
        assertEquals(
            listOf("C:\\mods\\498624231", "Höhle", "12", "a.xml", "5", "$HANDLE"),
            listOf("path", "title", "size", "fileName", "fileSize", "manifest").map { done.text(it) },
        )

        assertEquals("""{"result":1}""", request("$item/unsubscribe", "{}").second)
        assertEquals(emptySet<Long>() to setOf(498624231L), mods.ticked.toSet() to mods.later.toSet())
        assertEquals("""{"state":"none"}""", request("$item/install").second)
        assertEquals(listOf("subscribed $APP 498624231 true", "subscribed $APP 498624231 false"), workshop.log.toList())
        assertTrue(!mods.removed.isDone)
        SteamRelayServer.stop()
        assertEquals(setOf(498624231L), mods.removed.get(15, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `a download without subscribing is only for this game session`() {
        assertEquals("""{"result":1}""", request("$item/download", "{}").second)
        assertEquals(emptySet<Long>() to setOf(498624231L), mods.ticked.toSet() to mods.later.toSet())
        mods.finish.complete(false)
        installed("failed")
        assertTrue("$workshop", workshop.log.isEmpty())
    }

    @Test
    fun `a stopped game doesn't wait for a download`() {
        request("$item/subscribe", "{}")
        installed("working")
        SteamRelayServer.stop()
        assertEquals(emptySet<Long>(), mods.removed.get(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(setOf(498624231L), mods.ticked.toSet())
    }

    @Test
    fun `nothing changes here when steam refuses`() {
        workshop.changeResult = 15
        assertEquals("""{"result":15}""", request("$item/subscribe", "{}").second)
        assertEquals("""{"state":"none"}""", request("$item/install").second)
        mods.ticked += 498624231L
        assertEquals("""{"result":15}""", request("$item/unsubscribe", "{}").second)
        assertEquals(setOf(498624231L) to emptySet<Long>(), mods.ticked.toSet() to mods.later.toSet())
        assertEquals(404, request("/api/apps/480/workshop/498624231/subscribe", "{}").first)
    }

    private fun asked() = runBlocking { (keyboard!!.poll() as app.gamenative.service.SteamHostKeyboardPoll.State).request }

    @Test
    fun `a game asks for a text and gets it`() {
        val id = json(request("/api/keyboard", """{"kind":"text","inputMode":1,"lineMode":1,"maxChars":4294967295,"description":"Name?","existingText":"Jörg 🌙"}""")).text("id")
        val prompt = asked() as app.gamenative.service.SteamHostKeyboardRequest.Modal
        assertEquals("$id true true ${Int.MAX_VALUE} Name? Jörg 🌙", prompt.run { "$seq $isPassword $isMultiLine $maxChars $description $existingText" })
        assertEquals("""{"state":"open"}""", request("/api/keyboard/$id").second)
        runBlocking { keyboard!!.submitText(prompt.seq, "geheim \"ü\"") }
        assertEquals("geheim \"ü\"", json(request("/api/keyboard/$id")).text("text"))
        assertTrue(asked() is app.gamenative.service.SteamHostKeyboardRequest.Idle)
        runBlocking { keyboard!!.close(prompt.seq) } // too late
        assertEquals("submitted", json(request("/api/keyboard/$id")).text("state"))
        assertTrue(logFile.readText(), "geheim" !in logFile.readText() && "Jörg" !in logFile.readText())
    }

    @Test
    fun `keyboards are closed by the player, the game or a newer one`() {
        fun open() = json(request("/api/keyboard", """{"kind":"keyboard","mode":3,"x":-1,"y":2,"width":30,"height":4}""")).text("id").toLong()
        fun state(id: Long) = json(request("/api/keyboard/$id")).text("state")
        val first = open()
        assertEquals(app.gamenative.service.SteamHostKeyboardRequest.Floating(first, 3, -1, 2, 30, 4), asked())
        val second = open()
        assertEquals(listOf("closed", "open"), listOf(first, second).map { state(it) })
        request("/api/keyboard/$first/dismiss", "{}") // not that one anymore
        assertEquals("open", state(second))
        runBlocking { keyboard!!.close(second) }
        assertEquals("closed", state(second))
        val third = open()
        request("/api/keyboard/$third/dismiss", "{}")
        assertEquals("closed", state(third))
        assertEquals(app.gamenative.service.SteamHostKeyboardRequest.Idle(third), asked())
        listOf("{}", """{"kind":"x"}""").forEach { assertEquals(it, 400, request("/api/keyboard", it).first) }
    }

    @Test
    fun `without a keyboard nobody is asked`() {
        assertEquals("1", session.env()["GBE_CLASSIC_HUB_BIG_PICTURE"])
        keyboard = null
        start()
        assertEquals(null, session.env()["GBE_CLASSIC_HUB_BIG_PICTURE"])
        assertTrue("keyboard" !in request("/api/capabilities").second)
        assertEquals(404, request("/api/keyboard", """{"kind":"keyboard"}""").first)
    }

    @Test
    fun `voting and favorites`() {
        assertEquals("""{"result":1}""", request("/api/workshop/5/vote", """{"up":false}""").second)
        assertEquals("""{"result":1}""", request("$item/favorite", """{"add":true}""").second)
        assertEquals(listOf("vote 5 false", "favorite $APP 498624231 true"), workshop.log.toList())
        listOf("{}", """{"up":"x"}""").forEach { assertEquals(it, 400, request("/api/workshop/5/vote", it).first) }
        assertEquals(400, request("$item/favorite", "{}").first)
    }

    @Test
    fun `shared files come by their handle`() {
        assertEquals("""{"result":1,"appId":$APP,"owner":$STRANGER,"fileName":"a.xml","size":5}""", request("/api/ugc/$HANDLE").second)
        assertEquals(listOf<Byte>(1, 2, 3, -1, 0), bytes("/api/ugc/$HANDLE/file"))
        // steam is only asked about a file once
        assertEquals(listOf("file $HANDLE", "download http://x/y"), workshop.log)
        assertEquals("""{"result":9,"appId":0,"owner":0,"fileName":"","size":0}""", request("/api/ugc/123").second)
        assertEquals(404, request("/api/ugc/123/file").first)
    }

    @Test
    fun `a shared file that breaks off is never a whole one`() {
        workshop.brokenDownload = true
        val got = runCatching { bytes("/api/ugc/$HANDLE/file") }.getOrNull()
        assertTrue("$got", got == null || got.size < 5)
        assertEquals(200, request("/api/capabilities").first)
    }

    private fun bytes(path: String): List<Byte> {
        val connection = URL(session.url + path).openConnection() as HttpURLConnection
        connection.setRequestProperty("X-Hub-Key", session.key)
        return connection.inputStream.use { it.readBytes() }.toList()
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
        assertNull(SteamRelayServer.start(480, SteamWorkshopRelay(workshop, mods), SteamInventoryRelay(steam), cancelled = { true }))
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
        const val ME = 76561198000000013L
        const val STRANGER = 76561198000000014L
        const val SILENT = 76561198000000015L
        const val TICKETS = "/api/apps/$APP"
        const val INVENTORY = "/api/apps/$APP/inventory"
        const val SHARDS = 282202064293950690uL
        const val HANDLE = 14978044205725123072uL // doesn't fit in a signed number
    }
}
