package io.highloadguard.ton.highload

import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.QueryId
import io.highloadguard.ton.BatchMessageBuilder
import io.highloadguard.ton.SignedBatchMessage
import io.highloadguard.ton.cell.BocDeserializer
import io.highloadguard.ton.cell.BocSerializer
import io.highloadguard.ton.cell.Cell
import io.highloadguard.ton.cell.CellBuilder
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import java.math.BigInteger

class HighloadV3MessageBuilder(
    private val keyPair: Ed25519KeyPair,
    private val config: HighloadV3Config = HighloadV3Config(),
) : BatchMessageBuilder {

    override fun buildSignedBatch(
        walletAddress: String,
        queryId: QueryId,
        validUntilSeconds: Long,
        items: List<PayoutItem>,
        jettonWalletAddresses: Map<String, String>,
    ): SignedBatchMessage {
        require(items.isNotEmpty()) { "batch items must not be empty" }
        require(items.size <= 254) { "1-level highload v3 out_list supports up to 254 actions, got ${items.size}" }

        val walletAddr = TonAddress.parse(walletAddress)
        val outListCell = buildOutList(walletAddr, queryId, items, jettonWalletAddresses)

        // internal_transfer#ae42e5a4 query_id:uint64 actions:^OutList
        val internalBody = CellBuilder()
            .storeUInt(OP_INTERNAL_TRANSFER, 32)
            .storeUInt(queryId.rawValue.toLong(), 64)
            .storeRef(outListCell)
            .build()

        val selfInternalMsg = buildInternalMessage(
            destination = walletAddr,
            amountNano = BigInteger.valueOf(config.internalMessageValueNano),
            bounce = false,
            body = internalBody,
        )

        val outerSendMode = if (config.internalMessageValueNano > 0L) {
            config.defaultSendMode
        } else {
            HighloadV3Config.SEND_MODE_CARRY_ALL_REMAINING_BALANCE
        }

        val createdAt = maxOf(0L, validUntilSeconds - config.timeoutSeconds)

        // highload-v3 msg_inner: subwallet_id:uint32 message_to_send:^Cell send_mode:uint8
        // shift:uint13 bit_number:uint10 created_at:uint64 timeout:uint22
        val msgInner = CellBuilder()
            .storeUInt(config.subwalletId, 32)
            .storeRef(selfInternalMsg)
            .storeUInt(outerSendMode.toLong(), 8)
            .storeUInt(queryId.shift.toLong(), QueryId.SHIFT_BITS)
            .storeUInt(queryId.bitNumber.toLong(), QueryId.BIT_WIDTH)
            .storeUInt(createdAt, 64)
            .storeUInt(config.timeoutSeconds, 22)
            .build()

        val signature = keyPair.sign(msgInner.hash())

        val extBody = CellBuilder()
            .storeBytes(signature)
            .storeRef(msgInner)
            .build()

        // ext_in_msg_info$10 src:addr_none$00 dest:MsgAddressInt import_fee:Coins init:0 body:Either(1 ^body)
        val extMsg = CellBuilder()
            .storeUInt(0b10L, 2)
            .storeAddressNone()
            .storeAddress(walletAddr)
            .storeCoins(0L)
            .storeBit(false) // no StateInit
            .storeBit(true)  // body in ref
            .storeRef(extBody)
            .build()

        return SignedBatchMessage(
            queryId = queryId,
            validUntilSeconds = validUntilSeconds,
            bocBase64 = BocSerializer.toBocBase64(extMsg),
            messageHashHex = extMsg.hashHex(),
        )
    }

    private fun buildOutList(
        walletAddr: TonAddress,
        queryId: QueryId,
        items: List<PayoutItem>,
        jettonWalletAddresses: Map<String, String>,
    ): Cell {
        var listCell = Cell.EMPTY
        for ((idx, item) in items.withIndex()) {
            val outMsg = buildItemInternalMessage(walletAddr, queryId, idx, item, jettonWalletAddresses)
            listCell = CellBuilder()
                .storeUInt(ACTION_SEND_MSG, 32)
                .storeUInt(config.defaultSendMode.toLong(), 8)
                .storeRef(listCell)
                .storeRef(outMsg)
                .build()
        }
        return listCell
    }

    private fun buildItemInternalMessage(
        walletAddr: TonAddress,
        queryId: QueryId,
        index: Int,
        item: PayoutItem,
        jettonWalletAddresses: Map<String, String>,
    ): Cell {
        val destAddr = TonAddress.parse(item.destination)
        return when (val asset = item.asset) {
            is Asset.Ton -> {
                val body = buildTonBody(item)
                buildInternalMessage(
                    destination = destAddr,
                    amountNano = item.amountNano,
                    bounce = config.bounceTonTransfers,
                    body = body,
                )
            }
            is Asset.Jetton -> {
                val senderJettonWallet = jettonWalletAddresses[asset.masterAddress]
                    ?: error("missing resolved jetton wallet address for master ${asset.masterAddress}")
                val jwAddr = TonAddress.parse(senderJettonWallet)
                val jettonQueryId = (queryId.rawValue.toLong() shl 8) or (index.toLong() and 0xFFL)
                val body = JettonTransferPayloadBuilder.buildTransferBody(
                    queryId = jettonQueryId,
                    jettonAmount = item.amountNano,
                    destination = destAddr,
                    responseDestination = walletAddr,
                    forwardTonAmount = config.jettonFeeConfig.forwardTonNano,
                    forwardComment = item.comment,
                )
                buildInternalMessage(
                    destination = jwAddr,
                    amountNano = BigInteger.valueOf(config.jettonFeeConfig.attachTonNano),
                    bounce = true,
                    body = body,
                )
            }
        }
    }

    private fun buildTonBody(item: PayoutItem): Cell? {
        val payloadBoc = item.payloadBoc
        if (!payloadBoc.isNullOrBlank()) {
            return BocDeserializer.fromBocBase64(payloadBoc)
        }
        val comment = item.comment
        if (!comment.isNullOrEmpty()) {
            return JettonTransferPayloadBuilder.buildTextCommentCell(comment)
        }
        return null
    }

    private fun buildInternalMessage(
        destination: TonAddress,
        amountNano: BigInteger,
        bounce: Boolean,
        body: Cell?,
    ): Cell {
        // int_msg_info$0 ihr_disabled:1 bounce:Bool bounced:0 src:addr_none dest:Addr value:Coins extra:0
        // ihr_fee:0 fwd_fee:0 created_lt:0 created_at:0 init:0 body:Either
        val b = CellBuilder()
            .storeBit(false)
            .storeBit(true)  // ihr_disabled
            .storeBit(bounce)
            .storeBit(false) // bounced
            .storeAddressNone()
            .storeAddress(destination)
            .storeCoins(amountNano)
            .storeBit(false) // no extra currencies
            .storeCoins(0L)  // ihr_fee
            .storeCoins(0L)  // fwd_fee
            .storeUInt(0L, 64) // created_lt
            .storeUInt(0L, 32) // created_at
            .storeBit(false) // no StateInit

        if (body != null) {
            b.storeBit(true)
            b.storeRef(body)
        } else {
            b.storeBit(false)
        }
        return b.build()
    }

    companion object {
        const val OP_INTERNAL_TRANSFER = 0xae42e5a4L
        const val ACTION_SEND_MSG = 0x0ec3c86dL
    }
}
