package app.gamenative.steamrelay

import app.gamenative.service.SteamService
import app.gamenative.utils.Net
import app.gamenative.workshop.WorkshopItem
import app.gamenative.workshop.WorkshopManager
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetFileDetails_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetDetails_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetUserFiles_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetUserVoteSummary_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_QueryFiles_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Subscribe_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Unsubscribe_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Vote_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.PublishedFileDetails
import `in`.dragonbra.javasteam.rpc.service.Cloud
import `in`.dragonbra.javasteam.rpc.service.PublishedFile
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
import `in`.dragonbra.javasteam.types.SteamID
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** [result] is an EResult, [cursor] is where the next page starts for the queries that have one. */
data class WorkshopItems(val result: Int, val total: Int, val cursor: String, val items: List<PublishedFileDetails>)

data class WorkshopVote(val up: Boolean, val down: Boolean)

/** A file someone shared. [result] is an EResult. */
data class SharedFile(val result: Int, val appId: Int, val owner: Long, val name: String, val size: Long, val url: String)

/** The Steam calls behind [SteamWorkshopRelay]. */
interface SteamWorkshopApi {
    /** The account's SteamID64. */
    fun me(): Long
    suspend fun search(request: CPublishedFile_QueryFiles_Request): WorkshopItems
    suspend fun userFiles(request: CPublishedFile_GetUserFiles_Request): WorkshopItems
    suspend fun details(request: CPublishedFile_GetDetails_Request): WorkshopItems

    /** How the account voted. */
    suspend fun vote(itemId: Long): WorkshopVote

    // These change the account. They return Steam's EResult.
    suspend fun setVote(itemId: Long, up: Boolean): Int
    suspend fun setSubscribed(appId: Int, itemId: Long, subscribed: Boolean): Int
    suspend fun setFavorite(appId: Int, itemId: Long, favorite: Boolean): Int

    suspend fun file(handle: Long): SharedFile
    suspend fun download(url: String, to: OutputStream)
}

/**
 * The real workshop: searching it, a player's lists, details and votes, the files that games download by their handle, and
 * subscribing. A mod that a game subscribes to is also ticked in the app and installed right away, like the Steam client does.
 *
 * Queries come in with Steam's numbers for the kinds of queries and files (EPublishedFileQueryType and
 * EPublishedFileInfoMatchingFileType in the Steamworks web API docs), the emulator translates the SDK's.
 */
class SteamWorkshopRelay(private val steam: SteamWorkshopApi, private val mods: WorkshopMods) {

    private val installer = WorkshopInstaller(mods, ::find)

    private val files = ConcurrentHashMap<Long, SharedFile>() // a handle's file never changes

    // a game can want the pictures of a whole page at once
    private val downloads = Semaphore(4)

    suspend fun query(appId: Int, query: JsonObject): WorkshopItems = when (query.text("kind")) {
        "all" -> steam.search(searchRequest(appId, query))
        "user" -> steam.userFiles(userRequest(appId, query))
        "details" -> steam.details(detailsRequest(query))
        else -> throw IllegalArgumentException("no such kind of query")
    }

    suspend fun vote(itemId: Long): WorkshopVote = steam.vote(itemId)

    suspend fun setVote(itemId: Long, up: Boolean): Int = steam.setVote(itemId, up)

    suspend fun setFavorite(appId: Int, itemId: Long, favorite: Boolean): Int = steam.setFavorite(appId, itemId, favorite)

    suspend fun subscribe(appId: Int, itemId: Long): Int = steam.setSubscribed(appId, itemId, true).also {
        if (it != EResult.OK.code()) return@also
        mods.tick(appId, itemId, true)
        mods.removeLater(appId, itemId, false)
        installer.start(appId, itemId)
    }

    /** The files stay until the game is closed, it may still be using them. */
    suspend fun unsubscribe(appId: Int, itemId: Long): Int = steam.setSubscribed(appId, itemId, false).also {
        if (it != EResult.OK.code()) return@also
        installer.cancel(itemId)
        mods.tick(appId, itemId, false)
        mods.removeLater(appId, itemId, true)
    }

