package io.highloadguard.example.spring

import io.highloadguard.engine.ExpiredBatchPolicy
import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.metrics.GuardMetrics
import io.highloadguard.metrics.micrometer.MicrometerGuardMetrics
import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutItem
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.GuardStore
import io.highloadguard.store.pg.PostgresConfig
import io.highloadguard.store.pg.PostgresGuardStore
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.BatchMessageBuilder
import io.highloadguard.ton.TonTransport
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3Config
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.http.TonApiVersion
import io.highloadguard.ton.http.ToncenterConfig
import io.highloadguard.ton.http.ToncenterHttpTransport
import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.math.BigInteger
import java.nio.file.Path

data class SpringTonGuardProperties(
    val walletAddress: String,
    val seedHex: String,
    val pubHex: String,
    val subwalletId: Long = HighloadV3Config.DEFAULT_SUBWALLET_ID,
    val tonApiUrl: String = "https://toncenter.com/api/v2",
    val tonApiKey: String? = null,
    val tonApiVersion: TonApiVersion = TonApiVersion.V2,
    val sqlitePath: String = "highload-guard.db",
    val postgresUrl: String? = null,
    val postgresUser: String? = null,
    val postgresPassword: String? = null,
    val maxBatchSize: Int = 250,
    val flushIntervalMs: Long = 5_000L,
    val contractTimeoutSeconds: Long = 3_600L,
    val expiredPolicy: ExpiredBatchPolicy = ExpiredBatchPolicy.MANUAL_REVIEW,
    val autoStartLoop: Boolean = true,
)

@Configuration
open class HighloadGuardSpringConfiguration {

    @Bean
    open fun guardStore(props: SpringTonGuardProperties): GuardStore {
        return if (!props.postgresUrl.isNullOrBlank()) {
            PostgresGuardStore(
                PostgresConfig(
                    jdbcUrl = props.postgresUrl,
                    username = props.postgresUser.orEmpty(),
                    password = props.postgresPassword.orEmpty(),
                )
            )
        } else {
            SqliteGuardStore(SqliteConfig(Path.of(props.sqlitePath)))
        }
    }

    @Bean
    open fun guardTonTransport(props: SpringTonGuardProperties): TonTransport =
        ToncenterHttpTransport(
            ToncenterConfig(
                baseUrl = props.tonApiUrl,
                apiKey = props.tonApiKey,
                apiVersion = props.tonApiVersion,
            )
        )

    @Bean
    open fun guardMessageBuilder(props: SpringTonGuardProperties): BatchMessageBuilder =
        HighloadV3MessageBuilder(
            keyPair = Ed25519KeyPair.fromHex(props.seedHex, props.pubHex),
            config = HighloadV3Config(
                subwalletId = props.subwalletId,
                timeoutSeconds = props.contractTimeoutSeconds,
            ),
        )

    @Bean
    open fun guardMetrics(registry: MeterRegistry, props: SpringTonGuardProperties): GuardMetrics =
        MicrometerGuardMetrics(registry, walletTag = props.walletAddress.take(12))

    @Bean
    open fun highloadGuardEngine(
        props: SpringTonGuardProperties,
        store: GuardStore,
        transport: TonTransport,
        builder: BatchMessageBuilder,
        metrics: GuardMetrics,
    ): HighloadGuardEngine {
        val cfg = HighloadGuardConfig(
            walletAddress = props.walletAddress,
            maxBatchSize = props.maxBatchSize,
            flushIntervalMs = props.flushIntervalMs,
            contractTimeoutSeconds = props.contractTimeoutSeconds,
            expiredBatchPolicy = props.expiredPolicy,
        )
        return HighloadGuardEngine(
            config = cfg,
            store = store,
            transport = transport,
            messageBuilder = builder,
            metrics = metrics,
            addressValidator = TonAddress,
        )
    }

    @Bean
    open fun springTonPayoutService(
        engine: HighloadGuardEngine,
        props: SpringTonGuardProperties,
    ): SpringTonPayoutService = SpringTonPayoutService(engine, props.autoStartLoop)
}

class SpringTonPayoutService(
    private val engine: HighloadGuardEngine,
    private val autoStart: Boolean = true,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @PostConstruct
    fun start() {
        engine.init()
        if (autoStart) {
            engine.start(scope)
        }
    }

    @PreDestroy
    fun shutdown() {
        runBlocking { engine.stop() }
        engine.close()
    }

    // kotachi-ignore[unwired-code]: public Spring service bean API invoked by host application controllers
    fun sendTon(idempotencyKey: String, destination: String, amountNano: Long, comment: String? = null): PayoutItem =
        sendTon(idempotencyKey, destination, BigInteger.valueOf(amountNano), comment)

    fun sendTon(idempotencyKey: String, destination: String, amountNano: BigInteger, comment: String? = null): PayoutItem =
        engine.enqueue(
            PayoutRequest(
                idempotencyKey = idempotencyKey,
                destination = destination,
                amountNano = amountNano,
                asset = Asset.Ton,
                comment = comment,
            )
        )

    // kotachi-ignore[unwired-code]: public Spring service bean API invoked by host application controllers
    fun sendJetton(
        idempotencyKey: String,
        destination: String,
        jettonMaster: String,
        amountUnits: Long,
        comment: String? = null,
    ): PayoutItem = sendJetton(idempotencyKey, destination, jettonMaster, BigInteger.valueOf(amountUnits), comment)

    fun sendJetton(
        idempotencyKey: String,
        destination: String,
        jettonMaster: String,
        amountUnits: BigInteger,
        comment: String? = null,
    ): PayoutItem =
        engine.enqueue(
            PayoutRequest(
                idempotencyKey = idempotencyKey,
                destination = destination,
                amountNano = amountUnits,
                asset = Asset.Jetton(jettonMaster),
                comment = comment,
            )
        )

    // kotachi-ignore[unwired-code]: public Spring service bean API invoked by host application controllers
    fun status(idempotencyKey: String): PayoutItem? = engine.findPayout(idempotencyKey)
}
