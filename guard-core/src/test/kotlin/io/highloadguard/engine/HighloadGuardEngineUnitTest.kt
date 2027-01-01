package io.highloadguard.engine

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.metrics.GuardMetrics
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.store.GuardStore
import io.highloadguard.store.InMemoryGuardStore
import io.highloadguard.ton.BatchMessageBuilder
import io.highloadguard.ton.InsufficientBalanceException
import io.highloadguard.ton.InvalidDestinationAddressException
import io.highloadguard.ton.RateLimitException
import io.highloadguard.ton.SignedBatchMessage
import io.highloadguard.ton.TonAddressValidator
import io.highloadguard.ton.TonNetworkTimeoutException
import io.highloadguard.ton.TonTransport
import io.highloadguard.ton.TonTransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger

class HighloadGuardEngineUnitTest {

    private class MutableClock(var nowMs: Long = 1_700_000_000_000L) : GuardClock {
        override fun nowEpochMs(): Long = nowMs
        fun nowEpochSeconds(): Long = nowMs / 1_000L
        fun advanceSeconds(sec: Long) {
            nowMs += sec * 1_000L
        }
    }

    private class StubTransport : TonTransport {
        val sentBocs = mutableListOf<String>()
        val processedQueries = mutableSetOf<Int>()
        var balanceNano: Long = 10_000_000_000L
        var sendAction: (() -> Unit)? = null
        var processedAction: ((QueryId) -> Boolean)? = null
        var jettonResolveCount = 0

        override suspend fun sendBoc(bocBase64: String) {
            sendAction?.invoke()
            sentBocs += bocBase64
        }

        override suspend fun isQueryProcessed(walletAddress: String, queryId: QueryId): Boolean {
            processedAction?.let { return it(queryId) }
            return queryId.rawValue in processedQueries
        }

        override suspend fun getWalletBalanceNano(walletAddress: String): Long = balanceNano

        override suspend fun resolveJettonWalletAddress(ownerAddress: String, jettonMasterAddress: String): String {
            jettonResolveCount++
            return "JW_$jettonMasterAddress"
        }
    }

    private val stubBuilder = object : BatchMessageBuilder {
        override fun buildSignedBatch(
            walletAddress: String,
            queryId: QueryId,
            validUntilSeconds: Long,
            items: List<PayoutItem>,
            jettonWalletAddresses: Map<String, String>,
        ): SignedBatchMessage = SignedBatchMessage(
            queryId = queryId,
            validUntilSeconds = validUntilSeconds,
            bocBase64 = "boc-${queryId.rawValue}-${items.size}",
            messageHashHex = "hash-${queryId.rawValue}",
        )
    }

    private val wallet = "EQ_WALLET_ENGINE"

    @Test
    fun `handles full lifecycle, jetton caching, balance check, start-stop and address validation`() = runBlocking {
        val clock = MutableClock()
        val store = InMemoryGuardStore()
        val transport = StubTransport()
        val validator = TonAddressValidator { it.startsWith("EQ_") }

        val engine = HighloadGuardEngine(
            config = HighloadGuardConfig(
                walletAddress = wallet,
                maxBatchSize = 10,
                flushIntervalMs = 1_000L,
                pollIntervalMs = 20L,
                checkBalanceBeforePack = true,
            ),
            store = store,
            transport = transport,
            messageBuilder = stubBuilder,
            metrics = GuardMetrics.NOOP,
            clock = clock,
            addressValidator = validator,
        )
        engine.init()

        // Address validation rejects invalid destination & jetton master
        assertThrows(InvalidDestinationAddressException::class.java) {
            engine.enqueue(PayoutRequest("bad-dest", "INVALID", BigInteger.TEN, Asset.Ton))
        }
        assertThrows(InvalidDestinationAddressException::class.java) {
            engine.enqueue(PayoutRequest("bad-master", "EQ_OK", BigInteger.TEN, Asset.Jetton("INVALID_MASTER")))
        }

        // Enqueue TON + Jetton
        val tonItem = engine.enqueue(PayoutRequest("t1", "EQ_R1", BigInteger.valueOf(100_000_000L), Asset.Ton))
        val jettonItem = engine.enqueue(PayoutRequest("j1", "EQ_R2", BigInteger.valueOf(500_000L), Asset.Jetton("EQ_USDT")))
        assertEquals(PayoutStatus.QUEUED, tonItem.status)
        assertEquals(PayoutStatus.QUEUED, jettonItem.status)

        // Insufficient balance throws and leaves items queued
        transport.balanceNano = 1_000L
        clock.advanceSeconds(5)
        assertThrows(InsufficientBalanceException::class.java) {
            runBlocking { engine.tick(forceFlush = true) }
        }
        assertEquals(0, transport.sentBocs.size)
        assertEquals(2L, store.countQueuedItems(wallet))

        // Restore balance -> packs, resolves jetton wallet, sends
        transport.balanceNano = 10_000_000_000L
        engine.tick(forceFlush = true)
        assertEquals(1, transport.sentBocs.size)
        assertEquals(1, transport.jettonResolveCount)

        // Confirm on-chain
        transport.processedQueries += 0
        engine.tick()
        val b1 = store.findBatch(1L)!!
        assertEquals(BatchState.CONFIRMED, b1.state)

        // Second jetton payout uses cached jetton wallet address (no extra RPC)
        engine.enqueue(PayoutRequest("j2", "EQ_R3", BigInteger.valueOf(700_000L), Asset.Jetton("EQ_USDT")))
        engine.tick(forceFlush = true)
        assertEquals(1, transport.jettonResolveCount)
        transport.processedQueries += 1

        // Start/stop background loop + explicit tick confirms batch #2
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        engine.start(scope)
        engine.stop()
        scope.cancel()
        engine.tick()
        assertEquals(BatchState.CONFIRMED, store.findBatch(2L)!!.state)
        engine.close()
    }

