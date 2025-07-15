package io.highloadguard.engine

import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutBatch
import io.highloadguard.store.StoreStats

data class BatchHealthSummary(
    val walletAddress: String,
    val queuedItems: Long,
    val inFlightBatches: Long,
    val expiredBatches: Long,
    val slotUtilizationPercent: Double,
    val needsOperatorAttention: Boolean,
)

object BatchInspector {
    fun summarize(
        walletAddress: String,
        stats: StoreStats,
        totalSlots: Long,
    ): BatchHealthSummary {
        val inFlight = (stats.batchesByState[BatchState.PENDING] ?: 0L) +
            (stats.batchesByState[BatchState.PACKED] ?: 0L) +
            (stats.batchesByState[BatchState.SENT] ?: 0L)
        val expired = stats.batchesByState[BatchState.EXPIRED] ?: 0L
        val util = if (totalSlots <= 0L) 0.0 else (stats.occupiedSlotsInWindow.toDouble() / totalSlots.toDouble()) * 100.0
        return BatchHealthSummary(
            walletAddress = walletAddress,
            queuedItems = stats.queuedItems,
            inFlightBatches = inFlight,
            expiredBatches = expired,
            slotUtilizationPercent = util.coerceIn(0.0, 100.0),
            needsOperatorAttention = expired > 0L || util >= 85.0,
        )
    }

    fun isPastGracePeriod(batch: PayoutBatch, nowEpochSeconds: Long, gracePeriodSeconds: Long): Boolean =
        nowEpochSeconds > batch.validUntil + gracePeriodSeconds
}
