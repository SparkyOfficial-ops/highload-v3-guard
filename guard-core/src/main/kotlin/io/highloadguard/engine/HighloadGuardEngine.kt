package io.highloadguard.engine

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.allocator.QueryIdAllocator
import io.highloadguard.allocator.QueryIdExhaustedException
import io.highloadguard.metrics.GuardMetrics
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutBatch
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.GuardStore
import io.highloadguard.store.StoreStats
import io.highloadguard.ton.BatchMessageBuilder
import io.highloadguard.ton.InsufficientBalanceException
import io.highloadguard.ton.InvalidDestinationAddressException
import io.highloadguard.ton.RateLimitException
import io.highloadguard.ton.TonAddressValidator
import io.highloadguard.ton.TonNetworkTimeoutException
import io.highloadguard.ton.TonTransport
import io.highloadguard.ton.TonTransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class HighloadGuardEngine(
    val config: HighloadGuardConfig,
    private val store: GuardStore,
    private val transport: TonTransport,
    private val messageBuilder: BatchMessageBuilder,
    private val allocator: QueryIdAllocator = DefaultQueryIdAllocator(config.slotWindowPolicy()),
    private val metrics: GuardMetrics = GuardMetrics.NOOP,
    private val clock: GuardClock = GuardClock.SYSTEM,
    private val addressValidator: TonAddressValidator? = null,
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(HighloadGuardEngine::class.java)
    private val batcher = AdaptiveBatcher(
        maxBatchSize = config.maxBatchSize,
        flushIntervalMs = config.flushIntervalMs,
        jettonFeeConfig = config.jettonFeeConfig,
    )

    private val tickMutex = Mutex()
    private val running = AtomicBoolean(false)
    private val backoffUntilMs = AtomicLong(0L)
    private val consecutiveRateLimits = AtomicLong(0L)
    private val backoffPolicy = RetryBackoffPolicy(config.minRetryBackoffMs, config.maxRetryBackoffMs)
    private val lastResendAttemptMs = ConcurrentHashMap<Long, Long>()
    private val jettonWalletCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var workerJob: Job? = null

    fun init() {
        store.initSchema()
        refreshMetrics()
    }

    fun enqueue(request: PayoutRequest): PayoutItem {
        if (addressValidator != null && !addressValidator.isValid(request.destination)) {
            throw InvalidDestinationAddressException(request.destination)
        }
        if (request.asset is Asset.Jetton && addressValidator != null && !addressValidator.isValid(request.asset.masterAddress)) {
            throw InvalidDestinationAddressException(request.asset.masterAddress, "invalid jetton master address")
        }

        val result = store.enqueue(request, clock.nowEpochMs(), walletAddress = config.walletAddress)
        if (!result.created) {
            log.debug("Idempotent enqueue hit for key={}, existing item#{}", request.idempotencyKey, result.item.id)
        }
        return result.item
    }

    fun findPayout(idempotencyKey: String): PayoutItem? =
        store.findItemByIdempotencyKey(idempotencyKey)

    fun stats(): StoreStats {
        val windowStart = clock.nowEpochMs() - allocator.policy.holdDurationMs
        return store.getStats(config.walletAddress, windowStart)
    }

    fun healthSummary(): BatchHealthSummary =
        BatchInspector.summarize(config.walletAddress, stats(), allocator.policy.totalSlots)

    suspend fun recover(): RecoveryReport = tickMutex.withLock {
        val walletLock = store.tryAcquireWalletLock(config.walletAddress)
        if (walletLock == null) {
            log.debug("Skipping recover for {}: another replica holds the wallet lock", config.walletAddress)
            return@withLock RecoveryReport(0, 0, 0, 0)
        }
        walletLock.use {
            val now = clock.nowEpochMs()
            val orphaned = store.recoverOrphanedItems(now, config.walletAddress)
            val stuckPending = store.failStuckPendingBatches(now, config.walletAddress)
            val packed = store.findBatchesByState(BatchState.PACKED, config.walletAddress)
            val sent = store.findBatchesByState(BatchState.SENT, config.walletAddress)

            if (orphaned > 0 || stuckPending > 0 || packed.isNotEmpty() || sent.isNotEmpty()) {
                log.info(
                    "Crash recovery: packed={}, sent={}, orphanedRequeued={}, stuckPending={}",
                    packed.size, sent.size, orphaned, stuckPending
                )
            }

            for (batch in packed) {
                processPackedBatch(batch)
            }
            for (batch in sent) {
                processSentBatch(batch)
            }
            processExpiredBatchesIfAutoRequeue()

            refreshMetrics()
            RecoveryReport(
                packedBatchesFound = packed.size,
                sentBatchesFound = sent.size,
                orphanedItemsRequeued = orphaned,
                stuckPendingCleaned = stuckPending,
            )
        }
    }

    fun start(scope: CoroutineScope): Job {
        check(running.compareAndSet(false, true)) { "HighloadGuardEngine is already running" }
        val job = scope.launch {
            try {
                recover()
                while (isActive && running.get()) {
                    try {
                        tick()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.error("Unhandled error in guard loop tick", e)
                    }
                    delay(config.pollIntervalMs)
                }
            } finally {
                running.set(false)
            }
        }
        workerJob = job
        return job
    }

    suspend fun stop() {
        running.set(false)
        workerJob?.cancel()
        workerJob?.join()
        workerJob = null
    }

    suspend fun tick(forceFlush: Boolean = false) = tickMutex.withLock {
        val now = clock.nowEpochMs()
        if (now < backoffUntilMs.get()) {
            log.debug("In rate-limit backoff for {}ms more", backoffUntilMs.get() - now)
            return@withLock
        }

        val walletLock = store.tryAcquireWalletLock(config.walletAddress)
        if (walletLock == null) {
            log.debug("Skipping tick for {}: another replica holds the wallet lock", config.walletAddress)
            return@withLock
        }

        walletLock.use {
            try {
                val packed = store.findBatchesByState(BatchState.PACKED, config.walletAddress)
                for (batch in packed) {
                    if (clock.nowEpochMs() < backoffUntilMs.get()) break
                    processPackedBatch(batch)
                }

                val sent = store.findBatchesByState(BatchState.SENT, config.walletAddress)
                for (batch in sent) {
                    if (clock.nowEpochMs() < backoffUntilMs.get()) break
                    processSentBatch(batch)
                }

                if (clock.nowEpochMs() >= backoffUntilMs.get()) {
                    processExpiredBatchesIfAutoRequeue()
                }

                if (clock.nowEpochMs() >= backoffUntilMs.get()) {
                    val newlyPacked = tryPackNextBatch(forceFlush)
                    if (newlyPacked != null && clock.nowEpochMs() >= backoffUntilMs.get()) {
                        processPackedBatch(newlyPacked)
                        val refreshed = store.findBatch(newlyPacked.id)
                        if (refreshed != null && refreshed.state == BatchState.SENT && clock.nowEpochMs() >= backoffUntilMs.get()) {
                            processSentBatch(refreshed)
                        }
                    }
                }
            } finally {
                refreshMetrics()
            }
        }
    }

    suspend fun drain(timeoutMs: Long = 120_000L): Boolean {
        val deadline = clock.nowEpochMs() + timeoutMs
        while (clock.nowEpochMs() <= deadline) {
            tick(forceFlush = true)
            val queued = store.countQueuedItems(config.walletAddress)
            val packed = store.findBatchesByState(BatchState.PACKED, config.walletAddress)
            val sent = store.findBatchesByState(BatchState.SENT, config.walletAddress)
            if (queued == 0L && packed.isEmpty() && sent.isEmpty()) {
                val expired = store.findBatchesByState(BatchState.EXPIRED, config.walletAddress)
                return expired.isEmpty()
            }
            delay(minOf(config.pollIntervalMs, 250L))
        }
        return false
    }

    suspend fun recheckExpiredBatch(batchId: Long): Boolean = tickMutex.withLock {
        val batch = store.findBatch(batchId) ?: error("Batch#$batchId not found")
        val processed = transport.isQueryProcessed(batch.walletAddress, batch.queryId)
        consecutiveRateLimits.set(0L)
        if (processed && batch.state != BatchState.CONFIRMED) {
            confirmBatch(batch, clock.nowEpochMs())
        }
        processed
    }

    suspend fun requeueExpiredBatch(batchId: Long): RequeueResult = tickMutex.withLock {
        val batch = store.findBatch(batchId)
            ?: return@withLock RequeueResult.Rejected(batchId, "batch not found")
        if (batch.state != BatchState.EXPIRED) {
            return@withLock RequeueResult.Rejected(batchId, "batch state is ${batch.state}, expected EXPIRED")
        }

        val now = clock.nowEpochMs()
        val nowSec = now / 1000L
        if (nowSec <= batch.validUntil + config.gracePeriodSeconds) {
            return@withLock RequeueResult.Rejected(batchId, "grace period has not elapsed yet")
        }

        // double-check on-chain right before requeuing to avoid any duplicate payout
        val processed = transport.isQueryProcessed(batch.walletAddress, batch.queryId)
        consecutiveRateLimits.set(0L)
        if (processed) {
            confirmBatch(batch, now)
            return@withLock RequeueResult.AlreadyConfirmedOnChain(batchId)
        }

        val items = store.requeueExpiredBatch(batchId, now)
        metrics.recordBatchTransition(BatchState.FAILED)
        refreshMetrics()
        RequeueResult.Requeued(batchId, items.size)
    }

    suspend fun failBatchManually(batchId: Long, reason: String): PayoutBatch = tickMutex.withLock {
        val batch = store.findBatch(batchId) ?: error("Batch#$batchId not found")
        val now = clock.nowEpochMs()
        if (batch.state == BatchState.SENT || batch.state == BatchState.EXPIRED) {
            val processed = transport.isQueryProcessed(batch.walletAddress, batch.queryId)
            consecutiveRateLimits.set(0L)
            if (processed) {
                return@withLock confirmBatch(batch, now)
            }
        }
        val failed = store.markBatchFailed(batchId, reason, now)
        metrics.recordBatchTransition(BatchState.FAILED)
        refreshMetrics()
        failed
    }

    private suspend fun tryPackNextBatch(forceFlush: Boolean): PayoutBatch? {
        val now = clock.nowEpochMs()
        val queuedCount = store.countQueuedItems(config.walletAddress)
        val oldestCreatedAt = store.oldestQueuedCreatedAt(config.walletAddress)
        val decision = batcher.evaluate(queuedCount, oldestCreatedAt, now, force = forceFlush)
        if (!decision.shouldFlush) return null

        val previewItems = store.listQueuedItems(config.maxBatchSize, config.walletAddress)
        if (previewItems.isEmpty()) return null

        val jettonMasters = previewItems
            .mapNotNull { (it.asset as? Asset.Jetton)?.masterAddress }
            .distinct()

        val resolvedJettonWallets = mutableMapOf<String, String>()
        for (master in jettonMasters) {
            val cached = jettonWalletCache[master]
            if (cached != null) {
                resolvedJettonWallets[master] = cached
            } else {
                try {
                    val jw = transport.resolveJettonWalletAddress(config.walletAddress, master)
                    consecutiveRateLimits.set(0L)
                    jettonWalletCache[master] = jw
                    resolvedJettonWallets[master] = jw
                } catch (e: RateLimitException) {
                    applyBackoff(e.retryAfterMs)
                    return null
                } catch (e: TonTransportException) {
                    log.warn("Failed to resolve jetton wallet for master={}: {}", master, e.message)
                    return null
                }
            }
        }

        if (config.checkBalanceBeforePack) {
            val requiredNano = batcher.estimateRequiredTonNano(previewItems)
            val availableNano = try {
                transport.getWalletBalanceNano(config.walletAddress).also {
                    consecutiveRateLimits.set(0L)
                }
            } catch (e: RateLimitException) {
                applyBackoff(e.retryAfterMs)
                return null
            } catch (e: TonTransportException) {
                log.warn("Balance check failed before pack: {}", e.message)
                return null
            }
            if (availableNano < requiredNano) {
                log.error(
                    "Insufficient wallet TON balance for batch of {} items: need={}, have={}",
                    previewItems.size, requiredNano, availableNano
                )
                throw InsufficientBalanceException(requiredNano, availableNano)
            }
        }

        val validUntilSeconds = (now / 1000L) + config.messageTtlSeconds
        val previewIds = previewItems.map { it.id }
        try {
            val packed = store.allocateAndPackBatch(
                walletAddress = config.walletAddress,
                maxBatchSize = config.maxBatchSize,
                validUntilSeconds = validUntilSeconds,
                allocator = allocator,
                nowEpochMs = now,
                itemIds = previewIds,
            ) { queryId, validUntil, items ->
                messageBuilder.buildSignedBatch(
                    walletAddress = config.walletAddress,
                    queryId = queryId,
                    validUntilSeconds = validUntil,
                    items = items,
                    jettonWalletAddresses = resolvedJettonWallets,
                )
            }
            if (packed != null) {
                metrics.recordBatchTransition(BatchState.PACKED)
                log.info(
                    "Packed batch#{} ({} items, queryId={}, validUntil={}, reason={})",
                    packed.batch.id, packed.items.size, packed.batch.queryId, validUntilSeconds, decision.reason
                )
                return packed.batch
            }
        } catch (e: QueryIdExhaustedException) {
            log.warn("{}", e.message)
        }
        return null
    }

    private suspend fun processPackedBatch(batch: PayoutBatch) {
        val boc = batch.bocBase64
        if (boc.isNullOrBlank()) {
            log.error("Batch#{} in PACKED state has empty boc_base64; failing", batch.id)
            store.markBatchFailed(batch.id, "missing boc_base64", clock.nowEpochMs())
            metrics.recordBatchTransition(BatchState.FAILED)
            return
        }

        val now = clock.nowEpochMs()
        val nowSec = now / 1000L
        if (nowSec > batch.validUntil + config.gracePeriodSeconds) {
            // process may have been dead for a while; still verify on-chain before expiring
            val processed = try {
                transport.isQueryProcessed(batch.walletAddress, batch.queryId).also {
                    consecutiveRateLimits.set(0L)
                }
            } catch (e: RateLimitException) {
                applyBackoff(e.retryAfterMs)
                return
            } catch (e: TonTransportException) {
                log.warn("Could not verify stale packed batch#{}: {}", batch.id, e.message)
                return
            }

            if (processed) {
                val sentBatch = store.markBatchSent(batch.id, now)
                confirmBatch(sentBatch, now)
                return
            }
            // move PACKED -> SENT -> EXPIRED (or FAILED if auto-requeue) preserves audit trail
            store.markBatchSent(batch.id, now)
            handleExpiredBatch(batch.id, "packed batch passed valid_until before send", now)
            return
        }

        if (nowSec >= batch.validUntil) {
            // Already past valid_until, inside gracePeriod: do not send expired BOC; only check on-chain
            val processed = try {
                transport.isQueryProcessed(batch.walletAddress, batch.queryId).also {
                    consecutiveRateLimits.set(0L)
                }
            } catch (e: RateLimitException) {
                applyBackoff(e.retryAfterMs)
                return
            } catch (e: TonTransportException) {
                log.warn("Could not check packed batch#{} during grace period: {}", batch.id, e.message)
                return
            }
            if (processed) {
                val sentBatch = store.markBatchSent(batch.id, now)
                confirmBatch(sentBatch, now)
            } else {
                log.debug("Packed batch#{} past valid_until ({}), waiting out grace period", batch.id, batch.validUntil)
            }
            return
        }

        try {
            transport.sendBoc(boc)
            consecutiveRateLimits.set(0L)
            store.markBatchSent(batch.id, clock.nowEpochMs())
            lastResendAttemptMs[batch.id] = clock.nowEpochMs()
            metrics.recordBatchTransition(BatchState.SENT)
            log.info("Sent batch#{} (queryId={})", batch.id, batch.queryId)
        } catch (e: RateLimitException) {
            store.recordBatchRetry(batch.id, e.message, clock.nowEpochMs())
            applyBackoff(e.retryAfterMs)
            log.warn("Rate limited sending batch#{}, retry after {}ms", batch.id, e.retryAfterMs)
        } catch (e: TonNetworkTimeoutException) {
            // timeout is ambiguous: node might have accepted the ext message, so track as SENT and verify is_processed
            store.markBatchSent(batch.id, clock.nowEpochMs())
            store.recordBatchRetry(batch.id, "send timeout: ${e.message}", clock.nowEpochMs())
            lastResendAttemptMs[batch.id] = clock.nowEpochMs()
            metrics.recordBatchTransition(BatchState.SENT)
            log.warn("Timeout sending batch#{}, moving to SENT for on-chain is_processed verification", batch.id)
        } catch (e: TonTransportException) {
            store.recordBatchRetry(batch.id, e.message, clock.nowEpochMs())
            log.warn("Transient transport error sending batch#{}: {}", batch.id, e.message)
        }
    }

    private suspend fun processSentBatch(batch: PayoutBatch) {
        val processed = try {
            transport.isQueryProcessed(batch.walletAddress, batch.queryId).also {
                consecutiveRateLimits.set(0L)
            }
        } catch (e: RateLimitException) {
            applyBackoff(e.retryAfterMs)
            return
        } catch (e: TonTransportException) {
            store.recordBatchRetry(batch.id, "is_processed check failed: ${e.message}", clock.nowEpochMs())
            log.warn("Failed checking is_processed for batch#{}: {}", batch.id, e.message)
            return
        }

        val now = clock.nowEpochMs()
        if (processed) {
            confirmBatch(batch, now)
            return
        }

        val nowSec = now / 1000L
        if (nowSec < batch.validUntil) {
            val lastResend = lastResendAttemptMs[batch.id] ?: batch.sentAt ?: 0L
            if (now - lastResend >= config.resendIntervalMs) {
                val boc = batch.bocBase64 ?: return
                try {
                    transport.sendBoc(boc)
                    consecutiveRateLimits.set(0L)
                    lastResendAttemptMs[batch.id] = now
                    store.recordBatchRetry(batch.id, "resent same boc before valid_until", now)
                    log.info("Resent identical BOC for batch#{} (queryId={})", batch.id, batch.queryId)
                } catch (e: RateLimitException) {
                    applyBackoff(e.retryAfterMs)
                } catch (e: TonTransportException) {
                    store.recordBatchRetry(batch.id, "resend failed: ${e.message}", now)
                    log.warn("Resend failed for batch#{}: {}", batch.id, e.message)
                }
            }
        } else if (nowSec > batch.validUntil + config.gracePeriodSeconds) {
            handleExpiredBatch(batch.id, "unconfirmed past valid_until + gracePeriod", now)
        } else {
            log.debug("Batch#{} in grace period (validUntil={}, nowSec={})", batch.id, batch.validUntil, nowSec)
        }
    }

    private suspend fun processExpiredBatchesIfAutoRequeue() {
        if (config.expiredBatchPolicy != ExpiredBatchPolicy.AUTO_REQUEUE_NEW_QUERY_ID) return
        val expired = store.findBatchesByState(BatchState.EXPIRED, config.walletAddress)
        for (batch in expired) {
            if (clock.nowEpochMs() < backoffUntilMs.get()) break
            val now = clock.nowEpochMs()
            val nowSec = now / 1000L
            if (nowSec <= batch.validUntil + config.gracePeriodSeconds) continue
            val processed = try {
                transport.isQueryProcessed(batch.walletAddress, batch.queryId).also {
                    consecutiveRateLimits.set(0L)
                }
            } catch (e: RateLimitException) {
                applyBackoff(e.retryAfterMs)
                break
            } catch (e: TonTransportException) {
                log.warn("Failed checking stranded EXPIRED batch#{}: {}", batch.id, e.message)
                continue
            }
            if (processed) {
                confirmBatch(batch, now)
            } else {
                val requeued = store.requeueExpiredBatch(batch.id, now)
                metrics.recordBatchTransition(BatchState.FAILED)
                log.info("Recovered stranded EXPIRED batch#{} and requeued {} items", batch.id, requeued.size)
            }
        }
    }

    private fun confirmBatch(batch: PayoutBatch, nowEpochMs: Long): PayoutBatch {
        val confirmed = store.markBatchConfirmed(batch.id, nowEpochMs)
        lastResendAttemptMs.remove(batch.id)
        metrics.recordBatchTransition(BatchState.CONFIRMED)
        val sentAt = batch.sentAt
        if (sentAt != null && nowEpochMs >= sentAt) {
            metrics.recordConfirmLatencyMs(nowEpochMs - sentAt)
        }
        log.info("Confirmed batch#{} (queryId={})", batch.id, batch.queryId)
        return confirmed
    }

    private fun handleExpiredBatch(batchId: Long, reason: String, nowEpochMs: Long) {
        lastResendAttemptMs.remove(batchId)
        if (config.expiredBatchPolicy == ExpiredBatchPolicy.AUTO_REQUEUE_NEW_QUERY_ID) {
            val requeued = store.expireAndRequeueBatch(batchId, reason, nowEpochMs)
            metrics.recordBatchTransition(BatchState.EXPIRED)
            metrics.recordBatchTransition(BatchState.FAILED)
            log.info("Atomically expired and auto-requeued {} items from batch#{} ({})", requeued.size, batchId, reason)
            return
        }

        store.markBatchExpired(batchId, reason, nowEpochMs)
        metrics.recordBatchTransition(BatchState.EXPIRED)
        log.warn("Batch#{} expired: {}", batchId, reason)
    }

    private fun applyBackoff(retryAfterMs: Long) {
        val attempt = consecutiveRateLimits.incrementAndGet().toInt()
        val delayMs = backoffPolicy.delayForAttempt(attempt, serverHintMs = retryAfterMs)
        backoffUntilMs.set(clock.nowEpochMs() + delayMs)
    }

    private fun refreshMetrics() {
        val now = clock.nowEpochMs()
        val queued = store.countQueuedItems(config.walletAddress)
        val occupied = store.countOccupiedSlots(config.walletAddress, now - allocator.policy.holdDurationMs)
        val utilization = (occupied.toDouble() / allocator.policy.totalSlots.toDouble()) * 100.0
        metrics.updateQueueDepth(queued)
        metrics.updateQueryIdUtilization(utilization)
    }

    override fun close() {
        running.set(false)
        workerJob?.cancel()
        store.close()
    }
}
