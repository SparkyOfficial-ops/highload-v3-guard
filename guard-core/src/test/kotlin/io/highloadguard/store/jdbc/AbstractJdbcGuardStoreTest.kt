package io.highloadguard.store.jdbc

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.allocator.QueryIdExhaustedException
import io.highloadguard.allocator.SlotWindowPolicy
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.store.EnqueueResult
import io.highloadguard.ton.SignedBatchMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement

class AbstractJdbcGuardStoreTest {

    private class TestSqliteJdbcStore : AbstractJdbcGuardStore() {
        private val conn: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

        override fun initSchema() {
            val stmts = listOf(
                """
                CREATE TABLE IF NOT EXISTS payout_batches (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    wallet_address TEXT NOT NULL,
                    query_shift INTEGER NOT NULL,
                    query_bit INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    boc_base64 TEXT,
                    valid_until INTEGER NOT NULL,
                    sent_at INTEGER,
                    confirmed_at INTEGER,
                    retry_count INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT,
                    created_at INTEGER NOT NULL DEFAULT 0,
                    released_at INTEGER,
                    UNIQUE (wallet_address, query_shift, query_bit)
                )
                """.trimIndent(),
                """
                CREATE TABLE IF NOT EXISTS payout_batches_archive (
                    original_id INTEGER PRIMARY KEY,
                    wallet_address TEXT NOT NULL,
                    query_shift INTEGER NOT NULL,
                    query_bit INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    valid_until INTEGER NOT NULL,
                    sent_at INTEGER,
                    confirmed_at INTEGER,
                    retry_count INTEGER NOT NULL,
                    last_error TEXT,
                    created_at INTEGER NOT NULL,
                    released_at INTEGER,
                    archived_at INTEGER NOT NULL
                )
                """.trimIndent(),
                """
                CREATE TABLE IF NOT EXISTS payout_items (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    idempotency_key TEXT NOT NULL UNIQUE,
                    wallet_address TEXT,
                    batch_id INTEGER REFERENCES payout_batches(id),
                    destination TEXT NOT NULL,
                    amount_nano TEXT NOT NULL,
                    asset_type TEXT NOT NULL,
                    asset_master TEXT,
                    comment TEXT,
                    payload_boc TEXT,
                    status TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent(),
                """
                CREATE TABLE IF NOT EXISTS query_id_cursor (
                    wallet_address TEXT PRIMARY KEY,
                    last_shift INTEGER NOT NULL,
                    last_bit INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            conn.createStatement().use { st -> stmts.forEach { st.execute(it) } }
        }

        override fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String?): EnqueueResult =
            inWriteTransaction { c ->
                findItemByKeyInternal(c, request.idempotencyKey)?.let {
                    return@inWriteTransaction EnqueueResult(it, created = false)
                }
                val id = c.prepareStatement(
                    """
                    INSERT INTO payout_items (
                        idempotency_key, wallet_address, batch_id, destination, amount_nano,
                        asset_type, asset_master, comment, payload_boc, status, created_at
                    ) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    Statement.RETURN_GENERATED_KEYS,
                ).use { ps ->
                    bindEnqueueParams(ps, request, walletAddress, nowEpochMs)
                    ps.executeUpdate()
                    ps.generatedKeys.use { keys ->
                        check(keys.next())
                        keys.getLong(1)
                    }
                }
                EnqueueResult(newQueuedItem(id, request, nowEpochMs), created = true)
            }

        override fun <T> withReadConn(block: (Connection) -> T): T = block(conn)

        override fun <T> inWriteTransaction(block: (Connection) -> T): T {
            conn.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            return try {
                val res = block(conn)
                conn.createStatement().use { it.execute("COMMIT") }
                res
            } catch (t: Throwable) {
                runCatching { conn.createStatement().use { it.execute("ROLLBACK") } }
                throw t
            }
        }

        override fun selectQueuedForPack(conn: Connection, limit: Int, walletAddress: String): List<PayoutItem> =
            listQueuedInternal(conn, limit, walletAddress)

        override fun selectQueuedByIdsForPack(
            conn: Connection,
            itemIds: List<Long>,
            limit: Int,
            walletAddress: String,
        ): List<PayoutItem> {
            if (itemIds.isEmpty()) return emptyList()
            val placeholders = itemIds.joinToString(",") { "?" }
            return conn.prepareStatement(
                """
                SELECT * FROM payout_items
                WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?) AND id IN ($placeholders)
                ORDER BY id ASC LIMIT ?
                """.trimIndent()
            ).use { ps ->
                var idx = 1
                ps.setString(idx++, PayoutStatus.QUEUED.name)
                ps.setString(idx++, walletAddress)
                itemIds.forEach { ps.setLong(idx++, it) }
                ps.setInt(idx, limit)
                ps.executeQuery().use { rs -> collectItems(rs) }
            }
        }

        override fun insertBatchRow(
            conn: Connection,
            walletAddress: String,
            queryId: QueryId,
            state: BatchState,
            bocBase64: String?,
            validUntilSeconds: Long,
            createdAt: Long,
        ): Long = conn.prepareStatement(
            """
            INSERT INTO payout_batches (
                wallet_address, query_shift, query_bit, state, boc_base64,
                valid_until, sent_at, confirmed_at, retry_count, last_error, created_at, released_at
            ) VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, 0, NULL, ?, NULL)
            """.trimIndent(),
            Statement.RETURN_GENERATED_KEYS,
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setInt(2, queryId.shift)
            ps.setInt(3, queryId.bitNumber)
            ps.setString(4, state.name)
            setNullableString(ps, 5, bocBase64)
            ps.setLong(6, validUntilSeconds)
            ps.setLong(7, createdAt)
            ps.executeUpdate()
            ps.generatedKeys.use { keys ->
                check(keys.next())
                keys.getLong(1)
            }
        }

        override fun upsertCursorRow(conn: Connection, walletAddress: String, queryId: QueryId, nowEpochMs: Long) {
            conn.prepareStatement(
                """
                INSERT INTO query_id_cursor (wallet_address, last_shift, last_bit, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(wallet_address) DO UPDATE SET
                    last_shift = excluded.last_shift,
                    last_bit = excluded.last_bit,
                    updated_at = excluded.updated_at
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, walletAddress)
                ps.setInt(2, queryId.shift)
                ps.setInt(3, queryId.bitNumber)
                ps.setLong(4, nowEpochMs)
                ps.executeUpdate()
            }
        }

