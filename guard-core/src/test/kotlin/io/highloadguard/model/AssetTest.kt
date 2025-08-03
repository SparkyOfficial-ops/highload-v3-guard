package io.highloadguard.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AssetTest {

    @Test
    fun `parses raw asset types`() {
        val ton = Asset.fromRaw("ton", null)
        assertEquals(Asset.Ton, ton)
        assertNull(ton.masterAddress)

        val jetton = Asset.fromRaw("JETTON", "EQMaster")
        assertEquals(Asset.Jetton("EQMaster"), jetton)
        assertEquals("EQMaster", jetton.masterAddress)
    }

    @Test
    fun `rejects missing jetton master or unknown asset`() {
        assertThrows(IllegalArgumentException::class.java) { Asset.Jetton("   ") }
        assertThrows(IllegalArgumentException::class.java) { Asset.fromRaw("JETTON", null) }
        assertThrows(IllegalStateException::class.java) { Asset.fromRaw("NFT", null) }
    }
}
