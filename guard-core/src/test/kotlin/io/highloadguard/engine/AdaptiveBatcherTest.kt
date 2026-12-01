package io.highloadguard.engine

import io.highloadguard.model.Asset
import io.highloadguard.model.JettonFeeConfig
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AdaptiveBatcherTest {

    @Test
    fun `flushes on maxBatchSize or flushInterval`() {
        val batcher = AdaptiveBatcher(maxBatchSize = 50, flushIntervalMs = 5_000L)

        assertFalse(batcher.evaluate(0, null, 10_000L).shouldFlush)
        assertFalse(batcher.evaluate(10, 7_000L, 10_000L).shouldFlush)

        val bySize = batcher.evaluate(50, 9_900L, 10_000L)
        assertTrue(bySize.shouldFlush)
        assertEquals(FlushReason.MAX_BATCH_SIZE, bySize.reason)

        val byTime = batcher.evaluate(1, 5_000L, 10_000L)
        assertTrue(byTime.shouldFlush)
        assertEquals(FlushReason.FLUSH_INTERVAL_ELAPSED, byTime.reason)
    }

    @Test
    fun `accounts for jetton attach and overhead gas in ton cost estimate`() {
        val feeCfg = JettonFeeConfig(
            attachTonNano = 50_000_000L,
            forwardTonNano = 1_000_000L,
            internalMessageOverheadNano = 5_000_000L,
        )
        val batcher = AdaptiveBatcher(maxBatchSize = 250, flushIntervalMs = 5_000L, jettonFeeConfig = feeCfg)
        val items = listOf(
            PayoutItem(1, "k1", null, "EQA", 1_000_000_000L, Asset.Ton, null, null, PayoutStatus.QUEUED, 1L),
            PayoutItem(2, "k2", null, "EQB", 500_000L, Asset.Jetton("EQMaster"), null, null, PayoutStatus.QUEUED, 1L),
        )

        val expected = 20_000_000L + (1_000_000_000L + 5_000_000L) + (50_000_000L + 5_000_000L)
        assertEquals(expected, batcher.estimateRequiredTonNano(items))
    }

    @Test
    fun `supports force flush and validates batch size bounds`() {
        val batcher = AdaptiveBatcher(maxBatchSize = 250, flushIntervalMs = 5_000L)
        val forced = batcher.evaluate(queuedCount = 1, oldestItemCreatedAtMs = 9_999L, nowEpochMs = 10_000L, force = true)
        assertTrue(forced.shouldFlush)
        assertEquals(FlushReason.FORCE_FLUSH, forced.reason)

        assertThrows(IllegalArgumentException::class.java) { AdaptiveBatcher(maxBatchSize = 255, flushIntervalMs = 1_000L) }
    }
}