    /** Installs an item without subscribing to it. Then it's only there until the game is closed. */
    suspend fun install(appId: Int, itemId: Long) {
        if (!mods.isTicked(appId, itemId)) mods.removeLater(appId, itemId, true)
        installer.start(appId, itemId)
    }

    fun installState(itemId: Long): WorkshopInstall = installer.state(itemId)

    suspend fun close(appId: Int) = installer.close(appId)

    /** Null if there's no such item for this game. */
    private suspend fun find(appId: Int, itemId: Long): WorkshopItem? {
        val found = steam.details(CPublishedFile_GetDetails_Request.newBuilder().addPublishedfileids(itemId).build())
        val item = found.items.firstOrNull { it.publishedfileid == itemId && it.result == EResult.OK.code() } ?: return null
        return with(WorkshopManager) { item.toWorkshopItem(appId) }.takeIf { it.appId == appId }
    }

    suspend fun file(handle: Long): SharedFile = files[handle]
        ?: steam.file(handle).also { if (it.result == EResult.OK.code()) files[handle] = it }

    suspend fun download(file: SharedFile, to: OutputStream) {
        require(file.size <= MAX_FILE) { "file is too big" }
        downloads.withPermit { steam.download(file.url, to) }
    }

    private fun searchRequest(appId: Int, query: JsonObject) = CPublishedFile_QueryFiles_Request.newBuilder().apply {
        queryType = query.int("queryType")
        filetype = query.int("fileType")
        numperpage = PER_PAGE
        creatorAppid = query.int("creatorAppId")
        appid = query.int("consumerAppId").takeIf { it != 0 } ?: appId
        query.text("cursor")?.let { cursor = it } ?: run { page = query.int("page").coerceAtLeast(1) }
        matchAllTags = !query.flag("matchAnyTag")
        days = query.int("trendDays")
        language = query.int("language")
        query.text("searchText")?.takeIf { it.isNotEmpty() }?.let { searchText = it }
        addAllRequiredtags(query.texts("requiredTags"))
        addAllExcludedtags(query.texts("excludedTags"))
        query.list("tagGroups").forEach { group ->
            addTaggroups(CPublishedFile_QueryFiles_Request.TagGroup.newBuilder().addAllTags(group.jsonArray.map { it.jsonPrimitive.content }))
        }
        query.list("requiredKvTags").map { it.jsonObject }.forEach { tag ->
            addRequiredKvTags(CPublishedFile_QueryFiles_Request.KVTag.newBuilder().setKey(tag.text("key").orEmpty()).setValue(tag.text("value").orEmpty()))
        }
        query.range("created")?.let { (from, to) -> dateRangeCreated = dateRange(from, to) }
        query.range("updated")?.let { (from, to) -> dateRangeUpdated = dateRange(from, to) }
        totalonly = query.flag("totalOnly")
        idsOnly = query.flag("onlyIds")
        returnDetails = true
        returnVoteData = true
        returnTags = true
        returnKvTags = query.flag("kvTags")
        returnPreviews = query.flag("previews")
        returnChildren = query.flag("children")
        returnShortDescription = !query.flag("longDescription")
        returnMetadata = query.flag("metadata")
        returnPlaytimeStats = query.int("playtimeDays")
    }.build()

    private fun dateRange(from: Int, to: Int) =
        CPublishedFile_QueryFiles_Request.DateRange.newBuilder().setTimestampStart(from).setTimestampEnd(to).build()

