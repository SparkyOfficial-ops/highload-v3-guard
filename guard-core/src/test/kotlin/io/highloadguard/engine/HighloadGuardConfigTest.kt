package io.highloadguard.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HighloadGuardConfigTest {

    @Test
    fun `rejects out-of-range batch size and invalid timeout ratios`() {
        assertThrows(IllegalArgumentException::class.java) {
            HighloadGuardConfig(walletAddress = "EQW", maxBatchSize = 255)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HighloadGuardConfig(walletAddress = "EQW", maxBatchSize = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HighloadGuardConfig(walletAddress = "EQW", messageTtlSeconds = 300, contractTimeoutSeconds = 120)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HighloadGuardConfig(walletAddress = "EQW", messageTtlSeconds = 300, contractTimeoutSeconds = 300)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HighloadGuardConfig(walletAddress = "   ")
        }
    }

    @Test
    fun `derives slot window policy from 2x timeout and safety margin`() {
        val cfg = HighloadGuardConfig(
            walletAddress = "EQW",
            contractTimeoutSeconds = 600,
            safetyMarginSeconds = 60,
        )
        val policy = cfg.slotWindowPolicy()
        assertEquals(1_260_000L, policy.holdDurationMs)
    }
}
