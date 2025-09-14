package io.highloadguard.ton.http

import com.sun.net.httpserver.HttpServer
import io.highloadguard.model.QueryId
import io.highloadguard.ton.TonNetworkTimeoutException
import io.highloadguard.ton.TonTransportException
import io.highloadguard.ton.cell.BocSerializer
import io.highloadguard.ton.cell.CellBuilder
import io.highloadguard.ton.crypto.TonAddress
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class ToncenterErrorHandlingTest {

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
    fun `maps HTTP 504 to TonNetworkTimeoutException and non-zero exit_code to TonTransportException`() {
        server.createContext("/sendBoc") { ex ->
            val body = "gateway timeout".toByteArray()
            ex.sendResponseHeaders(504, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/runGetMethod") { ex ->
            val body = """{"ok":true,"result":{"exit_code":11,"stack":[]}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val transport = ToncenterHttpTransport(ToncenterConfig(baseUrl = baseUrl, apiVersion = TonApiVersion.V2))
        assertThrows(TonNetworkTimeoutException::class.java) {
            runBlocking { transport.sendBoc("te6ccg==") }
        }
        assertThrows(TonTransportException::class.java) {
            runBlocking { transport.isQueryProcessed("EQTest", QueryId.ZERO) }
        }
    }

    @Test
    fun `resolves jetton wallet address from BOC slice returned by get_wallet_address`() {
        val expectedJw = TonAddress.parse("0:" + "ef".repeat(32))
        val jwBoc = BocSerializer.toBocBase64(CellBuilder().storeAddress(expectedJw).build(), hasCrc32 = true)

        server.createContext("/runGetMethod") { ex ->
            val body = """{"ok":true,"result":{"exit_code":0,"stack":[["cell",{"bytes":"$jwBoc"}]]}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val owner = TonAddress.parse("0:" + "01".repeat(32)).toUserFriendly()
        val master = TonAddress.parse("0:" + "02".repeat(32)).toUserFriendly()
        val transport = ToncenterHttpTransport(ToncenterConfig(baseUrl = baseUrl, apiVersion = TonApiVersion.V2))
        val resolved = runBlocking { transport.resolveJettonWalletAddress(owner, master) }
        assertEquals(expectedJw.toUserFriendly(bounceable = true), resolved)
    }
}
