package io.highloadguard.ton.highload

import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.ton.cell.BocDeserializer
import io.highloadguard.ton.cell.BocSerializer
import io.highloadguard.ton.cell.CellBuilder
import io.highloadguard.ton.cell.CellSlice
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HighloadV3MessageBuilderTest {

    private val wallet = TonAddress.parse("0:" + "01".repeat(32)).toUserFriendly()
    private val destA = TonAddress.parse("0:" + "aa".repeat(32)).toUserFriendly()
    private val destB = TonAddress.parse("0:" + "bb".repeat(32)).toUserFriendly()
    private val jettonMaster = TonAddress.parse("0:" + "cc".repeat(32)).toUserFriendly()
    private val senderJettonWallet = TonAddress.parse("0:" + "dd".repeat(32)).toUserFriendly()

    @Test
    fun `builds valid CRC32C BOC for mixed TON and Jetton batch`() {
        val kp = Ed25519KeyPair.generate()
        val builder = HighloadV3MessageBuilder(kp)
        val items = listOf(
            PayoutItem(1L, "k1", 1L, destA, 2_500_000_000L, Asset.Ton, "ton payout", null, PayoutStatus.IN_BATCH, 1L),
            PayoutItem(2L, "k2", 1L, destB, 10_000_000L, Asset.Jetton(jettonMaster), "usdt payout", null, PayoutStatus.IN_BATCH, 1L),
        )

        val msg = builder.buildSignedBatch(
            walletAddress = wallet,
            queryId = QueryId(shift = 5, bitNumber = 19),
            validUntilSeconds = 1_750_000_000L,
            items = items,
            jettonWalletAddresses = mapOf(jettonMaster to senderJettonWallet),
        )

        assertTrue(BocSerializer.verifyBocBase64(msg.bocBase64))
        assertEquals(64, msg.messageHashHex.length)

        // different query_id produces distinct message hash and BOC
        val msg2 = builder.buildSignedBatch(
            walletAddress = wallet,
            queryId = QueryId(shift = 5, bitNumber = 20),
            validUntilSeconds = 1_750_000_000L,
            items = items,
            jettonWalletAddresses = mapOf(jettonMaster to senderJettonWallet),
        )
        assertNotEquals(msg.messageHashHex, msg2.messageHashHex)
        assertNotEquals(msg.bocBase64, msg2.bocBase64)
    }

    @Test
    fun `ed25519 sign and verify round-trips`() {
        val kp = Ed25519KeyPair.generate()
        val payload = "highload-v3-guard".toByteArray()
        val sig = kp.sign(payload)
        assertEquals(64, sig.size)
        assertTrue(kp.verify(payload, sig))
    }

    @Test
    fun `deserializes payloadBoc into TON internal message body preserving refs`() {
        val kp = Ed25519KeyPair.generate()
        val builder = HighloadV3MessageBuilder(kp)
        val innerRef = CellBuilder().storeUInt(0x12345678L, 32).build()
        val payloadCell = CellBuilder()
            .storeUInt(0xAABBCCDDL, 32)
            .storeRef(innerRef)
            .build()
        val payloadBoc = BocSerializer.toBocBase64(payloadCell, hasCrc32 = true)

        val item = PayoutItem(1L, "k-payload", 1L, destA, 1_000_000_000L, Asset.Ton, null, payloadBoc, PayoutStatus.IN_BATCH, 1L)
        val msg = builder.buildSignedBatch(
            walletAddress = wallet,
            queryId = QueryId(0, 1),
            validUntilSeconds = 1_750_000_000L,
            items = listOf(item),
            jettonWalletAddresses = emptyMap(),
        )

        // Walk extMsg -> extBody -> msgInner -> selfInternalMsg -> internalBody -> outList -> outMsg -> body
        val extMsg = BocDeserializer.fromBocBase64(msg.bocBase64)
        val extBody = extMsg.refs[0]
        val msgInner = extBody.refs[0]
        val selfInternal = msgInner.refs[0]
        val internalBody = selfInternal.refs[0]
        val outList = internalBody.refs[0]
        val outMsg = outList.refs[1]
        val outBody = outMsg.refs[0]

        assertEquals(payloadCell.hashHex(), outBody.hashHex())
        assertEquals(1, outBody.refs.size)
        assertEquals(0xAABBCCDDL, CellSlice(outBody).loadUInt(32))
        assertEquals(0x12345678L, CellSlice(outBody.refs[0]).loadUInt(32))
    }

    @Test
    fun `attaches gas to self-internal message and falls back to carry-all mode when value is zero`() {
        val kp = Ed25519KeyPair.generate()
        val item = PayoutItem(1L, "k-gas", 1L, destA, 50_000_000L, Asset.Ton, null, null, PayoutStatus.IN_BATCH, 1L)

        // Default config: positive self-internal value + defaultSendMode
        val defaultMsg = HighloadV3MessageBuilder(kp).buildSignedBatch(
            walletAddress = wallet,
            queryId = QueryId(0, 2),
            validUntilSeconds = 1_750_000_000L,
            items = listOf(item),
            jettonWalletAddresses = emptyMap(),
        )
        val defaultInner = BocDeserializer.fromBocBase64(defaultMsg.bocBase64).refs[0].refs[0]
        val defaultInnerSlice = CellSlice(defaultInner)
        assertEquals(HighloadV3Config.DEFAULT_SUBWALLET_ID, defaultInnerSlice.loadUInt(32))
        val defaultSendMode = defaultInnerSlice.loadUInt(8).toInt()
        assertEquals(
            HighloadV3Config.SEND_MODE_PAY_FEES_SEPARATELY or HighloadV3Config.SEND_MODE_IGNORE_ERRORS,
            defaultSendMode,
        )
        val selfInternalSlice = CellSlice(defaultInner.refs[0])
        selfInternalSlice.loadUInt(4) // int_msg_info$0 + ihr_disabled + bounce + bounced
        selfInternalSlice.loadAddress() // src (addr_none)
        selfInternalSlice.loadAddress() // dest (wallet)
        assertEquals(
            java.math.BigInteger.valueOf(HighloadV3Config.DEFAULT_INTERNAL_MESSAGE_VALUE_NANO),
            selfInternalSlice.loadCoins(),
        )

        // Zero self-internal value: automatically uses CARRY_ALL_REMAINING_BALANCE (128)
        val carryAllBuilder = HighloadV3MessageBuilder(
            kp,
            HighloadV3Config(internalMessageValueNano = 0L),
        )
        val carryAllMsg = carryAllBuilder.buildSignedBatch(
            walletAddress = wallet,
            queryId = QueryId(0, 3),
            validUntilSeconds = 1_750_000_000L,
            items = listOf(item),
            jettonWalletAddresses = emptyMap(),
        )
        val carryAllInner = BocDeserializer.fromBocBase64(carryAllMsg.bocBase64).refs[0].refs[0]
        val carryAllSlice = CellSlice(carryAllInner)
        carryAllSlice.loadUInt(32)
        assertEquals(
            HighloadV3Config.SEND_MODE_CARRY_ALL_REMAINING_BALANCE,
            carryAllSlice.loadUInt(8).toInt(),
        )
    }
}
