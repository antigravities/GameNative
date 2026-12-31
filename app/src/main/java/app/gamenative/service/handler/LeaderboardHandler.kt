package app.gamenative.service.handler

import com.google.protobuf.ByteString
import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.base.IPacketMsg
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverLbs.CMsgClientLBSFindOrCreateLB
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverLbs.CMsgClientLBSFindOrCreateLBResponse
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverLbs.CMsgClientLBSGetLBEntries
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverLbs.CMsgClientLBSGetLBEntriesResponse
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverLbs.CMsgClientLBSSetScore
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverLbs.CMsgClientLBSSetScoreResponse
import `in`.dragonbra.javasteam.steam.handlers.ClientMsgHandler
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Leaderboard messages. JavaSteam's SteamUserStats can't upload scores or ask for certain users' rows, and it loses the
 * last number of a row's details.
 *
 * Calls return null when Steam doesn't answer in time.
 */
class LeaderboardHandler : ClientMsgHandler() {

    private val pending = ConcurrentHashMap<Long, CompletableDeferred<IPacketMsg>>()

    override fun handleMsg(packetMsg: IPacketMsg) {
        when (packetMsg.msgType) {
            EMsg.ClientLBSFindOrCreateLBResponse,
            EMsg.ClientLBSGetLBEntriesResponse,
            EMsg.ClientLBSSetScoreResponse,
            -> pending.remove(packetMsg.targetJobID)?.complete(packetMsg)
            else -> Unit
        }
    }

    private suspend fun request(msg: ClientMsgProtobuf<*>, timeoutMs: Long): IPacketMsg? {
        val job = client.getNextJobID()
        msg.sourceJobID = job
        val answer = CompletableDeferred<IPacketMsg>()
        pending[job.value] = answer
        return try {
            client.send(msg)
            withTimeoutOrNull(timeoutMs) { answer.await() }
        } finally {
            pending.remove(job.value)
        }
    }

    /** [sortMethod] and [displayType] are only used for a leaderboard this creates. */
    suspend fun find(
        appId: Int,
        name: String,
        create: Boolean,
        sortMethod: Int,
        displayType: Int,
        timeoutMs: Long,
    ): CMsgClientLBSFindOrCreateLBResponse? {
        val msg = ClientMsgProtobuf<CMsgClientLBSFindOrCreateLB.Builder>(
            CMsgClientLBSFindOrCreateLB::class.java,
            EMsg.ClientLBSFindOrCreateLB,
        ).apply {
            protoHeader.routingAppid = appId // Steam doesn't answer without it
            body.appId = appId
            body.leaderboardName = name
            body.createIfNotFound = create
            if (create) {
                body.leaderboardSortMethod = sortMethod
                body.leaderboardDisplayType = displayType
            }
        }
        val answer = request(msg, timeoutMs) ?: return null
        return ClientMsgProtobuf<CMsgClientLBSFindOrCreateLBResponse.Builder>(
            CMsgClientLBSFindOrCreateLBResponse::class.java,
            answer,
        ).body.build()
    }

    /** [kind] is an ELeaderboardDataRequest. [users] is only for the one that asks for certain users. */
    suspend fun entries(
        appId: Int,
        leaderboardId: Int,
        kind: Int,
        start: Int,
        end: Int,
        users: List<Long>,
        timeoutMs: Long,
    ): CMsgClientLBSGetLBEntriesResponse? {
        val msg = ClientMsgProtobuf<CMsgClientLBSGetLBEntries.Builder>(
            CMsgClientLBSGetLBEntries::class.java,
            EMsg.ClientLBSGetLBEntries,
        ).apply {
            body.appId = appId
            body.leaderboardId = leaderboardId
            body.leaderboardDataRequest = kind
            body.rangeStart = start
            body.rangeEnd = end
            users.forEach { body.addSteamids(it) }
        }
        val answer = request(msg, timeoutMs) ?: return null
        return ClientMsgProtobuf<CMsgClientLBSGetLBEntriesResponse.Builder>(
            CMsgClientLBSGetLBEntriesResponse::class.java,
            answer,
        ).body.build()
    }

    /** [method] is an ELeaderboardUploadScoreMethod. */
    suspend fun setScore(
        appId: Int,
        leaderboardId: Int,
        method: Int,
        score: Int,
        details: List<Int>,
        timeoutMs: Long,
    ): CMsgClientLBSSetScoreResponse? {
        val msg = ClientMsgProtobuf<CMsgClientLBSSetScore.Builder>(
            CMsgClientLBSSetScore::class.java,
            EMsg.ClientLBSSetScore,
        ).apply {
            body.appId = appId
            body.leaderboardId = leaderboardId
            body.score = score
            body.uploadScoreMethod = method
            body.details = packDetails(details)
        }
        val answer = request(msg, timeoutMs) ?: return null
        return ClientMsgProtobuf<CMsgClientLBSSetScoreResponse.Builder>(
            CMsgClientLBSSetScoreResponse::class.java,
            answer,
        ).body.build()
    }

    companion object {
        /** A score's details travel as little-endian ints. */
        fun packDetails(details: List<Int>): ByteString {
            val buffer = ByteBuffer.allocate(details.size * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            details.forEach { buffer.putInt(it) }
            return ByteString.copyFrom(buffer.array())
        }

        fun unpackDetails(details: ByteString): List<Int> {
            val buffer = ByteBuffer.wrap(details.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            return List(buffer.remaining() / Int.SIZE_BYTES) { buffer.getInt() }
        }
    }
}
