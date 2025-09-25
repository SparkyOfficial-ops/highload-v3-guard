package io.highloadguard.store.sqlite

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.ton.SignedBatchMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SqliteCheckpointTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `wal checkpoint succeeds and concurrent reader sees committed batch`() {
        val db = tempDir.resolve("wal-reader.db")
        SqliteGuardStore(SqliteConfig(db)).use { writer ->
            writer.initSchema()
            writer.enqueue(PayoutRequest("w-1", "EQ1", 1000L, Asset.Ton), 100L)
            writer.allocateAndPackBatch("EQWallet", 10, 500L, DefaultQueryIdAllocator(), 200L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "boc-w1", "h")
            }

            SqliteGuardStore(SqliteConfig(db)).use { reader ->
                val packed = reader.findBatchesByState(BatchState.PACKED, "EQWallet")
                assertEquals(1, packed.size)
                assertEquals("boc-w1", packed.first().bocBase64)
            }

            val (busy, _, _) = writer.walCheckpoint("PASSIVE")
            assertEquals(0, busy)
            assertTrue(db.toFile().length() > 0L)
        }
    }
}
