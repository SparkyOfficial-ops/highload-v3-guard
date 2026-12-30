package io.highloadguard.engine

import io.highloadguard.allocator.SlotWindowPolicy
import io.highloadguard.model.JettonFeeConfig

enum class ExpiredBatchPolicy {
    MANUAL_REVIEW,
    AUTO_REQUEUE_NEW_QUERY_ID,
}

data class HighloadGuardConfig(
    val walletAddress: String,
    val maxBatchSize: Int = 250,
    val flushIntervalMs: Long = 5_000L,
    val pollIntervalMs: Long = 1_500L,
    val resendIntervalMs: Long = 10_000L,
    val messageTtlSeconds: Long = 120L,
    val gracePeriodSeconds: Long = 60L,
    val contractTimeoutSeconds: Long = 3_600L,
    val safetyMarginSeconds: Long = 120L,
    val expiredBatchPolicy: ExpiredBatchPolicy = ExpiredBatchPolicy.MANUAL_REVIEW,
    val jettonFeeConfig: JettonFeeConfig = JettonFeeConfig(),
    val checkBalanceBeforePack: Boolean = false,
    val minRetryBackoffMs: Long = 1_000L,
    val maxRetryBackoffMs: Long = 30_000L,
) {
    init {
        require(walletAddress.isNotBlank()) { "walletAddress must not be blank" }
        require(maxBatchSize in 1..254) { "maxBatchSize must be in 1..254" }
        require(flushIntervalMs > 0L) { "flushIntervalMs must be positive" }
        require(pollIntervalMs > 0L) { "pollIntervalMs must be positive" }
        require(resendIntervalMs > 0L) { "resendIntervalMs must be positive" }
        require(messageTtlSeconds > 0L) { "messageTtlSeconds must be positive" }
        require(gracePeriodSeconds >= 0L) { "gracePeriodSeconds must be >= 0" }
        require(contractTimeoutSeconds >= messageTtlSeconds + MIN_CLOCK_SKEW_BUFFER_SECONDS) {
            "contractTimeoutSeconds ($contractTimeoutSeconds) must be >= messageTtlSeconds ($messageTtlSeconds) + " +
                "$MIN_CLOCK_SKEW_BUFFER_SECONDS (clock skew buffer to prevent highload-v3 exit_code=35)"
        }
    }

    fun slotWindowPolicy(): SlotWindowPolicy = SlotWindowPolicy(
        contractTimeoutSeconds = contractTimeoutSeconds,
        safetyMarginSeconds = safetyMarginSeconds,
    )

    companion object {
        const val MIN_CLOCK_SKEW_BUFFER_SECONDS = 15L
    }
}

data class RecoveryReport(
    val packedBatchesFound: Int,
    val sentBatchesFound: Int,
    val orphanedItemsRequeued: Int,
    val stuckPendingCleaned: Int,
)

sealed interface RequeueResult {
    data class Requeued(val batchId: Long, val itemCount: Int) : RequeueResult
    data class AlreadyConfirmedOnChain(val batchId: Long) : RequeueResult
    data class Rejected(val batchId: Long, val reason: String) : RequeueResult
}
