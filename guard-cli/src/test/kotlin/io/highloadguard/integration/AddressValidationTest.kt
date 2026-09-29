package io.highloadguard.integration

import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.InMemoryGuardStore
import io.highloadguard.ton.InvalidDestinationAddressException
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.testing.FakeTonTransport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AddressValidationTest {

    @Test
    fun `rejects malformed destination or jetton master before writing to store`() {
        val wallet = TonAddress.parse("0:" + "12".repeat(32)).toUserFriendly()
        val validDest = TonAddress.parse("0:" + "34".repeat(32)).toUserFriendly()
        val store = InMemoryGuardStore()
        val engine = HighloadGuardEngine(
            config = HighloadGuardConfig(walletAddress = wallet),
            store = store,
            transport = FakeTonTransport(),
            messageBuilder = HighloadV3MessageBuilder(Ed25519KeyPair.generate()),
            addressValidator = TonAddress,
        )
        engine.init()

        assertThrows(InvalidDestinationAddressException::class.java) {
            engine.enqueue(PayoutRequest("bad-1", "EQBrokenChecksum", 1_000L, Asset.Ton))
        }
        assertThrows(InvalidDestinationAddressException::class.java) {
            engine.enqueue(PayoutRequest("bad-2", validDest, 1_000L, Asset.Jetton("not-a-ton-addr")))
        }
        assertEquals(0L, store.countQueuedItems())
    }
}
