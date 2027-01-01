package io.highloadguard.cli

import io.highloadguard.allocator.DefaultQueryIdAllocator
import io.highloadguard.model.Asset
import io.highloadguard.model.PayoutRequest
import io.highloadguard.store.sqlite.SqliteConfig
import io.highloadguard.store.sqlite.SqliteGuardStore
import io.highloadguard.ton.SignedBatchMessage
import io.highloadguard.ton.crypto.TonAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path

class GuardCliTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `status, enqueue, list-batches, and inspect-batch work against sqlite db`() {
        val db = tempDir.resolve("cli.db")
        val wallet = TonAddress.parse("0:" + "11".repeat(32)).toUserFriendly()
        val dest = TonAddress.parse("0:" + "22".repeat(32)).toUserFriendly()

        fun runCli(vararg args: String): Pair<Int, String> {
            val baos = ByteArrayOutputStream()
            val ps = PrintStream(baos)
            val code = GuardCli(out = ps, err = ps).run(args.toList().toTypedArray())
            return code to baos.toString()
        }

        val (c1, out1) = runCli(
            "enqueue", "--db", db.toString(),
            "--key", "cli-order-1", "--to", dest, "--amount", "1500000000", "--comment", "hi"
        )
        assertEquals(0, c1, out1)
        assertTrue(out1.contains("created=true"))

        // pack one batch via store to verify inspect-batch & list-batches
        SqliteGuardStore(SqliteConfig(db)).use { store ->
            store.initSchema()
            store.enqueue(PayoutRequest("cli-order-2", dest, 2_000_000_000L, Asset.Ton), 100L)
            store.allocateAndPackBatch(wallet, 10, 9999999999L, DefaultQueryIdAllocator(), 200L) { q, vu, _ ->
                SignedBatchMessage(q, vu, "te6ccg==", "h")
            }
        }

        val (c2, out2) = runCli("status", "--db", db.toString(), "--wallet", wallet)
        assertEquals(0, c2, out2)
        assertTrue(out2.contains("in_batch=2"))
        assertTrue(out2.contains("packed=1"))

        val (c3, out3) = runCli("list-batches", "--db", db.toString())
        assertEquals(0, c3, out3)
        assertTrue(out3.contains("#1 state=PACKED"))

        val (c4, out4) = runCli("inspect-batch", "1", "--db", db.toString(), "--raw-boc")
        assertEquals(0, c4, out4)
        assertTrue(out4.contains("cli-order-1"))
        assertTrue(out4.contains("cli-order-2"))
        assertTrue(out4.contains("boc_base64:   te6ccg=="))

        val (c5, out5) = runCli("status", "--db", db.toString(), "--wallet", wallet, "--json")
        assertEquals(0, c5, out5)
        assertTrue(out5.contains("\"in_batch\":2"))

        val (c6, out6) = runCli("list-items", "--db", db.toString(), "--status", "IN_BATCH")
        assertEquals(0, c6, out6)
        assertTrue(out6.contains("cli-order-1"))

        val (c7, out7) = runCli(
            "enqueue", "--db", db.toString(),
            "--key", "bad-jetton-1", "--to", dest, "--amount", "1000", "--jetton", "not-a-valid-address"
        )
        assertEquals(1, c7, out7)
        assertTrue(out7.contains("Invalid jetton master TON address"))

        // flag before positional argument
        val (c8, out8) = runCli("inspect-batch", "--raw-boc", "1", "--db", db.toString())
        assertEquals(0, c8, out8)
        assertTrue(out8.contains("boc_base64:   te6ccg=="))

        // help documents --wait-timeout-sec so it does not collide with --timeout-sec
        val (c9, out9) = runCli("help")
        assertEquals(0, c9, out9)
        assertTrue(out9.contains("drain [--wait-timeout-sec N]"))
    }
}
