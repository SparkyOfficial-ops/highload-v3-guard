package io.highloadguard.store.pg

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.ton.SignedBatchMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

class PostgresSchemaTest {

    @Test
    fun `ddl creates required tables and unique query_id slot constraint`() {
        val ddl = PostgresSchema.statements.joinToString("\n")
        assertTrue(ddl.contains("payout_items"))
        assertTrue(ddl.contains("payout_batches"))
        assertTrue(ddl.contains("query_id_cursor"))
        assertTrue(ddl.contains("payout_batches_archive"))
        assertTrue(ddl.contains("idx_pg_payout_items_status"))
        assertTrue(ddl.contains("idx_pg_payout_items_wallet_status"))
        assertTrue(ddl.contains("UNIQUE (wallet_address, query_shift, query_bit)"))

        val customDdl = PostgresSchema.statements("ton_payouts").joinToString("\n")
        assertTrue(customDdl.contains("""CREATE SCHEMA IF NOT EXISTS "ton_payouts""""))
    }
}

@Testcontainers(disabledWithoutDocker = true)
class PostgresGuardStoreIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("guard_test")
            .withUsername("guard")
            .withPassword("guard")
    }

    @Test
    fun `end to end enqueue, atomic pack, confirm, and cursor advance on postgres`() {
        val cfg = PostgresConfig(
            jdbcUrl = postgres.jdbcUrl,
            username = postgres.username,
            password = postgres.password,
        )
        PostgresGuardStore(cfg).use { store ->
            store.initSchema()

            val r1 = store.enqueue(PayoutRequest("pg-1", "EQDest1", 1_000_000_000L, Asset.Ton), 10_000L)
            val r2 = store.enqueue(PayoutRequest("pg-1", "EQDest1", 1_000_000_000L, Asset.Ton), 10_500L)
            assertTrue(r1.created)
            assertFalse(r2.created)

            val packed = store.allocateAndPackBatch(
                walletAddress = "EQPgWallet",
                maxBatchSize = 10,
                validUntilSeconds = 200L,
                allocator = DefaultQueryIdAllocator(),
                nowEpochMs = 11_000L,
            ) { q, vu, _ -> SignedBatchMessage(q, vu, "boc-pg", "hash-pg") }!!

            assertEquals(QueryId(0, 0), packed.batch.queryId)
            assertEquals(BatchState.PACKED, packed.batch.state)

            store.markBatchSent(packed.batch.id, 11_500L)
            store.markBatchConfirmed(packed.batch.id, 13_000L)

            assertEquals(PayoutStatus.CONFIRMED, store.findItemByIdempotencyKey("pg-1")!!.status)
            assertEquals(QueryId(0, 0), store.getCursor("EQPgWallet")!!.asQueryId())
        }
    }
}
