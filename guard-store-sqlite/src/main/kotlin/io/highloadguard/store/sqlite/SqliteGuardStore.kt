package io.highloadguard.store.sqlite

import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.store.EnqueueResult
import io.highloadguard.store.jdbc.AbstractJdbcGuardStore
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement

class SqliteGuardStore(
    private val config: SqliteConfig,
) : AbstractJdbcGuardStore() {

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

    override fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String?): EnqueueResult = inWriteTransaction { conn ->
        findItemByKeyInternal(conn, request.idempotencyKey)?.let { existing ->
            return@inWriteTransaction EnqueueResult(existing, created = false)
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
            bindEnqueueParams(ps, request, walletAddress, nowEpochMs)
            ps.executeUpdate()
            ps.generatedKeys.use { keys ->
                check(keys.next()) { "failed to obtain generated payout_items.id" }
                keys.getLong(1)
            }
        }

        EnqueueResult(newQueuedItem(id, request, nowEpochMs), created = true)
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

    override fun <T> withReadConn(block: (Connection) -> T): T = synchronized(lock) {
        block(connection)
    }

    override fun <T> inWriteTransaction(block: (Connection) -> T): T = synchronized(lock) {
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
            for (id in itemIds) ps.setLong(idx++, id)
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
}
