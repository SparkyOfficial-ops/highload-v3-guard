package io.highloadguard.store.pg

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.store.EnqueueResult
import io.highloadguard.store.jdbc.AbstractJdbcGuardStore
import java.sql.Connection
import javax.sql.DataSource

class PostgresGuardStore(
    private val dataSource: DataSource,
    private val ownsDataSource: Boolean = false,
    private val schemaName: String = "public",
) : AbstractJdbcGuardStore() {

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

    override fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String?): EnqueueResult = inWriteTransaction { conn ->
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
            bindEnqueueParams(ps, request, walletAddress, nowEpochMs)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

        if (insertedId != null) {
            EnqueueResult(newQueuedItem(insertedId, request, nowEpochMs), created = true)
        } else {
            val existing = requireNotNull(findItemByKeyInternal(conn, request.idempotencyKey))
            EnqueueResult(existing, created = false)
        }
    }

    override fun close() {
        if (ownsDataSource && dataSource is AutoCloseable) {
            dataSource.close()
        }
    }

    override fun <T> withReadConn(block: (Connection) -> T): T = dataSource.connection.use { conn ->
        if (schemaName != "public") conn.schema = schemaName
        block(conn)
    }

    override fun <T> inWriteTransaction(block: (Connection) -> T): T = dataSource.connection.use { conn ->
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

    override fun beforeWalletMutation(conn: Connection, walletAddress: String) {
        conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { ps ->
            ps.setString(1, walletAddress)
            ps.execute()
        }
    }

    override fun selectBatchForUpdateSql(): String = "SELECT * FROM payout_batches WHERE id = ? FOR UPDATE"

    override fun selectPendingBatchesSql(withWallet: Boolean): String =
        super.selectPendingBatchesSql(withWallet) + " FOR UPDATE"

    override fun selectQueuedForPack(conn: Connection, limit: Int, walletAddress: String): List<PayoutItem> {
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

    override fun selectQueuedByIdsForPack(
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

    override fun upsertCursorRow(conn: Connection, walletAddress: String, queryId: QueryId, nowEpochMs: Long) {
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
}
