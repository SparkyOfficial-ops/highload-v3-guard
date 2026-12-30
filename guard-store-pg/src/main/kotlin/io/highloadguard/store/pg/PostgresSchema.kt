package io.highloadguard.store.pg

object PostgresSchema {
    val statements: List<String> = statements("public")

    fun statements(schemaName: String = "public"): List<String> {
        val prefix = if (schemaName != "public") {
            listOf("""CREATE SCHEMA IF NOT EXISTS "$schemaName"""")
        } else {
            emptyList()
        }
        return prefix + listOf(
            """
            CREATE TABLE IF NOT EXISTS payout_batches (
                id              BIGSERIAL PRIMARY KEY,
                wallet_address  TEXT NOT NULL,
                query_shift     INTEGER NOT NULL,
                query_bit       INTEGER NOT NULL,
                state           TEXT NOT NULL,
                boc_base64      TEXT,
                valid_until     BIGINT NOT NULL,
                sent_at         BIGINT,
                confirmed_at    BIGINT,
                retry_count     INTEGER NOT NULL DEFAULT 0,
                last_error      TEXT,
                created_at      BIGINT NOT NULL DEFAULT 0,
                released_at     BIGINT,
                UNIQUE (wallet_address, query_shift, query_bit)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS payout_batches_archive (
                original_id     BIGINT PRIMARY KEY,
                wallet_address  TEXT NOT NULL,
                query_shift     INTEGER NOT NULL,
                query_bit       INTEGER NOT NULL,
                state           TEXT NOT NULL,
                valid_until     BIGINT NOT NULL,
                sent_at         BIGINT,
                confirmed_at    BIGINT,
                retry_count     INTEGER NOT NULL,
                last_error      TEXT,
                created_at      BIGINT NOT NULL,
                released_at     BIGINT,
                archived_at     BIGINT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS payout_items (
                id              BIGSERIAL PRIMARY KEY,
                idempotency_key TEXT NOT NULL UNIQUE,
                wallet_address  TEXT,
                batch_id        BIGINT REFERENCES payout_batches(id),
                destination     TEXT NOT NULL,
                amount_nano     BIGINT NOT NULL,
                asset_type      TEXT NOT NULL,
                asset_master    TEXT,
                comment         TEXT,
                payload_boc     TEXT,
                status          TEXT NOT NULL,
                created_at      BIGINT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS query_id_cursor (
                wallet_address  TEXT PRIMARY KEY,
                last_shift      INTEGER NOT NULL,
                last_bit        INTEGER NOT NULL,
                updated_at      BIGINT NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_pg_payout_items_status ON payout_items(status, id)",
            "CREATE INDEX IF NOT EXISTS idx_pg_payout_items_wallet_status ON payout_items(wallet_address, status, id)",
            "CREATE INDEX IF NOT EXISTS idx_pg_payout_items_batch ON payout_items(batch_id)",
            "CREATE INDEX IF NOT EXISTS idx_pg_payout_batches_state ON payout_batches(state, wallet_address)",
            "CREATE INDEX IF NOT EXISTS idx_pg_payout_batches_release ON payout_batches(wallet_address, released_at)",
        )
    }
}
