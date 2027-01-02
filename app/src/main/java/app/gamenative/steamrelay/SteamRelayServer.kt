package app.gamenative.steamrelay

import `in`.dragonbra.javasteam.enums.EResult
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import timber.log.Timber

/**
 * Lets the Steam emulator inside Wine make some Steam calls on the real account: our gbe_fork build sends them here,
 * and [SteamInventoryRelay], [SteamTicketRelay], [SteamLeaderboardRelay], [SteamFriendsRelay], [SteamUserStatsRelay],
 * [SteamRichPresenceRelay], [SteamProfileRelay] and [SteamWorkshopRelay] ask Steam over the app's login.
 *
 * Runs only while a game that opted in is running, on 127.0.0.1, with a new key for every launch, and only answers for
 * that game. The paths are the same as classic-steam-hub's, so the emulator doesn't need to know which one it talks to.
 */
object SteamRelayServer {
    private const val TAG = "SteamRelay"
    private const val HOST = "127.0.0.1"
    private const val KEY_HEADER = "X-Hub-Key"

    /** What this server can do. The emulator asks once and keeps its normal emulation for everything that isn't listed. */
    private val FEATURES = listOf(
        "inventory", "session-tickets", "webapi-tickets", "encrypted-tickets", "leaderboards", "personas", "friends",
        "user-stats", "current-players", "rich-presence", "steam-levels", "nicknames",
        "achievement-percentages", "global-stats", "workshop", "workshop-votes", "workshop-subscriptions",
    )

    /** What the emulator needs to find the server. */
    data class Session(val url: String, val key: String, val bigPicture: Boolean = false) {
        fun env(): Map<String, String> = buildMap {
            put("GBE_CLASSIC_HUB_URL", url)
            put("GBE_CLASSIC_HUB_KEY", key)
            if (bigPicture) put("GBE_CLASSIC_HUB_BIG_PICTURE", "1")
        }
    }

    private val LOG = AttributeKey<SteamRelayLog>("SteamRelayLog")

    /** What goes back to the emulator, and what the log says about it. [image] or [file] is sent instead of [json] if there is one. */
    private class Answer(val json: String, val summary: String, val image: ByteArray? = null, val file: (suspend (OutputStream) -> Unit)? = null)

    /** Steam answered that there is no such thing. */
    private class NotThereException(message: String) : Exception(message)

    private class Running(
        val appId: Int,
        val server: EmbeddedServer<*, *>,
        val inventory: SteamInventoryRelay,
        val tickets: SteamTicketRelay,
        val richPresence: SteamRichPresenceRelay,
        val workshop: SteamWorkshopRelay,
    )

    private var running: Running? = null // guarded by this object's lock, which is never held while waiting

    /**
     * Starts the server for one game, replacing an earlier one. Null if it couldn't start; the game then runs without it.
     * Waits for the port, so not for the main thread.
     *
     * [cancelled] is the launch's cancel flag. Exiting sets it before calling [stop], so a launch that gets here after
     * its exit doesn't leave a server behind or replace a newer launch's.
     *
     * With a [keyboard] the game can ask the player for text. The emulator then also says that Steam is in Big Picture
     * mode, because many games only ask in that mode.
     */
    fun start(
        appId: Int,
        workshop: SteamWorkshopRelay,
        inventory: SteamInventoryRelay = SteamInventoryRelay(JavaSteamInventoryApi()),
        tickets: SteamTicketRelay = SteamTicketRelay(JavaSteamTicketApi()),
        leaderboards: SteamLeaderboardRelay = SteamLeaderboardRelay(JavaSteamLeaderboardApi()),
        friends: SteamFriendsRelay = SteamFriendsRelay(JavaSteamFriendsApi()),
        userStats: SteamUserStatsRelay = SteamUserStatsRelay(JavaSteamUserStatsApi()),
        richPresence: SteamRichPresenceRelay = SteamRichPresenceRelay(JavaSteamRichPresenceApi()),
        profiles: SteamProfileRelay = SteamProfileRelay(JavaSteamProfileApi()),
        log: SteamRelayLog = SteamRelayLog(null),
        keyboard: RelayKeyboard? = null,
        cancelled: () -> Boolean = { false },
    ): Session? {
        stop(unless = cancelled)
        if (cancelled()) return null

        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val server = embeddedServer(CIO, port = 0, host = HOST) {
            relayModule(appId, key, inventory, tickets, leaderboards, friends, userStats, richPresence, profiles, workshop, keyboard, log)
        }
        val port = try {
            server.start(wait = false)
            runBlocking { withTimeout(5_000) { server.engine.resolvedConnectors().first().port } }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "could not start")
            stopInBackground(server)
            return null
        }

