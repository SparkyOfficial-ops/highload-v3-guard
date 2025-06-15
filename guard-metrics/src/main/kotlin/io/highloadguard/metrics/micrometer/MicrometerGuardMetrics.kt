package io.highloadguard.metrics.micrometer

import io.highloadguard.metrics.GuardMetrics
import io.highloadguard.model.BatchState
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.time.Duration
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MicrometerGuardMetrics(
    registry: MeterRegistry,
    walletTag: String? = null,
) : GuardMetrics {

    private val queueDepth = AtomicLong(0L)
    private val queryIdUtilization = AtomicReference(0.0)
    private val batchCounters: Map<BatchState, Counter>
    private val confirmLatency: Timer

    init {
        val baseTags = if (walletTag != null) arrayOf("wallet", walletTag) else emptyArray()

        Gauge.builder("highload_queue_depth", queueDepth) { it.get().toDouble() }
            .description("Number of payouts waiting to be packed into a batch")
            .tags(*baseTags)
            .register(registry)

        Gauge.builder("highload_query_id_utilization", queryIdUtilization) { it.get() }
            .description("Percentage of query_id slots occupied in the active timeout window")
            .tags(*baseTags)
            .register(registry)

        val counters = EnumMap<BatchState, Counter>(BatchState::class.java)
        for (state in BatchState.entries) {
            counters[state] = Counter.builder("highload_batches_total")
                .description("Batch state transitions")
                .tags(*baseTags)
                .tag("state", state.name.lowercase())
                .register(registry)
        }
        batchCounters = counters

        confirmLatency = Timer.builder("highload_confirm_latency_ms")
            .description("Latency from batch SENT to on-chain CONFIRMED")
            .tags(*baseTags)
            .register(registry)
    }

    override fun updateQueueDepth(depth: Long) {
        queueDepth.set(depth)
    }

    override fun recordBatchTransition(state: BatchState) {
        batchCounters[state]?.increment()
    }

    override fun recordConfirmLatencyMs(latencyMs: Long) {
        if (latencyMs >= 0L) {
            confirmLatency.record(Duration.ofMillis(latencyMs))
        }
    }

    override fun updateQueryIdUtilization(utilizationPercent: Double) {
        queryIdUtilization.set(utilizationPercent.coerceIn(0.0, 100.0))
    }
}
