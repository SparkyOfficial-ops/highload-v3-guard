package io.highloadguard.store

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.allocator.QueryIdExhaustedException
import io.highloadguard.allocator.SlotWindowPolicy
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.ton.SignedBatchMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InMemoryGuardStoreTest {

    @Test
    fun `supports full lifecycle and slot reuse window`() {
        val store = InMemoryGuardStore()
        val policy = SlotWindowPolicy(contractTimeoutSeconds = 30L, safetyMarginSeconds = 10L, maxShift = 0, maxBitNumber = 0)
        val allocator = DefaultQueryIdAllocator(policy)

        val e1 = store.enqueue(PayoutRequest("m1", "EQ1", 100L, Asset.Ton), 1_000L)
        assertTrue(e1.created)
        assertFalse(store.enqueue(PayoutRequest("m1", "EQ1", 100L, Asset.Ton), 1_000L).created)

        val packed = store.allocateAndPackBatch("EQW", 5, 100L, allocator, 1_000L) { q, vu, _ ->
            SignedBatchMessage(q, vu, "boc-1", "h1")
        }!!
        assertEquals(QueryId(0, 0), packed.batch.queryId)
        store.markBatchSent(packed.batch.id, 1_100L)
        store.markBatchConfirmed(packed.batch.id, 2_000L)
        assertEquals(PayoutStatus.CONFIRMED, store.findItemByIdempotencyKey("m1")!!.status)

        store.enqueue(PayoutRequest("m2", "EQ2", 100L, Asset.Ton), 10_000L)
        assertThrows(QueryIdExhaustedException::class.java) {
            store.allocateAndPackBatch("EQW", 5, 200L, allocator, 10_000L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-2", "h2")
            }
        }

        // blocked inside 2*30s + 10s = 70s window (releasedAt = 2_000 -> until 72_000)
        assertThrows(QueryIdExhaustedException::class.java) {
            store.allocateAndPackBatch("EQW", 5, 200L, allocator, 42_001L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-2", "h2")
            }
        }

        val reused = store.allocateAndPackBatch("EQW", 5, 200L, allocator, 72_001L) { q, vu, _ ->
            SignedBatchMessage(q, vu, "boc-2", "h2")
        }!!
        assertEquals(BatchState.PACKED, reused.batch.state)
        assertEquals(QueryId(0, 0), reused.batch.queryId)
    }

    @Test
    fun `isolates queued items and stuck pending recovery per wallet`() {
        val store = InMemoryGuardStore()
        val allocator = DefaultQueryIdAllocator()
        store.enqueue(PayoutRequest("wa-1", "EQ1", 100L, Asset.Ton), 1_000L, walletAddress = "EQWalletA")
        store.enqueue(PayoutRequest("wb-1", "EQ2", 200L, Asset.Ton), 1_000L, walletAddress = "EQWalletB")

        assertEquals(1L, store.countQueuedItems("EQWalletA"))
        assertEquals(1L, store.countQueuedItems("EQWalletB"))

        val pendingA = store.createPendingBatch("EQWalletA", 10, 200L, allocator, 1_100L)!!
        val pendingB = store.createPendingBatch("EQWalletB", 10, 200L, allocator, 1_100L)!!
        assertEquals(listOf("wa-1"), pendingA.items.map { it.idempotencyKey })
        assertEquals(listOf("wb-1"), pendingB.items.map { it.idempotencyKey })

        // Failing stuck pending for wallet A must NOT touch wallet B
        assertEquals(1, store.failStuckPendingBatches(2_000L, "EQWalletA"))
        assertEquals(BatchState.FAILED, store.findBatch(pendingA.batch.id)!!.state)
        assertEquals(BatchState.PENDING, store.findBatch(pendingB.batch.id)!!.state)
    }
}
