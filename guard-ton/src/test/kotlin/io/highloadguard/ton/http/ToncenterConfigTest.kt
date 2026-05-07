package io.highloadguard.ton.http

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ToncenterConfigTest {

    @Test
    fun `validates non-blank url and positive timeouts`() {
        assertThrows(IllegalArgumentException::class.java) { ToncenterConfig("") }
        assertThrows(IllegalArgumentException::class.java) { ToncenterConfig("https://example.com", connectTimeoutMs = 0L) }
        assertThrows(IllegalArgumentException::class.java) { ToncenterConfig("https://example.com", requestTimeoutMs = -1L) }

        val cfg = ToncenterConfig("https://toncenter.com/api/v3", apiVersion = TonApiVersion.V3)
        assertEquals(TonApiVersion.V3, cfg.apiVersion)
    }
}
