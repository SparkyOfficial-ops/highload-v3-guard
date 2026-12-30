package io.highloadguard.store.sqlite

object SqliteSchema {
    val statements: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS payout_batches (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            wallet_address  TEXT NOT NULL,
            query_shift     INTEGER NOT NULL,
            query_bit       INTEGER NOT NULL,
            state           TEXT NOT NULL,
            boc_base64      TEXT,
            valid_until     INTEGER NOT NULL,
            sent_at         INTEGER,
            confirmed_at    INTEGER,
            retry_count     INTEGER NOT NULL DEFAULT 0,
            last_error      TEXT,
            created_at      INTEGER NOT NULL DEFAULT 0,
            released_at     INTEGER,
            UNIQUE (wallet_address, query_shift, query_bit)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS payout_batches_archive (
            original_id     INTEGER PRIMARY KEY,
            wallet_address  TEXT NOT NULL,
            query_shift     INTEGER NOT NULL,
            query_bit       INTEGER NOT NULL,
            state           TEXT NOT NULL,
            valid_until     INTEGER NOT NULL,
            sent_at         INTEGER,
            confirmed_at    INTEGER,
            retry_count     INTEGER NOT NULL,
            last_error      TEXT,
            created_at      INTEGER NOT NULL,
            released_at     INTEGER,
            archived_at     INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS payout_items (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            idempotency_key TEXT NOT NULL UNIQUE,
            wallet_address  TEXT,
            batch_id        INTEGER REFERENCES payout_batches(id),
            destination     TEXT NOT NULL,
            amount_nano     INTEGER NOT NULL,
            asset_type      TEXT NOT NULL,
            asset_master    TEXT,
            comment         TEXT,
            payload_boc     TEXT,
            status          TEXT NOT NULL,
            created_at      INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS query_id_cursor (
            wallet_address  TEXT PRIMARY KEY,
            last_shift      INTEGER NOT NULL,
            last_bit        INTEGER NOT NULL,
            updated_at      INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_payout_items_status ON payout_items(status, id)",
        "CREATE INDEX IF NOT EXISTS idx_payout_items_wallet_status ON payout_items(wallet_address, status, id)",
        "CREATE INDEX IF NOT EXISTS idx_payout_items_batch ON payout_items(batch_id)",
        "CREATE INDEX IF NOT EXISTS idx_payout_batches_state ON payout_batches(state, wallet_address)",
        "CREATE INDEX IF NOT EXISTS idx_payout_batches_wallet_release ON payout_batches(wallet_address, released_at)",
    )
}
