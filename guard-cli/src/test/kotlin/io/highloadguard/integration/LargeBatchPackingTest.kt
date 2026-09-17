package io.highloadguard.integration

import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.QueryId
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.cell.BocSerializer
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.testing.FakeTonTransport
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class LargeBatchPackingTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `packs 100 mixed TON and Jetton payouts into a single valid Highload v3 BOC`() = runTest {
        val wallet = TonAddress.parse("0:" + "05".repeat(32)).toUserFriendly()
        val master = TonAddress.parse("0:" + "06".repeat(32)).toUserFriendly()
        val jw = TonAddress.parse("0:" + "07".repeat(32)).toUserFriendly()
        val kp = Ed25519KeyPair.generate()
        val transport = FakeTonTransport(walletBalanceNano = 500_000_000_000L)
        transport.registerJettonWallet(wallet, master, jw)

        SqliteGuardStore(SqliteConfig(tempDir.resolve("large-batch.db"))).use { store ->
            val engine = HighloadGuardEngine(
                config = HighloadGuardConfig(walletAddress = wallet, maxBatchSize = 100, checkBalanceBeforePack = true),
                store = store,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp),
                addressValidator = TonAddress,
            )
            engine.init()

            for (i in 0 until 100) {
                val hexByte = "%02x".format((i % 200) + 10)
                val recipient = TonAddress.parse("0:" + hexByte.repeat(32)).toUserFriendly()
                val asset = if (i % 2 == 0) Asset.Ton else Asset.Jetton(master)
                engine.enqueue(PayoutRequest("bulk-$i", recipient, 1_000_000L, asset, comment = "b$i"))
            }

            engine.tick()
            val batch = store.findBatch(1L)!!
            assertEquals(BatchState.SENT, batch.state)
            assertEquals(100, store.listItemsByBatch(1L).size)
            assertTrue(BocSerializer.verifyBocBase64(batch.bocBase64!!))

            transport.confirmOnChain(wallet, QueryId(0, 0))
            engine.tick()
            assertEquals(BatchState.CONFIRMED, store.findBatch(1L)!!.state)
            assertEquals(100L, engine.stats().confirmedItems)
        }
    }
}
