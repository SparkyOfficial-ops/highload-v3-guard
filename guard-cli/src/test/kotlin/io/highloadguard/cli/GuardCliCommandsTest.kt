package io.highloadguard.cli

import com.sun.net.httpserver.HttpServer
import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.SignedBatchMessage
import io.highloadguard.ton.crypto.Ed25519KeyPair
import io.highloadguard.ton.crypto.TonAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

class GuardCliCommandsTest {

    @TempDir
    lateinit var tempDir: Path

    private fun runCli(vararg args: String): Pair<Int, String> {
        val baos = ByteArrayOutputStream()
        val ps = PrintStream(baos)
        val code = GuardCli(out = ps, err = ps).run(args.toList().toTypedArray())
        return code to baos.toString()
    }

    private fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun `covers drain, inspect-batch --check-onchain, requeue-expired, fail-batch, and error paths`() {
        val isProcessed = AtomicBoolean(true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/sendBoc") { ex ->
            val body = """{"ok":true,"result":{"@type":"ok"}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/runGetMethod") { ex ->
            val num = if (isProcessed.get()) "-0x1" else "0x0"
            val body = """{"ok":true,"result":{"exit_code":0,"stack":[["num","$num"]]}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v3/message") { ex ->
            val body = """{"message_hash":"abc"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v3/runGetMethod") { ex ->
            val num = if (isProcessed.get()) "-0x1" else "0x0"
            val body = """{"exit_code":0,"stack":[{"type":"num","value":"$num"}]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        try {
            val port = server.address.port
            val db = tempDir.resolve("commands.db")
            val kp = Ed25519KeyPair.generate()
            val seedHex = bytesToHex(kp.seedBytes())
            val pubHex = bytesToHex(kp.publicKeyBytes())
            val wallet = TonAddress.parse("0:" + "11".repeat(32)).toUserFriendly()
            val dest = TonAddress.parse("0:" + "22".repeat(32)).toUserFriendly()

            // Unknown command & empty listings
            val (cUnknown, outUnknown) = runCli("no-such-cmd")
            assertEquals(2, cUnknown, outUnknown)
            assertTrue(outUnknown.contains("Unknown command"))

            val (cEmptyB, outEmptyB) = runCli("list-batches", "--db", db.toString())
            assertEquals(0, cEmptyB, outEmptyB)
            assertTrue(outEmptyB.contains("no batches found"))

            val (cEmptyI, outEmptyI) = runCli("list-items", "--db", db.toString())
            assertEquals(0, cEmptyI, outEmptyI)
            assertTrue(outEmptyI.contains("no items with status=QUEUED"))

            // Invalid destination on enqueue
            val (cBadDest, outBadDest) = runCli(
                "enqueue", "--db", db.toString(),
                "--key", "bad1", "--to", "not-valid", "--amount", "1000"
            )
            assertEquals(1, cBadDest, outBadDest)
            assertTrue(outBadDest.contains("Invalid destination TON address"))

            // Enqueue & drain via v2 API with --wait-timeout-sec and hex subwallet-id
            val (cEnq1, _) = runCli(
                "enqueue", "--db", db.toString(), "--wallet", wallet,
                "--key", "ord-1", "--to", dest, "--amount", "50000000", "--comment", "hello"
            )
            assertEquals(0, cEnq1)

            val (cDrain1, outDrain1) = runCli(
                "drain",
                "--db", db.toString(),
                "--wallet", wallet,
                "--seed-hex", seedHex,
                "--pub-hex", pubHex,
                "--subwallet-id", "0x10ad",
                "--ton-api-url", "http://127.0.0.1:$port/v2",
                "--ton-api-version", "v2",
                "--wait-timeout-sec", "15",
            )
            assertEquals(0, cDrain1, outDrain1)
            assertTrue(outDrain1.contains("drain completed=true"))

            // inspect-batch --check-onchain via v3 API
            val (cInsp, outInsp) = runCli(
                "inspect-batch", "1", "--check-onchain",
                "--db", db.toString(),
                "--ton-api-url", "http://127.0.0.1:$port/v3",
                "--ton-api-version", "v3",
            )
            assertEquals(0, cInsp, outInsp)
            assertTrue(outInsp.contains("onchain_is_processed: true"))

            // requeue-expired on CONFIRMED batch -> rejected (exit 2)
            val (cRej, outRej) = runCli(
                "requeue-expired", "1",
                "--db", db.toString(),
                "--wallet", wallet,
                "--seed-hex", seedHex,
                "--pub-hex", pubHex,
                "--subwallet-id", "4269",
                "--ton-api-url", "http://127.0.0.1:$port/v2",
            )
            assertEquals(2, cRej, outRej)
            assertTrue(outRej.contains("requeue rejected"))

            // Create two EXPIRED batches in SQLite to test requeue-expired (Requeued & AlreadyConfirmedOnChain) and fail-batch
            SqliteGuardStore(SqliteConfig(db)).use { store ->
                store.initSchema()
                store.enqueue(PayoutRequest("ord-2", dest, 1000L, Asset.Ton), 100L, wallet)
                val b2 = store.allocateAndPackBatch(wallet, 10, 100L, DefaultQueryIdAllocator(), 200L) { q, vu, _ ->
                    SignedBatchMessage(q, vu, "te6ccg==", "h2")
                }!!
                store.markBatchSent(b2.batch.id, 210L)
                store.markBatchExpired(b2.batch.id, "expired", 220L)

                store.enqueue(PayoutRequest("ord-3", dest, 2000L, Asset.Ton), 300L, wallet)
                val b3 = store.allocateAndPackBatch(wallet, 10, 100L, DefaultQueryIdAllocator(), 400L) { q, vu, _ ->
                    SignedBatchMessage(q, vu, "te6ccg==", "h3")
                }!!
                store.markBatchSent(b3.batch.id, 410L)
                store.markBatchExpired(b3.batch.id, "expired", 420L)

                store.enqueue(PayoutRequest("ord-4", dest, 3000L, Asset.Ton), 500L, wallet)
                store.allocateAndPackBatch(wallet, 10, 9999999999L, DefaultQueryIdAllocator(), 600L) { q, vu, _ ->
                    SignedBatchMessage(q, vu, "te6ccg==", "h4")
                }!!
            }

            // requeue-expired #2 with processed? = false -> Requeued
            isProcessed.set(false)
            val (cReq, outReq) = runCli(
                "requeue-expired", "2",
                "--db", db.toString(),
                "--wallet", wallet,
                "--seed-hex", seedHex,
                "--pub-hex", pubHex,
                "--ton-api-url", "http://127.0.0.1:$port/v2",
            )
            assertEquals(0, cReq, outReq)
            assertTrue(outReq.contains("requeued 1 items"))

            // requeue-expired #3 with processed? = true -> AlreadyConfirmedOnChain
            isProcessed.set(true)
            val (cConf, outConf) = runCli(
                "requeue-expired", "3",
                "--db", db.toString(),
                "--wallet", wallet,
                "--seed-hex", seedHex,
                "--pub-hex", pubHex,
                "--ton-api-url", "http://127.0.0.1:$port/v3",
                "--ton-api-version", "v3",
            )
            assertEquals(0, cConf, outConf)
            assertTrue(outConf.contains("already CONFIRMED on-chain"))

            // fail-batch #4
            val (cFail, outFail) = runCli(
                "fail-batch", "4", "--reason", "manual stop test",
                "--db", db.toString(),
                "--wallet", wallet,
                "--seed-hex", seedHex,
                "--pub-hex", pubHex,
                "--ton-api-url", "http://127.0.0.1:$port/v2",
            )
            assertEquals(0, cFail, outFail)
            assertTrue(outFail.contains("batch#4 -> FAILED"))

            // status after cursor initialized
            val (cStat, outStat) = runCli("status", "--db", db.toString(), "--wallet", wallet)
            assertEquals(0, cStat, outStat)
            assertTrue(outStat.contains("cursor: shift=0"))
        } finally {
            server.stop(0)
        }
    }
}
