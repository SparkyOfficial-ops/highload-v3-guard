package io.highloadguard.ton.highload

import io.highloadguard.ton.cell.Cell
import io.highloadguard.ton.cell.CellBuilder
import io.highloadguard.ton.crypto.TonAddress
import java.math.BigInteger
import java.nio.charset.StandardCharsets

object JettonTransferPayloadBuilder {
    const val OP_JETTON_TRANSFER = 0x0f8a7ea5L
    const val OP_TEXT_COMMENT = 0x00000000L

    fun buildTextCommentCell(comment: String): Cell {
        val bytes = comment.toByteArray(StandardCharsets.UTF_8)
        // single cell holds up to 123 bytes after 32-bit opcode; chain refs for longer comments
        return buildCommentChain(bytes, 0, includeOp = true)
    }

    private fun buildCommentChain(bytes: ByteArray, offset: Int, includeOp: Boolean): Cell {
        val builder = CellBuilder()
        if (includeOp) {
            builder.storeUInt(OP_TEXT_COMMENT, 32)
        }
        val maxBytes = builder.remainingBits / 8
        val end = minOf(bytes.size, offset + maxBytes)
        builder.storeBytes(bytes.copyOfRange(offset, end))
        if (end < bytes.size) {
            builder.storeRef(buildCommentChain(bytes, end, includeOp = false))
        }
        return builder.build()
    }

    fun buildTransferBody(
        queryId: Long,
        jettonAmount: Long,
        destination: TonAddress,
        responseDestination: TonAddress,
        forwardTonAmount: Long,
        forwardComment: String? = null,
        customPayload: Cell? = null,
    ): Cell = buildTransferBody(
        queryId = queryId,
        jettonAmount = BigInteger.valueOf(jettonAmount),
        destination = destination,
        responseDestination = responseDestination,
        forwardTonAmount = forwardTonAmount,
        forwardComment = forwardComment,
        customPayload = customPayload,
    )

    fun buildTransferBody(
        queryId: Long,
        jettonAmount: BigInteger,
        destination: TonAddress,
        responseDestination: TonAddress,
        forwardTonAmount: Long,
        forwardComment: String? = null,
        customPayload: Cell? = null,
    ): Cell {
        val b = CellBuilder()
            .storeUInt(OP_JETTON_TRANSFER, 32)
            .storeUInt(queryId, 64)
            .storeCoins(jettonAmount)
            .storeAddress(destination)
            .storeAddress(responseDestination)
            .storeMaybeRef(customPayload)
            .storeCoins(forwardTonAmount)

        if (!forwardComment.isNullOrEmpty()) {
            b.storeBit(true) // Either ^Cell
            b.storeRef(buildTextCommentCell(forwardComment))
        } else {
            b.storeBit(false) // inline empty forward_payload
        }
        return b.build()
    }
}
