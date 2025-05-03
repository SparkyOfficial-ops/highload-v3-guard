package io.highloadguard.ton.highload

import io.highloadguard.model.JettonFeeConfig

data class HighloadV3Config(
    val subwalletId: Long = DEFAULT_SUBWALLET_ID,
    val timeoutSeconds: Long = 3_600L,
    val defaultSendMode: Int = SEND_MODE_PAY_FEES_SEPARATELY or SEND_MODE_IGNORE_ERRORS,
    val bounceTonTransfers: Boolean = false,
    val jettonFeeConfig: JettonFeeConfig = JettonFeeConfig(),
) {
    init {
        require(subwalletId in 0L..0xFFFFFFFFL) { "subwalletId must fit uint32" }
        require(timeoutSeconds in 1L..0x3FFFFFL) { "timeoutSeconds must fit uint22" }
        require(defaultSendMode in 0..255) { "defaultSendMode must fit uint8" }
    }

    companion object {
        const val DEFAULT_SUBWALLET_ID = 698983191L
        const val SEND_MODE_PAY_FEES_SEPARATELY = 1
        const val SEND_MODE_IGNORE_ERRORS = 2
    }
}
