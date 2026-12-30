package io.highloadguard.store

import io.highloadguard.allocator.QueryIdAllocator
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutBatch
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.model.QueryIdCursor
import io.highloadguard.ton.SignedBatchMessage

data class EnqueueResult(
    val item: PayoutItem,
    val created: Boolean,
)

data class PackedBatchResult(
    val batch: PayoutBatch,
    val items: List<PayoutItem>,
)

data class StoreStats(
    val queuedItems: Long,
    val inBatchItems: Long,
    val sentItems: Long,
    val confirmedItems: Long,
    val failedItems: Long,
    val batchesByState: Map<BatchState, Long>,
    val occupiedSlotsInWindow: Long,
    val cursor: QueryIdCursor?,
)

interface GuardStore : AutoCloseable {
    fun initSchema()

    fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String? = null): EnqueueResult

    fun findItemByIdempotencyKey(idempotencyKey: String): PayoutItem?

    fun listItemsByBatch(batchId: Long): List<PayoutItem>

    fun listItemsByStatus(status: PayoutStatus, limit: Int = 50): List<PayoutItem>

    fun listQueuedItems(limit: Int, walletAddress: String? = null): List<PayoutItem>

    fun countQueuedItems(walletAddress: String? = null): Long

    fun oldestQueuedCreatedAt(walletAddress: String? = null): Long?

    fun allocateAndPackBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
        itemIds: List<Long>? = null,
        messageSigner: (queryId: QueryId, validUntilSeconds: Long, items: List<PayoutItem>) -> SignedBatchMessage,
    ): PackedBatchResult?

    fun createPendingBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
    ): PackedBatchResult?

    fun markBatchPacked(batchId: Long, bocBase64: String, nowEpochMs: Long): PayoutBatch

    fun markBatchSent(batchId: Long, sentAtEpochMs: Long): PayoutBatch

    fun recordBatchRetry(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch

    fun markBatchConfirmed(batchId: Long, confirmedAtEpochMs: Long): PayoutBatch

    fun markBatchExpired(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch

    fun markBatchFailed(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch

    fun requeueExpiredBatch(batchId: Long, nowEpochMs: Long): List<PayoutItem>

    fun expireAndRequeueBatch(batchId: Long, error: String?, nowEpochMs: Long): List<PayoutItem>

    fun findBatch(batchId: Long): PayoutBatch?

    fun findBatchesByState(state: BatchState, walletAddress: String? = null): List<PayoutBatch>

    fun listRecentBatches(limit: Int = 50, state: BatchState? = null): List<PayoutBatch>

    fun getCursor(walletAddress: String): QueryIdCursor?

    fun countOccupiedSlots(walletAddress: String, windowStartEpochMs: Long): Long

    fun recoverOrphanedItems(nowEpochMs: Long, walletAddress: String? = null): Int

    fun failStuckPendingBatches(nowEpochMs: Long, walletAddress: String? = null): Int

    fun getStats(walletAddress: String, windowStartEpochMs: Long): StoreStats

    /**
     * Acquires a cluster-wide non-blocking lock for [walletAddress] (e.g. Postgres session advisory lock)
     * so multiple replicas do not process the same PACKED/SENT batches concurrently.
     * Returns null if another replica currently holds the lock.
     */
    fun tryAcquireWalletLock(walletAddress: String): AutoCloseable? = AutoCloseable {}

    override fun close() {}
}
