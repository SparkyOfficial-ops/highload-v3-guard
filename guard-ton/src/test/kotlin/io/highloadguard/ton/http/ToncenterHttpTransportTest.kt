package io.highloadguard.ton.http

import com.sun.net.httpserver.HttpServer
import io.highloadguard.model.QueryId
import io.highloadguard.ton.RateLimitException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class ToncenterHttpTransportTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `handles Toncenter v2 sendBoc, processed get-method, balance, and 429 Retry-After`() = runTest {
        val sendAttempts = AtomicInteger(0)
        server.createContext("/sendBoc") { ex ->
            val attempt = sendAttempts.incrementAndGet()
            if (attempt == 1) {
                ex.responseHeaders.add("Retry-After", "4")
                val body = """{"ok":false,"error":"rate limit"}""".toByteArray()
                ex.sendResponseHeaders(429, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = """{"ok":true,"result":{"@type":"ok"}}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.createContext("/runGetMethod") { ex ->
            val req = ex.requestBody.bufferedReader().readText()
            assertTrue(req.contains("\"method\":\"processed?\""), "expected processed? method, got: $req")
            assertTrue(req.contains("[\"num\",\"-1\"]"), "expected need_clean=-1 arg, got: $req")
            val num = if (req.contains("\"42\"")) "-0x1" else "0x0"
            val body = """{"ok":true,"result":{"exit_code":0,"stack":[["num","$num"]]}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/getAddressBalance") { ex ->
            val body = """{"ok":true,"result":"5432100000"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val transport = ToncenterHttpTransport(ToncenterConfig(baseUrl = baseUrl, apiVersion = TonApiVersion.V2))

        val rl = assertThrows(RateLimitException::class.java) {
            kotlinx.coroutines.runBlocking { transport.sendBoc("te6ccg==") }
        }
        assertEquals(4_000L, rl.retryAfterMs)

        transport.sendBoc("te6ccg==")
        assertTrue(transport.isQueryProcessed("EQTest", QueryId.fromRaw(42)))
        assertFalse(transport.isQueryProcessed("EQTest", QueryId.fromRaw(43)))
        assertEquals(5_432_100_000L, transport.getWalletBalanceNano("EQTest"))
    }

    @Test
    fun `handles Toncenter v3 message, runGetMethod, and null uninit balance`() = runTest {
        server.createContext("/message") { ex ->
            val body = """{"message_hash":"abc"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/runGetMethod") { ex ->
            val req = ex.requestBody.bufferedReader().readText()
            assertTrue(req.contains("\"method\":\"processed?\""), "expected processed? method, got: $req")
            assertTrue(req.contains("{\"type\":\"num\",\"value\":\"-1\"}"), "expected need_clean=-1 arg, got: $req")
            val body = """{"exit_code":0,"stack":[{"type":"num","value":"-1"}]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/account") { ex ->
            val body = """{"balance":null,"status":"uninit"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val transport = ToncenterHttpTransport(ToncenterConfig(baseUrl = baseUrl, apiVersion = TonApiVersion.V3))
        transport.sendBoc("te6ccg==")
        assertTrue(transport.isQueryProcessed("EQTest", QueryId(0, 7)))
        assertEquals(0L, transport.getWalletBalanceNano("EQTest"))
    }
}