    private fun userRequest(appId: Int, query: JsonObject): CPublishedFile_GetUserFiles_Request {
        val user = query.text("user") ?: "me"
        val id = if (user == "me") steam.me() else user.toULongOrNull()?.toLong()
        require(id != null && SteamID(id).isIndividualAccount) { "not a player's id" }
        return CPublishedFile_GetUserFiles_Request.newBuilder().apply {
            steamid = id
            appid = query.int("consumerAppId").takeIf { it != 0 } ?: appId
            creatorAppid = query.int("creatorAppId")
            page = query.int("page").coerceAtLeast(1)
            numperpage = PER_PAGE
            type = query.text("list") ?: "myfiles"
            sortmethod = query.text("sort") ?: "creationorder"
            filetype = query.int("fileType")
            language = query.int("language")
            query.text("cloudFileName")?.takeIf { it.isNotEmpty() }?.let { matchCloudFilename = it }
            addAllRequiredtags(query.texts("requiredTags"))
            addAllExcludedtags(query.texts("excludedTags"))
            query.list("requiredKvTags").map { it.jsonObject }.forEach { tag ->
                addRequiredKvTags(CPublishedFile_GetUserFiles_Request.KVTag.newBuilder().setKey(tag.text("key").orEmpty()).setValue(tag.text("value").orEmpty()))
            }
            totalonly = query.flag("totalOnly")
            idsOnly = query.flag("onlyIds")
            returnVoteData = true
            returnTags = true
            returnKvTags = query.flag("kvTags")
            returnPreviews = query.flag("previews")
            returnChildren = query.flag("children")
            returnShortDescription = !query.flag("longDescription")
            returnMetadata = query.flag("metadata")
            returnPlaytimeStats = query.int("playtimeDays")
        }.build()
    }

    // No app id: Steam then only finds items of that game, and a game can ask for any.
    private fun detailsRequest(query: JsonObject) = CPublishedFile_GetDetails_Request.newBuilder().apply {
        val ids = query.list("ids").map { it.jsonPrimitive.content.toULong().toLong() }
        require(ids.size in 1..MAX_DETAILS) { "no list of items" }
        addAllPublishedfileids(ids)
        language = query.int("language")
        includetags = true
        includevotes = true
        includekvtags = query.flag("kvTags")
        includeadditionalpreviews = query.flag("previews")
        includechildren = query.flag("children")
        shortDescription = !query.flag("longDescription")
        includemetadata = query.flag("metadata")
        returnPlaytimeStats = query.int("playtimeDays")
    }.build()

    private fun JsonObject.text(name: String): String? = get(name)?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

    private fun JsonObject.flag(name: String): Boolean = get(name)?.jsonPrimitive?.booleanOrNull == true

    /** Steam's fields are unsigned, and "every kind of file" is the highest number. */
    private fun JsonObject.int(name: String): Int = get(name)?.jsonPrimitive?.longOrNull?.toInt() ?: 0

    private fun JsonObject.list(name: String): List<JsonElement> =
        get(name)?.takeIf { it !is JsonNull }?.jsonArray.orEmpty()

    private fun JsonObject.texts(name: String): List<String> = list(name).map { it.jsonPrimitive.content }

    private fun JsonObject.range(name: String): Pair<Int, Int>? =
        (int("${name}From") to int("${name}To")).takeIf { it.first != 0 || it.second != 0 }

