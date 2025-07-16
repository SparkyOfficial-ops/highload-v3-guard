package io.highloadguard.engine

import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutBatch
import io.highloadguard.model.QueryId
import io.highloadguard.store.StoreStats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BatchInspectorTest {

    @Test
    fun `flags operator attention when expired batches exist or slot utilization is high`() {
        val healthy = BatchInspector.summarize(
            walletAddress = "EQW",
            stats = StoreStats(
                queuedItems = 5,
                inBatchItems = 2,
                sentItems = 0,
                confirmedItems = 10,
                failedItems = 0,
                batchesByState = mapOf(BatchState.PACKED to 1L, BatchState.CONFIRMED to 3L),
                occupiedSlotsInWindow = 4,
                cursor = null,
            ),
            totalSlots = 100,
        )
        assertFalse(healthy.needsOperatorAttention)
        assertEquals(4.0, healthy.slotUtilizationPercent, 0.001)

        val degraded = BatchInspector.summarize(
            walletAddress = "EQW",
            stats = StoreStats(
                queuedItems = 0,
                inBatchItems = 0,
                sentItems = 0,
                confirmedItems = 0,
                failedItems = 0,
                batchesByState = mapOf(BatchState.EXPIRED to 1L),
                occupiedSlotsInWindow = 1,
                cursor = null,
            ),
            totalSlots = 100,
        )
        assertTrue(degraded.needsOperatorAttention)
    }

    @Test
    fun `checks grace period boundary strictly`() {
        val b = PayoutBatch(1L, "EQW", QueryId.ZERO, BatchState.SENT, "boc", validUntil = 1000L, sentAt = 900_000L, confirmedAt = null, retryCount = 0, lastError = null)
        assertFalse(BatchInspector.isPastGracePeriod(b, nowEpochSeconds = 1060L, gracePeriodSeconds = 60L))
        assertTrue(BatchInspector.isPastGracePeriod(b, nowEpochSeconds = 1061L, gracePeriodSeconds = 60L))
    }
}
