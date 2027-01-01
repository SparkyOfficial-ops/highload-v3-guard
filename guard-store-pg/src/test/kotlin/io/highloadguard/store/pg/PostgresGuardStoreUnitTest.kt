package io.highloadguard.store.pg

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.ton.SignedBatchMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.Closeable
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.sql.Array as SqlArray
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

class PostgresGuardStoreUnitTest {

    private class FakePgHarness {
        val executedSql = mutableListOf<String>()
        var committed = 0
        var rolledBack = 0
        var connectionsClosed = 0
        var dataSourceClosed = false
        var lockAcquired = true
        var failOnSqlContains: String? = null
        var schemaSetTo: String? = null
        var enqueueReturnsId: Long? = 1L
        var queuedRows: List<Map<String, Any?>> = emptyList()
        var cursorRows: List<Map<String, Any?>> = emptyList()
        var batchRows: List<Map<String, Any?>> = emptyList()

        private fun makeResultSet(rows: List<Map<String, Any?>>): ResultSet {
            var idx = -1
            var lastWasNull = false
            return Proxy.newProxyInstance(
                ResultSet::class.java.classLoader,
                arrayOf(ResultSet::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "next" -> {
                        idx++
                        idx < rows.size
                    }
                    "getBoolean" -> {
                        val v = resolveVal(rows[idx], args!![0])
                        lastWasNull = v == null
                        (v as? Boolean) ?: false
                    }
                    "getLong" -> {
                        val v = resolveVal(rows[idx], args!![0])
                        lastWasNull = v == null
                        (v as? Number)?.toLong() ?: 0L
                    }
                    "getInt" -> {
                        val v = resolveVal(rows[idx], args!![0])
                        lastWasNull = v == null
                        (v as? Number)?.toInt() ?: 0
                    }
                    "getString" -> {
                        val v = resolveVal(rows[idx], args!![0])
                        lastWasNull = v == null
                        v?.toString()
                    }
                    "wasNull" -> lastWasNull
                    "close" -> Unit
                    else -> null
                }
            } as ResultSet
        }

        private fun resolveVal(row: Map<String, Any?>, key: Any): Any? = when (key) {
            is String -> row[key]
            is Int -> row.values.elementAtOrNull(key - 1)
            else -> null
        }

        private fun makePreparedStatement(sql: String): PreparedStatement {
            val normalized = sql.trim()
            return Proxy.newProxyInstance(
                PreparedStatement::class.java.classLoader,
                arrayOf(PreparedStatement::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "executeQuery" -> {
                        executedSql += normalized
                        failOnSqlContains?.let { needle ->
                            if (normalized.contains(needle, ignoreCase = true)) {
                                throw SQLException("simulated error on $needle")
                            }
                        }
                        when {
                            normalized.contains("pg_try_advisory_lock") ->
                                makeResultSet(listOf(mapOf("ok" to lockAcquired)))
                            normalized.startsWith("INSERT INTO payout_items") ->
                                makeResultSet(enqueueReturnsId?.let { listOf(mapOf("id" to it)) } ?: emptyList())
                            normalized.startsWith("INSERT INTO payout_batches") ->
                                makeResultSet(listOf(mapOf("id" to 10L)))
                            normalized.contains("FROM payout_batches WHERE id = ?") ->
                                makeResultSet(batchRows)
                            normalized.contains("FROM payout_items") ->
                                makeResultSet(queuedRows)
                            normalized.contains("FROM query_id_cursor") ->
                                makeResultSet(cursorRows)
                            normalized.contains("FROM payout_batches") ->
                                makeResultSet(emptyList())
                            else -> makeResultSet(emptyList())
                        }
                    }
                    "execute" -> {
                        executedSql += normalized
                        true
                    }
                    "executeUpdate" -> {
                        executedSql += normalized
                        1
                    }
                    "close", "setString", "setLong", "setInt", "setNull", "setArray" -> Unit
                    else -> null
                }
            } as PreparedStatement
        }

