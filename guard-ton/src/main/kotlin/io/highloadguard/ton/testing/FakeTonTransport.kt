package io.highloadguard.ton.testing

import io.highloadguard.model.QueryId
import io.highloadguard.ton.RateLimitException
import io.highloadguard.ton.TonNetworkTimeoutException
import io.highloadguard.ton.TonTransport
import io.highloadguard.ton.TonTransportException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

sealed interface SendFault {
    data class RateLimit(val retryAfterMs: Long = 1_000L) : SendFault
    data object TimeoutDropped : SendFault
    /**
     * Simulates the classic double-spend trap: node accepted the message and confirms it on-chain,
     * but the HTTP response timed out before reaching the client.
     */
    data class TimeoutButAcceptedOnChain(val walletAddress: String, val queryId: QueryId) : SendFault
    data object SilentDrop : SendFault
    data class ServerError(val message: String = "502 bad gateway") : SendFault
}

class FakeTonTransport(
    var autoConfirmOnSend: Boolean = false,
    var walletBalanceNano: Long = 100_000_000_000L, // 100 TON
) : TonTransport {

    private val processedQueries = ConcurrentHashMap<String, MutableSet<Int>>()
    private val sendFaults = LinkedBlockingQueue<SendFault>()
    private val checkFaults = LinkedBlockingQueue<Throwable>()
    private val jettonWallets = ConcurrentHashMap<Pair<String, String>, String>()
    private val bocToQueryMeta = ConcurrentHashMap<String, Pair<String, QueryId>>()

    val sentBocs: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
    val checkHistory: CopyOnWriteArrayList<Pair<String, QueryId>> = CopyOnWriteArrayList()

    fun registerBocMeta(bocBase64: String, walletAddress: String, queryId: QueryId) {
        bocToQueryMeta[bocBase64] = walletAddress to queryId
    }

    fun registerJettonWallet(ownerAddress: String, jettonMaster: String, jettonWalletAddress: String) {
        jettonWallets[ownerAddress to jettonMaster] = jettonWalletAddress
    }

    fun enqueueSendFault(fault: SendFault) {
        sendFaults.add(fault)
    }

    fun enqueueCheckFault(error: Throwable) {
        checkFaults.add(error)
    }

    fun confirmOnChain(walletAddress: String, queryId: QueryId) {
        processedQueries.computeIfAbsent(walletAddress) { ConcurrentHashMap.newKeySet() }.add(queryId.rawValue)
    }

    fun isProcessedLocally(walletAddress: String, queryId: QueryId): Boolean =
        processedQueries[walletAddress]?.contains(queryId.rawValue) == true

    override suspend fun sendBoc(bocBase64: String) {
        sentBocs.add(bocBase64)
        when (val fault = sendFaults.poll()) {
            is SendFault.RateLimit -> throw RateLimitException(fault.retryAfterMs)
            SendFault.TimeoutDropped -> throw TonNetworkTimeoutException("simulated read timeout (dropped)")
            is SendFault.TimeoutButAcceptedOnChain -> {
                confirmOnChain(fault.walletAddress, fault.queryId)
                throw TonNetworkTimeoutException("simulated timeout AFTER on-chain accept")
            }
            SendFault.SilentDrop -> return
            is SendFault.ServerError -> throw TonTransportException(fault.message)
            null -> {
                if (autoConfirmOnSend) {
                    bocToQueryMeta[bocBase64]?.let { (w, q) -> confirmOnChain(w, q) }
                }
            }
        }
    }

    override suspend fun isQueryProcessed(walletAddress: String, queryId: QueryId): Boolean {
        checkHistory.add(walletAddress to queryId)
        checkFaults.poll()?.let { throw it }
        return isProcessedLocally(walletAddress, queryId)
    }

    override suspend fun getWalletBalanceNano(walletAddress: String): Long = walletBalanceNano

    override suspend fun resolveJettonWalletAddress(ownerAddress: String, jettonMasterAddress: String): String {
        return jettonWallets[ownerAddress to jettonMasterAddress]
            ?: throw TonTransportException("No fake jetton wallet registered for ($ownerAddress, $jettonMasterAddress)")
    }
}