    @Test
    fun `handles timeout ambiguity, resend, rate limit, manual expiry, requeue and manual fail`() = runBlocking {
        val clock = MutableClock()
        val store = InMemoryGuardStore()
        val transport = StubTransport()

        val engine = HighloadGuardEngine(
            config = HighloadGuardConfig(
                walletAddress = wallet,
                messageTtlSeconds = 60L,
                gracePeriodSeconds = 30L,
                resendIntervalMs = 10_000L,
                expiredBatchPolicy = ExpiredBatchPolicy.MANUAL_REVIEW,
            ),
            store = store,
            transport = transport,
            messageBuilder = stubBuilder,
            clock = clock,
        )
        engine.init()

        // Recover with stuck pending batch
        store.enqueue(PayoutRequest("p1", "EQ_A", BigInteger.TEN, Asset.Ton), clock.nowMs, wallet)
        store.createPendingBatch(wallet, 10, clock.nowEpochSeconds() + 60, DefaultQueryIdAllocator(), clock.nowMs)
        val report = engine.recover()
        assertEquals(1, report.stuckPendingCleaned)

        // sendBoc times out -> moves to SENT without repacking
        transport.sendAction = { throw TonNetworkTimeoutException("read timed out") }
        engine.tick(forceFlush = true)
        val b2 = store.findBatchesByState(BatchState.SENT, wallet).single()
        assertEquals(BatchState.SENT, b2.state)

        // Rate limit on resend triggers backoff
        transport.sendAction = { throw RateLimitException(retryAfterMs = 5_000L) }
        clock.advanceSeconds(15)
        engine.tick()
        assertEquals(BatchState.SENT, store.findBatch(b2.id)!!.state)

        // Resend succeeds after backoff
        transport.sendAction = null
        clock.advanceSeconds(15)
        engine.tick()
        assertEquals(1, transport.sentBocs.size)

        // Advance past valid_until + gracePeriod -> EXPIRED (MANUAL_REVIEW)
        clock.advanceSeconds(120)
        engine.tick()
        assertEquals(BatchState.EXPIRED, store.findBatch(b2.id)!!.state)

        // requeueExpiredBatch: if on-chain already confirmed, marks CONFIRMED instead of requeuing
        transport.processedQueries += b2.queryId.rawValue
        val alreadyConfirmed = engine.requeueExpiredBatch(b2.id)
        assertTrue(alreadyConfirmed is RequeueResult.AlreadyConfirmedOnChain)
        assertEquals(BatchState.CONFIRMED, store.findBatch(b2.id)!!.state)

        // requeueExpiredBatch on non-expired batch returns Rejected
        val rejected = engine.requeueExpiredBatch(b2.id)
        assertTrue(rejected is RequeueResult.Rejected)

        // Another batch: expire and requeue for real, then failBatchManually
        engine.enqueue(PayoutRequest("p2", "EQ_B", BigInteger.TEN, Asset.Ton))
        engine.tick(forceFlush = true)
        val b3 = store.findBatchesByState(BatchState.SENT, wallet).single()
        clock.advanceSeconds(120)
        engine.tick()
        assertEquals(BatchState.EXPIRED, store.findBatch(b3.id)!!.state)
        val requeued = engine.requeueExpiredBatch(b3.id)
        assertTrue(requeued is RequeueResult.Requeued)

        // Pack again and fail manually
        transport.sendAction = { throw TonTransportException("rpc down") }
        engine.tick(forceFlush = true)
        val packed = store.findBatchesByState(BatchState.PACKED, wallet).single()
        val failed = engine.failBatchManually(packed.id, "operator stop")
        assertEquals(BatchState.FAILED, failed.state)

        // Verify exception helper properties
        val ins = InsufficientBalanceException(requiredNano = 100L, availableNano = 50L)
        assertEquals(100L, ins.requiredNano)
        assertEquals(50L, ins.availableNano)
        val inv = InvalidDestinationAddressException("BAD")
        assertEquals("BAD", inv.address)
    }

    @Test
    fun `skips tick when wallet lock is held by another replica and supports auto-requeue drain`() = runBlocking {
        val clock = MutableClock()
        var lockHeld = true
        val delegate = InMemoryGuardStore()
        val store = object : GuardStore by delegate {
            override fun tryAcquireWalletLock(walletAddress: String): AutoCloseable? =
                if (lockHeld) null else AutoCloseable {}
        }
        val transport = StubTransport()
        val engine = HighloadGuardEngine(
            config = HighloadGuardConfig(
                walletAddress = wallet,
                pollIntervalMs = 10L,
                expiredBatchPolicy = ExpiredBatchPolicy.AUTO_REQUEUE_NEW_QUERY_ID,
            ),
            store = store,
            transport = transport,
            messageBuilder = stubBuilder,
            clock = clock,
        )
        engine.init()
        engine.enqueue(PayoutRequest("d1", "EQ_D1", BigInteger.TEN, Asset.Ton))

        // Lock held -> tick does nothing
        engine.tick(forceFlush = true)
        assertEquals(0, transport.sentBocs.size)

        // Release lock -> drain confirms
        lockHeld = false
        transport.processedQueries += 0
        val drained = engine.drain(timeoutMs = 2_000L)
        assertTrue(drained)
        assertEquals(0L, store.countQueuedItems(wallet))
        assertNotNull(store.findBatch(1L))
        assertFalse(store.findBatchesByState(BatchState.CONFIRMED, wallet).isEmpty())
    }
}
