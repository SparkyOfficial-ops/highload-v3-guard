package io.highloadguard.model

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
    val amountNano: Long,
    val asset: Asset,
    val comment: String? = null,
    val payloadBoc: String? = null,
) {
    init {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(destination.isNotBlank()) { "destination must not be blank" }
        require(amountNano > 0L) { "amountNano must be positive, got $amountNano" }
    }
}

data class PayoutItem(
    val id: Long,
    val idempotencyKey: String,
    val batchId: Long?,
    val destination: String,
    val amountNano: Long,
    val asset: Asset,
    val comment: String?,
    val payloadBoc: String?,
    val status: PayoutStatus,
    val createdAt: Long,
)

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
