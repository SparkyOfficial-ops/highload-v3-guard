package io.highloadguard.ton.testing

import io.highloadguard.model.QueryId
import io.highloadguard.ton.TonTransportException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FakeTonTransportTest {

    @Test
    fun `autoConfirmOnSend marks registered boc query_id processed and propagates server errors`() = runTest {
        val transport = FakeTonTransport(autoConfirmOnSend = true)
        transport.registerBocMeta("boc-auto", "EQWallet", QueryId(1, 5))

        assertFalse(transport.isQueryProcessed("EQWallet", QueryId(1, 5)))
        transport.sendBoc("boc-auto")
        assertTrue(transport.isQueryProcessed("EQWallet", QueryId(1, 5)))

        transport.enqueueSendFault(SendFault.ServerError("503 unavailable"))
        assertThrows(TonTransportException::class.java) {
            kotlinx.coroutines.runBlocking { transport.sendBoc("boc-fail") }
        }
    }
}
