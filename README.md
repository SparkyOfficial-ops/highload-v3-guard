# highload-v3-guard

JVM library / small daemon for TON & Jetton mass payouts through Highload Wallet v3 without double-spending on crashes, 429s, or send timeouts.

### modules

- `guard-core` — batch state machine, 23-bit `query_id` allocator, adaptive batcher, engine loop
- `guard-store-sqlite` — SQLite WAL store
- `guard-store-pg` — Postgres store (HikariCP + advisory locks)
- `guard-ton` — Highload v3 BOC builder (TON + TEP-74 jettons), Toncenter v2/v3 HTTP client, `FakeTonTransport`
- `guard-metrics` — Micrometer / Prometheus meters
- `guard-cli` — `status`, `list-batches`, `list-items`, `inspect-batch`, `drain`, `daemon`
- `examples/spring-ton` — spring wiring sketch

### rough usage

```kotlin
val store = SqliteGuardStore(SqliteConfig(Path.of("guard.db")))
val engine = HighloadGuardEngine(
    config = HighloadGuardConfig(walletAddress = wallet),
    store = store,
    transport = ToncenterHttpTransport(ToncenterConfig(baseUrl = apiUrl, apiKey = apiKey)),
    messageBuilder = HighloadV3MessageBuilder(keyPair),
)
engine.init()
engine.enqueue(PayoutRequest("order-42", recipient, 1_500_000_000L, Asset.Ton))
```

### notes

- `SENT` / `EXPIRED` batches are never repacked with a fresh `query_id` automatically before checking `is_processed(query_id)` on-chain.
- `bit_number` caps at `1022` (not `1023`), slot reuse waits for `released_at + timeout + safetyMargin`.
- default expired policy is `MANUAL_REVIEW`.
- TODO: multi-level recursive internal action lists (>254 transfers per batch)
