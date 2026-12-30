package io.highloadguard.ton.highload

import io.highloadguard.ton.cell.CellSlice
import io.highloadguard.ton.crypto.TonAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger

class JettonTransferPayloadTest {

    private val dest = TonAddress.parse("0:" + "aa".repeat(32))
    private val response = TonAddress.parse("0:" + "11".repeat(32))

    @Test
    fun `encodes TEP-74 transfer opcode, amounts, addresses, and forward comment`() {
        val cell = JettonTransferPayloadBuilder.buildTransferBody(
            queryId = 99L,
            jettonAmount = 25_000_000L,
            destination = dest,
            responseDestination = response,
            forwardTonAmount = 1_000_000L,
            forwardComment = "payout #99",
        )

        val slice = CellSlice(cell)
        assertEquals(JettonTransferPayloadBuilder.OP_JETTON_TRANSFER, slice.loadUInt(32))
        assertEquals(99L, slice.loadUInt(64))
        assertEquals(BigInteger.valueOf(25_000_000L), slice.loadCoins())
        assertEquals(dest, slice.loadAddress())
        assertEquals(response, slice.loadAddress())
        assertEquals(false, slice.loadBit()) // custom_payload = null
        assertEquals(BigInteger.valueOf(1_000_000L), slice.loadCoins())
        assertEquals(true, slice.loadBit())  // forward_payload in ref
        val commentCell = slice.loadRef()
        val commentSlice = CellSlice(commentCell)
        assertEquals(0L, commentSlice.loadUInt(32))
    }

    @Test
    fun `chains long utf8 comments across multiple cells`() {
        val longText = "a".repeat(200)
        val cell = JettonTransferPayloadBuilder.buildTextCommentCell(longText)
        assertTrue(cell.refs.size == 1)
        assertTrue(cell.maxDepth >= 1)
    }

    @Test
    fun `supports 18-decimal BigInteger jetton amounts exceeding Long MAX_VALUE`() {
        val hugeAmount = BigInteger("100000000000000000000000000") // 10^26 > Long.MAX_VALUE
        val cell = JettonTransferPayloadBuilder.buildTransferBody(
            queryId = 100L,
            jettonAmount = hugeAmount,
            destination = dest,
            responseDestination = response,
            forwardTonAmount = 1_000_000L,
        )
        val slice = CellSlice(cell)
        assertEquals(JettonTransferPayloadBuilder.OP_JETTON_TRANSFER, slice.loadUInt(32))
        assertEquals(100L, slice.loadUInt(64))
        assertEquals(hugeAmount, slice.loadCoins())
    }
}
