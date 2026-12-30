package io.highloadguard.example.spring

import io.highloadguard.engine.HighloadGuardEngine
import io.highloadguard.model.PayoutStatus
import io.highloadguard.ton.TonTransport
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import io.highloadguard.ton.testing.FakeTonTransport
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.nio.file.Path
import java.util.function.Supplier

class SpringTonIntegrationTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `wires engine via Spring context and processes TON payout idempotently`() = runTest {
        val kp = Ed25519KeyPair.generate()
        val wallet = TonAddress.parse("0:" + "44".repeat(32)).toUserFriendly()
        val dest = TonAddress.parse("0:" + "55".repeat(32)).toUserFriendly()
        val seedHex = kp.seedBytes().joinToString("") { "%02x".format(it) }
        val pubHex = kp.publicKeyBytes().joinToString("") { "%02x".format(it) }
        val dbFile = tempDir.resolve("spring-guard.db").toString()
        val fakeTransport = FakeTonTransport()

        val ctx = AnnotationConfigApplicationContext()
        ctx.registerBean(SpringTonGuardProperties::class.java, Supplier {
            SpringTonGuardProperties(
                walletAddress = wallet,
                seedHex = seedHex,
                pubHex = pubHex,
                sqlitePath = dbFile,
                maxBatchSize = 2,
                autoStartLoop = false,
            )
        })
        ctx.registerBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
        ctx.register(HighloadGuardSpringConfiguration::class.java, TestTransportOverride::class.java)
        TestTransportOverride.transport = fakeTransport
        ctx.refresh()

        try {
            val svc = ctx.getBean(SpringTonPayoutService::class.java)
            val engine = ctx.getBean(HighloadGuardEngine::class.java)

            val p1 = svc.sendTon("spring-tx-1", dest, 1_000_000_000L, "salary")
            val p1Dup = svc.sendTon("spring-tx-1", dest, 1_000_000_000L, "salary")
            assertEquals(p1.id, p1Dup.id)

            val master = TonAddress.parse("0:" + "66".repeat(32)).toUserFriendly()
            val senderJw = TonAddress.parse("0:" + "77".repeat(32)).toUserFriendly()
            fakeTransport.registerJettonWallet(wallet, master, senderJw)
            svc.sendJetton("spring-usdt-1", dest, master, 15_000_000L, "bonus")

            engine.tick(forceFlush = true)
            fakeTransport.confirmOnChain(wallet, io.highloadguard.model.QueryId(0, 0))
            engine.tick()

            assertEquals(PayoutStatus.CONFIRMED, svc.status("spring-tx-1")!!.status)
            assertEquals(PayoutStatus.CONFIRMED, svc.status("spring-usdt-1")!!.status)
        } finally {
            ctx.close()
        }
    }

    @Configuration
    open class TestTransportOverride {
        @Bean
        @Primary
        open fun testTonTransport(): TonTransport = transport

        companion object {
            lateinit var transport: FakeTonTransport
        }
    }
}
