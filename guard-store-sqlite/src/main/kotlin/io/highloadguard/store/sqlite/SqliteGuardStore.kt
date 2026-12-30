package io.highloadguard.store.sqlite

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
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types

class SqliteGuardStore(
    private val config: SqliteConfig,
) : GuardStore {

    private val lock = Any()
    private val connection: Connection

    init {
        config.dbPath.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        connection = DriverManager.getConnection(config.jdbcUrl())
        connection.autoCommit = true
        applyPragmas(connection)
    }

    private fun applyPragmas(conn: Connection) {
        conn.createStatement().use { st ->
            // wal + full sync so kill -9 does not drop cursor or committed packed boc
            st.execute("PRAGMA journal_mode = WAL")
            val syncMode = if (config.synchronousFull) "FULL" else "NORMAL"
            st.execute("PRAGMA synchronous = $syncMode")
            st.execute("PRAGMA foreign_keys = ON")
            st.execute("PRAGMA busy_timeout = ${config.busyTimeoutMs}")
        }
    }

    fun readPragma(name: String): String = synchronized(lock) {
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA $name").use { rs ->
                if (rs.next()) rs.getString(1) else ""
            }
        }
    }

    fun walCheckpoint(mode: String = "PASSIVE"): Triple<Int, Int, Int> = synchronized(lock) {
        val m = mode.uppercase()
        require(m in setOf("PASSIVE", "FULL", "RESTART", "TRUNCATE")) { "unsupported wal checkpoint mode: $mode" }
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA wal_checkpoint($m)").use { rs ->
                if (rs.next()) Triple(rs.getInt(1), rs.getInt(2), rs.getInt(3)) else Triple(0, 0, 0)
            }
        }
    }

    override fun initSchema() = synchronized(lock) {
        connection.createStatement().use { st ->
            for (sql in SqliteSchema.statements) {
                st.execute(sql)
            }
        }
    }

    override fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String?): EnqueueResult = inWriteTx { conn ->
        findItemByKeyInternal(conn, request.idempotencyKey)?.let { existing ->
            return@inWriteTx EnqueueResult(existing, created = false)
        }

        val id = conn.prepareStatement(
            """
            INSERT INTO payout_items (
                idempotency_key, wallet_address, batch_id, destination, amount_nano,
                asset_type, asset_master, comment, payload_boc, status, created_at
            ) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            Statement.RETURN_GENERATED_KEYS,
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
            ps.executeUpdate()
            ps.generatedKeys.use { keys ->
                check(keys.next()) { "failed to obtain generated payout_items.id" }
                keys.getLong(1)
            }
        }

        val created = PayoutItem(
            id = id,
            idempotencyKey = request.idempotencyKey,
            batchId = null,
            destination = request.destination,
            amountNano = request.amountNano,
            asset = request.asset,
            comment = request.comment,
            payloadBoc = request.payloadBoc,
            status = PayoutStatus.QUEUED,
            createdAt = nowEpochMs,
        )
        EnqueueResult(created, created = true)
    }

    override fun findItemByIdempotencyKey(idempotencyKey: String): PayoutItem? = synchronized(lock) {
        findItemByKeyInternal(connection, idempotencyKey)
    }

    override fun listItemsByBatch(batchId: Long): List<PayoutItem> = synchronized(lock) {
        listItemsByBatchInternal(connection, batchId)
    }

    override fun listItemsByStatus(status: PayoutStatus, limit: Int): List<PayoutItem> = synchronized(lock) {
        connection.prepareStatement(
            "SELECT * FROM payout_items WHERE status = ? ORDER BY id DESC LIMIT ?"
        ).use { ps ->
            ps.setString(1, status.name)
            ps.setInt(2, limit)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<PayoutItem>()
                while (rs.next()) list.add(mapItem(rs))
                list
            }
        }
    }

    override fun listQueuedItems(limit: Int, walletAddress: String?): List<PayoutItem> = synchronized(lock) {
        listQueuedInternal(connection, limit, walletAddress)
    }

    override fun countQueuedItems(walletAddress: String?): Long = synchronized(lock) {
        val sql = if (walletAddress != null) {
            "SELECT COUNT(*) FROM payout_items WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?)"
        } else {
            "SELECT COUNT(*) FROM payout_items WHERE status = ?"
        }
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    override fun oldestQueuedCreatedAt(walletAddress: String?): Long? = synchronized(lock) {
        val sql = if (walletAddress != null) {
            "SELECT MIN(created_at) FROM payout_items WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?)"
        } else {
            "SELECT MIN(created_at) FROM payout_items WHERE status = ?"
        }
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    val v = rs.getLong(1)
                    if (rs.wasNull()) null else v
                } else {
                    null
                }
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
    ): PackedBatchResult? = inWriteTx { conn ->
        val queued = if (itemIds != null) {
            listQueuedByIdsInternal(conn, itemIds, maxBatchSize, walletAddress)
        } else {
            listQueuedInternal(conn, maxBatchSize, walletAddress)
        }
        if (queued.isEmpty()) return@inWriteTx null

        val queryId = allocateQueryIdInTx(conn, walletAddress, allocator, nowEpochMs)
        val signed = messageSigner(queryId, validUntilSeconds, queued)
        check(signed.queryId == queryId) { "signer returned mismatched queryId: ${signed.queryId} != $queryId" }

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

        val batch = requireNotNull(findBatchInternal(conn, batchId))
        val updatedItems = queued.map { it.copy(batchId = batchId, status = PayoutStatus.IN_BATCH) }
        PackedBatchResult(batch, updatedItems)
    }

    override fun createPendingBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
    ): PackedBatchResult? = inWriteTx { conn ->
        val queued = listQueuedInternal(conn, maxBatchSize, walletAddress)
        if (queued.isEmpty()) return@inWriteTx null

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

        val batch = requireNotNull(findBatchInternal(conn, batchId))
        val updatedItems = queued.map { it.copy(batchId = batchId, status = PayoutStatus.IN_BATCH) }
        PackedBatchResult(batch, updatedItems)
    }

    override fun markBatchPacked(batchId: Long, bocBase64: String, nowEpochMs: Long): PayoutBatch = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun markBatchSent(batchId: Long, sentAtEpochMs: Long): PayoutBatch = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun recordBatchRetry(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = inWriteTx { conn ->
        requireBatch(conn, batchId)
        conn.prepareStatement(
            "UPDATE payout_batches SET retry_count = retry_count + 1, last_error = ? WHERE id = ?"
        ).use { ps ->
            setNullableString(ps, 1, error)
            ps.setLong(2, batchId)
            ps.executeUpdate()
        }
        requireBatch(conn, batchId)
    }

    override fun markBatchConfirmed(batchId: Long, confirmedAtEpochMs: Long): PayoutBatch = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun markBatchExpired(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun markBatchFailed(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun requeueExpiredBatch(batchId: Long, nowEpochMs: Long): List<PayoutItem> = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun expireAndRequeueBatch(batchId: Long, error: String?, nowEpochMs: Long): List<PayoutItem> = inWriteTx { conn ->
        val existing = requireBatch(conn, batchId)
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

    override fun findBatch(batchId: Long): PayoutBatch? = synchronized(lock) {
        findBatchInternal(connection, batchId)
    }

    override fun findBatchesByState(state: BatchState, walletAddress: String?): List<PayoutBatch> = synchronized(lock) {
        val sql = if (walletAddress != null) {
            "SELECT * FROM payout_batches WHERE state = ? AND wallet_address = ? ORDER BY id ASC"
        } else {
            "SELECT * FROM payout_batches WHERE state = ? ORDER BY id ASC"
        }
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, state.name)
            if (walletAddress != null) ps.setString(2, walletAddress)
            ps.executeQuery().use { rs ->
                val result = mutableListOf<PayoutBatch>()
                while (rs.next()) result.add(mapBatch(rs))
                result
            }
        }
    }

    override fun listRecentBatches(limit: Int, state: BatchState?): List<PayoutBatch> = synchronized(lock) {
        val sql = if (state != null) {
            "SELECT * FROM payout_batches WHERE state = ? ORDER BY id DESC LIMIT ?"
        } else {
            "SELECT * FROM payout_batches ORDER BY id DESC LIMIT ?"
        }
        connection.prepareStatement(sql).use { ps ->
            if (state != null) {
                ps.setString(1, state.name)
                ps.setInt(2, limit)
            } else {
                ps.setInt(1, limit)
            }
            ps.executeQuery().use { rs ->
                val result = mutableListOf<PayoutBatch>()
                while (rs.next()) result.add(mapBatch(rs))
                result
            }
        }
    }

    override fun getCursor(walletAddress: String): QueryIdCursor? = synchronized(lock) {
        getCursorInternal(connection, walletAddress)
    }

    override fun countOccupiedSlots(walletAddress: String, windowStartEpochMs: Long): Long = synchronized(lock) {
        connection.prepareStatement(
            """
            SELECT COUNT(*) FROM payout_batches
            WHERE wallet_address = ?
              AND (released_at IS NULL OR released_at >= ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setLong(2, windowStartEpochMs)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    override fun recoverOrphanedItems(nowEpochMs: Long, walletAddress: String?): Int = inWriteTx { conn ->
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

    override fun failStuckPendingBatches(nowEpochMs: Long, walletAddress: String?): Int = inWriteTx { conn ->
        val pendingIds = mutableListOf<Long>()
        val sql = if (walletAddress != null) {
            "SELECT id FROM payout_batches WHERE state = ? AND boc_base64 IS NULL AND wallet_address = ?"
        } else {
            "SELECT id FROM payout_batches WHERE state = ? AND boc_base64 IS NULL"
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

    override fun getStats(walletAddress: String, windowStartEpochMs: Long): StoreStats = synchronized(lock) {
        val itemCounts = mutableMapOf<PayoutStatus, Long>()
        connection.prepareStatement(
            "SELECT status, COUNT(*) FROM payout_items WHERE wallet_address IS NULL OR wallet_address = ? GROUP BY status"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    itemCounts[PayoutStatus.valueOf(rs.getString(1))] = rs.getLong(2)
                }
            }
        }

        val batchCounts = mutableMapOf<BatchState, Long>()
        connection.prepareStatement(
            "SELECT state, COUNT(*) FROM payout_batches WHERE wallet_address = ? GROUP BY state"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    batchCounts[BatchState.valueOf(rs.getString(1))] = rs.getLong(2)
                }
            }
        }

        StoreStats(
            queuedItems = itemCounts[PayoutStatus.QUEUED] ?: 0L,
            inBatchItems = itemCounts[PayoutStatus.IN_BATCH] ?: 0L,
            sentItems = itemCounts[PayoutStatus.SENT] ?: 0L,
            confirmedItems = itemCounts[PayoutStatus.CONFIRMED] ?: 0L,
            failedItems = itemCounts[PayoutStatus.FAILED] ?: 0L,
            batchesByState = batchCounts,
            occupiedSlotsInWindow = countOccupiedSlots(walletAddress, windowStartEpochMs),
            cursor = getCursorInternal(connection, walletAddress),
        )
    }

    override fun close() = synchronized(lock) {
        if (!connection.isClosed) {
            try {
                connection.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") }
            } catch (_: Throwable) {
            }
            connection.close()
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
        // detach already-terminal items from the archived batch so FK stays clean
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
                check(keys.next()) { "failed to obtain generated payout_batches.id" }
                keys.getLong(1)
            }
        }
    }

    private fun attachItemsToBatch(
        conn: Connection,
        batchId: Long,
        items: List<PayoutItem>,
        status: PayoutStatus,
    ) {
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

    private fun findItemByKeyInternal(conn: Connection, key: String): PayoutItem? {
        return conn.prepareStatement("SELECT * FROM payout_items WHERE idempotency_key = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) mapItem(rs) else null }
        }
    }

    private fun listItemsByBatchInternal(conn: Connection, batchId: Long): List<PayoutItem> {
        return conn.prepareStatement("SELECT * FROM payout_items WHERE batch_id = ? ORDER BY id ASC").use { ps ->
            ps.setLong(1, batchId)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<PayoutItem>()
                while (rs.next()) list.add(mapItem(rs))
                list
            }
        }
    }

    private fun listQueuedInternal(conn: Connection, limit: Int, walletAddress: String?): List<PayoutItem> {
        val sql = if (walletAddress != null) {
            "SELECT * FROM payout_items WHERE status = ? AND (wallet_address IS NULL OR wallet_address = ?) ORDER BY id ASC LIMIT ?"
        } else {
            "SELECT * FROM payout_items WHERE status = ? ORDER BY id ASC LIMIT ?"
        }
        return conn.prepareStatement(sql).use { ps ->
            var idx = 1
            ps.setString(idx++, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(idx++, walletAddress)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<PayoutItem>()
                while (rs.next()) list.add(mapItem(rs))
                list
            }
        }
    }

    private fun listQueuedByIdsInternal(
        conn: Connection,
        itemIds: List<Long>,
        limit: Int,
        walletAddress: String?,
    ): List<PayoutItem> {
        if (itemIds.isEmpty()) return emptyList()
        val placeholders = itemIds.joinToString(",") { "?" }
        val walletClause = if (walletAddress != null) "AND (wallet_address IS NULL OR wallet_address = ?)" else ""
        return conn.prepareStatement(
            "SELECT * FROM payout_items WHERE status = ? $walletClause AND id IN ($placeholders) ORDER BY id ASC LIMIT ?"
        ).use { ps ->
            var idx = 1
            ps.setString(idx++, PayoutStatus.QUEUED.name)
            if (walletAddress != null) ps.setString(idx++, walletAddress)
            for (id in itemIds) ps.setLong(idx++, id)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<PayoutItem>()
                while (rs.next()) list.add(mapItem(rs))
                list
            }
        }
    }

    private fun findBatchInternal(conn: Connection, batchId: Long): PayoutBatch? {
        return conn.prepareStatement("SELECT * FROM payout_batches WHERE id = ?").use { ps ->
            ps.setLong(1, batchId)
            ps.executeQuery().use { rs -> if (rs.next()) mapBatch(rs) else null }
        }
    }

    private fun findBatchBySlotInternal(conn: Connection, walletAddress: String, queryId: QueryId): PayoutBatch? {
        return conn.prepareStatement(
            "SELECT * FROM payout_batches WHERE wallet_address = ? AND query_shift = ? AND query_bit = ?"
        ).use { ps ->
            ps.setString(1, walletAddress)
            ps.setInt(2, queryId.shift)
            ps.setInt(3, queryId.bitNumber)
            ps.executeQuery().use { rs -> if (rs.next()) mapBatch(rs) else null }
        }
    }

    private fun requireBatch(conn: Connection, batchId: Long): PayoutBatch =
        findBatchInternal(conn, batchId) ?: error("Batch#$batchId not found")

    private fun getCursorInternal(conn: Connection, walletAddress: String): QueryIdCursor? {
        return conn.prepareStatement("SELECT * FROM query_id_cursor WHERE wallet_address = ?").use { ps ->
            ps.setString(1, walletAddress)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    QueryIdCursor(
                        walletAddress = rs.getString("wallet_address"),
                        lastShift = rs.getInt("last_shift"),
                        lastBit = rs.getInt("last_bit"),
                        updatedAt = rs.getLong("updated_at"),
                    )
                } else {
                    null
                }
            }
        }
    }

    private inline fun <T> inWriteTx(block: (Connection) -> T): T = synchronized(lock) {
        connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        try {
            val result = block(connection)
            connection.createStatement().use { it.execute("COMMIT") }
            result
        } catch (t: Throwable) {
            try {
                connection.createStatement().use { it.execute("ROLLBACK") }
            } catch (_: Throwable) {
            }
            throw t
        }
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

    private fun setNullableString(ps: java.sql.PreparedStatement, idx: Int, value: String?) {
        if (value == null) ps.setNull(idx, Types.VARCHAR) else ps.setString(idx, value)
    }

    private fun setNullableLong(ps: java.sql.PreparedStatement, idx: Int, value: Long?) {
        if (value == null) ps.setNull(idx, Types.BIGINT) else ps.setLong(idx, value)
    }
}
