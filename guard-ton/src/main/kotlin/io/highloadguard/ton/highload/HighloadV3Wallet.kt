package io.highloadguard.ton.highload

import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress

class HighloadV3Wallet(
    val address: TonAddress,
    val keyPair: Ed25519KeyPair,
    val config: HighloadV3Config = HighloadV3Config(),
) {
    val userFriendlyAddress: String
        get() = address.toUserFriendly(bounceable = true)

    fun messageBuilder(): HighloadV3MessageBuilder = HighloadV3MessageBuilder(keyPair, config)

    companion object {
        fun of(address: String, keyPair: Ed25519KeyPair, config: HighloadV3Config = HighloadV3Config()): HighloadV3Wallet =
            HighloadV3Wallet(TonAddress.parse(address), keyPair, config)
    }
}