        val published = synchronized(this) {
            if (cancelled()) false else true.also { running = Running(appId, server, inventory, tickets, richPresence, workshop) }
        }
        if (!published) {
            stopInBackground(server)
            return null
        }
        Timber.tag(TAG).i("serving app %d on %s:%d", appId, HOST, port)
        log.begin("Steam Relay for app $appId")
        log.line("waiting for the game")
        return Session("http://$HOST:$port", key, bigPicture = keyboard != null)
    }

    /**
     * Stops the server. Changes that were still waiting never reach Steam, even if the server takes a moment to go away.
     * Does nothing when [unless] says so: a launch passes its cancel flag, because once it's cancelled the server
     * can already be a newer launch's.
     */
    fun stop(unless: () -> Boolean = { false }) {
        val stopped = synchronized(this) {
            if (unless()) null else running.also { running = null }
        } ?: return
        stopped.inventory.close()
        stopInBackground(stopped.server, stopped)
    }

    /** For after Steam was told that [appId] is being played. Does nothing if that game doesn't use the relay. */
    fun resendRichPresence(appId: Int) {
        synchronized(this) { running?.takeIf { it.appId == appId } }?.richPresence?.resend(appId)
    }

    // Stopping waits for open calls, and exiting a game happens on the main thread.
    private fun stopInBackground(server: EmbeddedServer<*, *>, stopped: Running? = null) {
        Thread(
            {
                stopped?.tickets?.close()
                runCatching { server.stop(500, 2_000) }
                stopped?.run { runBlocking { workshop.close(appId) } }
            },
            "steam-relay-stop",
        ).start()
    }

    internal fun Application.relayModule(
        appId: Int,
        key: String,
        inventory: SteamInventoryRelay,
        tickets: SteamTicketRelay,
        leaderboards: SteamLeaderboardRelay,
        friends: SteamFriendsRelay,
        userStats: SteamUserStatsRelay,
        richPresence: SteamRichPresenceRelay,
        profiles: SteamProfileRelay,
        workshop: SteamWorkshopRelay,
        keyboard: RelayKeyboard?,
        log: SteamRelayLog,
    ) {
        val features = if (keyboard == null) FEATURES else FEATURES + "keyboard"
        intercept(ApplicationCallPipeline.Plugins) {
            call.attributes.put(LOG, log)
            val given = call.request.headers[KEY_HEADER].orEmpty()
            if (!MessageDigest.isEqual(given.toByteArray(), key.toByteArray())) {
                call.logCall(HttpStatusCode.Unauthorized, "bad key")
                call.respondError(HttpStatusCode.Unauthorized, "bad key")
                finish()
            }
        }
        routing {
            get("/api/capabilities") {
                call.logCall(HttpStatusCode.OK, features.joinToString())
                call.respondJson(buildJsonObject { putJsonArray("features") { features.forEach { add(it) } } }.toString())
            }
            route("/api/apps/{app}") {
                post("/session-ticket") { call.ticketCall(appId) { tickets.session(appId) } }
                post("/webapi-ticket") {
                    call.ticketCall(appId) { tickets.webApi(appId, call.receiveJson()["identity"]?.jsonPrimitive?.content.orEmpty()) }
                }
                listOf("session-ticket", "webapi-ticket").forEach { kind ->
                    post("/$kind/{id}/cancel") {
                        call.steamCall(appId) {
                            val known = tickets.cancel(call.parameters["id"].orEmpty().toInt())
                            Answer("{}", if (known) "cancelled" else "no such ticket")
                        }
                    }
                }
                post("/encrypted-ticket") {
                    call.steamCall(appId) {
                        val userData = fromHex(call.receiveJson()["userData"]?.jsonPrimitive?.content.orEmpty())
                        val answer = tickets.encrypted(appId, userData)
                        val ticket = answer.ticket ?: ByteArray(0)
                        val json = buildJsonObject {
                            put("result", answer.result)
                            put("ticket", toHex(ticket))
                        }
                        Answer(json.toString(), "result ${answer.result}, ${ticket.size} bytes, for ${userData.size} bytes of game data")
                    }
                }
            }
            route("/api/apps/{app}/leaderboards") {
                post("/find") {
                    call.steamCall(appId) {
                        val body = call.receiveJson()
                        val name = body.getValue("name").jsonPrimitive.content
                        require(name.isNotEmpty()) { "no name" }
                        val create = body["create"]?.jsonPrimitive?.booleanOrNull == true
                        val found = leaderboards.find(appId, name, create, body.int("sortMethod"), body.int("displayType"))
                        val json = buildJsonObject {
                            put("found", found.id != 0)
                            put("id", found.id)
                            put("entryCount", found.entryCount)
                            put("sortMethod", found.sortMethod)
                            put("displayType", found.displayType)
                        }
                        Answer(json.toString(), if (found.id == 0) "no '$name'" else "'$name' is ${found.id}, ${found.entryCount} entries")
                    }
                }
                post("/{id}/entries") {
                    call.steamCall(appId) {
                        val body = call.receiveJson()
                        val users = body["users"]?.takeIf { it !is JsonNull }?.jsonArray.orEmpty().map { it.jsonPrimitive.content.toULong().toLong() }
                        val answer = leaderboards.entries(
                            appId,
                            call.leaderboardId(),
                            body.int("request"),
                            body.int("start"),
                            body.int("end"),
                            users,
                            me = body["me"]?.jsonPrimitive?.booleanOrNull == true,
                        )
                        val me = leaderboards.me()
                        // the names come along, so the emulator doesn't have to ask for them
                        val names = leaderboards.names(answer.rows.map { it.steamId })
                        val json = buildJsonObject {
                            put("entryCount", answer.entryCount)
                            putJsonArray("entries") {
                                answer.rows.forEach { row ->
                                    add(
                                        buildJsonObject {
                                            put("steamId", row.steamId)
                                            put("isMe", row.steamId == me)
                                            put("rank", row.rank)
                                            put("score", row.score)
                                            putJsonArray("details") { row.details.forEach { add(it) } }
                                            names[row.steamId]?.let { put("name", it) }
                                        },
                                    )
                                }
                            }
                        }
                        Answer(json.toString(), "${answer.rows.size} of ${answer.entryCount} entries, ${names.size} names")
                    }
                }
                post("/{id}/score") {
                    call.steamCall(appId) {
                        val body = call.receiveJson()
                        val score = body.getValue("score").jsonPrimitive.int
                        val details = body["details"]?.takeIf { it !is JsonNull }?.jsonArray.orEmpty().map { it.jsonPrimitive.int }
                        val answer = leaderboards.setScore(appId, call.leaderboardId(), body.int("method"), score, details)
                        val json = buildJsonObject {
                            put("success", answer.success)
                            put("scoreChanged", answer.changed)
                            put("rankNew", answer.rankNew)
                            put("rankPrevious", answer.rankPrevious)
                            put("entryCount", answer.entryCount)
                        }
                        val outcome = when {
                            !answer.success -> "refused"
                            answer.changed -> "rank ${answer.rankPrevious} to ${answer.rankNew}"
                            else -> "kept the old score"
                        }
                        Answer(json.toString(), "score $score, $outcome")
                    }
                }
            }
            post("/api/personas") {
                call.steamCall(appId = null) {
                    val ids = call.receiveJson().getValue("ids").jsonArray.map { it.jsonPrimitive.content.toULong().toLong() }
                    val names = leaderboards.names(ids)
                    val json = buildJsonArray {
                        names.forEach { (id, name) ->
                            add(
                                buildJsonObject {
                                    put("steamId", id)
                                    put("name", name)
                                },
                            )
                        }
                    }
                    Answer(json.toString(), "${names.size} of ${ids.size} names")
                }
            }
            get("/api/friends") {
                call.steamCall(appId = null, repeated = true) {
                    val list = friends.friends()
                    val json = buildJsonObject {
                        putJsonArray("friends") {
                            list.forEach { friend ->
                                add(
                                    buildJsonObject {
                                        put("steamId", friend.steamId)
                                        put("name", friend.name)
                                        put("state", friend.state)
                                        put("gameId", friend.gameId.toString()) // doesn't fit in a JSON number
                                        put("avatar", friend.avatar)
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "${list.size} friends")
                }
            }
            get("/api/avatars/{who}") {
                call.steamCall(appId = null) {
                    val image = friends.avatar(call.parameters["who"].orEmpty()) ?: throw NotThereException("no picture")
                    Answer("", "${image.size} bytes", image)
                }
            }
            post("/api/steam-levels") {
                call.steamCall(appId = null) {
                    val ids = call.receiveJson().getValue("ids").jsonArray.map { it.jsonPrimitive.content.toULong().toLong() }
                    val levels = profiles.levels(ids)
                    val json = buildJsonObject {
                        put("me", levels.mine)
                        putJsonArray("levels") {
                            levels.others.forEach { (id, level) ->
                                add(
                                    buildJsonObject {
                                        put("steamId", id)
                                        put("level", level)
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "${levels.others.size} of ${ids.size} levels, the account's is ${levels.mine ?: "missing"}")
                }
            }
            get("/api/nicknames") {
                call.steamCall(appId = null, repeated = true) {
                    val nicknames = profiles.nicknames()
                    val json = buildJsonObject {
                        putJsonArray("nicknames") {
                            nicknames.forEach { (id, nickname) ->
                                add(
                                    buildJsonObject {
                                        put("steamId", id)
                                        put("nickname", nickname)
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "${nicknames.size} nicknames")
                }
            }
            get("/api/apps/{app}/users/{user}/stats") {
                call.steamCall(appId) {
                    val answer = userStats.stats(appId, call.parameters["user"].orEmpty())
                    val json = buildJsonObject {
                        put("result", answer.result)
                        putJsonArray("stats") {
                            answer.stats.forEach { stat ->
                                add(
                                    buildJsonObject {
                                        put("name", stat.name)
                                        put("type", stat.type)
                                        put("raw", stat.raw.toUInt().toLong())
                                    },
                                )
                            }
                        }
                        putJsonArray("achievements") {
                            answer.unlocked.forEach { achievement ->
                                add(
                                    buildJsonObject {
                                        put("name", achievement.name)
                                        put("time", achievement.time.toUInt().toLong())
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "result ${answer.result}, ${answer.stats.size} stats, ${answer.unlocked.size} achievements")
                }
            }
            get("/api/apps/{app}/players") {
                call.steamCall(appId) {
                    val answer = userStats.playerCount(appId)
                    val json = buildJsonObject {
                        put("result", answer.result)
                        put("players", answer.players)
                    }
                    Answer(json.toString(), "result ${answer.result}, ${answer.players} players")
                }
            }
            post("/api/apps/{app}/rich-presence") {
                call.steamCall(appId) {
                    val values = call.receiveJson().getValue("values").jsonObject.mapValues { it.value.jsonPrimitive.content }
                    richPresence.set(appId, values)
                    // no values in the log, they can have the way into a private match
                    Answer("{}", if (values.isEmpty()) "cleared" else "set ${values.keys.joinToString()}")
                }
            }
            post("/api/apps/{app}/rich-presence/friends") {
                call.steamCall(appId, repeated = true) {
                    val ids = call.receiveJson().getValue("ids").jsonArray.map { it.jsonPrimitive.content.toULong().toLong() }
                    val found = richPresence.of(appId, ids)
                    val json = buildJsonObject {
                        putJsonArray("friends") {
                            found.forEach { (id, values) ->
                                add(
                                    buildJsonObject {
                                        put("steamId", id)
                                        put("values", JsonObject(values.mapValues { JsonPrimitive(it.value) }))
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "${found.size} of ${ids.size} have some")
                }
            }
            get("/api/apps/{app}/achievement-percentages") {
                call.steamCall(appId) {
                    val percentages = userStats.achievementPercentages(appId)
                    val json = buildJsonObject {
                        putJsonArray("achievements") {
                            percentages.forEach { (name, percent) ->
                                add(
                                    buildJsonObject {
                                        put("name", name)
                                        put("percent", percent)
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "${percentages.size} achievements")
                }
            }
            get("/api/apps/{app}/global-stats") {
                call.steamCall(appId) {
                    val answer = userStats.globalStats(appId, call.request.queryParameters["days"]?.toInt() ?: 0)
                    val json = buildJsonObject {
                        put("result", answer.result)
                        putJsonArray("stats") {
                            answer.stats.forEach { stat ->
                                add(
                                    buildJsonObject {
                                        put("name", stat.name)
                                        put("type", stat.type)
                                        // strings, they don't fit in a JSON number
                                        put("total", stat.total.toString())
                                        putJsonArray("days") { stat.days.forEach { add(it.toString()) } }
                                    },
                                )
                            }
                        }
                    }
                    Answer(json.toString(), "result ${answer.result}, ${answer.stats.size} stats")
                }
            }
            post("/api/apps/{app}/workshop/query") {
                call.steamCall(appId) {
                    val query = call.receiveJson()
                    val found = workshop.query(appId, query)
                    val json = buildJsonObject {
                        put("result", found.result)
                        put("total", found.total)
                        put("nextCursor", found.cursor)
                        put("items", SteamWorkshopRelay.json(found.items))
                    }
                    val kind = query["kind"]?.jsonPrimitive?.content
                    Answer(json.toString(), "$kind, result ${found.result}, ${found.items.size} of ${found.total} items")
                }
            }
            get("/api/workshop/{item}/vote") {
                call.steamCall(appId = null) {
                    val vote = workshop.vote(call.parameters["item"].orEmpty().toULong().toLong())
                    val json = buildJsonObject {
                        put("up", vote.up)
                        put("down", vote.down)
                    }
                    Answer(json.toString(), if (vote.up) "up" else if (vote.down) "down" else "no vote")
                }
            }
            post("/api/workshop/{item}/vote") {
                call.steamCall(appId = null) {
                    val up = call.receiveJson().flag("up")
                    changed(workshop.setVote(call.item(), up), if (up) "up" else "down")
                }
            }
            route("/api/apps/{app}/workshop/{item}") {
                post("/favorite") {
                    call.steamCall(appId) {
                        val add = call.receiveJson().flag("add")
                        changed(workshop.setFavorite(appId, call.item(), add), if (add) "added" else "removed")
                    }
                }
                post("/subscribe") { call.steamCall(appId) { changed(workshop.subscribe(appId, call.item()), "subscribed") } }
                post("/unsubscribe") { call.steamCall(appId) { changed(workshop.unsubscribe(appId, call.item()), "unsubscribed") } }
                post("/download") {
                    call.steamCall(appId) {
                        workshop.install(appId, call.item())
                        changed(EResult.OK.code(), "started")
                    }
                }
                get("/install") { call.steamCall(appId, repeated = true) { installAnswer(workshop.installState(call.item())) } }
            }
            get("/api/ugc/{handle}") {
                call.steamCall(appId = null) {
                    val file = workshop.file(call.parameters["handle"].orEmpty().toULong().toLong())
                    val json = buildJsonObject {
                        put("result", file.result)
                        put("appId", file.appId)
                        put("owner", file.owner)
                        put("fileName", file.name)
                        put("size", file.size)
                    }
                    Answer(json.toString(), "result ${file.result}, ${file.size} bytes")
                }
            }
            get("/api/ugc/{handle}/file") {
                call.steamCall(appId = null) {
                    val file = workshop.file(call.parameters["handle"].orEmpty().toULong().toLong())
                    if (file.result != EResult.OK.code()) throw NotThereException("Steam said EResult ${file.result}")
                    Answer("", "${file.size} bytes", file = { workshop.download(file, it) })
                }
            }
            if (keyboard != null) {
                post("/api/keyboard") {
                    call.steamCall(appId = null) {
                        val body = call.receiveJson()
                        fun text(name: String) = body[name]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val kind = text("kind")
                        val id = when (kind) {
                            "text" -> keyboard.askForText(
                                body.int("inputMode"),
                                body.int("lineMode"),
                                body["maxChars"]?.jsonPrimitive?.longOrNull ?: 0,
                                text("description"),
                                text("existingText"),
                            )
                            "keyboard" -> keyboard.askForKeyboard(body.int("mode"), body.int("x"), body.int("y"), body.int("width"), body.int("height"))
                            else -> throw IllegalArgumentException("no such kind of keyboard")
                        }
                        Answer(buildJsonObject { put("id", id) }.toString(), "$kind $id")
                    }
                }
                get("/api/keyboard/{id}") {
                    call.steamCall(appId = null, repeated = true) {
                        // no texts in the log, it can be a password
                        when (val state = keyboard.state(call.parameters["id"].orEmpty().toLong())) {
                            RelayKeyboard.State.Open -> Answer("""{"state":"open"}""", "open")
                            RelayKeyboard.State.Closed -> Answer("""{"state":"closed"}""", "closed")
                            is RelayKeyboard.State.Submitted -> Answer(
                                buildJsonObject {
                                    put("state", "submitted")
                                    put("text", state.text)
                                }.toString(),
                                "submitted",
                            )
                        }
                    }
                }
                post("/api/keyboard/{id}/dismiss") {
                    call.steamCall(appId = null) {
                        keyboard.dismiss(call.parameters["id"].orEmpty().toLong())
                        Answer("{}", "the game closed it")
                    }
                }
            }
            route("/api/apps/{app}/inventory") {
                get("/definitions") { call.steamCall(appId) { inventory.definitions(appId).let { Answer(it, "${it.length} characters") } } }
                get("/items") { call.inventoryCall(appId) { inventory.items(appId) } }
                post("/drops/{generator}") {
                    call.inventoryCall(appId) { inventory.claimDrop(appId, call.parameters["generator"].orEmpty().toULong()) }
                }
                post("/exchange") {
                    call.inventoryCall(appId) {
                        val body = call.receiveJson()
                        // Steam makes one item per exchange
                        val output = body.getValue("generate").jsonArray.single().jsonObject
                        require(output.quantity() == 1) { "one item per exchange" }
                        val materials = body.getValue("destroy").jsonArray.map { it.jsonObject.itemUse("itemId") }
                        require(materials.isNotEmpty()) { "nothing to exchange" }
                        inventory.exchange(appId, output.id("itemDef"), materials)
                    }
                }
                post("/consume") { call.inventoryCall(appId) { inventory.consume(appId, call.receiveJson().itemUse("itemId")) } }
                post("/transfer") {
                    call.inventoryCall(appId) {
                        val body = call.receiveJson()
                        val dest = body["dest"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content?.toULong()
                        inventory.transfer(appId, body.itemUse("source"), dest)
                    }
                }
                post("/promo") {
                    call.inventoryCall(appId) {
                        inventory.promo(appId, call.receiveJson().getValue("itemDefs").jsonArray.map { it.jsonPrimitive.content.toULong() })
                    }
                }
            }
        }
    }

    private fun changed(result: Int, what: String) =
        Answer(buildJsonObject { put("result", result) }.toString(), if (result == EResult.OK.code()) what else "result $result")

    private fun installAnswer(install: WorkshopInstall): Answer = when (install) {
        WorkshopInstall.None -> Answer("""{"state":"none"}""", "nothing to install")
        WorkshopInstall.Failed -> Answer("""{"state":"failed"}""", "failed")
        is WorkshopInstall.Working -> Answer(
            buildJsonObject {
                put("state", "working")
                put("done", install.done)
                put("total", install.total)
            }.toString(),
            "working", // the same until it's finished, so the log has it once
        )
        is WorkshopInstall.Installed -> Answer(
            buildJsonObject {
                val item = install.item
                put("state", "installed")
                put("path", item.path)
                put("title", item.title)
                put("size", item.sizeBytes)
                put("fileName", item.fileName)
                put("fileSize", item.fileSizeBytes)
                put("updated", item.timeUpdated)
                put("manifest", item.manifestId.toULong().toString()) // doesn't fit in a JSON number
            }.toString(),
            "installed, ${install.item.sizeBytes} bytes",
        )
    }

    private fun ApplicationCall.item(): Long = parameters["item"].orEmpty().toULong().toLong()

    private fun JsonObject.flag(name: String): Boolean =
        requireNotNull(getValue(name).jsonPrimitive.booleanOrNull) { "$name must be true or false" }

    private suspend fun ApplicationCall.receiveJson(): JsonObject = Json.parseToJsonElement(receiveText()).jsonObject

    private fun ApplicationCall.leaderboardId(): Int = parameters["id"].orEmpty().toInt()

    private fun JsonObject.int(name: String): Int = get(name)?.jsonPrimitive?.intOrNull ?: 0

    private fun JsonObject.id(name: String): ULong = getValue(name).jsonPrimitive.content.toULong()

    private fun JsonObject.quantity(): Int = getValue("quantity").jsonPrimitive.content.toInt()

    private fun JsonObject.itemUse(idName: String): ItemUse {
        require(quantity() > 0) { "quantity must be positive" }
        return ItemUse(id(idName), quantity())
    }

    private fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "not hex" }
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private suspend fun ApplicationCall.ticketCall(appId: Int, block: suspend () -> Pair<Int, ByteArray>) = steamCall(appId) {
        val (id, ticket) = block()
        val json = buildJsonObject {
            put("id", id)
            put("ticket", toHex(ticket))
        }
        Answer(json.toString(), "ticket $id, ${ticket.size} bytes")
    }

    private suspend fun ApplicationCall.inventoryCall(appId: Int, block: suspend () -> InventoryReply) = steamCall(appId) {
        val reply = block()
        val json = buildJsonObject {
            put("result", reply.result)
            put("items", reply.items)
            // strings, item ids don't fit in a JSON number
            putJsonArray("removed") { reply.removed.forEach { add(it.toString()) } }
        }
        Answer(json.toString(), "result ${reply.result}, ${reply.items.size} items, ${reply.removed.size} removed")
    }

    /**
     * 200 = Steam answered. Anything else means there is no answer, which the emulator reports to the game as a failure
     * and never as an empty inventory.
     *
     * [appId] is null for calls that aren't about a game. [repeated] calls are made again and again while the game runs, so
     * they're only logged when something is different from the last time.
     */
    private suspend fun ApplicationCall.steamCall(appId: Int?, repeated: Boolean = false, block: suspend () -> Answer) {
        val started = System.nanoTime()
        fun took() = (System.nanoTime() - started) / 1_000_000
        suspend fun fail(status: HttpStatusCode, message: String?) {
            logCall(status, message ?: "failed", took(), repeated)
            respondError(status, message)
        }
        if (appId != null && parameters["app"] != appId.toString()) return fail(HttpStatusCode.NotFound, "not the running game")
        val answer = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotThereException) {
            return fail(HttpStatusCode.NotFound, e.message)
        } catch (e: NoSteamAnswerException) {
            Timber.tag(TAG).w("%s: %s", request.local.uri, e.message)
            return fail(HttpStatusCode.ServiceUnavailable, e.message)
        } catch (e: IllegalArgumentException) { // malformed request
            return fail(HttpStatusCode.BadRequest, e.message)
        } catch (e: NoSuchElementException) { // a field is missing
            return fail(HttpStatusCode.BadRequest, e.message)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "%s failed", request.local.uri)
            return fail(HttpStatusCode.BadGateway, e.message)
        }
        if (answer.file != null) {
            try {
                respondOutputStream(ContentType.Application.OctetStream) { answer.file.invoke(this) }
                logCall(HttpStatusCode.OK, answer.summary, took())
            } catch (e: NoSteamAnswerException) {
                // it has started already, so this cuts it off. The emulator knows how long it should be.
                logCall(HttpStatusCode.OK, "${answer.summary}, but ${e.message}", took())
                throw e
            }
            return
        }
        logCall(HttpStatusCode.OK, answer.summary, took(), repeated)
        if (answer.image != null) respondBytes(answer.image, ContentType.Image.JPEG) else respondJson(answer.json)
    }

    private fun ApplicationCall.logCall(status: HttpStatusCode, summary: String, tookMs: Long? = null, repeated: Boolean = false) {
        val time = tookMs?.let { " after $it ms" }.orEmpty()
        val call = "${request.local.method.value} ${request.local.uri}"
        val line = "$call -> ${status.value}$time, $summary"
        if (repeated) attributes[LOG].lineIfNew(call, "${status.value} $summary", line) else attributes[LOG].line(line)
    }

    private suspend fun ApplicationCall.respondJson(json: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respondText(json, ContentType.Application.Json, status)

    private suspend fun ApplicationCall.respondError(status: HttpStatusCode, message: String?) =
        respondJson(buildJsonObject { put("error", JsonPrimitive(message ?: "failed")) }.toString(), status)
}
