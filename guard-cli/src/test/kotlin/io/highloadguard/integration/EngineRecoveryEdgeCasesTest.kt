package io.highloadguard.integration

import io.highloadguard.engine.ExpiredBatchPolicy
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
import io.highloadguard.ton.InsufficientBalanceException
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3Config
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.testing.FakeTonTransport
import io.highloadguard.ton.testing.SendFault
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

    @Test
    fun `InsufficientBalanceException on new batch does not freeze already SENT batch`() = runTest {
        val db = tempDir.resolve("no-freeze.db")
        val now = AtomicLong(1_765_000_000_000L)
        val clock = GuardClock { now.get() }
        val transport = FakeTonTransport(walletBalanceNano = 2_000_000_000L)

        val cfg = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = 1,
            messageTtlSeconds = 60L,
            gracePeriodSeconds = 30L,
            contractTimeoutSeconds = 300L,
            checkBalanceBeforePack = true,
        )

        SqliteGuardStore(SqliteConfig(db)).use { store ->
            val engine = HighloadGuardEngine(
                config = cfg,
                store = store,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
                clock = clock,
            )
            engine.init()
            engine.enqueue(PayoutRequest("b1", dest, 1_000_000_000L, Asset.Ton))
            engine.tick()
            assertEquals(BatchState.SENT, store.findBatch(1L)!!.state)

            // Wallet balance drops; enqueue a second item that cannot be packed, while batch #1 confirms on-chain
            transport.walletBalanceNano = 100L
            engine.enqueue(PayoutRequest("b2", dest, 1_000_000_000L, Asset.Ton))
            transport.confirmOnChain(wallet, QueryId(0, 0))

            assertThrows(InsufficientBalanceException::class.java) {
                kotlinx.coroutines.runBlocking { engine.tick() }
            }
            // Batch #1 MUST still have been confirmed before InsufficientBalanceException was thrown!
            assertEquals(BatchState.CONFIRMED, store.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.CONFIRMED, engine.findPayout("b1")!!.status)
        }
    }

    @Test
    fun `does not resend expired PACKED batch during grace period`() = runTest {
        val db = tempDir.resolve("packed-grace.db")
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

        SqliteGuardStore(SqliteConfig(db)).use { store ->
            val engine = HighloadGuardEngine(
                config = cfg,
                store = store,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
                clock = clock,
            )
            engine.init()
            engine.enqueue(PayoutRequest("grace-1", dest, 1_000_000_000L, Asset.Ton))
            transport.enqueueSendFault(SendFault.ServerError("initial failure"))
            engine.tick()
            assertEquals(BatchState.PACKED, store.findBatch(1L)!!.state)
            assertEquals(1, transport.sentBocs.size)

            // Advance into grace period (validUntil + 10s): must NOT call sendBoc again!
            now.addAndGet(70_000L)
            engine.tick()
            assertEquals(BatchState.PACKED, store.findBatch(1L)!!.state)
            assertEquals(1, transport.sentBocs.size)
        }
    }

    @Test
    fun `drain returns false when EXPIRED batches exist and AUTO_REQUEUE recovers stranded EXPIRED batch`() = runTest {
        val db = tempDir.resolve("expired-drain.db")
        val now = AtomicLong(1_765_000_000_000L)
        val clock = GuardClock { now.get() }
        val transport = FakeTonTransport()

        val manualCfg = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = 1,
            messageTtlSeconds = 30L,
            gracePeriodSeconds = 15L,
            contractTimeoutSeconds = 300L,
            expiredBatchPolicy = ExpiredBatchPolicy.MANUAL_REVIEW,
        )

        SqliteGuardStore(SqliteConfig(db)).use { store ->
            val manualEngine = HighloadGuardEngine(
                config = manualCfg,
                store = store,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
                clock = clock,
            )
            manualEngine.init()
            manualEngine.enqueue(PayoutRequest("exp-drain", dest, 1_000_000_000L, Asset.Ton))
            manualEngine.tick()
            now.addAndGet(50_000L)
            manualEngine.tick()
            assertEquals(BatchState.EXPIRED, store.findBatch(1L)!!.state)

            // drain() must NOT report success while EXPIRED batches exist
            assertFalse(manualEngine.drain(timeoutMs = 1_000L))

            // Restarting with AUTO_REQUEUE_NEW_QUERY_ID must recover the stranded EXPIRED batch
            val autoEngine = HighloadGuardEngine(
                config = manualCfg.copy(expiredBatchPolicy = ExpiredBatchPolicy.AUTO_REQUEUE_NEW_QUERY_ID),
                store = store,
                transport = transport,
                messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
                clock = clock,
            )
            autoEngine.recover()
            assertEquals(BatchState.FAILED, store.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.QUEUED, autoEngine.findPayout("exp-drain")!!.status)
        }
    }
}