        private fun makeStatement(): Statement = Proxy.newProxyInstance(
            Statement::class.java.classLoader,
            arrayOf(Statement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execute" -> {
                    val sql = args!![0].toString()
                    executedSql += sql
                    failOnSqlContains?.let { needle ->
                        if (sql.contains(needle, ignoreCase = true)) {
                            throw SQLException("simulated statement failure: $needle")
                        }
                    }
                    true
                }
                "close" -> Unit
                else -> null
            }
        } as Statement

        private fun makeConnection(): Connection {
            var autoCommit = true
            return Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAutoCommit" -> autoCommit
                    "setAutoCommit" -> {
                        autoCommit = args!![0] as Boolean
                        Unit
                    }
                    "setSchema" -> {
                        schemaSetTo = args!![0]?.toString()
                        Unit
                    }
                    "createStatement" -> makeStatement()
                    "prepareStatement" -> makePreparedStatement(args!![0].toString())
                    "createArrayOf" -> Proxy.newProxyInstance(
                        SqlArray::class.java.classLoader,
                        arrayOf(SqlArray::class.java),
                    ) { _, _, _ -> null } as SqlArray
                    "commit" -> {
                        committed++
                        Unit
                    }
                    "rollback" -> {
                        rolledBack++
                        Unit
                    }
                    "close" -> {
                        connectionsClosed++
                        Unit
                    }
                    else -> null
                }
            } as Connection
        }

        fun makeDataSource(): DataSource = Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java, Closeable::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getConnection" -> makeConnection()
                "close" -> {
                    dataSourceClosed = true
                    Unit
                }
                else -> null
            }
        } as DataSource
    }

    @Test
    fun `initSchema creates custom schema, runs DDL and rolls back on failure`() {
        val h = FakePgHarness()
        val store = PostgresGuardStore(h.makeDataSource(), ownsDataSource = true, schemaName = "payouts")
        store.initSchema()
        assertEquals("payouts", h.schemaSetTo)
        assertTrue(h.executedSql.any { it.contains("""CREATE SCHEMA IF NOT EXISTS "payouts"""") })
        assertEquals(1, h.committed)

        h.failOnSqlContains = "payout_items"
        assertThrows(SQLException::class.java) { store.initSchema() }
        assertEquals(1, h.rolledBack)

        store.close()
        assertTrue(h.dataSourceClosed)
    }

    @Test
    fun `tryAcquireWalletLock handles acquired, denied, unlock and error`() {
        val h = FakePgHarness()
        val store = PostgresGuardStore(h.makeDataSource(), ownsDataSource = false)

        h.lockAcquired = true
        val handle = store.tryAcquireWalletLock("EQ_W1")
        assertNotNull(handle)
        handle!!.close()
        assertTrue(h.executedSql.any { it.contains("pg_advisory_unlock") })

        h.lockAcquired = false
        assertNull(store.tryAcquireWalletLock("EQ_W1"))

        h.failOnSqlContains = "pg_try_advisory_lock"
        assertThrows(SQLException::class.java) { store.tryAcquireWalletLock("EQ_W1") }

        store.close()
        assertFalse(h.dataSourceClosed)
    }

    @Test
    fun `enqueue handles insert and idempotent conflict lookup`() {
        val h = FakePgHarness()
        val store = PostgresGuardStore(h.makeDataSource())

        h.enqueueReturnsId = 42L
        val r1 = store.enqueue(PayoutRequest("k1", "EQ_D1", BigInteger.valueOf(100), Asset.Ton), 1000L, "EQ_W1")
        assertTrue(r1.created)
        assertEquals(42L, r1.item.id)

        h.enqueueReturnsId = null
        h.queuedRows = listOf(
            mapOf(
                "id" to 42L,
                "idempotency_key" to "k1",
                "batch_id" to null,
                "destination" to "EQ_D1",
                "amount_nano" to "100",
                "asset_type" to "TON",
                "asset_master" to null,
                "comment" to null,
                "payload_boc" to null,
                "status" to PayoutStatus.QUEUED.name,
                "created_at" to 1000L,
            )
        )
        val r2 = store.enqueue(PayoutRequest("k1", "EQ_D1", BigInteger.valueOf(100), Asset.Ton), 2000L, "EQ_W1")
        assertFalse(r2.created)
        assertEquals(42L, r2.item.id)
    }

    @Test
    fun `covers pack, pending batch, select FOR UPDATE SKIP LOCKED, and rollback`() {
        val h = FakePgHarness()
        h.queuedRows = listOf(
            mapOf(
                "id" to 7L,
                "idempotency_key" to "k7",
                "batch_id" to null,
                "destination" to "EQ_D7",
                "amount_nano" to "500",
                "asset_type" to "TON",
                "asset_master" to null,
                "comment" to null,
                "payload_boc" to null,
                "status" to PayoutStatus.QUEUED.name,
                "created_at" to 100L,
            )
        )
        h.batchRows = listOf(
            mapOf(
                "id" to 10L,
                "wallet_address" to "EQ_W1",
                "query_shift" to 0,
                "query_bit" to 0,
                "state" to BatchState.PACKED.name,
                "boc_base64" to "boc",
                "valid_until" to 2000L,
                "sent_at" to null,
                "confirmed_at" to null,
                "retry_count" to 0,
                "last_error" to null,
                "created_at" to 1000L,
                "released_at" to null,
            )
        )
        val store = PostgresGuardStore(h.makeDataSource(), schemaName = "custom")

        // Pack with normal queue (uses pg_advisory_xact_lock, FOR UPDATE SKIP LOCKED, RETURNING id, ON CONFLICT cursor)
        val packed = store.allocateAndPackBatch(
            walletAddress = "EQ_W1",
            maxBatchSize = 10,
            validUntilSeconds = 2000L,
            allocator = DefaultQueryIdAllocator(),
            nowEpochMs = 1000L,
        ) { q, vu, _ -> SignedBatchMessage(q, vu, "boc", "hash") }
        assertNotNull(packed)
        assertEquals(10L, packed!!.batch.id)
        assertTrue(h.executedSql.any { it.contains("pg_advisory_xact_lock") })
        assertTrue(h.executedSql.any { it.contains("FOR UPDATE SKIP LOCKED") })
        assertTrue(h.executedSql.any { it.contains("ON CONFLICT (wallet_address) DO UPDATE") })

        // Pack with explicit itemIds (uses id = ANY(?))
        val packedByIds = store.allocateAndPackBatch(
            walletAddress = "EQ_W1",
            maxBatchSize = 10,
            validUntilSeconds = 2000L,
            allocator = DefaultQueryIdAllocator(),
            nowEpochMs = 1000L,
            itemIds = listOf(7L),
        ) { q, vu, _ -> SignedBatchMessage(q, vu, "boc2", "hash2") }
        assertNotNull(packedByIds)
        assertTrue(h.executedSql.any { it.contains("id = ANY(?)") })

        // Empty itemIds returns null
        assertNull(
            store.allocateAndPackBatch(
                walletAddress = "EQ_W1",
                maxBatchSize = 10,
                validUntilSeconds = 2000L,
                allocator = DefaultQueryIdAllocator(),
                nowEpochMs = 1000L,
                itemIds = emptyList(),
            ) { q, vu, _ -> SignedBatchMessage(q, vu, "boc3", "hash3") }
        )

        // Read conn with custom schema & pending batches FOR UPDATE
        assertEquals(0, store.failStuckPendingBatches(2000L, "EQ_W1"))
        assertTrue(h.executedSql.any { it.contains("FOR UPDATE") })
        h.batchRows = emptyList()
        assertNull(store.findBatch(99L))
        assertEquals(BatchState.PACKED, packed.batch.state)
    }
}
