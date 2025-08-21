package io.highloadguard.ton.cell

import io.highloadguard.ton.crypto.TonAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger

class CellAndBocTest {

    @Test
    fun `round-trips uint, int, coins, address, and refs through CellBuilder and CellSlice`() {
        val addr = TonAddress.parse("-1:" + "7f".repeat(32))
        val child = CellBuilder().storeUInt(0xCAFEBABEL, 32).build()

        val root = CellBuilder()
            .storeUInt(42L, 13)
            .storeInt(-5L, 8)
            .storeCoins(123_456_789_012L)
            .storeAddress(addr)
            .storeRef(child)
            .build()

        val slice = CellSlice(root)
        assertEquals(42L, slice.loadUInt(13))
        assertEquals(-5L, slice.loadInt(8))
        assertEquals(BigInteger.valueOf(123_456_789_012L), slice.loadCoins())
        assertEquals(addr, slice.loadAddress())
        assertEquals(0xCAFEBABEL, CellSlice(slice.loadRef()).loadUInt(32))
    }

    @Test
    fun `detects corrupted CRC32C in BOC`() {
        val c = CellBuilder().storeUInt(123456L, 32).build()
        val boc = BocSerializer.toBocBase64(c, hasCrc32 = true)
        assertTrue(BocSerializer.verifyBocBase64(boc))

        val bytes = java.util.Base64.getDecoder().decode(boc)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        val badBoc = java.util.Base64.getEncoder().encodeToString(bytes)
        assertFalse(BocSerializer.verifyBocBase64(badBoc))
    }
}
