package io.highloadguard.integration

import io.highloadguard.engine.GuardClock
import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3Config
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.testing.FakeTonTransport
import io.highloadguard.ton.testing.SendFault
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

class EngineRecoveryEdgeCasesTest {

    @TempDir
    lateinit var tempDir: Path

    private val wallet = TonAddress.parse("0:" + "19".repeat(32)).toUserFriendly()
    private val dest = TonAddress.parse("0:" + "29".repeat(32)).toUserFriendly()
    private val kp = Ed25519KeyPair.generate()

    @Test
    fun `recover detects stale PACKED batch that already confirmed on-chain while process was down`() = runTest {
        val db = tempDir.resolve("stale-packed.db")
        val now = AtomicLong(1_765_000_000_000L)
        val clock = GuardClock { now.get() }
        val transport = FakeTonTransport()

        val cfg = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = 1,
            messageTtlSeconds = 60L,
            gracePeriodSeconds = 30L,
            contractTimeoutSeconds = 300L,
        )

        SqliteGuardStore(SqliteConfig(db)).use { store1 ->
            val e1 = HighloadGuardEngine(
                config = cfg,
                store = store1,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
                clock = clock,
            )
            e1.init()
            e1.enqueue(PayoutRequest("stale-1", dest, 1_000_000_000L, Asset.Ton))
            transport.enqueueSendFault(SendFault.ServerError("simulated crash before SENT update"))
            e1.tick()
            assertEquals(BatchState.PACKED, store1.findBatch(1L)!!.state)
        }

        // process was down past valid_until + gracePeriod, and message actually landed on-chain
        now.addAndGet(150_000L)
        transport.confirmOnChain(wallet, QueryId(0, 0))

        SqliteGuardStore(SqliteConfig(db)).use { store2 ->
            val e2 = HighloadGuardEngine(
                config = cfg,
                store = store2,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
                clock = clock,
            )
            e2.init()
            val report = e2.recover()
            assertEquals(1, report.packedBatchesFound)
            assertEquals(BatchState.CONFIRMED, store2.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.CONFIRMED, e2.findPayout("stale-1")!!.status)
        }
    }
}
