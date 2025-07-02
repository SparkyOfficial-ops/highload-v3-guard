package io.highloadguard.metrics.micrometer

import io.highloadguard.model.BatchState
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

class PrometheusMetricsServerTest {

    @Test
    fun `serves prometheus metrics and health endpoint over HTTP`() {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val metrics = MicrometerGuardMetrics(registry)
        metrics.updateQueueDepth(3)
        metrics.recordBatchTransition(BatchState.SENT)

        PrometheusMetricsServer(registry, host = "127.0.0.1", port = 0).use { srv ->
            val port = srv.start()
            val client = HttpClient.newHttpClient()

            val health = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, health.statusCode())
            assertEquals("ok", health.body().trim())

            val scrape = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, scrape.statusCode())
            assertTrue(scrape.body().contains("highload_queue_depth 3.0"))
        }
    }
}
