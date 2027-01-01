package io.highloadguard.cli

import io.highloadguard.engine.ExpiredBatchPolicy
import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.engine.RequeueResult
import io.highloadguard.metrics.micrometer.MicrometerGuardMetrics
import io.highloadguard.metrics.micrometer.PrometheusMetricsServer
import io.highloadguard.model.Asset
import io.highloadguard.model.BatchState
import io.highloadguard.model.PayoutRequest
import io.highloadguard.model.PayoutStatus
import io.highloadguard.store.GuardStore
import io.highloadguard.store.pg.PostgresConfig
import io.highloadguard.store.pg.PostgresGuardStore
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3Config
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.http.TonApiVersion
import io.highloadguard.ton.http.ToncenterConfig
import io.highloadguard.ton.http.ToncenterHttpTransport
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

class GuardCli(
    private val out: PrintStream = System.out,
    private val err: PrintStream = System.err,
) {
    fun run(args: Array<String>): Int {
        val parsed = CliArgsParser.parse(args)
        return try {
            when (parsed.command) {
                "status" -> runStatus(parsed)
                "list-batches" -> runListBatches(parsed)
                "list-items" -> runListItems(parsed)
                "inspect-batch" -> runInspectBatch(parsed)
                "enqueue" -> runEnqueue(parsed)
                "drain" -> runDrain(parsed)
                "requeue-expired" -> runRequeueExpired(parsed)
                "fail-batch" -> runFailBatch(parsed)
                "daemon" -> runDaemon(parsed)
                "help", "-h", "--help" -> {
                    printUsage()
                    0
                }
                else -> {
                    err.println("Unknown command: ${parsed.command}")
                    printUsage()
                    2
                }
            }
        } catch (e: Exception) {
            err.println("Error: ${e.message}")
            1
        }
    }

    private fun runStatus(cli: ParsedCli): Int {
        val wallet = requireWallet(cli)
        val timeoutSec = cli.opt("timeout-sec", "GUARD_CONTRACT_TIMEOUT_SEC", "3600")!!.toLong()
        val marginSec = cli.opt("margin-sec", "GUARD_SAFETY_MARGIN_SEC", "120")!!.toLong()
        openStore(cli).use { store ->
            store.initSchema()
            val windowStart = System.currentTimeMillis() - (2L * timeoutSec + marginSec) * 1000L
            val stats = store.getStats(wallet, windowStart)
            if (cli.hasFlag("json")) {
                val cursorJson = stats.cursor?.let { """{"shift":${it.lastShift},"bit":${it.lastBit}}""" } ?: "null"
                out.println(
                    """{"wallet":"$wallet","queued":${stats.queuedItems},"in_batch":${stats.inBatchItems},"sent":${stats.sentItems},"confirmed":${stats.confirmedItems},"failed":${stats.failedItems},"occupied_slots":${stats.occupiedSlotsInWindow},"cursor":$cursorJson}"""
                )
                return 0
            }
            out.println("wallet: $wallet")
            out.println(
                "items: queued=${stats.queuedItems} in_batch=${stats.inBatchItems} " +
                    "sent=${stats.sentItems} confirmed=${stats.confirmedItems} failed=${stats.failedItems}"
            )
            val batchSummary = BatchState.entries.joinToString(" ") { st ->
                "${st.name.lowercase()}=${stats.batchesByState[st] ?: 0L}"
            }
            out.println("batches: $batchSummary")
            val cursor = stats.cursor
            if (cursor != null) {
                out.println("cursor: shift=${cursor.lastShift} bit=${cursor.lastBit} updated=${Instant.ofEpochMilli(cursor.updatedAt)}")
            } else {
                out.println("cursor: <not initialized>")
            }
            out.println("occupied_slots_in_window: ${stats.occupiedSlotsInWindow}")
        }
        return 0
    }

    private fun runListBatches(cli: ParsedCli): Int {
        val limit = cli.opt("limit", default = "25")!!.toInt()
        val stateFilter = cli.opt("state")?.let { BatchState.valueOf(it.uppercase()) }
        openStore(cli).use { store ->
            store.initSchema()
            val batches = store.listRecentBatches(limit = limit, state = stateFilter)
            if (batches.isEmpty()) {
                out.println("no batches found")
                return 0
            }
            for (b in batches) {
                out.println(
                    "#${b.id} state=${b.state} query_id=${b.queryId.shift}:${b.queryId.bitNumber}(${b.queryId.rawValue}) " +
                        "valid_until=${b.validUntil} retries=${b.retryCount} err=${b.lastError ?: "-"}"
                )
            }
        }
        return 0
    }

    private fun runListItems(cli: ParsedCli): Int {
        val status = PayoutStatus.valueOf(cli.opt("status", default = "QUEUED")!!.uppercase())
        val limit = cli.opt("limit", default = "25")!!.toInt()
        openStore(cli).use { store ->
            store.initSchema()
            val items = store.listItemsByStatus(status, limit)
            if (items.isEmpty()) {
                out.println("no items with status=$status")
                return 0
            }
            for (item in items) {
                out.println(
                    "#${item.id} key=${item.idempotencyKey} batch=${item.batchId ?: "-"} " +
                        "${item.asset.typeName} amount=${item.amountNano} to=${item.destination} status=${item.status}"
                )
            }
        }
        return 0
    }

    private fun runInspectBatch(cli: ParsedCli): Int {
        val batchId = cli.positionals.firstOrNull()?.toLongOrNull()
            ?: error("inspect-batch requires <batchId>")
        openStore(cli).use { store ->
            store.initSchema()
            val batch = store.findBatch(batchId) ?: error("Batch#$batchId not found")
            val items = store.listItemsByBatch(batchId)
            out.println("batch #${batch.id}")
            out.println("  wallet:       ${batch.walletAddress}")
            out.println("  state:        ${batch.state}")
            out.println("  query_id:     shift=${batch.queryId.shift} bit=${batch.queryId.bitNumber} raw=${batch.queryId.rawValue}")
            out.println("  valid_until:  ${batch.validUntil} (${Instant.ofEpochSecond(batch.validUntil)})")
            out.println("  sent_at:      ${batch.sentAt?.let { Instant.ofEpochMilli(it) } ?: "-"}")
            out.println("  confirmed_at: ${batch.confirmedAt?.let { Instant.ofEpochMilli(it) } ?: "-"}")
            out.println("  retry_count:  ${batch.retryCount}")
            out.println("  last_error:   ${batch.lastError ?: "-"}")
            out.println("  boc_len:      ${batch.bocBase64?.length ?: 0}")
            if (cli.hasFlag("raw-boc") && !batch.bocBase64.isNullOrBlank()) {
                out.println("  boc_base64:   ${batch.bocBase64}")
            }
            if (cli.hasFlag("check-onchain")) {
                val transport = buildTransport(cli)
                val processed = runBlocking { transport.isQueryProcessed(batch.walletAddress, batch.queryId) }
                out.println("  onchain_is_processed: $processed")
            }
            out.println("  items (${items.size}):")
            for (item in items) {
                out.println(
                    "    - #${item.id} key=${item.idempotencyKey} ${item.asset.typeName} " +
                        "amount=${item.amountNano} to=${item.destination} status=${item.status}"
                )
            }
        }
        return 0
    }

    private fun runEnqueue(cli: ParsedCli): Int {
        val key = cli.opt("key") ?: error("--key is required")
        val dest = cli.opt("to") ?: error("--to is required")
        val amount = cli.opt("amount")?.toBigIntegerOrNull() ?: error("--amount (nano/units) is required")
        val jettonMaster = cli.opt("jetton")
        val comment = cli.opt("comment")
        require(TonAddress.isValid(dest)) { "Invalid destination TON address: $dest" }
        if (jettonMaster != null) {
            require(TonAddress.isValid(jettonMaster)) { "Invalid jetton master TON address: $jettonMaster" }
        }
        val asset = if (jettonMaster != null) Asset.Jetton(jettonMaster) else Asset.Ton

        val wallet = cli.opt("wallet", "HIGHLOAD_WALLET_ADDRESS")
        openStore(cli).use { store ->
            store.initSchema()
            val res = store.enqueue(
                PayoutRequest(
                    idempotencyKey = key,
                    destination = dest,
                    amountNano = amount,
                    asset = asset,
                    comment = comment,
                ),
                nowEpochMs = System.currentTimeMillis(),
                walletAddress = wallet,
            )
            out.println("enqueued item #${res.item.id} key=${res.item.idempotencyKey} created=${res.created} status=${res.item.status}")
        }
        return 0
    }

    private fun runDrain(cli: ParsedCli): Int {
        val waitTimeoutSec = cli.opt("wait-timeout-sec", default = "120")!!.toLong()
        openEngine(cli).use { (engine, _) ->
            engine.init()
            val drained = runBlocking {
                val report = engine.recover()
                if (report.packedBatchesFound > 0 || report.sentBatchesFound > 0 ||
                    report.orphanedItemsRequeued > 0 || report.stuckPendingCleaned > 0
                ) {
                    out.println(
                        "recovered: packed=${report.packedBatchesFound} sent=${report.sentBatchesFound} " +
                            "orphaned=${report.orphanedItemsRequeued} stuck_pending=${report.stuckPendingCleaned}"
                    )
                }
                engine.drain(waitTimeoutSec * 1000L)
            }
            out.println("drain completed=$drained")
            return if (drained) 0 else 3
        }
    }

    private fun runRequeueExpired(cli: ParsedCli): Int {
        val batchId = cli.positionals.firstOrNull()?.toLongOrNull()
            ?: error("requeue-expired requires <batchId>")
        openEngine(cli).use { (engine, _) ->
            engine.init()
            val outcome = runBlocking { engine.requeueExpiredBatch(batchId) }
            when (outcome) {
                is RequeueResult.Requeued -> {
                    out.println("requeued ${outcome.itemCount} items from expired batch#${outcome.batchId}")
                    return 0
                }
                is RequeueResult.AlreadyConfirmedOnChain -> {
                    out.println("batch#${outcome.batchId} is already CONFIRMED on-chain; marked CONFIRMED, nothing requeued")
                    return 0
                }
                is RequeueResult.Rejected -> {
                    err.println("requeue rejected for batch#${outcome.batchId}: ${outcome.reason}")
                    return 2
                }
            }
        }
    }

    private fun runFailBatch(cli: ParsedCli): Int {
        val batchId = cli.positionals.firstOrNull()?.toLongOrNull()
            ?: error("fail-batch requires <batchId>")
        val reason = cli.opt("reason", default = "manual operator stop")!!
        openEngine(cli).use { (engine, _) ->
            engine.init()
            val updated = runBlocking { engine.failBatchManually(batchId, reason) }
            out.println("batch#${updated.id} -> ${updated.state}")
        }
        return 0
    }

    private fun runDaemon(cli: ParsedCli): Int {
        val metricsPort = cli.opt("metrics-port", "GUARD_METRICS_PORT", "9095")!!.toInt()
        val (engine, registry) = openEngine(cli)
        var metricsServer: PrometheusMetricsServer? = null
        try {
            if (metricsPort > 0) {
                metricsServer = PrometheusMetricsServer(registry, port = metricsPort)
                val bound = metricsServer.start()
                out.println("metrics listening on :$bound/metrics")
            }

            engine.init()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            engine.start(scope)
            out.println("highload-v3-guard daemon started for wallet=${engine.config.walletAddress}")
        } catch (t: Throwable) {
            try {
                metricsServer?.close()
            } catch (_: Throwable) {
            }
            try {
                engine.close()
            } catch (_: Throwable) {
            }
            throw t
        }

        val latch = CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(Thread {
            runBlocking { engine.stop() }
            metricsServer?.close()
            engine.close()
            latch.countDown()
        })
        latch.await()
        return 0
    }

    private fun openStore(cli: ParsedCli): GuardStore {
        val pgUrl = cli.opt("pg-url", "GUARD_PG_URL")
        if (!pgUrl.isNullOrBlank()) {
            val user = cli.opt("pg-user", "GUARD_PG_USER", "postgres")!!
            val pass = cli.opt("pg-password", "GUARD_PG_PASSWORD", "")!!
            return PostgresGuardStore(PostgresConfig(pgUrl, user, pass))
        }
        val dbPath = cli.opt("db", "GUARD_SQLITE_PATH", "highload-guard.db")!!
        return SqliteGuardStore(SqliteConfig(Path.of(dbPath)))
    }

    private fun buildTransport(cli: ParsedCli): ToncenterHttpTransport {
        val url = cli.opt("ton-api-url", "TON_API_URL", "https://toncenter.com/api/v2")!!
        val apiKey = cli.opt("ton-api-key", "TON_API_KEY")
        val version = when (cli.opt("ton-api-version", "TON_API_VERSION", "v2")!!.lowercase()) {
            "v3", "3" -> TonApiVersion.V3
            else -> TonApiVersion.V2
        }
        return ToncenterHttpTransport(ToncenterConfig(baseUrl = url, apiKey = apiKey, apiVersion = version))
    }

    private fun openEngine(cli: ParsedCli): Pair<HighloadGuardEngine, PrometheusMeterRegistry> {
        val wallet = requireWallet(cli)
        val seedHex = cli.opt("seed-hex", "HIGHLOAD_SEED_HEX")
            ?: error("--seed-hex or HIGHLOAD_SEED_HEX is required")
        val pubHex = cli.opt("pub-hex", "HIGHLOAD_PUB_HEX")
            ?: error("--pub-hex or HIGHLOAD_PUB_HEX is required")

        val keyPair = Ed25519KeyPair.fromHex(seedHex, pubHex)
        val store = openStore(cli)
        val transport = buildTransport(cli)
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val metrics = MicrometerGuardMetrics(registry, walletTag = wallet.take(12))

        val expiredPolicy = when (cli.opt("expired-policy", "GUARD_EXPIRED_POLICY", "manual")!!.lowercase()) {
            "auto", "auto_requeue" -> ExpiredBatchPolicy.AUTO_REQUEUE_NEW_QUERY_ID
            else -> ExpiredBatchPolicy.MANUAL_REVIEW
        }

        val config = HighloadGuardConfig(
            walletAddress = wallet,
            maxBatchSize = cli.opt("max-batch-size", "GUARD_MAX_BATCH_SIZE", "250")!!.toInt(),
            flushIntervalMs = cli.opt("flush-interval-ms", "GUARD_FLUSH_INTERVAL_MS", "5000")!!.toLong(),
            contractTimeoutSeconds = cli.opt("timeout-sec", "GUARD_CONTRACT_TIMEOUT_SEC", "3600")!!.toLong(),
            expiredBatchPolicy = expiredPolicy,
        )

        val subwalletRaw = cli.opt("subwallet-id", "HIGHLOAD_SUBWALLET_ID", HighloadV3Config.DEFAULT_SUBWALLET_ID.toString())!!
        val subwalletId = parseSubwalletId(subwalletRaw)

        val builder = HighloadV3MessageBuilder(
            keyPair = keyPair,
            config = HighloadV3Config(
                subwalletId = subwalletId,
                timeoutSeconds = config.contractTimeoutSeconds,
            ),
        )
        val engine = HighloadGuardEngine(
            config = config,
            store = store,
            transport = transport,
            messageBuilder = builder,
            metrics = metrics,
            addressValidator = TonAddress,
        )
        return engine to registry
    }

    private fun requireWallet(cli: ParsedCli): String =
        cli.opt("wallet", "HIGHLOAD_WALLET_ADDRESS")
            ?: error("--wallet or HIGHLOAD_WALLET_ADDRESS is required")

    private fun parseSubwalletId(raw: String): Long {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("0x", ignoreCase = true)) {
            trimmed.substring(2).toLong(16)
        } else {
            trimmed.toLong()
        }
    }

    private fun printUsage() {
        out.println(
            """
            highload-v3-guard cli
            commands:
              status [--json]
              list-batches [--state STATE] [--limit N]
              list-items [--status STATUS] [--limit N]
              inspect-batch <id> [--check-onchain] [--raw-boc]
              enqueue --key KEY --to ADDR --amount NANO [--jetton MASTER] [--comment TEXT]
              drain [--wait-timeout-sec N]
              requeue-expired <id>
              fail-batch <id> [--reason TEXT]
              daemon [--metrics-port PORT]
            """.trimIndent()
        )
    }
}

private inline fun <T : AutoCloseable, U, R> Pair<T, U>.use(block: (Pair<T, U>) -> R): R =
    try {
        block(this)
    } finally {
        first.close()
    }

fun main(args: Array<String>) {
    exitProcess(GuardCli().run(args))
}
