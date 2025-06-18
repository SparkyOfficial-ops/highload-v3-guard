package io.highloadguard.metrics.micrometer

import com.sun.net.httpserver.HttpServer
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

class PrometheusMetricsServer(
    private val registry: PrometheusMeterRegistry,
    private val host: String = "0.0.0.0",
    private val port: Int = 9095,
) : AutoCloseable {

    private var server: HttpServer? = null

    fun start(): Int {
        val srv = HttpServer.create(InetSocketAddress(host, port), 0)
        srv.createContext("/metrics") { ex ->
            val payload = registry.scrape().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        srv.createContext("/health") { ex ->
            val ok = "ok\n".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, ok.size.toLong())
            ex.responseBody.use { it.write(ok) }
        }
        srv.start()
        server = srv
        return srv.address.port
    }

    override fun close() {
        server?.stop(0)
        server = null
    }
}
