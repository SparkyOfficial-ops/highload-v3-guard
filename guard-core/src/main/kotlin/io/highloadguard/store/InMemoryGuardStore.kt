package io.highloadguard.store

import io.highloadguard.allocator.QueryIdAllocator
import io.highloadguard.allocator.QueryIdExhaustedException
import io.highloadguard.fsm.BatchStateMachine
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutBatch
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.model.QueryId
import io.highloadguard.model.QueryIdCursor
import io.highloadguard.ton.SignedBatchMessage
import java.util.concurrent.atomic.AtomicLong

class InMemoryGuardStore : GuardStore {
    private val lock = Any()
    private val itemSeq = AtomicLong(0L)
    private val batchSeq = AtomicLong(0L)

    private val itemsById = LinkedHashMap<Long, PayoutItem>()
    private val itemWalletById = HashMap<Long, String?>()
    private val itemIdByKey = HashMap<String, Long>()
    private val batchesById = LinkedHashMap<Long, PayoutBatch>()
    private val cursors = HashMap<String, QueryIdCursor>()

    override fun initSchema() = Unit

    override fun enqueue(request: PayoutRequest, nowEpochMs: Long, walletAddress: String?): EnqueueResult = synchronized(lock) {
        val existingId = itemIdByKey[request.idempotencyKey]
        if (existingId != null) {
            return@synchronized EnqueueResult(itemsById.getValue(existingId), created = false)
        }
        val id = itemSeq.incrementAndGet()
        val item = PayoutItem(
            id = id,
            idempotencyKey = request.idempotencyKey,
            batchId = null,
            destination = request.destination,
            amountNano = request.amountNano,
            asset = request.asset,
            comment = request.comment,
            payloadBoc = request.payloadBoc,
            status = PayoutStatus.QUEUED,
            createdAt = nowEpochMs,
        )
        itemsById[id] = item
        itemWalletById[id] = walletAddress
        itemIdByKey[request.idempotencyKey] = id
        EnqueueResult(item, created = true)
    }

    override fun findItemByIdempotencyKey(idempotencyKey: String): PayoutItem? = synchronized(lock) {
        itemIdByKey[idempotencyKey]?.let { itemsById[it] }
    }

    override fun listItemsByBatch(batchId: Long): List<PayoutItem> = synchronized(lock) {
        itemsById.values.filter { it.batchId == batchId }.sortedBy { it.id }
    }

    override fun listItemsByStatus(status: PayoutStatus, limit: Int): List<PayoutItem> = synchronized(lock) {
        itemsById.values.filter { it.status == status }.sortedByDescending { it.id }.take(limit)
    }

    private fun matchesWallet(itemId: Long, walletAddress: String?): Boolean {
        if (walletAddress == null) return true
        val itemWallet = itemWalletById[itemId]
        return itemWallet == null || itemWallet == walletAddress
    }

    override fun listQueuedItems(limit: Int, walletAddress: String?): List<PayoutItem> = synchronized(lock) {
        itemsById.values
            .filter { it.status == PayoutStatus.QUEUED && matchesWallet(it.id, walletAddress) }
            .sortedBy { it.id }
            .take(limit)
    }

    override fun countQueuedItems(walletAddress: String?): Long = synchronized(lock) {
        itemsById.values.count { it.status == PayoutStatus.QUEUED && matchesWallet(it.id, walletAddress) }.toLong()
    }

    override fun oldestQueuedCreatedAt(walletAddress: String?): Long? = synchronized(lock) {
        itemsById.values
            .filter { it.status == PayoutStatus.QUEUED && matchesWallet(it.id, walletAddress) }
            .minOfOrNull { it.createdAt }
    }

