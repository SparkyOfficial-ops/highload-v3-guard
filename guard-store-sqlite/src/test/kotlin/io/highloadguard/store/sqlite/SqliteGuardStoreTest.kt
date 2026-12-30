package io.highloadguard.store.sqlite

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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SqliteGuardStoreTest {

    @TempDir
    lateinit var tempDir: Path

    private fun newStore(): SqliteGuardStore {
        val store = SqliteGuardStore(SqliteConfig(tempDir.resolve("guard.db")))
        store.initSchema()
        return store
    }

    @Test
    fun `enables WAL mode and synchronous FULL`() {
        newStore().use { store ->
            assertEquals("wal", store.readPragma("journal_mode").lowercase())
            // sqlite returns 2 for FULL
            assertEquals("2", store.readPragma("synchronous"))
            assertEquals("1", store.readPragma("foreign_keys"))
        }
    }

    @Test
    fun `enqueue is strictly idempotent by idempotencyKey`() {
        newStore().use { store ->
            val req = PayoutRequest("order-1", "EQDest1", 1_000_000_000L, Asset.Ton, comment = "payout")
            val first = store.enqueue(req, 10_000L)
            val second = store.enqueue(req, 11_000L)

            assertTrue(first.created)
            assertFalse(second.created)
            assertEquals(first.item.id, second.item.id)
            assertEquals(1L, store.countQueuedItems())
        }
    }

    @Test
    fun `rolls back query_id cursor and items if signing crashes inside transaction`() {
        newStore().use { store ->
            store.enqueue(PayoutRequest("k1", "EQDest1", 500L, Asset.Ton), 1_000L)
            val allocator = DefaultQueryIdAllocator()

            assertThrows(RuntimeException::class.java) {
                store.allocateAndPackBatch("EQWallet", 10, 200L, allocator, 1_500L) { _, _, _ ->
                    throw RuntimeException("simulated crash mid-pack")
                }
            }

            assertNull(store.getCursor("EQWallet"))
            assertEquals(1L, store.countQueuedItems())
            assertTrue(store.findBatchesByState(BatchState.PACKED).isEmpty())
        }
    }

    @Test
    fun `blocks slot reuse inside timeout window and allows reuse after timeout + safetyMargin`() {
        newStore().use { store ->
            val policy = SlotWindowPolicy(
                contractTimeoutSeconds = 100L,
                safetyMarginSeconds = 20L,
                maxShift = 0,
                maxBitNumber = 1, // only 2 slots: (0,0) and (0,1)
            )
            val allocator = DefaultQueryIdAllocator(policy)
            val wallet = "EQSmallWindow"

            store.enqueue(PayoutRequest("k1", "EQA", 100L, Asset.Ton), 1_000L)
            val b1 = store.allocateAndPackBatch(wallet, 1, 200L, allocator, 1_000L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-1", "h1")
            }!!
            assertEquals(QueryId(0, 0), b1.batch.queryId)
            store.markBatchSent(b1.batch.id, 1_100L)
            store.markBatchConfirmed(b1.batch.id, 1_500L)

            store.enqueue(PayoutRequest("k2", "EQB", 100L, Asset.Ton), 2_000L)
            val b2 = store.allocateAndPackBatch(wallet, 1, 200L, allocator, 2_000L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-2", "h2")
            }!!
            assertEquals(QueryId(0, 1), b2.batch.queryId)
            store.markBatchSent(b2.batch.id, 2_100L)
            store.markBatchConfirmed(b2.batch.id, 2_500L)

            // wrap-around back to (0,0) at t=150_000 (< 1_500 + 2*100_000 + 20_000 = 221_500) must fail
            store.enqueue(PayoutRequest("k3", "EQC", 100L, Asset.Ton), 150_000L)
            assertThrows(QueryIdExhaustedException::class.java) {
                store.allocateAndPackBatch(wallet, 1, 300L, allocator, 150_000L) { q, vu, _ ->
                    SignedBatchMessage(q, vu, "boc-3", "h3")
                }
            }

            // once past released_at + 2*timeout + safetyMargin (1_500 + 220_000 = 221_500), reuse succeeds
            val b3 = store.allocateAndPackBatch(wallet, 1, 400L, allocator, 221_501L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-3", "h3")
            }!!
            assertEquals(QueryId(0, 0), b3.batch.queryId)
            assertEquals(PayoutStatus.CONFIRMED, store.findItemByIdempotencyKey("k1")!!.status)
        }
    }

    @Test
    fun `recovers stuck pending batches and orphaned in_batch items`() {
        newStore().use { store ->
            val allocator = DefaultQueryIdAllocator()
            store.enqueue(PayoutRequest("p1", "EQA", 100L, Asset.Ton), 1_000L)
            val pending = store.createPendingBatch("EQWallet", 10, 200L, allocator, 1_100L)!!
            assertEquals(BatchState.PENDING, pending.batch.state)
            assertEquals(PayoutStatus.IN_BATCH, store.findItemByIdempotencyKey("p1")!!.status)

            val cleaned = store.failStuckPendingBatches(2_000L)
            assertEquals(1, cleaned)
            assertEquals(BatchState.FAILED, store.findBatch(pending.batch.id)!!.state)
            assertEquals(PayoutStatus.QUEUED, store.findItemByIdempotencyKey("p1")!!.status)
            assertNotNull(store.getCursor("EQWallet"))
        }
    }

    @Test
    fun `filters items by status and recent batches by state`() {
        newStore().use { store ->
            store.enqueue(PayoutRequest("f1", "EQ1", 10L, Asset.Ton), 100L)
            store.enqueue(PayoutRequest("f2", "EQ2", 20L, Asset.Ton), 101L)
            val b = store.allocateAndPackBatch("EQW", 1, 500L, DefaultQueryIdAllocator(), 200L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc", "h")
            }!!
            store.markBatchSent(b.batch.id, 250L)

            assertEquals(1, store.listItemsByStatus(PayoutStatus.QUEUED).size)
            assertEquals(1, store.listItemsByStatus(PayoutStatus.SENT).size)
            assertEquals(1, store.listRecentBatches(limit = 10, state = BatchState.SENT).size)
            assertEquals(0, store.listRecentBatches(limit = 10, state = BatchState.EXPIRED).size)
        }
    }

    @Test
    fun `persists BigInteger jetton amounts exceeding Long MAX_VALUE`() {
        newStore().use { store ->
            val huge = java.math.BigInteger("99999999999999999999999999999")
            val res = store.enqueue(PayoutRequest("big-1", "EQA", huge, Asset.Jetton("EQM")), 1_000L)
            assertEquals(huge, res.item.amountNano)
            assertEquals(huge, store.findItemByIdempotencyKey("big-1")!!.amountNano)
        }
    }
}