        fun execRaw(sql: String) {
            conn.createStatement().use { it.execute(sql) }
        }

        override fun close() {
            conn.close()
        }
    }

    private val walletA = "EQ_WALLET_A"
    private val walletB = "EQ_WALLET_B"
    private val allocator = DefaultQueryIdAllocator(SlotWindowPolicy(contractTimeoutSeconds = 10, safetyMarginSeconds = 5))

    @Test
    fun `covers enqueue, pack, send, retry, confirm, expire, fail, requeue, stats and queries`() {
        TestSqliteJdbcStore().use { store ->
            store.initSchema()

            // Empty state checks
            assertNull(store.findItemByIdempotencyKey("missing"))
            assertNull(store.findBatch(999L))
            assertNull(store.getCursor(walletA))
            assertNull(store.oldestQueuedCreatedAt())
            assertNull(store.oldestQueuedCreatedAt(walletA))
            assertEquals(0L, store.countQueuedItems())
            assertEquals(0L, store.countQueuedItems(walletA))
            assertNull(store.allocateAndPackBatch(walletA, 10, 2000L, allocator, 1000L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc", "h")
            })
            assertNull(store.createPendingBatch(walletA, 10, 2000L, allocator, 1000L))

            // Enqueue TON + Jetton + wallet isolation
            val e1 = store.enqueue(
                PayoutRequest("k1", "EQ_DEST_1", BigInteger.valueOf(1000), Asset.Ton, comment = "c1", payloadBoc = "te6ccg=="),
                nowEpochMs = 100L,
                walletAddress = walletA,
            )
            assertTrue(e1.created)
            assertFalse(store.enqueue(PayoutRequest("k1", "EQ_DEST_1", BigInteger.valueOf(1000), Asset.Ton), 101L, walletA).created)

            val e2 = store.enqueue(
                PayoutRequest("k2", "EQ_DEST_2", BigInteger("99999999999999999999"), Asset.Jetton("EQ_MASTER")),
                nowEpochMs = 200L,
                walletAddress = walletA,
            )
            val e3 = store.enqueue(
                PayoutRequest("k3", "EQ_DEST_3", BigInteger.valueOf(3000), Asset.Ton),
                nowEpochMs = 300L,
                walletAddress = walletB,
            )
            assertNotNull(store.findItemByIdempotencyKey("k2"))
            assertEquals(Asset.Jetton("EQ_MASTER"), store.findItemByIdempotencyKey("k2")!!.asset)
            assertEquals(3L, store.countQueuedItems())
            assertEquals(2L, store.countQueuedItems(walletA))
            assertEquals(100L, store.oldestQueuedCreatedAt())
            assertEquals(100L, store.oldestQueuedCreatedAt(walletA))
            assertEquals(300L, store.oldestQueuedCreatedAt(walletB))
            assertEquals(3, store.listQueuedItems(10).size)
            assertEquals(2, store.listQueuedItems(10, walletA).size)
            assertEquals(3, store.listItemsByStatus(PayoutStatus.QUEUED, 10).size)

            // Pack specific pinned itemIds
            val packed1 = store.allocateAndPackBatch(
                walletAddress = walletA,
                maxBatchSize = 10,
                validUntilSeconds = 2000L,
                allocator = allocator,
                nowEpochMs = 1000L,
                itemIds = listOf(e1.item.id),
            ) { q, vu, _ -> SignedBatchMessage(q, vu, "boc-1", "h1") }!!
            assertEquals(1, packed1.items.size)
            assertEquals(BatchState.PACKED, packed1.batch.state)
            assertEquals(1, store.listItemsByBatch(packed1.batch.id).size)
            val cursor = store.getCursor(walletA)!!
            assertEquals(0, cursor.lastShift)
            assertEquals(0, cursor.lastBit)

            // Mark sent -> retry -> confirmed
            val sent1 = store.markBatchSent(packed1.batch.id, 1100L)
            assertEquals(BatchState.SENT, sent1.state)
            val retried1 = store.recordBatchRetry(packed1.batch.id, "429", 1200L)
            assertEquals(1, retried1.retryCount)
            assertEquals("429", retried1.lastError)
            val confirmed1 = store.markBatchConfirmed(packed1.batch.id, 1300L)
            assertEquals(BatchState.CONFIRMED, confirmed1.state)
            assertEquals(PayoutStatus.CONFIRMED, store.findItemByIdempotencyKey("k1")!!.status)

            // Pack e2, send, expire, requeue
            val packed2 = store.allocateAndPackBatch(walletA, 10, 2000L, allocator, 1400L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-2", "h2")
            }!!
            store.markBatchSent(packed2.batch.id, 1500L)
            val expired2 = store.markBatchExpired(packed2.batch.id, "ttl passed", 1600L)
            assertEquals(BatchState.EXPIRED, expired2.state)
            assertThrows(IllegalStateException::class.java) {
                store.requeueExpiredBatch(packed1.batch.id, 1650L)
            }
            val requeued = store.requeueExpiredBatch(packed2.batch.id, 1700L)
            assertEquals(1, requeued.size)
            assertEquals(PayoutStatus.QUEUED, store.findItemByIdempotencyKey("k2")!!.status)

            // Pack e2 again -> send -> atomic expireAndRequeueBatch
            val packed3 = store.allocateAndPackBatch(walletA, 10, 2000L, allocator, 1800L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-3", "h3")
            }!!
            store.markBatchSent(packed3.batch.id, 1900L)
            val autoRequeued = store.expireAndRequeueBatch(packed3.batch.id, "auto", 2000L)
            assertEquals(1, autoRequeued.size)
            assertEquals(BatchState.FAILED, store.findBatch(packed3.batch.id)!!.state)

            // Pack e2 again -> failBatch
            val packed4 = store.allocateAndPackBatch(walletA, 10, 2000L, allocator, 2100L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-4", "h4")
            }!!
            val failed4 = store.markBatchFailed(packed4.batch.id, "manual stop", 2200L)
            assertEquals(BatchState.FAILED, failed4.state)
            assertEquals(PayoutStatus.FAILED, store.findItemByIdempotencyKey("k2")!!.status)

            // Pending batch + failStuckPendingBatches
            val pendingB = store.createPendingBatch(walletB, 10, 2000L, allocator, 2300L)!!
            assertEquals(BatchState.PENDING, pendingB.batch.state)
            assertEquals(1, store.findBatchesByState(BatchState.PENDING).size)
            assertEquals(1, store.findBatchesByState(BatchState.PENDING, walletB).size)
            assertEquals(0, store.findBatchesByState(BatchState.PENDING, walletA).size)
            assertEquals(1, store.failStuckPendingBatches(2400L, walletB))
            assertEquals(PayoutStatus.QUEUED, store.findItemByIdempotencyKey("k3")!!.status)
            assertEquals(0, store.failStuckPendingBatches(2450L))

            // Orphaned items recovery
            store.execRaw("UPDATE payout_items SET status = 'IN_BATCH', batch_id = NULL WHERE idempotency_key = 'k3'")
            assertEquals(1, store.recoverOrphanedItems(2500L, walletB))
            assertEquals(PayoutStatus.QUEUED, store.findItemByIdempotencyKey("k3")!!.status)
            assertEquals(0, store.recoverOrphanedItems(2550L))

            // Listing & stats
            assertTrue(store.listRecentBatches(10).size >= 4)
            assertEquals(1, store.listRecentBatches(10, BatchState.CONFIRMED).size)
            assertTrue(store.countOccupiedSlots(walletA, 0L) >= 4L)
            val stats = store.getStats(walletA, 0L)
            assertEquals(1L, stats.confirmedItems)
            assertEquals(1L, stats.failedItems)
            assertNotNull(stats.cursor)

            // Missing batch errors
            assertThrows(IllegalStateException::class.java) { store.markBatchSent(9999L, 1L) }
            assertThrows(IllegalStateException::class.java) { store.recordBatchRetry(9999L, "e", 1L) }
            assertThrows(IllegalStateException::class.java) { store.markBatchConfirmed(9999L, 1L) }
            assertThrows(IllegalStateException::class.java) { store.markBatchExpired(9999L, "e", 1L) }
            assertThrows(IllegalStateException::class.java) { store.markBatchFailed(9999L, "e", 1L) }
            assertThrows(IllegalStateException::class.java) { store.requeueExpiredBatch(9999L, 1L) }
            assertThrows(IllegalStateException::class.java) { store.expireAndRequeueBatch(9999L, "e", 1L) }
        }
    }

    @Test
    fun `archives and reuses released query_id slot after hold window and blocks active occupant`() {
        TestSqliteJdbcStore().use { store ->
            store.initSchema()
            val fixedAllocator = DefaultQueryIdAllocator(
                SlotWindowPolicy(contractTimeoutSeconds = 10, safetyMarginSeconds = 5, maxShift = 0, maxBitNumber = 0)
            )

            store.enqueue(PayoutRequest("s1", "EQ_D", BigInteger.TEN, Asset.Ton), 100L, walletA)
            val b1 = store.allocateAndPackBatch(walletA, 10, 2000L, fixedAllocator, 1000L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-1", "h1")
            }!!

            // Active occupant cannot be reused
            store.enqueue(PayoutRequest("s2", "EQ_D", BigInteger.TEN, Asset.Ton), 1100L, walletA)
            assertThrows(QueryIdExhaustedException::class.java) {
                store.allocateAndPackBatch(walletA, 10, 2000L, fixedAllocator, 1200L) { q, vu, _ ->
                    SignedBatchMessage(q, vu, "boc-2", "h2")
                }
            }

            // Send then confirm b1 at t=2000; holdDurationMs = (2*10 + 5)*1000 = 25000ms
            store.markBatchSent(b1.batch.id, 1500L)
            store.markBatchConfirmed(b1.batch.id, 2000L)
            assertThrows(QueryIdExhaustedException::class.java) {
                store.allocateAndPackBatch(walletA, 10, 2000L, fixedAllocator, 10_000L) { q, vu, _ ->
                    SignedBatchMessage(q, vu, "boc-2", "h2")
                }
            }

            // After hold window (t=30_000 >= 27_000), slot is archived and reused
            val b2 = store.allocateAndPackBatch(walletA, 10, 3000L, fixedAllocator, 30_000L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-2", "h2")
            }!!
            assertEquals(QueryId(0, 0), b2.batch.queryId)
            assertNull(store.findBatch(b1.batch.id))
        }
    }
}
