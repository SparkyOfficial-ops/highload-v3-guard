package io.highloadguard.ton

import io.highloadguard.model.PayoutItem
import io.highloadguard.model.QueryId

data class SignedBatchMessage(
    val queryId: QueryId,
    val validUntilSeconds: Long,
    val bocBase64: String,
    val messageHashHex: String,
)

open class TonTransportException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class RateLimitException(
    val retryAfterMs: Long,
    message: String = "TON API rate limited (429)",
    cause: Throwable? = null,
) : TonTransportException(message, cause)

class TonNetworkTimeoutException(
    message: String,
    cause: Throwable? = null,
) : TonTransportException(message, cause)

open class FatalBatchException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class InvalidDestinationAddressException(
    val address: String,
    reason: String = "invalid TON address",
) : FatalBatchException("$reason: $address")

class InsufficientBalanceException(
    val requiredNano: Long,
    val availableNano: Long,
) : FatalBatchException("insufficient TON balance: required=$requiredNano, available=$availableNano")

fun interface TonAddressValidator {
    fun isValid(address: String): Boolean
}

interface BatchMessageBuilder {
    fun buildSignedBatch(
        walletAddress: String,
        queryId: QueryId,
        validUntilSeconds: Long,
        items: List<PayoutItem>,
        jettonWalletAddresses: Map<String, String> = emptyMap(),
    ): SignedBatchMessage
}

interface TonTransport {
    suspend fun sendBoc(bocBase64: String)

    suspend fun isQueryProcessed(walletAddress: String, queryId: QueryId): Boolean

    suspend fun getWalletBalanceNano(walletAddress: String): Long

    suspend fun resolveJettonWalletAddress(ownerAddress: String, jettonMasterAddress: String): String
}
