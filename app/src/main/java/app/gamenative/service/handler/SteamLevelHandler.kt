package app.gamenative.service.handler

import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.base.IPacketMsg
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientFSGetFriendsSteamLevels
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientFSGetFriendsSteamLevelsResponse
import `in`.dragonbra.javasteam.steam.handlers.ClientMsgHandler
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Steam levels of any accounts. JavaSteam has the messages but no handler for them. */
class SteamLevelHandler : ClientMsgHandler() {

    private val pending = ConcurrentHashMap<Long, CompletableDeferred<IPacketMsg>>()

    override fun handleMsg(packetMsg: IPacketMsg) {
        if (packetMsg.msgType == EMsg.ClientFSGetFriendsSteamLevelsResponse) {
            pending.remove(packetMsg.targetJobID)?.complete(packetMsg)
        }
    }

    /** Level by account id, without the ones Steam says nothing about. Null if it doesn't answer in time. */
    suspend fun get(accountIds: List<Int>, timeoutMs: Long): Map<Int, Int>? {
        val msg = ClientMsgProtobuf<CMsgClientFSGetFriendsSteamLevels.Builder>(
            CMsgClientFSGetFriendsSteamLevels::class.java,
            EMsg.ClientFSGetFriendsSteamLevels,
        ).apply { body.addAllAccountids(accountIds) }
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
        return ClientMsgProtobuf<CMsgClientFSGetFriendsSteamLevelsResponse.Builder>(
            CMsgClientFSGetFriendsSteamLevelsResponse::class.java,
            packet,
        ).body.friendsList.associate { it.accountid to it.level }
    }
}
