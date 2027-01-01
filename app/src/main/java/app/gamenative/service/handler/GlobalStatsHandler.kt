package app.gamenative.service.handler

import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.base.IPacketMsg
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientUGSGetGlobalStats
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientUGSGetGlobalStatsResponse
import `in`.dragonbra.javasteam.steam.handlers.ClientMsgHandler
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** A game's stats added up over all players. JavaSteam has the messages but no handler for them. */
class GlobalStatsHandler : ClientMsgHandler() {

    private val pending = ConcurrentHashMap<Long, CompletableDeferred<IPacketMsg>>()

    override fun handleMsg(packetMsg: IPacketMsg) {
        if (packetMsg.msgType == EMsg.ClientUGSGetGlobalStatsResponse) {
            pending.remove(packetMsg.targetJobID)?.complete(packetMsg)
        }
    }

    /**
     * Day 0 in the answer is all time, the others count up to the current day. A value is 64 raw bits, which are a double
     * unless the stat is a whole number. Null if Steam doesn't answer in time.
     */
    suspend fun get(appId: Int, historyDays: Int, timeoutMs: Long): CMsgClientUGSGetGlobalStatsResponse? {
        val msg = ClientMsgProtobuf<CMsgClientUGSGetGlobalStats.Builder>(
            CMsgClientUGSGetGlobalStats::class.java,
            EMsg.ClientUGSGetGlobalStats,
        ).apply {
            protoHeader.routingAppid = appId
            body.gameid = appId.toLong()
            body.historyDaysRequested = historyDays
        }
        val job = client.getNextJobID()
        msg.sourceJobID = job
        val answer = CompletableDeferred<IPacketMsg>()
        pending[job.value] = answer
        val packet = try {
            client.send(msg)
            withTimeoutOrNull(timeoutMs) { answer.await() }
        } finally {
            pending.remove(job.value)
        } ?: return null
        return ClientMsgProtobuf<CMsgClientUGSGetGlobalStatsResponse.Builder>(
            CMsgClientUGSGetGlobalStatsResponse::class.java,
            packet,
        ).body.build()
    }
}