    companion object {
        private const val PER_PAGE = 50 // kNumUGCResultsPerPage
        private const val MAX_DETAILS = 1000
        private const val MAX_FILE = 200_000_000L // the emulator keeps a file in memory

        /** How the emulator gets items. Handles are strings because they don't fit in a JSON number. */
        fun json(items: List<PublishedFileDetails>): JsonArray = buildJsonArray { items.forEach { add(json(it)) } }

        private fun json(item: PublishedFileDetails) = buildJsonObject {
            put("id", item.publishedfileid)
            put("result", item.result)
            put("owner", item.creator)
            put("creatorAppId", item.creatorAppid.toUInt().toLong())
            put("consumerAppId", item.consumerAppid.toUInt().toLong())
            put("file", item.hcontentFile.toULong().toString())
            put("previewFile", item.hcontentPreview.toULong().toString())
            put("fileName", item.filename)
            put("fileSize", item.fileSize)
            put("previewSize", item.previewFileSize)
            put("previewUrl", item.previewUrl)
            put("url", item.url)
            put("title", item.title)
            put("description", item.fileDescription.ifEmpty { item.shortDescription })
            put("created", item.timeCreated.toUInt().toLong())
            put("updated", item.timeUpdated.toUInt().toLong())
            put("added", item.timeSubscribed.toUInt().toLong())
            put("visibility", item.visibility)
            put("banned", item.banned)
            put("accepted", item.workshopAccepted)
            put("fileType", item.fileType)
            put(
                "tags",
                buildJsonArray {
                    item.tagsList.forEach { tag ->
                        add(
                            buildJsonObject {
                                put("tag", tag.tag)
                                put("name", tag.displayName.ifEmpty { tag.tag })
                            },
                        )
                    }
                },
            )
            put("votesUp", item.voteData.votesUp)
            put("votesDown", item.voteData.votesDown)
            put("score", item.voteData.score)
            put("childCount", item.numChildren)
            put("children", buildJsonArray { item.childrenList.sortedBy { it.sortorder }.forEach { add(it.publishedfileid) } })
            put(
                "kvTags",
                buildJsonArray {
                    item.kvtagsList.forEach { tag ->
                        add(
                            buildJsonObject {
                                put("key", tag.key)
                                put("value", tag.value)
                            },
                        )
                    }
                },
            )
            put("metadata", item.metadata)
            put(
                "previews",
                buildJsonArray {
                    item.previewsList.sortedBy { it.sortorder }.forEach { preview ->
                        add(
                            buildJsonObject {
                                put("url", preview.youtubevideoid.ifEmpty { preview.externalReference.ifEmpty { preview.url } })
                                put("fileName", preview.filename)
                                put("type", preview.previewType)
                            },
                        )
                    }
                },
            )
            put("stats", buildJsonArray { stats(item).forEach { add(it) } })
        }

        /** In the order of EItemStatistic. */
        private fun stats(item: PublishedFileDetails): List<Long> = listOf(
            item.subscriptions.toLong(),
            item.favorited.toLong(),
            item.followers.toLong(),
            item.lifetimeSubscriptions.toLong(),
            item.lifetimeFavorited.toLong(),
            item.lifetimeFollowers.toLong(),
            item.views.toLong(),
            item.numReports.toLong(),
            item.lifetimePlaytime,
            item.lifetimePlaytimeSessions,
            item.numCommentsPublic.toLong(),
            item.playtimeStats.playtimeSeconds,
            item.playtimeStats.numSessions,
        ).map { it.coerceAtLeast(0) }
    }
}

/** Asks Steam over the app's own login. */
class JavaSteamWorkshopApi : SteamWorkshopApi {

    private val http by lazy { Net.http.newBuilder().callTimeout(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS).build() }

    private fun client() = SteamService.instance?.steamClient?.takeIf { SteamService.isLoggedIn }
        ?: throw NoSteamAnswerException("not logged in to Steam")

    private fun service(): PublishedFile {
        val messages = client().getHandler(SteamUnifiedMessages::class.java) ?: throw NoSteamAnswerException("no unified messages")
        return messages.createService(PublishedFile::class.java)
    }

    override fun me(): Long = client().steamID?.convertToUInt64() ?: throw NoSteamAnswerException("not logged in to Steam")

    override suspend fun search(request: CPublishedFile_QueryFiles_Request): WorkshopItems {
        val answer = service().queryFiles(request).answer(TIMEOUT_MS)
        return WorkshopItems(answer.result.code(), answer.body.total, answer.body.nextCursor, answer.body.publishedfiledetailsList)
    }

    override suspend fun userFiles(request: CPublishedFile_GetUserFiles_Request): WorkshopItems {
        val answer = service().getUserFiles(request).answer(TIMEOUT_MS)
        return WorkshopItems(answer.result.code(), answer.body.total, "", answer.body.publishedfiledetailsList)
    }

