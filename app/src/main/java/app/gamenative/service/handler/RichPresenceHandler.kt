package app.gamenative.service.handler

import com.google.protobuf.ByteString
import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.base.IPacketMsg
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientRichPresenceInfo
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientRichPresenceRequest
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientRichPresenceUpload
import `in`.dragonbra.javasteam.steam.handlers.ClientMsgHandler
import `in`.dragonbra.javasteam.types.KeyValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Rich presence: the handful of strings a game sets so friends can see what its player is doing. Steam only keeps them
 * while it knows that the game is being played. JavaSteam has the messages but no handler for them.
 */
class RichPresenceHandler : ClientMsgHandler() {

    private val pending = ConcurrentHashMap<Long, CompletableDeferred<IPacketMsg>>()

    override fun handleMsg(packetMsg: IPacketMsg) {
        if (packetMsg.msgType == EMsg.ClientRichPresenceInfo) pending.remove(packetMsg.targetJobID)?.complete(packetMsg)
    }

    /** Replaces everything the account has set in this game. Steam doesn't answer it. */
    fun upload(appId: Int, values: Map<String, String>) {
        client.send(
            ClientMsgProtobuf<CMsgClientRichPresenceUpload.Builder>(
                CMsgClientRichPresenceUpload::class.java,
                EMsg.ClientRichPresenceUpload,
            ).apply {
                protoHeader.routingAppid = appId
                body.richPresenceKv = ByteString.copyFrom(pack(values))
            },
        )
    }

    /** What these players have set in this game, without the ones Steam has nothing for. Null if it doesn't answer in time. */
    suspend fun get(appId: Int, steamIds: List<Long>, timeoutMs: Long): Map<Long, Map<String, String>>? {
        val msg = ClientMsgProtobuf<CMsgClientRichPresenceRequest.Builder>(
            CMsgClientRichPresenceRequest::class.java,
            EMsg.ClientRichPresenceRequest,
        ).apply {
            protoHeader.routingAppid = appId
            steamIds.forEach { body.addSteamidRequest(it) }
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
        val info = ClientMsgProtobuf<CMsgClientRichPresenceInfo.Builder>(CMsgClientRichPresenceInfo::class.java, packet).body
        return info.richPresenceList
            .associate { player ->
                // Steam has two ways to send them
                player.steamidUser to unpack(player.richPresenceKv.toByteArray()) + player.richPresenseList.associate { it.key to it.value }
            }
            .filterValues { it.isNotEmpty() }
    }

    companion object {
        /** They travel as binary key values. */
        fun pack(values: Map<String, String>): ByteArray {
            val root = KeyValue("RP")
            values.forEach { (key, value) -> root.children.add(KeyValue(key, value)) }
            return ByteArrayOutputStream().also { root.saveToStream(it, true) }.toByteArray()
        }

        fun unpack(packed: ByteArray): Map<String, String> {
            if (packed.isEmpty()) return emptyMap()
            val root = KeyValue()
            try {
                if (!root.tryReadAsBinary(ByteArrayInputStream(packed))) return emptyMap()
            } catch (_: IOException) { // cut off
                return emptyMap()
            }
            return root.children.mapNotNull { entry -> entry.name?.let { name -> entry.value?.let { name to it } } }.toMap()
        }
    }
}
