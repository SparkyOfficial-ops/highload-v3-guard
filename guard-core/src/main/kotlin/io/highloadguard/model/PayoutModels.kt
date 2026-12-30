package io.highloadguard.model

import java.math.BigInteger

enum class PayoutStatus {
    QUEUED,
    IN_BATCH,
    SENT,
    CONFIRMED,
    FAILED,
}

enum class BatchState {
    PENDING,
    PACKED,
    SENT,
    CONFIRMED,
    EXPIRED,
    FAILED,
}

data class PayoutRequest(
    val idempotencyKey: String,
    val destination: String,
    val amountNano: BigInteger,
    val asset: Asset,
    val comment: String? = null,
    val payloadBoc: String? = null,
) {
    constructor(
        idempotencyKey: String,
        destination: String,
        amountNano: Long,
        asset: Asset,
        comment: String? = null,
        payloadBoc: String? = null,
    ) : this(
        idempotencyKey = idempotencyKey,
        destination = destination,
        amountNano = BigInteger.valueOf(amountNano),
        asset = asset,
        comment = comment,
        payloadBoc = payloadBoc,
    )

    init {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(destination.isNotBlank()) { "destination must not be blank" }
        require(amountNano > BigInteger.ZERO) { "amountNano must be positive, got $amountNano" }
        require(amountNano <= MAX_COINS) { "amountNano exceeds 120-bit VarUInteger 16 max: $amountNano" }
    }

    companion object {
        val MAX_COINS: BigInteger = BigInteger.ONE.shiftLeft(120).subtract(BigInteger.ONE)
    }
}

data class PayoutItem(
    val id: Long,
    val idempotencyKey: String,
    val batchId: Long?,
    val destination: String,
    val amountNano: BigInteger,
    val asset: Asset,
    val comment: String?,
    val payloadBoc: String?,
    val status: PayoutStatus,
    val createdAt: Long,
) {
    constructor(
        id: Long,
        idempotencyKey: String,
        batchId: Long?,
        destination: String,
        amountNano: Long,
        asset: Asset,
        comment: String?,
        payloadBoc: String?,
        status: PayoutStatus,
        createdAt: Long,
    ) : this(
        id = id,
        idempotencyKey = idempotencyKey,
        batchId = batchId,
        destination = destination,
        amountNano = BigInteger.valueOf(amountNano),
        asset = asset,
        comment = comment,
        payloadBoc = payloadBoc,
        status = status,
        createdAt = createdAt,
    )
}

data class PayoutBatch(
    val id: Long,
    val walletAddress: String,
    val queryId: QueryId,
    val state: BatchState,
    val bocBase64: String?,
    val validUntil: Long,
    val sentAt: Long?,
    val confirmedAt: Long?,
    val retryCount: Int,
    val lastError: String?,
    val createdAt: Long = 0L,
    val releasedAt: Long? = null,
)

data class JettonFeeConfig(
    val attachTonNano: Long = 50_000_000L, // 0.05 TON per jetton transfer
    val forwardTonNano: Long = 1_000_000L, // 0.001 TON notification forward
    val internalMessageOverheadNano: Long = 5_000_000L,
) {
    init {
        require(attachTonNano > 0L) { "attachTonNano must be positive" }
        require(forwardTonNano >= 0L) { "forwardTonNano must be >= 0" }
        require(attachTonNano > forwardTonNano) { "attachTonNano must exceed forwardTonNano" }
        require(internalMessageOverheadNano >= 0L) { "internalMessageOverheadNano must be >= 0" }
    }

    fun perJettonTransferTonCost(): Long = attachTonNano + internalMessageOverheadNano
}