    override suspend fun details(request: CPublishedFile_GetDetails_Request): WorkshopItems {
        val answer = service().getDetails(request).answer(TIMEOUT_MS)
        val items = answer.body.publishedfiledetailsList
        return WorkshopItems(answer.result.code(), items.size, "", items)
    }

    override suspend fun vote(itemId: Long): WorkshopVote {
        val request = CPublishedFile_GetUserVoteSummary_Request.newBuilder().addPublishedfileids(itemId).build()
        val answer = service().getUserVoteSummary(request).answer(TIMEOUT_MS)
        if (answer.result != EResult.OK) throw SteamErrorException(answer.result.code())
        val vote = answer.body.summariesList.firstOrNull { it.publishedfileid == itemId }
        return WorkshopVote(up = vote?.voteFor == true, down = vote?.voteAgainst == true)
    }

    override suspend fun setVote(itemId: Long, up: Boolean): Int =
        service().vote(CPublishedFile_Vote_Request.newBuilder().setPublishedfileid(itemId).setVoteUp(up).build()).answer(TIMEOUT_MS).result.code()

    override suspend fun setSubscribed(appId: Int, itemId: Long, subscribed: Boolean): Int =
        setInList(LIST_SUBSCRIBED, appId, itemId, subscribed)

    override suspend fun setFavorite(appId: Int, itemId: Long, favorite: Boolean): Int =
        setInList(LIST_FAVORITES, appId, itemId, favorite)

    // notifyClient: Steam on the player's other devices hears about it too
    private suspend fun setInList(list: Int, appId: Int, itemId: Long, add: Boolean): Int = if (add) {
        val request = CPublishedFile_Subscribe_Request.newBuilder()
            .setPublishedfileid(itemId).setListType(list).setAppid(appId).setNotifyClient(true).build()
        service().subscribe(request).answer(TIMEOUT_MS).result.code()
    } else {
        val request = CPublishedFile_Unsubscribe_Request.newBuilder()
            .setPublishedfileid(itemId).setListType(list).setAppid(appId).setNotifyClient(true).build()
        service().unsubscribe(request).answer(TIMEOUT_MS).result.code()
    }

    override suspend fun file(handle: Long): SharedFile {
        // JavaSteam's SteamCloud.requestUGCDetails sends an older message that Steam doesn't answer anymore
        val messages = client().getHandler(SteamUnifiedMessages::class.java) ?: throw NoSteamAnswerException("no unified messages")
        val answer = messages.createService(Cloud::class.java)
            .getFileDetails(CCloud_GetFileDetails_Request.newBuilder().setUgcid(handle).build())
            .answer(TIMEOUT_MS)
        val file = answer.body.details
        // no address means that there's no such file, whatever else it says
        val result = if (answer.result == EResult.OK && file.url.isEmpty()) EResult.FileNotFound else answer.result
        return SharedFile(
            result = result.code(),
            appId = file.appid,
            owner = file.steamidCreator,
            name = file.filename,
            size = file.fileSize.toUInt().toLong(),
            url = file.url,
        )
    }

    override suspend fun download(url: String, to: OutputStream) = withContext(Dispatchers.IO) {
        val secure = url.toHttpUrl().newBuilder().scheme("https").port(443).build()
        try {
            http.newCall(Request.Builder().url(secure).build()).execute().use { response ->
                if (!response.isSuccessful) throw NoSteamAnswerException("download failed with ${response.code}")
                val body = response.body ?: throw NoSteamAnswerException("empty download")
                body.byteStream().use { it.copyTo(to) }
            }
            Unit
        } catch (e: IOException) {
            throw NoSteamAnswerException("download failed: ${e.message}")
        }
    }

    private companion object {
        // EUCMListType
        const val LIST_SUBSCRIBED = 1
        const val LIST_FAVORITES = 2

        const val TIMEOUT_MS = 20_000L // the emulator gives up after 25 s
        const val DOWNLOAD_TIMEOUT_S = 540L // and after 10 minutes on a file
    }
}