    override fun allocateAndPackBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
        itemIds: List<Long>?,
        messageSigner: (queryId: QueryId, validUntilSeconds: Long, items: List<PayoutItem>) -> SignedBatchMessage,
    ): PackedBatchResult? = synchronized(lock) {
        val queued = if (itemIds != null) {
            val allowed = itemIds.toHashSet()
            itemsById.values
                .filter { it.status == PayoutStatus.QUEUED && it.id in allowed && matchesWallet(it.id, walletAddress) }
                .sortedBy { it.id }
                .take(maxBatchSize)
        } else {
            listQueuedItems(maxBatchSize, walletAddress)
        }
        if (queued.isEmpty()) return@synchronized null

        val candidate = allocateSlot(walletAddress, allocator, nowEpochMs)
        val signed = messageSigner(candidate, validUntilSeconds, queued)
        val batchId = batchSeq.incrementAndGet()
        val batch = PayoutBatch(
            id = batchId,
            walletAddress = walletAddress,
            queryId = candidate,
            state = BatchState.PACKED,
            bocBase64 = signed.bocBase64,
            validUntil = signed.validUntilSeconds,
            sentAt = null,
            confirmedAt = null,
            retryCount = 0,
            lastError = null,
            createdAt = nowEpochMs,
            releasedAt = null,
        )
        batchesById[batchId] = batch
        val updated = queued.map {
            val next = it.copy(batchId = batchId, status = PayoutStatus.IN_BATCH)
            itemsById[it.id] = next
            next
        }
        cursors[walletAddress] = QueryIdCursor(walletAddress, candidate.shift, candidate.bitNumber, nowEpochMs)
        PackedBatchResult(batch, updated)
    }

    override fun createPendingBatch(
        walletAddress: String,
        maxBatchSize: Int,
        validUntilSeconds: Long,
        allocator: QueryIdAllocator,
        nowEpochMs: Long,
    ): PackedBatchResult? = synchronized(lock) {
        val queued = listQueuedItems(maxBatchSize, walletAddress)
        if (queued.isEmpty()) return@synchronized null

        val candidate = allocateSlot(walletAddress, allocator, nowEpochMs)
        val batchId = batchSeq.incrementAndGet()
        val batch = PayoutBatch(
            id = batchId,
            walletAddress = walletAddress,
            queryId = candidate,
            state = BatchState.PENDING,
            bocBase64 = null,
            validUntil = validUntilSeconds,
            sentAt = null,
            confirmedAt = null,
            retryCount = 0,
            lastError = null,
            createdAt = nowEpochMs,
            releasedAt = null,
        )
        batchesById[batchId] = batch
        val updated = queued.map {
            val next = it.copy(batchId = batchId, status = PayoutStatus.IN_BATCH)
            itemsById[it.id] = next
            next
        }
        cursors[walletAddress] = QueryIdCursor(walletAddress, candidate.shift, candidate.bitNumber, nowEpochMs)
        PackedBatchResult(batch, updated)
    }

    override fun markBatchPacked(batchId: Long, bocBase64: String, nowEpochMs: Long): PayoutBatch = synchronized(lock) {
        val b = requireBatch(batchId)
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.PACKED)
        b.copy(state = BatchState.PACKED, bocBase64 = bocBase64, lastError = null).also { batchesById[batchId] = it }
    }

    override fun markBatchSent(batchId: Long, sentAtEpochMs: Long): PayoutBatch = synchronized(lock) {
        val b = requireBatch(batchId)
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.SENT)
        val next = b.copy(state = BatchState.SENT, sentAt = b.sentAt ?: sentAtEpochMs)
        batchesById[batchId] = next
        setBatchItemsStatus(batchId, PayoutStatus.SENT)
        next
    }

    override fun recordBatchRetry(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = synchronized(lock) {
        val b = requireBatch(batchId)
        b.copy(retryCount = b.retryCount + 1, lastError = error).also { batchesById[batchId] = it }
    }

    override fun markBatchConfirmed(batchId: Long, confirmedAtEpochMs: Long): PayoutBatch = synchronized(lock) {
        val b = requireBatch(batchId)
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.CONFIRMED)
        val next = b.copy(
            state = BatchState.CONFIRMED,
            confirmedAt = confirmedAtEpochMs,
            releasedAt = b.releasedAt ?: confirmedAtEpochMs,
            lastError = null,
        )
        batchesById[batchId] = next
        setBatchItemsStatus(batchId, PayoutStatus.CONFIRMED)
        next
    }

    override fun markBatchExpired(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = synchronized(lock) {
        val b = requireBatch(batchId)
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.EXPIRED)
        val releasedAt = maxOf(b.validUntil * 1000L, nowEpochMs)
        b.copy(state = BatchState.EXPIRED, lastError = error, releasedAt = b.releasedAt ?: releasedAt)
            .also { batchesById[batchId] = it }
    }

    override fun markBatchFailed(batchId: Long, error: String?, nowEpochMs: Long): PayoutBatch = synchronized(lock) {
        val b = requireBatch(batchId)
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.FAILED)
        val next = b.copy(state = BatchState.FAILED, lastError = error, releasedAt = b.releasedAt ?: nowEpochMs)
        batchesById[batchId] = next
        setBatchItemsStatus(batchId, PayoutStatus.FAILED)
        next
    }

    override fun requeueExpiredBatch(batchId: Long, nowEpochMs: Long): List<PayoutItem> = synchronized(lock) {
        val b = requireBatch(batchId)
        check(b.state == BatchState.EXPIRED) { "batch#$batchId is ${b.state}" }
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.FAILED)
        batchesById[batchId] = b.copy(
            state = BatchState.FAILED,
            lastError = "requeued to new query_id",
            releasedAt = b.releasedAt ?: nowEpochMs,
        )
        val requeued = mutableListOf<PayoutItem>()
        for (item in itemsById.values.filter { it.batchId == batchId }) {
            val next = item.copy(batchId = null, status = PayoutStatus.QUEUED)
            itemsById[item.id] = next
            requeued.add(next)
        }
        requeued
    }

    override fun expireAndRequeueBatch(batchId: Long, error: String?, nowEpochMs: Long): List<PayoutItem> = synchronized(lock) {
        val b = requireBatch(batchId)
        BatchStateMachine.requireTransition(batchId, b.state, BatchState.EXPIRED)
        BatchStateMachine.requireTransition(batchId, BatchState.EXPIRED, BatchState.FAILED)
        val releasedAt = maxOf(b.validUntil * 1000L, nowEpochMs)
        batchesById[batchId] = b.copy(
            state = BatchState.FAILED,
            lastError = error ?: "expired and requeued to new query_id",
            releasedAt = b.releasedAt ?: releasedAt,
        )
        val requeued = mutableListOf<PayoutItem>()
        for (item in itemsById.values.filter { it.batchId == batchId }) {
            val next = item.copy(batchId = null, status = PayoutStatus.QUEUED)
            itemsById[item.id] = next
            requeued.add(next)
        }
        requeued
    }

    override fun findBatch(batchId: Long): PayoutBatch? = synchronized(lock) { batchesById[batchId] }

    override fun findBatchesByState(state: BatchState, walletAddress: String?): List<PayoutBatch> = synchronized(lock) {
        batchesById.values
            .filter { it.state == state && (walletAddress == null || it.walletAddress == walletAddress) }
            .sortedBy { it.id }
    }

    override fun listRecentBatches(limit: Int, state: BatchState?): List<PayoutBatch> = synchronized(lock) {
        batchesById.values
            .filter { state == null || it.state == state }
            .sortedByDescending { it.id }
            .take(limit)
    }

    override fun getCursor(walletAddress: String): QueryIdCursor? = synchronized(lock) { cursors[walletAddress] }

    override fun countOccupiedSlots(walletAddress: String, windowStartEpochMs: Long): Long = synchronized(lock) {
        batchesById.values.count {
            it.walletAddress == walletAddress && (it.releasedAt == null || it.releasedAt >= windowStartEpochMs)
        }.toLong()
    }

    override fun recoverOrphanedItems(nowEpochMs: Long, walletAddress: String?): Int = synchronized(lock) {
        val activeStates = setOf(BatchState.PENDING, BatchState.PACKED, BatchState.SENT)
        var count = 0
        for (item in itemsById.values.toList()) {
            if (item.status == PayoutStatus.IN_BATCH && matchesWallet(item.id, walletAddress)) {
                val batch = item.batchId?.let { batchesById[it] }
                if (batch == null || batch.state !in activeStates) {
                    itemsById[item.id] = item.copy(batchId = null, status = PayoutStatus.QUEUED)
                    count++
                }
            }
        }
        count
    }

    override fun failStuckPendingBatches(nowEpochMs: Long, walletAddress: String?): Int = synchronized(lock) {
        val stuck = batchesById.values.filter {
            it.state == BatchState.PENDING &&
                it.bocBase64 == null &&
                (walletAddress == null || it.walletAddress == walletAddress)
        }
        for (b in stuck) {
            for (item in itemsById.values.filter { it.batchId == b.id }) {
                itemsById[item.id] = item.copy(batchId = null, status = PayoutStatus.QUEUED)
            }
            batchesById[b.id] = b.copy(
                state = BatchState.FAILED,
                lastError = "aborted pending batch on crash recovery",
                releasedAt = b.releasedAt ?: nowEpochMs,
            )
        }
        stuck.size
    }

    override fun getStats(walletAddress: String, windowStartEpochMs: Long): StoreStats = synchronized(lock) {
        val byItem = itemsById.values
            .filter { matchesWallet(it.id, walletAddress) }
            .groupingBy { it.status }
            .eachCount()
            .mapValues { it.value.toLong() }
        val byBatch = batchesById.values
            .filter { it.walletAddress == walletAddress }
            .groupingBy { it.state }
            .eachCount()
            .mapValues { it.value.toLong() }
        StoreStats(
            queuedItems = byItem[PayoutStatus.QUEUED] ?: 0L,
            inBatchItems = byItem[PayoutStatus.IN_BATCH] ?: 0L,
            sentItems = byItem[PayoutStatus.SENT] ?: 0L,
            confirmedItems = byItem[PayoutStatus.CONFIRMED] ?: 0L,
            failedItems = byItem[PayoutStatus.FAILED] ?: 0L,
            batchesByState = byBatch,
            occupiedSlotsInWindow = countOccupiedSlots(walletAddress, windowStartEpochMs),
            cursor = cursors[walletAddress],
        )
    }

    private fun allocateSlot(walletAddress: String, allocator: QueryIdAllocator, nowEpochMs: Long): QueryId {
        val candidate = allocator.computeNext(cursors[walletAddress])
        val occupant = batchesById.values.find { it.walletAddress == walletAddress && it.queryId == candidate }
        if (occupant != null) {
            if (!BatchStateMachine.isTerminal(occupant.state) || occupant.releasedAt == null) {
                throw QueryIdExhaustedException(walletAddress, candidate, nowEpochMs + allocator.policy.holdDurationMs)
            }
            allocator.verifyReusable(walletAddress, candidate, occupant.releasedAt, nowEpochMs)
            batchesById.remove(occupant.id)
        }
        return candidate
    }

    private fun requireBatch(batchId: Long): PayoutBatch =
        batchesById[batchId] ?: error("Batch#$batchId not found")

    private fun setBatchItemsStatus(batchId: Long, status: PayoutStatus) {
        for (item in itemsById.values.filter { it.batchId == batchId }) {
            itemsById[item.id] = item.copy(status = status)
        }
    }
}
