package io.highloadguard.integration

import io.highloadguard.allocator.DefaultQueryIdAllocator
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
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3Config
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.testing.FakeTonTransport
import io.highloadguard.ton.testing.SendFault
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

class AutoRequeueAndDrainTest {

    @TempDir
    lateinit var tempDir: Path

    private val wallet = TonAddress.parse("0:" + "77".repeat(32)).toUserFriendly()
    private val dest = TonAddress.parse("0:" + "88".repeat(32)).toUserFriendly()
    private val kp = Ed25519KeyPair.generate()

    @Test
    fun `AUTO_REQUEUE_NEW_QUERY_ID requeues expired batch automatically after grace period`() = runTest {
        val now = AtomicLong(1_760_000_000_000L)
        val clock = GuardClock { now.get() }
        val store = SqliteGuardStore(SqliteConfig(tempDir.resolve("auto-req.db")))
        val transport = FakeTonTransport()
        val cfg = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = 1,
            flushIntervalMs = 1_000L,
            resendIntervalMs = 5_000L,
            messageTtlSeconds = 30L,
            gracePeriodSeconds = 15L,
            contractTimeoutSeconds = 300L,
            expiredBatchPolicy = ExpiredBatchPolicy.AUTO_REQUEUE_NEW_QUERY_ID,
        )
        val engine = HighloadGuardEngine(
            config = cfg,
            store = store,
            transport = transport,
            messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
            allocator = DefaultQueryIdAllocator(cfg.slotWindowPolicy()),
            clock = clock,
            addressValidator = TonAddress,
        )
        engine.init()

        try {
            engine.enqueue(PayoutRequest("auto-1", dest, 1_000_000_000L, Asset.Ton))
            transport.enqueueSendFault(SendFault.SilentDrop)
            engine.tick()
            assertEquals(BatchState.SENT, store.findBatch(1L)!!.state)

            // advance past valid_until (30s) + gracePeriod (15s)
            now.addAndGet(50_000L)
            engine.tick()

            // batch #1 failed after expiry and item returned to QUEUED
            assertEquals(BatchState.FAILED, store.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.QUEUED, engine.findPayout("auto-1")!!.status)

            // next tick packs under query_id (0, 1)
            engine.tick(forceFlush = true)
            val b2 = store.findBatch(2L)!!
            assertEquals(QueryId(0, 1), b2.queryId)
            transport.confirmOnChain(wallet, QueryId(0, 1))
            engine.tick()
            assertEquals(BatchState.CONFIRMED, store.findBatch(2L)!!.state)
            assertEquals(PayoutStatus.CONFIRMED, engine.findPayout("auto-1")!!.status)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `drain completes once queued items confirm and failBatchManually checks on-chain first`() = runTest {
        val now = AtomicLong(1_760_100_000_000L)
        val clock = GuardClock { now.get() }
        val store = SqliteGuardStore(SqliteConfig(tempDir.resolve("drain.db")))
        val transport = FakeTonTransport()
        val cfg = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = 5,
            flushIntervalMs = 5_000L,
            pollIntervalMs = 50L,
            contractTimeoutSeconds = 300L,
        )
        val engine = HighloadGuardEngine(
            config = cfg,
            store = store,
            transport = transport,
            messageBuilder = HighloadV3MessageBuilder(kp, HighloadV3Config(timeoutSeconds = 300L)),
            clock = clock,
            addressValidator = TonAddress,
        )
        engine.init()

        try {
            engine.enqueue(PayoutRequest("d-1", dest, 500_000_000L, Asset.Ton))
            // pre-confirm query_id (0, 0) so drain finishes cleanly on first loop
            transport.confirmOnChain(wallet, QueryId(0, 0))
            assertTrue(engine.drain(timeoutMs = 5_000L))
            assertEquals(PayoutStatus.CONFIRMED, engine.findPayout("d-1")!!.status)

            // test manual fail safety when already processed on-chain
            engine.enqueue(PayoutRequest("d-2", dest, 500_000_000L, Asset.Ton))
            engine.tick(forceFlush = true)
            assertEquals(BatchState.SENT, store.findBatch(2L)!!.state)
            transport.confirmOnChain(wallet, QueryId(0, 1))
            val res = engine.failBatchManually(2L, "operator mistake")
            assertEquals(BatchState.CONFIRMED, res.state)
        } finally {
            engine.close()
        }
    }
}
