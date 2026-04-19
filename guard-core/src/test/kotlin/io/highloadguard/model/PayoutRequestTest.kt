package io.highloadguard.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PayoutRequestTest {

    @Test
    fun `rejects blank idempotencyKey, blank destination, and non-positive amounts`() {
        assertThrows(IllegalArgumentException::class.java) {
            PayoutRequest("", "EQDest", 100L, Asset.Ton)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PayoutRequest("k1", "   ", 100L, Asset.Ton)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PayoutRequest("k1", "EQDest", 0L, Asset.Ton)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PayoutRequest("k1", "EQDest", -5L, Asset.Ton)
        }
        val valid = PayoutRequest("k1", "EQDest", 1L, Asset.Ton, comment = "ok")
        assertEquals("ok", valid.comment)
    }
}
