package io.highloadguard.engine

import io.highloadguard.model.Asset
import io.highloadguard.model.JettonFeeConfig
import io.highloadguard.model.PayoutItem
import java.math.BigInteger

enum class FlushReason {
    MAX_BATCH_SIZE,
    FLUSH_INTERVAL_ELAPSED,
    FORCE_FLUSH,
}

data class FlushDecision(
    val shouldFlush: Boolean,
    val reason: FlushReason? = null,
)

class AdaptiveBatcher(
    private val maxBatchSize: Int,
    private val flushIntervalMs: Long,
    private val jettonFeeConfig: JettonFeeConfig = JettonFeeConfig(),
) {
    init {
        require(maxBatchSize in 1..254) { "maxBatchSize must be in 1..254, got $maxBatchSize" }
        require(flushIntervalMs > 0L) { "flushIntervalMs must be positive" }
    }

    fun evaluate(
        queuedCount: Long,
        oldestItemCreatedAtMs: Long?,
        nowEpochMs: Long,
        force: Boolean = false,
    ): FlushDecision {
        if (queuedCount <= 0L) return FlushDecision(false)
        if (force) return FlushDecision(true, FlushReason.FORCE_FLUSH)
        if (queuedCount >= maxBatchSize) return FlushDecision(true, FlushReason.MAX_BATCH_SIZE)
        if (oldestItemCreatedAtMs != null && nowEpochMs - oldestItemCreatedAtMs >= flushIntervalMs) {
            return FlushDecision(true, FlushReason.FLUSH_INTERVAL_ELAPSED)
        }
        return FlushDecision(false)
    }

    fun estimateRequiredTonNano(items: List<PayoutItem>, baseBatchOverheadNano: Long = 20_000_000L): Long {
        var total = BigInteger.valueOf(baseBatchOverheadNano)
        for (item in items) {
            total = total.add(
                when (item.asset) {
                    is Asset.Ton -> item.amountNano.add(BigInteger.valueOf(jettonFeeConfig.internalMessageOverheadNano))
                    is Asset.Jetton -> BigInteger.valueOf(jettonFeeConfig.perJettonTransferTonCost())
                }
            )
        }
        val maxLong = BigInteger.valueOf(Long.MAX_VALUE)
        return if (total > maxLong) Long.MAX_VALUE else total.toLong()
    }
}
