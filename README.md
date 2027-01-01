# highload-v3-guard

[![Maven Central](https://img.shields.io/maven-central/v/io.github.sparkyofficial-ops/guard-core)](https://central.sonatype.com/artifact/io.github.sparkyofficial-ops/guard-core)
[![CI](https://github.com/SparkyOfficial-ops/highload-v3-guard/actions/workflows/ci.yml/badge.svg)](https://github.com/SparkyOfficial-ops/highload-v3-guard/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/SparkyOfficial-ops/highload-v3-guard/graph/badge.svg)](https://codecov.io/gh/SparkyOfficial-ops/highload-v3-guard)
[![Release](https://img.shields.io/github/v/release/SparkyOfficial-ops/highload-v3-guard)](https://github.com/SparkyOfficial-ops/highload-v3-guard/releases)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Buy Me a Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-sparkyofficial-FFDD00?logo=buy-me-a-coffee&logoColor=black)](https://buymeacoffee.com/sparkyofficial)

JVM library and standalone daemon for TON and TEP-74 Jetton mass payouts via Highload Wallet v3. It prevents double-spending across process crashes, HTTP 429 rate limits, and network timeouts by persisting signed BOCs, managing the 23-bit `query_id` window, and verifying `is_processed(query_id)` on-chain before any retry or requeue.

Requires **JDK 21+**.

## Modules

All library modules are published to Maven Central under group `io.github.sparkyofficial-ops`:

| Artifact | Purpose |
| --- | --- |
| `guard-core` | Batch state machine, 23-bit `query_id` allocator, adaptive batcher, retry backoff, and engine loop |
| `guard-store-sqlite` | Single-node SQLite WAL store with full synchronous durability |
| `guard-store-pg` | Multi-replica PostgreSQL store using HikariCP and session advisory locks |
| `guard-ton` | Highload v3 BOC builder (TON and TEP-74 jettons), Toncenter v2/v3 HTTP client, `TonAddress`, and `FakeTonTransport` |
| `guard-metrics` | Micrometer meters and embedded Prometheus HTTP endpoint (`PrometheusMetricsServer`) |
| `guard-cli` | Standalone CLI and daemon (`status`, `list-batches`, `list-items`, `inspect-batch`, `enqueue`, `drain`, `requeue-expired`, `fail-batch`, `daemon`) |
| `examples:spring-ton` | Reference Spring configuration and service wiring |

## Installation

### Gradle (Kotlin DSL)

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    val guardVersion = "0.3.0"

    implementation("io.github.sparkyofficial-ops:guard-core:$guardVersion")
    implementation("io.github.sparkyofficial-ops:guard-ton:$guardVersion")

    // Pick one storage backend:
    implementation("io.github.sparkyofficial-ops:guard-store-sqlite:$guardVersion")
    // implementation("io.github.sparkyofficial-ops:guard-store-pg:$guardVersion")

    // Optional Prometheus / Micrometer metrics:
    implementation("io.github.sparkyofficial-ops:guard-metrics:$guardVersion")
}
```

### Gradle (Groovy DSL)

```groovy
repositories {
    mavenCentral()
}

dependencies {
    def guardVersion = '0.3.0'

    implementation "io.github.sparkyofficial-ops:guard-core:${guardVersion}"
    implementation "io.github.sparkyofficial-ops:guard-ton:${guardVersion}"
    implementation "io.github.sparkyofficial-ops:guard-store-sqlite:${guardVersion}"
    // implementation "io.github.sparkyofficial-ops:guard-store-pg:${guardVersion}"
    // implementation "io.github.sparkyofficial-ops:guard-metrics:${guardVersion}"
}
```

### Maven

```xml
<properties>
    <guard.version>0.3.0</guard.version>
</properties>

<dependencies>
    <dependency>
        <groupId>io.github.sparkyofficial-ops</groupId>
        <artifactId>guard-core</artifactId>
        <version>${guard.version}</version>
    </dependency>
    <dependency>
        <groupId>io.github.sparkyofficial-ops</groupId>
        <artifactId>guard-ton</artifactId>
        <version>${guard.version}</version>
    </dependency>
    <dependency>
        <groupId>io.github.sparkyofficial-ops</groupId>
        <artifactId>guard-store-sqlite</artifactId>
        <version>${guard.version}</version>
    </dependency>
</dependencies>
```

### GitHub Packages (snapshots and releases)

Snapshots from `main` and release builds are also published to GitHub Packages:

```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/SparkyOfficial-ops/highload-v3-guard")
        credentials {
            username = project.findProperty("gpr.user") as String? ?: System.getenv("GITHUB_ACTOR")
            password = project.findProperty("gpr.key") as String? ?: System.getenv("GITHUB_TOKEN")
        }
    }
}
```

## Quick start

```kotlin
import io.highloadguard.engine.HighloadGuardConfig
import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.highload.HighloadV3Config
import io.highloadguard.ton.highload.HighloadV3MessageBuilder
import io.highloadguard.ton.http.TonApiVersion
import io.highloadguard.ton.http.ToncenterConfig
import io.highloadguard.ton.http.ToncenterHttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.math.BigInteger
import java.nio.file.Path

val keyPair = Ed25519KeyPair.fromHex(seedHex, pubHex)
val store = SqliteGuardStore(SqliteConfig(Path.of("guard.db")))
val transport = ToncenterHttpTransport(
    ToncenterConfig(
        baseUrl = "https://toncenter.com/api/v2",
        apiKey = System.getenv("TON_API_KEY"),
        apiVersion = TonApiVersion.V2, // or TonApiVersion.V3
    )
)
val messageBuilder = HighloadV3MessageBuilder(
    keyPair = keyPair,
    config = HighloadV3Config(
        subwalletId = HighloadV3Config.DEFAULT_SUBWALLET_ID,
        timeoutSeconds = 3_600L,
    ),
)

val engine = HighloadGuardEngine(
    config = HighloadGuardConfig(walletAddress = walletAddress),
    store = store,
    transport = transport,
    messageBuilder = messageBuilder,
    addressValidator = TonAddress,
)

engine.init()

val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
engine.start(scope)

// Enqueue a TON payout (1.5 TON = 1_500_000_000 nanoTON).
// Re-enqueuing with the same idempotencyKey returns the existing PayoutItem.
engine.enqueue(
    PayoutRequest(
        idempotencyKey = "order-42",
        destination = recipientAddress,
        amountNano = BigInteger.valueOf(1_500_000_000L),
        asset = Asset.Ton,
        comment = "Payout #42",
    )
)
```

### TEP-74 Jetton payouts

`amountNano` is a `BigInteger`, so tokens with 9 or 18 decimals do not overflow `Long`. The engine resolves and caches each Jetton wallet address automatically.

```kotlin
engine.enqueue(
    PayoutRequest(
        idempotencyKey = "usdt-payout-101",
        destination = recipientAddress,
        amountNano = BigInteger("25000000"), // 25 USDT (6 decimals)
        asset = Asset.Jetton(masterAddress = usdtMasterAddress),
        comment = "Withdrawal #101",
    )
)
```

Configure attached TON and forward TON per Jetton transfer via `HighloadGuardConfig(jettonFeeConfig = JettonFeeConfig(attachTonNano = 50_000_000L, forwardTonNano = 1_000_000L))`.

### PostgreSQL storage (multi-replica)

Use `PostgresGuardStore` when running multiple application replicas. It uses HikariCP and acquires a PostgreSQL session advisory lock per wallet so only one replica processes `PACKED` and `SENT` batches at a time.

```kotlin
val store = PostgresGuardStore(
    PostgresConfig(
        jdbcUrl = "jdbc:postgresql://localhost:5432/payouts",
        username = "guard",
        password = System.getenv("GUARD_PG_PASSWORD") ?: "",
    )
)
```

### Spring integration

See [HighloadGuardSpringConfiguration.kt](examples/spring-ton/src/main/kotlin/io/highloadguard/example/spring/HighloadGuardSpringConfiguration.kt) for a working `@Configuration` class that wires `GuardStore` (SQLite or PostgreSQL), `ToncenterHttpTransport`, `HighloadV3MessageBuilder`, `MicrometerGuardMetrics`, and a lifecycle-managed `SpringTonPayoutService`.

### Metrics (Micrometer and Prometheus)

Add `guard-metrics` and pass `MicrometerGuardMetrics` into `HighloadGuardEngine`. To expose a standalone `/metrics` endpoint:

```kotlin
val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
val metrics = MicrometerGuardMetrics(registry, walletTag = walletAddress.take(12))
val server = PrometheusMetricsServer(registry, port = 9095)
server.start()
```

### Testing without a live network

`guard-ton` ships `FakeTonTransport` for deterministic unit and chaos testing (simulated 429 rate limits, timeouts, wallet balance checks, and manual `is_processed` confirmation).

## Configuration reference

`HighloadGuardConfig` fields and defaults:

| Field | Default | Notes |
| --- | --- | --- |
| `walletAddress` | required | Highload Wallet v3 address |
| `maxBatchSize` | `250` | Valid range `1..254` |
| `flushIntervalMs` | `5_000` | Max wait before flushing a partial batch |
| `pollIntervalMs` | `1_500` | Engine loop poll interval |
| `resendIntervalMs` | `10_000` | Interval for resending the identical signed BOC while `valid_until` has not passed |
| `messageTtlSeconds` | `120` | Message TTL (`valid_until = now + messageTtlSeconds`) |
| `gracePeriodSeconds` | `60` | Wait window after `valid_until` before marking a batch `EXPIRED` |
| `contractTimeoutSeconds` | `3_600` | Highload v3 contract timeout; must be `>= messageTtlSeconds + 15` |
| `safetyMarginSeconds` | `120` | Extra hold time before reusing a `query_id` slot |
| `expiredBatchPolicy` | `MANUAL_REVIEW` | `MANUAL_REVIEW` or `AUTO_REQUEUE_NEW_QUERY_ID` |
| `jettonFeeConfig` | `0.05 TON` attach / `0.001 TON` forward | Gas attached to TEP-74 transfers |
| `checkBalanceBeforePack` | `false` | Checks wallet TON balance before packing a batch |
| `minRetryBackoffMs` | `1_000` | Initial exponential backoff on HTTP 429 |
| `maxRetryBackoffMs` | `30_000` | Maximum exponential backoff on HTTP 429 |

## CLI and daemon

Download the prebuilt `guard-cli` archive (`.zip` or `.tar`) from [GitHub Releases](https://github.com/SparkyOfficial-ops/highload-v3-guard/releases), or build locally with `./gradlew :guard-cli:installDist`.

### Commands

```bash
guard-cli status [--json]
guard-cli list-batches [--state STATE] [--limit N]
guard-cli list-items [--status STATUS] [--limit N]
guard-cli inspect-batch <id> [--check-onchain] [--raw-boc]
guard-cli enqueue --key KEY --to ADDR --amount NANO [--jetton MASTER] [--comment TEXT]
guard-cli drain [--wait-timeout-sec N]
guard-cli requeue-expired <id>
guard-cli fail-batch <id> [--reason TEXT]
guard-cli daemon [--metrics-port PORT]
```

### Environment variables and flags

| Flag | Environment variable | Default |
| --- | --- | --- |
| `--wallet` | `HIGHLOAD_WALLET_ADDRESS` | required |
| `--seed-hex` | `HIGHLOAD_SEED_HEX` | required for signing commands |
| `--pub-hex` | `HIGHLOAD_PUB_HEX` | required for signing commands |
| `--subwallet-id` | `HIGHLOAD_SUBWALLET_ID` | `0x10ad` (`4269`) |
| `--db` | `GUARD_SQLITE_PATH` | `highload-guard.db` |
| `--pg-url` | `GUARD_PG_URL` | none (uses SQLite when unset) |
| `--pg-user` | `GUARD_PG_USER` | `postgres` |
| `--pg-password` | `GUARD_PG_PASSWORD` | empty |
| `--ton-api-url` | `TON_API_URL` | `https://toncenter.com/api/v2` |
| `--ton-api-key` | `TON_API_KEY` | none |
| `--ton-api-version` | `TON_API_VERSION` | `v2` (`v2` or `v3`) |
| `--max-batch-size` | `GUARD_MAX_BATCH_SIZE` | `250` |
| `--flush-interval-ms` | `GUARD_FLUSH_INTERVAL_MS` | `5000` |
| `--timeout-sec` | `GUARD_CONTRACT_TIMEOUT_SEC` | `3600` |
| `--margin-sec` | `GUARD_SAFETY_MARGIN_SEC` | `120` |
| `--expired-policy` | `GUARD_EXPIRED_POLICY` | `manual` (`manual` or `auto`) |
| `--metrics-port` | `GUARD_METRICS_PORT` | `9095` (`0` disables server) |

## Safety invariants

- **No silent repacking:** `SENT` and `EXPIRED` batches are never repacked with a new `query_id` before checking `is_processed(query_id)` on-chain.
- **Ambiguous timeout handling:** If `sendBoc` times out, the batch moves to `SENT` and the engine polls `is_processed(query_id)` and resends the exact same signed BOC until `valid_until`.
- **Highload v3 `query_id` bounds:** `shift` is 13 bits (`0..8191`) and `bit_number` caps at `1022` (bit `1023` is reserved in Highload v3). Slot reuse waits for `released_at + 2 * contractTimeoutSeconds + safetyMarginSeconds`.
- **Conservative expiry default:** `expiredBatchPolicy` defaults to `MANUAL_REVIEW`, requiring operator inspection (`inspect-batch --check-onchain`, `requeue-expired`, or `fail-batch`).
- **Crash durability:** SQLite runs in WAL mode with `PRAGMA synchronous = FULL` so a `kill -9` does not drop the `query_id` cursor or a committed `PACKED` BOC.
- **Known limitation:** Each batch holds up to 254 transfers (single-level `OutList`). Multi-level recursive internal action lists (>254 transfers in one external message) are not implemented yet.

## Development and CI/CD

Run all tests and [kotachi](https://github.com/PfauLabs/kotachi) static analysis locally:

```bash
./gradlew check
```

### GitHub Actions workflows

- **CI** ([ci.yml](.github/workflows/ci.yml)): Runs `./gradlew check` (unit tests, integration tests, and `kotachiCheck`) plus CLI archive builds on every push and pull request to `main`.
- **Packages** ([packages.yml](.github/workflows/packages.yml)): Publishes `<version>-SNAPSHOT` artifacts to GitHub Packages on pushes to `main` touching library modules.
- **Release** ([release.yml](.github/workflows/release.yml)): Triggered by pushing a version tag `vX.Y.Z` (or manually via `workflow_dispatch`). Runs `./gradlew check`, publishes signed artifacts to Maven Central, publishes artifacts to GitHub Packages, and creates a GitHub Release with `guard-cli` `.zip`, `.tar`, and `checksums.sha256`.

Required repository secrets for Maven Central publishing in `release.yml`:
- `MAVEN_CENTRAL_USERNAME`
- `MAVEN_CENTRAL_PASSWORD`
- `SIGNING_KEY`
- `SIGNING_KEY_ID`
- `SIGNING_PASSWORD`

GitHub Packages and GitHub Releases use the built-in `GITHUB_TOKEN`.

## Support

If `highload-v3-guard` saves you time or helps protect your TON payout pipeline, you can support the project here:

[https://buymeacoffee.com/sparkyofficial](https://buymeacoffee.com/sparkyofficial)

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
