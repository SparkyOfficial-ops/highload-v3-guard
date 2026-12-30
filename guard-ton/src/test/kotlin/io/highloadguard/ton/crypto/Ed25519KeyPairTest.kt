package io.highloadguard.ton.crypto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Ed25519KeyPairTest {

    @Test
    fun `loads keypair from hex seed and rejects tampered signature`() {
        val generated = Ed25519KeyPair.generate()
        val seedHex = generated.seedBytes().joinToString("") { "%02x".format(it) }
        val pubHex = generated.publicKeyBytes().joinToString("") { "%02x".format(it) }
        val loaded = Ed25519KeyPair.fromHex(seedHex, pubHex)
        assertEquals(32, loaded.publicKeyBytes().size)

        val msg = "batch-42".toByteArray()
        val sig = loaded.sign(msg)
        assertTrue(loaded.verify(msg, sig))
        assertTrue(generated.verify(msg, sig))
        assertFalse(loaded.verify("batch-43".toByteArray(), sig))
    }

    @Test
    fun `rejects mismatched private seed and public key`() {
        val generated = Ed25519KeyPair.generate()
        val pubHex = generated.publicKeyBytes().joinToString("") { "%02x".format(it) }
        assertThrows(IllegalArgumentException::class.java) {
            Ed25519KeyPair.fromHex("11".repeat(32), pubHex)
        }
    }

    @Test
    fun `rejects wrong key lengths`() {
        assertThrows(IllegalArgumentException::class.java) {
            Ed25519KeyPair.fromRawSeedAndPublic(ByteArray(16), ByteArray(32))
        }
    }
}
