package io.highloadguard.store.pg

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.highloadguard.allocator.QueryIdAllocator
import io.highloadguard.allocator.QueryIdExhaustedException
import io.highloadguard.fsm.BatchStateMachine
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutBatch
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.model.QueryIdCursor
import io.highloadguard.store.EnqueueResult
import io.highloadguard.store.GuardStore
import io.highloadguard.store.PackedBatchResult
import io.highloadguard.store.StoreStats
import io.highloadguard.ton.SignedBatchMessage
import java.math.BigInteger
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource

class PostgresGuardStore(
    private val dataSource: DataSource,
    private val ownsDataSource: Boolean = false,
    private val schemaName: String = "public",
) : GuardStore {

    constructor(config: PostgresConfig) : this(
        dataSource = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = config.jdbcUrl
                username = config.username
                password = config.password
                maximumPoolSize = config.maxPoolSize
                connectionTimeout = config.connectionTimeoutMs
                isAutoCommit = true
                poolName = "highload-v3-guard-pg"
            }
        ),
        ownsDataSource = true,
        schemaName = config.schemaName,
    )

    override fun initSchema() {
        dataSource.connection.use { conn ->
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                conn.createStatement().use { st ->
                    if (schemaName != "public") {
                        st.execute("""CREATE SCHEMA IF NOT EXISTS "$schemaName"""")
                    }
                    conn.schema = schemaName
                    for (sql in PostgresSchema.statements("public")) {
                        st.execute(sql)
                    }
                }
                conn.commit()
            } catch (t: Throwable) {
                try {
                    conn.rollback()
                } catch (_: Throwable) {
                }
                throw t
            } finally {
                try {
                    conn.autoCommit = prevAutoCommit
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun tryAcquireWalletLock(walletAddress: String): AutoCloseable? {
        val lockKey = "tick:$schemaName:$walletAddress"
        val conn = dataSource.connection
        val acquired = try {
            conn.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))").use { ps ->
                ps.setString(1, lockKey)
                ps.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        } catch (t: Throwable) {
            try {
                conn.close()
            } catch (_: Throwable) {
            }
            throw t
        }
        if (!acquired) {
            conn.close()
            return null
        }
        return AutoCloseable {
            try {
                conn.prepareStatement("SELECT pg_advisory_unlock(hashtext(?))").use { ps ->
                    ps.setString(1, lockKey)
                    ps.execute()
                }
            } finally {
                conn.close()
            }
        }
    }

    override fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String?): EnqueueResult = inTx { conn ->
        val insertedId: Long? = conn.prepareStatement(
            """
            INSERT INTO payout_items (
                idempotency_key, wallet_address, batch_id, destination, amount_nano,
                asset_type, asset_master, comment, payload_boc, status, created_at
            ) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (idempotency_key) DO NOTHING
            RETURNING id
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, request.idempotencyKey)
            setNullableString(ps, 2, walletAddress)
            ps.setString(3, request.destination)
            ps.setString(4, request.amountNano.toString())
            ps.setString(5, request.asset.typeName)
            setNullableString(ps, 6, request.asset.masterAddress)
            setNullableString(ps, 7, request.comment)
            setNullableString(ps, 8, request.payloadBoc)
            ps.setString(9, PayoutStatus.QUEUED.name)
            ps.setLong(10, nowEpochMs)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

        if (insertedId != null) {
            EnqueueResult(
                item = PayoutItem(
                    id = insertedId,
                    idempotencyKey = request.idempotencyKey,
                    batchId = null,
                    destination = request.destination,
                    amountNano = request.amountNano,
                    asset = request.asset,
                    comment = request.comment,
                    payloadBoc = request.payloadBoc,
                    status = PayoutStatus.QUEUED,
                    createdAt = nowEpochMs,
                ),
                created = true,
            )
        } else {
            val existing = requireNotNull(findItemByKeyInternal(conn, request.idempotencyKey))
            EnqueueResult(existing, created = false)
        }
    }

    override fun findItemByIdempotencyKey(idempotencyKey: String): PayoutItem? = withConn { conn ->
        findItemByKeyInternal(conn, idempotencyKey)
    }

    override fun listItemsByBatch(batchId: Long): List<PayoutItem> = withConn { conn ->
        listItemsByBatchInternal(conn, batchId)
    }

    override fun listItemsByStatus(status: PayoutStatus, limit: Int): List<PayoutItem> = withConn { conn ->
        conn.prepareStatement(
            "SELECT * FROM payout_items WHERE status = ? ORDER BY id DESC LIMIT ?"
        ).use { ps ->
            ps.setString(1, status.name)
            ps.setInt(2, limit)
            ps.executeQuery().use { rs -> collectItems(rs) }
        }
    }

    override fun listQueuedItems(limit: Int, walletAddress: String?): List<PayoutItem> = withConn { conn ->
        val sql = if (walletAddress != null) {
            "SELECT * FROM payout_items WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?) ORDER BY id ASC LIMIT ?"
        } else {
            "SELECT * FROM payout_items WHERE status = ? ORDER BY id ASC LIMIT ?"
        }
        conn.prepareStatement(sql).use { ps ->
            var idx = 1
            ps.setString(idx++, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(idx++, walletAddress)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs -> collectItems(rs) }
        }
    }

    override fun countQueuedItems(walletAddress: String?): Long = withConn { conn ->
        val sql = if (walletAddress != null) {
            "SELECT COUNT(*) FROM payout_items WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?)"
        } else {
            "SELECT COUNT(*) FROM payout_items WHERE status = ?"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    override fun oldestQueuedCreatedAt(walletAddress: String?): Long? = withConn { conn ->
        val sql = if (walletAddress != null) {
            "SELECT MIN(created_at) FROM payout_items WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?)"
        } else {
            "SELECT MIN(created_at) FROM payout_items WHERE status = ?"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    val v = rs.getLong(1)
                    if (rs.wasNull()) null else v
                } else null
            }
        }
    }

    override fun allocateAndPackBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
        itemIds: List<Long>?,
        messageSigner: (queryId: QueryId, validUntilSeconds: Long, items: List<PayoutItem>) -> SignedBatchMessage,
    ): PackedBatchResult? = inTx { conn ->
        // serialize query_id cursor advancement per wallet across cluster replicas
        acquireWalletAdvisoryLock(conn, walletAddress)

        val queued = if (itemIds != null) {
            lockQueuedItemsByIds(conn, itemIds, maxBatchSize, walletAddress)
        } else {
            lockQueuedItems(conn, maxBatchSize, walletAddress)
        }
        if (queued.isEmpty()) return@inTx null

        val queryId = allocateQueryIdInTx(conn, walletAddress, allocator, nowEpochMs)
        val signed = messageSigner(queryId, validUntilSeconds, queued)
        check(signed.queryId == queryId) { "signer returned mismatched queryId" }

        val batchId = insertBatchInternal(
            conn = conn,
            walletAddress = walletAddress,
            queryId = queryId,
            state = BatchState.PACKED,
            bocBase64 = signed.bocBase64,
            validUntilSeconds = signed.validUntilSeconds,
            createdAt = nowEpochMs,
        )
        attachItemsToBatch(conn, batchId, queued, PayoutStatus.IN_BATCH)
        upsertCursor(conn, walletAddress, queryId, nowEpochMs)

        val batch = requireBatch(conn, batchId)
        val updatedItems = queued.map { it.copy(batchId = batchId, status = PayoutStatus.IN_BATCH) }
        PackedBatchResult(batch, updatedItems)
    }

    override fun createPendingBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
    ): PackedBatchResult? = inTx { conn ->
        acquireWalletAdvisoryLock(conn, walletAddress)

        val queued = lockQueuedItems(conn, maxBatchSize, walletAddress)
        if (queued.isEmpty()) return@inTx null

        val queryId = allocateQueryIdInTx(conn, walletAddress, allocator, nowEpochMs)
        val batchId = insertBatchInternal(
            conn = conn,
            walletAddress = walletAddress,
            queryId = queryId,
            state = BatchState.PENDING,
            bocBase64 = null,
            validUntilSeconds = validUntilSeconds,
            createdAt = nowEpochMs,
        )
        attachItemsToBatch(conn, batchId, queued, PayoutStatus.IN_BATCH)
        upsertCursor(conn, walletAddress, queryId, nowEpochMs)

        val batch = requireBatch(conn, batchId)
        val updatedItems = queued.map { it.copy(batchId = batchId, status = PayoutStatus.IN_BATCH) }
        PackedBatchResult(batch, updatedItems)
    }

    override fun markBatchPacked(batchId: Long, bocBase64: String, nowEpochMs: Long): PayoutBatch = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.PACKED)
        conn.prepareStatement(
            "UPDATE payout_batches SET state = ?, boc_base64 = ?, last_error = NULL WHERE id = ?"
        ).use { ps ->
            ps.setString(1, BatchState.PACKED.name)
            ps.setString(2, bocBase64)
            ps.setLong(3, batchId)
            ps.executeUpdate()
        }
        requireBatch(conn, batchId)
    }

    override fun markBatchSent(batchId: Long, sentAtEpochMs: Long): PayoutBatch = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.SENT)
        conn.prepareStatement(
            "UPDATE payout_batches SET state = ?, sent_at = COALESCE(sent_at, ?) WHERE id = ?"
        ).use { ps ->
            ps.setString(1, BatchState.SENT.name)
            ps.setLong(2, sentAtEpochMs)
            ps.setLong(3, batchId)
            ps.executeUpdate()
        }
        updateItemsStatusByBatch(conn, batchId, PayoutStatus.SENT)
        requireBatch(conn, batchId)
    }

    override fun recordBatchRetry(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = inTx { conn ->
        requireBatchForUpdate(conn, batchId)
        conn.prepareStatement(
            "UPDATE payout_batches SET retry_count = retry_count + 1, last_error = ? WHERE id = ?"
        ).use { ps ->
            setNullableString(ps, 1, error)
            ps.setLong(2, batchId)
            ps.executeUpdate()
        }
        requireBatch(conn, batchId)
    }

    override fun markBatchConfirmed(batchId: Long, confirmedAtEpochMs: Long): PayoutBatch = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.CONFIRMED)
        conn.prepareStatement(
            """
            UPDATE payout_batches
            SET state = ?, confirmed_at = ?, released_at = COALESCE(released_at, ?), last_error = NULL
            WHERE id = ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, BatchState.CONFIRMED.name)
            ps.setLong(2, confirmedAtEpochMs)
            ps.setLong(3, confirmedAtEpochMs)
            ps.setLong(4, batchId)
            ps.executeUpdate()
        }
        updateItemsStatusByBatch(conn, batchId, PayoutStatus.CONFIRMED)
        requireBatch(conn, batchId)
    }

    override fun markBatchExpired(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.EXPIRED)
        val releasedAt = maxOf(existing.validUntil * 1000L, nowEpochMs)
        conn.prepareStatement(
            """
            UPDATE payout_batches
            SET state = ?, last_error = ?, released_at = COALESCE(released_at, ?)
            WHERE id = ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, BatchState.EXPIRED.name)
            setNullableString(ps, 2, error)
            ps.setLong(3, releasedAt)
            ps.setLong(4, batchId)
            ps.executeUpdate()
        }
        requireBatch(conn, batchId)
    }

    override fun markBatchFailed(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.FAILED)
        conn.prepareStatement(
            """
            UPDATE payout_batches
            SET state = ?, last_error = ?, released_at = COALESCE(released_at, ?)
            WHERE id = ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, BatchState.FAILED.name)
            setNullableString(ps, 2, error)
            ps.setLong(3, nowEpochMs)
            ps.setLong(4, batchId)
            ps.executeUpdate()
        }
        updateItemsStatusByBatch(conn, batchId, PayoutStatus.FAILED)
        requireBatch(conn, batchId)
    }

    override fun requeueExpiredBatch(batchId: Long, nowEpochMs: Long): List<PayoutItem> = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        check(existing.state == BatchState.EXPIRED) {
            "Can only requeue EXPIRED batch, batch#$batchId is ${existing.state}"
        }
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.FAILED)
        val items = listItemsByBatchInternal(conn, batchId)
        conn.prepareStatement(
            """
            UPDATE payout_batches
            SET state = ?, last_error = ?, released_at = COALESCE(released_at, ?)
            WHERE id = ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, BatchState.FAILED.name)
            ps.setString(2, "requeued to new query_id")
            ps.setLong(3, nowEpochMs)
            ps.setLong(4, batchId)
            ps.executeUpdate()
        }
        conn.prepareStatement(
            "UPDATE payout_items SET batch_id = NULL, status = ? WHERE batch_id = ?"
        ).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            ps.setLong(2, batchId)
            ps.executeUpdate()
        }
        items.map { it.copy(batchId = null, status = PayoutStatus.QUEUED) }
    }

    override fun expireAndRequeueBatch(batchId: Long, error: String?, nowEpochMs: Long): List<PayoutItem> = inTx { conn ->
        val existing = requireBatchForUpdate(conn, batchId)
        BatchStateMachine.requireTransition(batchId, existing.state, BatchState.EXPIRED)
        BatchStateMachine.requireTransition(batchId, BatchState.EXPIRED, BatchState.FAILED)
        val releasedAt = maxOf(existing.validUntil * 1000L, nowEpochMs)
        val items = listItemsByBatchInternal(conn, batchId)
        conn.prepareStatement(
            """
            UPDATE payout_batches
            SET state = ?, last_error = ?, released_at = COALESCE(released_at, ?)
            WHERE id = ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, BatchState.FAILED.name)
            ps.setString(2, error ?: "expired and requeued to new query_id")
            ps.setLong(3, releasedAt)
            ps.setLong(4, batchId)
            ps.executeUpdate()
        }
        conn.prepareStatement(
            "UPDATE payout_items SET batch_id = NULL, status = ? WHERE batch_id = ?"
        ).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            ps.setLong(2, batchId)
            ps.executeUpdate()
        }
        items.map { it.copy(batchId = null, status = PayoutStatus.QUEUED) }
    }

    override fun findBatch(batchId: Long): PayoutBatch? = withConn { conn ->
        findBatchInternal(conn, batchId)
    }

    override fun findBatchesByState(state: BatchState, walletAddress: String?): List<PayoutBatch> = withConn { conn ->
        val sql = if (walletAddress != null) {
            "SELECT * FROM payout_batches WHERE state = ? AND wallet_address = ? ORDER BY id ASC"
        } else {
            "SELECT * FROM payout_batches WHERE state = ? ORDER BY id ASC"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, state.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs -> collectBatches(rs) }
        }
    }

    override fun listRecentBatches(limit: Int, state: BatchState?): List<PayoutBatch> = withConn { conn ->
        val sql = if (state != null) {
            "SELECT * FROM payout_batches WHERE state = ? ORDER BY id DESC LIMIT ?"
        } else {
            "SELECT * FROM payout_batches ORDER BY id DESC LIMIT ?"
        }
        conn.prepareStatement(sql).use { ps ->
            if (state != null) {
                ps.setString(1, state.name)
                ps.setInt(2, limit)
            } else {
                ps.setInt(1, limit)
            }
            ps.executeQuery().use { rs -> collectBatches(rs) }
        }
    }

    override fun getCursor(walletAddress: String): QueryIdCursor? = withConn { conn ->
        getCursorInternal(conn, walletAddress)
    }

    override fun countOccupiedSlots(walletAddress: String, windowStartEpochMs: Long): Long = withConn { conn ->
        conn.prepareStatement(
            """
            SELECT COUNT(*) FROM payout_batches
            WHERE wallet_address = ? AND (released_at IS NULL OR released_at >= ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setLong(2, windowStartEpochMs)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    override fun recoverOrphanedItems(nowEpochMs: Long, walletAddress: String?): Int = inTx { conn ->
        val walletClause = if (walletAddress != null) "AND (wallet_address IS NULL OR wallet_address = ?)" else ""
        conn.prepareStatement(
            """
            UPDATE payout_items
            SET status = ?, batch_id = NULL
            WHERE status = ?
              $walletClause
              AND (
                  batch_id IS NULL
                  OR batch_id NOT IN (
                      SELECT id FROM payout_batches WHERE state IN (?, ?, ?)
                  )
              )
            """.trimIndent()
        ).use { ps ->
            var idx = 1
            ps.setString(idx++, PayoutStatus.QUEUED.name)
            ps.setString(idx++, PayoutStatus.IN_BATCH.name)
            if (walletAddress != null) ps.setString(idx++, walletAddress)
            ps.setString(idx++, BatchState.PENDING.name)
            ps.setString(idx++, BatchState.PACKED.name)
            ps.setString(idx, BatchState.SENT.name)
            ps.executeUpdate()
        }
    }

    override fun failStuckPendingBatches(nowEpochMs: Long, walletAddress: String?): Int = inTx { conn ->
        val pendingIds = mutableListOf<Long>()
        val sql = if (walletAddress != null) {
            "SELECT id FROM payout_batches WHERE state = ? AND boc_base64 IS NULL AND wallet_address = ? FOR UPDATE"
        } else {
            "SELECT id FROM payout_batches WHERE state = ? AND boc_base64 IS NULL FOR UPDATE"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, BatchState.PENDING.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs ->
                while (rs.next()) pendingIds.add(rs.getLong(1))
            }
        }
        for (id in pendingIds) {
            conn.prepareStatement(
                "UPDATE payout_items SET status = ?, batch_id = NULL WHERE batch_id = ?"
            ).use { ps ->
                ps.setString(1, PayoutStatus.QUEUED.name)
                ps.setLong(2, id)
                ps.executeUpdate()
            }
            conn.prepareStatement(
                """
                UPDATE payout_batches
                SET state = ?, last_error = ?, released_at = COALESCE(released_at, ?)
                WHERE id = ?
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, BatchState.FAILED.name)
                ps.setString(2, "aborted pending batch on crash recovery")
                ps.setLong(3, nowEpochMs)
                ps.setLong(4, id)
                ps.executeUpdate()
            }
        }
        pendingIds.size
    }

    override fun getStats(walletAddress: String, windowStartEpochMs: Long): StoreStats = withConn { conn ->
        val itemCounts = mutableMapOf<PayoutStatus, Long>()
        conn.prepareStatement(
            "SELECT status, COUNT(*) FROM payout_items WHERE wallet_address IS NULL OR wallet_address = ? GROUP BY status"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.executeQuery().use { rs ->
                while (rs.next()) itemCounts[PayoutStatus.valueOf(rs.getString(1))] = rs.getLong(2)
            }
        }

        val batchCounts = mutableMapOf<BatchState, Long>()
        conn.prepareStatement(
            "SELECT state, COUNT(*) FROM payout_batches WHERE wallet_address = ? GROUP BY state"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.executeQuery().use { rs ->
                while (rs.next()) batchCounts[BatchState.valueOf(rs.getString(1))] = rs.getLong(2)
            }
        }

        val occupied = conn.prepareStatement(
            "SELECT COUNT(*) FROM payout_batches WHERE wallet_address = ? AND (released_at IS NULL OR released_at >= ?)"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setLong(2, windowStartEpochMs)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

        StoreStats(
            queuedItems = itemCounts[PayoutStatus.QUEUED] ?: 0L,
            inBatchItems = itemCounts[PayoutStatus.IN_BATCH] ?: 0L,
            sentItems = itemCounts[PayoutStatus.SENT] ?: 0L,
            confirmedItems = itemCounts[PayoutStatus.CONFIRMED] ?: 0L,
            failedItems = itemCounts[PayoutStatus.FAILED] ?: 0L,
            batchesByState = batchCounts,
            occupiedSlotsInWindow = occupied,
            cursor = getCursorInternal(conn, walletAddress),
        )
    }

    override fun close() {
        if (ownsDataSource && dataSource is AutoCloseable) {
            dataSource.close()
        }
    }

    private fun acquireWalletAdvisoryLock(conn: Connection, walletAddress: String) {
        conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { ps ->
            ps.setString(1, walletAddress)
            ps.execute()
        }
    }

    private fun lockQueuedItems(conn: Connection, limit: Int, walletAddress: String): List<PayoutItem> {
        return conn.prepareStatement(
            """
            SELECT * FROM payout_items
            WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?)
            ORDER BY id ASC LIMIT ? FOR UPDATE SKIP LOCKED
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            ps.setString(2, walletAddress)
            ps.setInt(3, limit)
            ps.executeQuery().use { rs -> collectItems(rs) }
        }
    }

    private fun lockQueuedItemsByIds(
        conn: Connection,
        itemIds: List<Long>,
        limit: Int,
        walletAddress: String,
    ): List<PayoutItem> {
        if (itemIds.isEmpty()) return emptyList()
        val sqlArray = conn.createArrayOf("bigint", itemIds.toTypedArray())
        return conn.prepareStatement(
            """
            SELECT * FROM payout_items
            WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?) AND id = ANY(?)
            ORDER BY id ASC LIMIT ? FOR UPDATE SKIP LOCKED
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            ps.setString(2, walletAddress)
            ps.setArray(3, sqlArray)
            ps.setInt(4, limit)
            ps.executeQuery().use { rs -> collectItems(rs) }
        }
    }

    private fun allocateQueryIdInTx(
        conn: Connection,
        walletAddress: String,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
    ): QueryId {
        val cursor = getCursorInternal(conn, walletAddress)
        val candidate = allocator.computeNext(cursor)
        val occupant = findBatchBySlotInternal(conn, walletAddress, candidate)
        if (occupant != null) {
            if (!BatchStateMachine.isTerminal(occupant.state) || occupant.releasedAt == null) {
                throw QueryIdExhaustedException(
                    walletAddress = walletAddress,
                    candidate = candidate,
                    reusableAfterEpochMs = nowEpochMs + allocator.policy.holdDurationMs,
                )
            }
            allocator.verifyReusable(walletAddress, candidate, occupant.releasedAt, nowEpochMs)
            archiveBatchForSlotReuse(conn, occupant, nowEpochMs)
        }
        return candidate
    }

    private fun archiveBatchForSlotReuse(conn: Connection, old: PayoutBatch, nowEpochMs: Long) {
        conn.prepareStatement(
            """
            INSERT INTO payout_batches_archive (
                original_id, wallet_address, query_shift, query_bit, state,
                valid_until, sent_at, confirmed_at, retry_count, last_error,
                created_at, released_at, archived_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { ps ->
            ps.setLong(1, old.id)
            ps.setString(2, old.walletAddress)
            ps.setInt(3, old.queryId.shift)
            ps.setInt(4, old.queryId.bitNumber)
            ps.setString(5, old.state.name)
            ps.setLong(6, old.validUntil)
            setNullableLong(ps, 7, old.sentAt)
            setNullableLong(ps, 8, old.confirmedAt)
            ps.setInt(9, old.retryCount)
            setNullableString(ps, 10, old.lastError)
            ps.setLong(11, old.createdAt)
            setNullableLong(ps, 12, old.releasedAt)
            ps.setLong(13, nowEpochMs)
            ps.executeUpdate()
        }
        conn.prepareStatement("UPDATE payout_items SET batch_id = NULL WHERE batch_id = ?").use { ps ->
            ps.setLong(1, old.id)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM payout_batches WHERE id = ?").use { ps ->
            ps.setLong(1, old.id)
            ps.executeUpdate()
        }
    }

    private fun insertBatchInternal(
        conn: Connection,
        walletAddress: String,
        queryId: QueryId,
        state: BatchState,
        bocBase64: String?,
        validUntilSeconds: Long,
        createdAt: Long,
    ): Long {
        return conn.prepareStatement(
            """
            INSERT INTO payout_batches (
                wallet_address, query_shift, query_bit, state, boc_base64,
                valid_until, sent_at, confirmed_at, retry_count, last_error, created_at, released_at
            ) VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, 0, NULL, ?, NULL)
            RETURNING id
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setInt(2, queryId.shift)
            ps.setInt(3, queryId.bitNumber)
            ps.setString(4, state.name)
            setNullableString(ps, 5, bocBase64)
            ps.setLong(6, validUntilSeconds)
            ps.setLong(7, createdAt)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "missing returned payout_batches.id" }
                rs.getLong(1)
            }
        }
    }

    private fun attachItemsToBatch(conn: Connection, batchId: Long, items: List<PayoutItem>, status: PayoutStatus) {
        conn.prepareStatement("UPDATE payout_items SET batch_id = ?, status = ? WHERE id = ?").use { ps ->
            for (item in items) {
                ps.setLong(1, batchId)
                ps.setString(2, status.name)
                ps.setLong(3, item.id)
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun updateItemsStatusByBatch(conn: Connection, batchId: Long, status: PayoutStatus) {
        conn.prepareStatement("UPDATE payout_items SET status = ? WHERE batch_id = ?").use { ps ->
            ps.setString(1, status.name)
            ps.setLong(2, batchId)
            ps.executeUpdate()
        }
    }

    private fun upsertCursor(conn: Connection, walletAddress: String, queryId: QueryId, nowEpochMs: Long) {
        conn.prepareStatement(
            """
            INSERT INTO query_id_cursor (wallet_address, last_shift, last_bit, updated_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (wallet_address) DO UPDATE SET
                last_shift = EXCLUDED.last_shift,
                last_bit = EXCLUDED.last_bit,
                updated_at = EXCLUDED.updated_at
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setInt(2, queryId.shift)
            ps.setInt(3, queryId.bitNumber)
            ps.setLong(4, nowEpochMs)
            ps.executeUpdate()
        }
    }

    private fun findItemByKeyInternal(conn: Connection, key: String): PayoutItem? =
        conn.prepareStatement("SELECT * FROM payout_items WHERE idempotency_key = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) mapItem(rs) else null }
        }

    private fun listItemsByBatchInternal(conn: Connection, batchId: Long): List<PayoutItem> =
        conn.prepareStatement("SELECT * FROM payout_items WHERE batch_id = ? ORDER BY id ASC").use { ps ->
            ps.setLong(1, batchId)
            ps.executeQuery().use { rs -> collectItems(rs) }
        }

    private fun findBatchInternal(conn: Connection, batchId: Long): PayoutBatch? =
        conn.prepareStatement("SELECT * FROM payout_batches WHERE id = ?").use { ps ->
            ps.setLong(1, batchId)
            ps.executeQuery().use { rs -> if (rs.next()) mapBatch(rs) else null }
        }

    private fun findBatchBySlotInternal(conn: Connection, walletAddress: String, queryId: QueryId): PayoutBatch? =
        conn.prepareStatement(
            "SELECT * FROM payout_batches WHERE wallet_address = ? AND query_shift = ? AND query_bit = ?"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setInt(2, queryId.shift)
            ps.setInt(3, queryId.bitNumber)
            ps.executeQuery().use { rs -> if (rs.next()) mapBatch(rs) else null }
        }

    private fun requireBatch(conn: Connection, batchId: Long): PayoutBatch =
        findBatchInternal(conn, batchId) ?: error("Batch#$batchId not found")

    private fun requireBatchForUpdate(conn: Connection, batchId: Long): PayoutBatch =
        conn.prepareStatement("SELECT * FROM payout_batches WHERE id = ? FOR UPDATE").use { ps ->
            ps.setLong(1, batchId)
            ps.executeQuery().use { rs ->
                if (rs.next()) mapBatch(rs) else error("Batch#$batchId not found")
            }
        }

    private fun getCursorInternal(conn: Connection, walletAddress: String): QueryIdCursor? =
        conn.prepareStatement("SELECT * FROM query_id_cursor WHERE wallet_address = ?").use { ps ->
            ps.setString(1, walletAddress)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    QueryIdCursor(
                        walletAddress = rs.getString("wallet_address"),
                        lastShift = rs.getInt("last_shift"),
                        lastBit = rs.getInt("last_bit"),
                        updatedAt = rs.getLong("updated_at"),
                    )
                } else null
            }
        }

    private inline fun <T> withConn(block: (Connection) -> T): T =
        dataSource.connection.use { conn ->
            if (schemaName != "public") conn.schema = schemaName
            block(conn)
        }

    private inline fun <T> inTx(block: (Connection) -> T): T = dataSource.connection.use { conn ->
        if (schemaName != "public") conn.schema = schemaName
        val prevAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            val result = block(conn)
            conn.commit()
            result
        } catch (t: Throwable) {
            try {
                conn.rollback()
            } catch (_: Throwable) {
            }
            throw t
        } finally {
            try {
                conn.autoCommit = prevAutoCommit
            } catch (_: Throwable) {
            }
        }
    }

    private fun collectItems(rs: ResultSet): List<PayoutItem> {
        val list = mutableListOf<PayoutItem>()
        while (rs.next()) list.add(mapItem(rs))
        return list
    }

    private fun collectBatches(rs: ResultSet): List<PayoutBatch> {
        val list = mutableListOf<PayoutBatch>()
        while (rs.next()) list.add(mapBatch(rs))
        return list
    }

    private fun mapItem(rs: ResultSet): PayoutItem {
        val batchIdRaw = rs.getLong("batch_id")
        val batchId = if (rs.wasNull()) null else batchIdRaw
        return PayoutItem(
            id = rs.getLong("id"),
            idempotencyKey = rs.getString("idempotency_key"),
            batchId = batchId,
            destination = rs.getString("destination"),
            amountNano = BigInteger(rs.getString("amount_nano")),
            asset = Asset.fromRaw(rs.getString("asset_type"), rs.getString("asset_master")),
            comment = rs.getString("comment"),
            payloadBoc = rs.getString("payload_boc"),
            status = PayoutStatus.valueOf(rs.getString("status")),
            createdAt = rs.getLong("created_at"),
        )
    }

    private fun mapBatch(rs: ResultSet): PayoutBatch {
        val sentAtRaw = rs.getLong("sent_at")
        val sentAt = if (rs.wasNull()) null else sentAtRaw
        val confirmedAtRaw = rs.getLong("confirmed_at")
        val confirmedAt = if (rs.wasNull()) null else confirmedAtRaw
        val releasedAtRaw = rs.getLong("released_at")
        val releasedAt = if (rs.wasNull()) null else releasedAtRaw
        return PayoutBatch(
            id = rs.getLong("id"),
            walletAddress = rs.getString("wallet_address"),
            queryId = QueryId(rs.getInt("query_shift"), rs.getInt("query_bit")),
            state = BatchState.valueOf(rs.getString("state")),
            bocBase64 = rs.getString("boc_base64"),
            validUntil = rs.getLong("valid_until"),
            sentAt = sentAt,
            confirmedAt = confirmedAt,
            retryCount = rs.getInt("retry_count"),
            lastError = rs.getString("last_error"),
            createdAt = rs.getLong("created_at"),
            releasedAt = releasedAt,
        )
    }

    private fun setNullableString(ps: PreparedStatement, idx: Int, value: String?) {
        if (value == null) ps.setNull(idx, Types.VARCHAR) else ps.setString(idx, value)
    }

    private fun setNullableLong(ps: PreparedStatement, idx: Int, value: Long?) {
        if (value == null) ps.setNull(idx, Types.BIGINT) else ps.setLong(idx, value)
    }
}
