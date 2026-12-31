package app.gamenative.steamrelay

import `in`.dragonbra.javasteam.base.PacketClientMsgProtobuf
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_AddItem_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_CombineItemStacks_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_ConsumeItem_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_ConsumePlaytime_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_ExchangeItem_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetEligiblePromoItemDefIDs_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetEligiblePromoItemDefIDs_Response
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetInventory_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetItemDefMeta_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_GetItemDefMeta_Response
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_Response
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesInventorySteamclient.CInventory_SplitItemStack_Request
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.UnifiedService
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.callback.ServiceMethodResponse
import `in`.dragonbra.javasteam.types.AsyncJobSingle

internal typealias InventoryJob = AsyncJobSingle<ServiceMethodResponse<CInventory_Response.Builder>>

/** JavaSteam unified-messages stub for Steam's `Inventory` service, the server side of ISteamInventory. */
class InventoryUnifiedService(
    unifiedMessages: SteamUnifiedMessages,
) : UnifiedService(unifiedMessages) {

    override val serviceName: String = "Inventory"

    fun getInventory(request: CInventory_GetInventory_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.GetInventory#1", request)

    fun consumePlaytime(request: CInventory_ConsumePlaytime_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.ConsumePlaytime#1", request)

    fun exchangeItem(request: CInventory_ExchangeItem_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.ExchangeItem#1", request)

    fun consumeItem(request: CInventory_ConsumeItem_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.ConsumeItem#1", request)

    fun splitItemStack(request: CInventory_SplitItemStack_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.SplitItemStack#1", request)

    fun combineItemStacks(request: CInventory_CombineItemStacks_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.CombineItemStacks#1", request)

    fun addPromoItem(request: CInventory_AddItem_Request): InventoryJob =
        unifiedMessages!!.sendMessage(CInventory_Response.Builder::class.java, "Inventory.AddPromoItem#1", request)

    fun getEligiblePromoItemDefIDs(
        request: CInventory_GetEligiblePromoItemDefIDs_Request,
    ): AsyncJobSingle<ServiceMethodResponse<CInventory_GetEligiblePromoItemDefIDs_Response.Builder>> =
        unifiedMessages!!.sendMessage(
            CInventory_GetEligiblePromoItemDefIDs_Response.Builder::class.java,
            "Inventory.GetEligiblePromoItemDefIDs#1",
            request,
        )

    fun getItemDefMeta(
        request: CInventory_GetItemDefMeta_Request,
    ): AsyncJobSingle<ServiceMethodResponse<CInventory_GetItemDefMeta_Response.Builder>> =
        unifiedMessages!!.sendMessage(
            CInventory_GetItemDefMeta_Response.Builder::class.java,
            "Inventory.GetItemDefMeta#1",
            request,
        )

    override fun handleResponseMsg(methodName: String, packetMsg: PacketClientMsgProtobuf) {
        when (methodName) {
            "GetInventory", "ConsumePlaytime", "ExchangeItem", "ConsumeItem", "SplitItemStack", "CombineItemStacks", "AddPromoItem" ->
                postResponseMsg<CInventory_Response.Builder>(CInventory_Response::class.java, packetMsg)
            "GetEligiblePromoItemDefIDs" ->
                postResponseMsg<CInventory_GetEligiblePromoItemDefIDs_Response.Builder>(
                    CInventory_GetEligiblePromoItemDefIDs_Response::class.java,
                    packetMsg,
                )
            "GetItemDefMeta" ->
                postResponseMsg<CInventory_GetItemDefMeta_Response.Builder>(CInventory_GetItemDefMeta_Response::class.java, packetMsg)
        }
    }

    override fun handleNotificationMsg(methodName: String, packetMsg: PacketClientMsgProtobuf) {
        // Inventory has no notifications we consume.
    }
}
