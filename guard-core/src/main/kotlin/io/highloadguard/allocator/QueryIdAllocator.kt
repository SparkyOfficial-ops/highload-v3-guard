package io.highloadguard.allocator

import io.highloadguard.model.QueryId
import io.highloadguard.model.QueryIdCursor

class QueryIdExhaustedException(
    val walletAddress: String,
    val candidate: QueryId,
    val reusableAfterEpochMs: Long,
) : RuntimeException(
    "query_id slot $candidate for $walletAddress is still inside timeout window until $reusableAfterEpochMs"
)

data class SlotWindowPolicy(
    val contractTimeoutSeconds: Long = 3600L,
    val safetyMarginSeconds: Long = 120L,
    val maxShift: Int = QueryId.MAX_SHIFT,
    val maxBitNumber: Int = QueryId.MAX_BIT_NUMBER,
) {
    init {
        require(contractTimeoutSeconds > 0L) { "contractTimeoutSeconds must be > 0" }
        require(safetyMarginSeconds >= 0L) { "safetyMarginSeconds must be >= 0" }
        require(maxShift in 0..QueryId.MAX_SHIFT) { "maxShift out of range: $maxShift" }
        require(maxBitNumber in 0..QueryId.MAX_BIT_NUMBER) { "maxBitNumber out of range: $maxBitNumber" }
    }

    val holdDurationMs: Long
        get() = (2L * contractTimeoutSeconds + safetyMarginSeconds) * 1000L

    val totalSlots: Long
        get() = (maxShift + 1L) * (maxBitNumber + 1L)

    fun nextCandidate(current: QueryIdCursor?): QueryId {
        if (current == null) return QueryId.ZERO
        return if (current.lastBit < maxBitNumber) {
            QueryId(current.lastShift, current.lastBit + 1)
        } else {
            val nextShift = if (current.lastShift < maxShift) current.lastShift + 1 else 0
            QueryId(nextShift, 0)
        }
    }

    fun isReusable(releasedAtEpochMs: Long, nowEpochMs: Long): Boolean =
        nowEpochMs > releasedAtEpochMs + holdDurationMs

    fun reusableAfter(releasedAtEpochMs: Long): Long =
        releasedAtEpochMs + holdDurationMs
}

open class QueryIdAllocator(
    val policy: SlotWindowPolicy = SlotWindowPolicy(),
) {
    open fun computeNext(current: QueryIdCursor?): QueryId = policy.nextCandidate(current)

    open fun verifyReusable(
        walletAddress: String,
        candidate: QueryId,
        previousReleasedAtMs: Long?,
        nowEpochMs: Long,
    ) {
        if (previousReleasedAtMs == null) return
        if (!policy.isReusable(previousReleasedAtMs, nowEpochMs)) {
            throw QueryIdExhaustedException(
                walletAddress = walletAddress,
                candidate = candidate,
                reusableAfterEpochMs = policy.reusableAfter(previousReleasedAtMs),
            )
        }
    }
}

@Suppress("FunctionName")
fun DefaultQueryIdAllocator(policy: SlotWindowPolicy = SlotWindowPolicy()): QueryIdAllocator =
    QueryIdAllocator(policy)
