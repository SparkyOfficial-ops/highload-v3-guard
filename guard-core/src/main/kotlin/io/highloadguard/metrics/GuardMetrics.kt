package io.highloadguard.metrics

import io.highloadguard.model.BatchState

interface GuardMetrics {
    fun updateQueueDepth(depth: Long)

    fun recordBatchTransition(state: BatchState)

    fun recordConfirmLatencyMs(latencyMs: Long)

    fun updateQueryIdUtilization(utilizationPercent: Double)

    companion object {
        val NOOP: GuardMetrics = object : GuardMetrics {
            override fun updateQueueDepth(depth: Long) = Unit
            override fun recordBatchTransition(state: BatchState) = Unit
            override fun recordConfirmLatencyMs(latencyMs: Long) = Unit
            override fun updateQueryIdUtilization(utilizationPercent: Double) = Unit
        }
    }
}
