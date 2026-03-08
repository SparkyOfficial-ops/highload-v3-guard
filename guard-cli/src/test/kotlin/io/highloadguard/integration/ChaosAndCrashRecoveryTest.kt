package io.highloadguard.integration

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.engine.ExpiredBatchPolicy
import io.highloadguard.engine.GuardClock
import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.engine.RequeueResult
import io.highloadguard.metrics.micrometer.MicrometerGuardMetrics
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
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

class ChaosAndCrashRecoveryTest {

    @TempDir
    lateinit var tempDir: Path

    private val wallet = TonAddress.parse("0:" + "01".repeat(32)).toUserFriendly()
    private val dest1 = TonAddress.parse("0:" + "a1".repeat(32)).toUserFriendly()
    private val dest2 = TonAddress.parse("0:" + "b2".repeat(32)).toUserFriendly()
    private val usdtMaster = TonAddress.parse("0:" + "cc".repeat(32)).toUserFriendly()
    private val ourUsdtWallet = TonAddress.parse("0:" + "dd".repeat(32)).toUserFriendly()
    private val keyPair = Ed25519KeyPair.generate()

    private class ManualClock(startMs: Long) : GuardClock {
        private val current = AtomicLong(startMs)
        override fun nowEpochMs(): Long = current.get()
        fun advanceMs(delta: Long) { current.addAndGet(delta) }
        fun advanceSeconds(sec: Long) { current.addAndGet(sec * 1000L) }
    }

