package io.highloadguard.metrics.micrometer

import io.highloadguard.model.BatchState
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MicrometerGuardMetricsTest {

    @Test
    fun `exposes all required prometheus metrics`() {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val metrics = MicrometerGuardMetrics(registry)

        metrics.updateQueueDepth(17L)
        metrics.recordBatchTransition(BatchState.PACKED)
        metrics.recordBatchTransition(BatchState.SENT)
        metrics.recordBatchTransition(BatchState.CONFIRMED)
        metrics.recordConfirmLatencyMs(2_350L)
        metrics.updateQueryIdUtilization(12.5)

        val scrape = registry.scrape()
        assertTrue(scrape.contains("highload_queue_depth"))
        assertTrue(scrape.contains("highload_batches_total"))
        assertTrue(scrape.contains("state=\"confirmed\""))
        assertTrue(scrape.contains("highload_confirm_latency_ms"))
        assertTrue(scrape.contains("highload_query_id_utilization"))
    }

    @Test
    fun `clamps utilization bounds, attaches wallet tag, and ignores negative latency`() {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val metrics = MicrometerGuardMetrics(registry, walletTag = "EQWallet001")

        metrics.updateQueryIdUtilization(142.0)
        metrics.recordConfirmLatencyMs(-50L)

        val scrape = registry.scrape()
        assertTrue(scrape.contains("wallet=\"EQWallet001\""))
        assertTrue(scrape.contains("highload_query_id_utilization{wallet=\"EQWallet001\"} 100.0"))
        assertTrue(scrape.contains("highload_confirm_latency_ms_seconds_count{wallet=\"EQWallet001\"} 0"))
    }
}
