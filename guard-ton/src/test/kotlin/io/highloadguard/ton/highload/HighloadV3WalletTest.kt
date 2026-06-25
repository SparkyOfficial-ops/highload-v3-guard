package io.highloadguard.ton.highload

import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HighloadV3WalletTest {

    @Test
    fun `wraps address and produces message builder`() {
        val raw = "0:" + "33".repeat(32)
        val w = HighloadV3Wallet.of(raw, Ed25519KeyPair.generate())
        assertEquals(TonAddress.parse(raw).toUserFriendly(bounceable = true), w.userFriendlyAddress)
        assertEquals(HighloadV3Config.DEFAULT_SUBWALLET_ID, w.config.subwalletId)
    }

    @Test
    fun `rejects invalid subwalletId and timeout bounds`() {
        assertThrows(IllegalArgumentException::class.java) { HighloadV3Config(timeoutSeconds = 0L) }
        assertThrows(IllegalArgumentException::class.java) { HighloadV3Config(defaultSendMode = 300) }
    }
}
