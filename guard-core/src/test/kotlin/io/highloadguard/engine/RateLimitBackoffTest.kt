package io.highloadguard.engine

import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.QueryId
import io.highloadguard.store.InMemoryGuardStore
import io.highloadguard.ton.BatchMessageBuilder
import io.highloadguard.ton.RateLimitException
import io.highloadguard.ton.SignedBatchMessage
import io.highloadguard.ton.TonTransport
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RateLimitBackoffTest {

    @Test
    fun `scales backoff on consecutive 429s and resumes cleanly once window passes`() = runTest {
        val now = AtomicLong(1_760_000_000_000L)
        val clock = GuardClock { now.get() }
        val store = InMemoryGuardStore()
        val attempts = AtomicInteger(0)

        val transport = object : TonTransport {
            override suspend fun sendBoc(bocBase64: String) {
                val n = attempts.incrementAndGet()
                if (n <= 2) throw RateLimitException(retryAfterMs = 1_000L)
            }
            override suspend fun isQueryProcessed(walletAddress: String, queryId: QueryId): Boolean = false
            override suspend fun getWalletBalanceNano(walletAddress: String): Long = 10_000_000_000L
            override suspend fun resolveJettonWalletAddress(ownerAddress: String, jettonMasterAddress: String): String = "EQJ"
        }

        val builder = object : BatchMessageBuilder {
            override fun buildSignedBatch(
                walletAddress: String,
                queryId: QueryId,
                validUntilSeconds: Long,
                items: List<PayoutItem>,
                jettonWalletAddresses: Map<String, String>,
            ) = SignedBatchMessage(queryId, validUntilSeconds, "boc-rl", "h")
        }

        val engine = HighloadGuardEngine(
            config = HighloadGuardConfig(
                walletAddress = "EQW",
                maxBatchSize = 1,
                minRetryBackoffMs = 1_000L,
                maxRetryBackoffMs = 10_000L,
            ),
            store = store,
            transport = transport,
            messageBuilder = builder,
            clock = clock,
        )
        engine.init()
        engine.enqueue(PayoutRequest("rl-1", "EQDest", 1_000L, Asset.Ton))

        // attempt 1 -> 429, backoff 1_000ms
        engine.tick()
        assertEquals(1, attempts.get())
        assertEquals(BatchState.PACKED, store.findBatch(1L)!!.state)

        // still in backoff at +500ms -> skipped
        now.addAndGet(500L)
        engine.tick()
        assertEquals(1, attempts.get())

        // attempt 2 at +1_000ms -> 429 again, exponential backoff now 2_000ms
        now.addAndGet(500L)
        engine.tick()
        assertEquals(2, attempts.get())

        // skipped at +1_500ms (needs 2_000ms)
        now.addAndGet(1_500L)
        engine.tick()
        assertEquals(2, attempts.get())

        // succeeds at +2_000ms
        now.addAndGet(500L)
        engine.tick()
        assertEquals(3, attempts.get())
        assertEquals(BatchState.SENT, store.findBatch(1L)!!.state)
    }

    @Test
    fun `resets consecutive rate-limit counter after successful isQueryProcessed`() = runTest {
        val now = AtomicLong(1_760_000_000_000L)
        val clock = GuardClock { now.get() }
        val store = InMemoryGuardStore()
        val checkCalls = AtomicInteger(0)

        val transport = object : TonTransport {
            override suspend fun sendBoc(bocBase64: String) = Unit
            override suspend fun isQueryProcessed(walletAddress: String, queryId: QueryId): Boolean {
                val n = checkCalls.incrementAndGet()
                // 1st and 3rd calls return 429; 2nd call succeeds -> should reset consecutiveRateLimits!
                if (n == 1 || n == 3) throw RateLimitException(retryAfterMs = 1_000L)
                return false
            }
            override suspend fun getWalletBalanceNano(walletAddress: String): Long = 10_000_000_000L
            override suspend fun resolveJettonWalletAddress(ownerAddress: String, jettonMasterAddress: String): String = "EQJ"
        }

        val builder = object : BatchMessageBuilder {
            override fun buildSignedBatch(
                walletAddress: String,
                queryId: QueryId,
                validUntilSeconds: Long,
                items: List<PayoutItem>,
                jettonWalletAddresses: Map<String, String>,
            ) = SignedBatchMessage(queryId, validUntilSeconds, "boc-rl", "h")
        }

        val engine = HighloadGuardEngine(
            config = HighloadGuardConfig(
                walletAddress = "EQW",
                maxBatchSize = 1,
                minRetryBackoffMs = 1_000L,
                maxRetryBackoffMs = 10_000L,
            ),
            store = store,
            transport = transport,
            messageBuilder = builder,
            clock = clock,
        )
        engine.init()
        engine.enqueue(PayoutRequest("rl-reset", "EQDest", 1_000L, Asset.Ton))

        // tick 1: packs -> sends -> calls isQueryProcessed (#1 -> 429, backoff 1_000ms)
        engine.tick()
        assertEquals(1, checkCalls.get())

        // tick 2 at +1_000ms: isQueryProcessed (#2 -> false, resets counter!)
        now.addAndGet(1_000L)
        engine.tick()
        assertEquals(2, checkCalls.get())

        // tick 3: isQueryProcessed (#3 -> 429; since counter reset, backoff is 1_000ms, NOT 2_000ms!)
        now.addAndGet(100L)
        engine.tick()
        assertEquals(3, checkCalls.get())

        // at +1_000ms: should NOT be skipped (if counter hadn't reset, it would have waited 2_000ms)
        now.addAndGet(1_000L)
        engine.tick()
        assertEquals(4, checkCalls.get())
    }
}