    private fun buildEngine(
        dbPath: Path,
        transport: FakeTonTransport,
        clock: ManualClock,
        expiredPolicy: ExpiredBatchPolicy = ExpiredBatchPolicy.MANUAL_REVIEW,
        maxBatchSize: Int = 2,
        checkBalance: Boolean = false,
        registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
    ): Pair<HighloadGuardEngine, SqliteGuardStore> {
        val store = SqliteGuardStore(SqliteConfig(dbPath))
        val cfg = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = maxBatchSize,
            flushIntervalMs = 5_000L,
            resendIntervalMs = 5_000L,
            messageTtlSeconds = 60L,
            gracePeriodSeconds = 30L,
            contractTimeoutSeconds = 300L,
            safetyMarginSeconds = 30L,
            expiredBatchPolicy = expiredPolicy,
            checkBalanceBeforePack = checkBalance,
        )
        val engine = HighloadGuardEngine(
            config = cfg,
            store = store,
            transport = transport,
            messageBuilder = HighloadV3MessageBuilder(keyPair, HighloadV3Config(timeoutSeconds = 300L)),
            allocator = DefaultQueryIdAllocator(cfg.slotWindowPolicy()),
            metrics = MicrometerGuardMetrics(registry),
            clock = clock,
            addressValidator = TonAddress,
        )
        engine.init()
        return engine to store
    }

    @Test
    fun `crash after PACKED recovers and sends the exact saved BOC without allocating a new query_id`() = runTest {
        val db = tempDir.resolve("crash-packed.db")
        val clock = ManualClock(1_750_000_000_000L)
        val transport = FakeTonTransport()

        // Process 1: packs a batch into SQLite WAL, then crashes BEFORE sendBoc succeeds
        val (e1, store1) = buildEngine(db, transport, clock, maxBatchSize = 2)
        e1.enqueue(PayoutRequest("c-1", dest1, 1_000_000_000L, Asset.Ton))
        e1.enqueue(PayoutRequest("c-2", dest2, 2_000_000_000L, Asset.Ton))

        // fail send with 429 so batch stays PACKED on disk, then simulate kill -9 by closing store1
        transport.enqueueSendFault(SendFault.RateLimit(retryAfterMs = 2_000L))
        e1.tick()
        val savedBatch = store1.findBatch(1L)!!
        assertEquals(BatchState.PACKED, savedBatch.state)
        val savedBoc = savedBatch.bocBase64!!
        store1.close()

        // Process 2 starts up fresh on the same SQLite DB
        clock.advanceSeconds(3)
        val (e2, store2) = buildEngine(db, transport, clock, maxBatchSize = 2)
        try {
            val report = e2.recover()
            assertEquals(1, report.packedBatchesFound)
            assertEquals(BatchState.SENT, store2.findBatch(1L)!!.state)
            assertEquals(QueryId(0, 0), store2.getCursor(wallet)!!.asQueryId())
            // every send attempt used the exact same signed BOC
            assertEquals(2, transport.sentBocs.size)
            assertEquals(savedBoc, transport.sentBocs[0])
            assertEquals(savedBoc, transport.sentBocs[1])

            transport.confirmOnChain(wallet, QueryId(0, 0))
            e2.tick()
            assertEquals(BatchState.CONFIRMED, store2.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.CONFIRMED, e2.findPayout("c-1")!!.status)
            assertEquals(PayoutStatus.CONFIRMED, e2.findPayout("c-2")!!.status)
        } finally {
            e2.close()
        }
    }

    @Test
    fun `never double-pays when sendBoc times out AFTER node accepted message on-chain`() = runTest {
        val db = tempDir.resolve("blind-accept.db")
        val clock = ManualClock(1_750_000_000_000L)
        val transport = FakeTonTransport()
        val (engine, store) = buildEngine(db, transport, clock, maxBatchSize = 1)

        try {
            engine.enqueue(PayoutRequest("double-spend-trap", dest1, 5_000_000_000L, Asset.Ton))
            transport.enqueueSendFault(SendFault.TimeoutButAcceptedOnChain(wallet, QueryId(0, 0)))

            engine.tick() // packs -> sendBoc times out -> moves to SENT -> same-tick is_processed(0,0) returns true -> CONFIRMED!
            assertEquals(BatchState.CONFIRMED, store.findBatch(1L)!!.state)
            assertEquals(1, transport.sentBocs.size)
            assertEquals(1, transport.checkHistory.size)
            assertEquals(QueryId(0, 0), store.getCursor(wallet)!!.asQueryId())
            assertEquals(PayoutStatus.CONFIRMED, engine.findPayout("double-spend-trap")!!.status)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `resends identical BOC on silent drop before valid_until and handles expiry + manual review safely`() = runTest {
        val db = tempDir.resolve("expiry-manual.db")
        val clock = ManualClock(1_750_000_000_000L)
        val transport = FakeTonTransport()
        val (engine, store) = buildEngine(
            db, transport, clock,
            expiredPolicy = ExpiredBatchPolicy.MANUAL_REVIEW,
            maxBatchSize = 1,
        )

        try {
            engine.enqueue(PayoutRequest("exp-1", dest1, 1_000_000_000L, Asset.Ton))
            transport.enqueueSendFault(SendFault.SilentDrop)
            engine.tick() // packs & sends #1
            assertEquals(BatchState.SENT, store.findBatch(1L)!!.state)

            // advance 10s (< valid_until = 60s): should check is_processed=false and resend IDENTICAL BOC
            clock.advanceSeconds(10)
            transport.enqueueSendFault(SendFault.SilentDrop)
            engine.tick()
            assertEquals(2, transport.sentBocs.size)
            assertEquals(1, transport.sentBocs.distinct().size)

            // advance to t=75s (past valid_until=60s, inside gracePeriod=30s -> must still wait in SENT!)
            clock.advanceSeconds(65)
            engine.tick()
            assertEquals(BatchState.SENT, store.findBatch(1L)!!.state)
            assertEquals(2, transport.sentBocs.size) // no resend past valid_until

            // advance to t=95s (past valid_until + gracePeriod = 90s -> transitions to EXPIRED)
            clock.advanceSeconds(20)
            engine.tick()
            assertEquals(BatchState.EXPIRED, store.findBatch(1L)!!.state)

            // operator manually requeues expired batch -> verifies is_processed=false -> moves item to QUEUED
            val requeue = engine.requeueExpiredBatch(1L)
            assertTrue(requeue is RequeueResult.Requeued)
            assertEquals(BatchState.FAILED, store.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.QUEUED, engine.findPayout("exp-1")!!.status)

            // next tick allocates fresh query_id (0, 1), never reusing (0, 0)
            engine.tick(forceFlush = true)
            val b2 = store.findBatch(2L)!!
            assertEquals(QueryId(0, 1), b2.queryId)
            assertEquals(BatchState.SENT, b2.state)

            transport.confirmOnChain(wallet, QueryId(0, 1))
            clock.advanceSeconds(2)
            engine.tick()
            assertEquals(BatchState.CONFIRMED, store.findBatch(2L)!!.state)
            assertEquals(PayoutStatus.CONFIRMED, engine.findPayout("exp-1")!!.status)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `requeueExpiredBatch refuses if batch actually confirmed on-chain late`() = runTest {
        val db = tempDir.resolve("late-confirm.db")
        val clock = ManualClock(1_750_000_000_000L)
        val transport = FakeTonTransport()
        val (engine, store) = buildEngine(db, transport, clock, maxBatchSize = 1)

        try {
            engine.enqueue(PayoutRequest("late-1", dest1, 1_000_000_000L, Asset.Ton))
            engine.tick()
            clock.advanceSeconds(95)
            engine.tick()
            assertEquals(BatchState.EXPIRED, store.findBatch(1L)!!.state)

            // suppose the tx actually landed on-chain right before operator clicks requeue
            transport.confirmOnChain(wallet, QueryId(0, 0))
            val res = engine.requeueExpiredBatch(1L)
            assertTrue(res is RequeueResult.AlreadyConfirmedOnChain)
            assertEquals(BatchState.CONFIRMED, store.findBatch(1L)!!.state)
            assertEquals(PayoutStatus.CONFIRMED, engine.findPayout("late-1")!!.status)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `handles mixed Jetton + TON payouts, balance fee check, and prometheus metrics`() = runTest {
        val db = tempDir.resolve("jetton-metrics.db")
        val clock = ManualClock(1_750_000_000_000L)
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val transport = FakeTonTransport(walletBalanceNano = 10_000_000L) // 0.01 TON -> too low!
        transport.registerJettonWallet(wallet, usdtMaster, ourUsdtWallet)

        val (engine, store) = buildEngine(
            db, transport, clock,
            maxBatchSize = 2,
            checkBalance = true,
            registry = registry,
        )

        try {
            engine.enqueue(PayoutRequest("j-1", dest1, 50_000_000L, Asset.Jetton(usdtMaster), comment = "usdt"))
            engine.enqueue(PayoutRequest("t-1", dest2, 500_000_000L, Asset.Ton, comment = "ton"))

            assertThrows(InsufficientBalanceException::class.java) {
                kotlinx.coroutines.runBlocking { engine.tick() }
            }
            // items stay safely QUEUED when balance is insufficient
            assertEquals(2L, store.countQueuedItems())

            transport.walletBalanceNano = 10_000_000_000L // 10 TON
            engine.tick()
            assertEquals(BatchState.SENT, store.findBatch(1L)!!.state)

            clock.advanceSeconds(4)
            transport.confirmOnChain(wallet, QueryId(0, 0))
            engine.tick()

            assertEquals(BatchState.CONFIRMED, store.findBatch(1L)!!.state)
            val scrape = registry.scrape()
            assertTrue(scrape.contains("highload_queue_depth 0.0"))
            assertTrue(scrape.contains("highload_batches_total{state=\"confirmed\"} 1.0"))
            assertTrue(scrape.contains("highload_confirm_latency_ms_seconds_count 1"))
            assertTrue(scrape.contains("highload_query_id_utilization"))
        } finally {
            engine.close()
        }
    }
}
