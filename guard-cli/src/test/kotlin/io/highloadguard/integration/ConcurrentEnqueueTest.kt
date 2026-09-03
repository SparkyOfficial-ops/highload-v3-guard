package io.highloadguard.integration

import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.crypto.TonAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ConcurrentEnqueueTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `handles concurrent overlapping idempotent enqueues on SQLite WAL without duplicates`() = runBlocking {
        val dest = TonAddress.parse("0:" + "ab".repeat(32)).toUserFriendly()
        SqliteGuardStore(SqliteConfig(tempDir.resolve("concurrent.db"))).use { store ->
            store.initSchema()

            val jobs = (0 until 50).map { idx ->
                async(Dispatchers.IO) {
                    val key = "order-${idx % 10}" // 10 unique keys, 5x contention each
                    store.enqueue(PayoutRequest(key, dest, 100_000L, Asset.Ton), 1000L + idx)
                }
            }
            val results = jobs.awaitAll()
            val createdCount = results.count { it.created }
            assertEquals(10, createdCount)
            assertEquals(10L, store.countQueuedItems())
        }
    }
}
