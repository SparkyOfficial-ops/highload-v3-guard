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
}
