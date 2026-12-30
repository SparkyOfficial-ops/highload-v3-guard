package io.highloadguard.ton.cell

import io.highloadguard.ton.crypto.Crc
import java.io.ByteArrayOutputStream
import java.util.Base64

object BocSerializer {
    internal val BOC_MAGIC = byteArrayOf(0xB5.toByte(), 0xEE.toByte(), 0x9C.toByte(), 0x72.toByte())

    fun toBoc(root: Cell, hasCrc32: Boolean = true, hasIndex: Boolean = false): ByteArray {
        val ordered = topologicalOrder(root)
        val cellCount = ordered.size
        val indexByHash = HashMap<String, Int>(cellCount * 2)
        ordered.forEachIndexed { idx, c -> indexByHash[c.hashHex()] = idx }

        val refSizeBytes = minBytesFor(cellCount)
        val serializedCells = ordered.map { cell ->
            val out = ByteArrayOutputStream()
            out.write(cell.descriptors())
            out.write(cell.paddedData())
            for (ref in cell.refs) {
                val refIdx = requireNotNull(indexByHash[ref.hashHex()])
                writeUnsignedBe(out, refIdx.toLong(), refSizeBytes)
            }
            out.toByteArray()
        }

        val totalCellsBytes = serializedCells.sumOf { it.size }
        val offsetSizeBytes = minBytesFor(totalCellsBytes)

        val out = ByteArrayOutputStream()
        out.write(BOC_MAGIC)

        var flags = refSizeBytes and 0x07
        if (hasIndex) flags = flags or 0x80
        if (hasCrc32) flags = flags or 0x40
        out.write(flags)
        out.write(offsetSizeBytes)

        writeUnsignedBe(out, cellCount.toLong(), refSizeBytes) // cells
        writeUnsignedBe(out, 1L, refSizeBytes) // roots
        writeUnsignedBe(out, 0L, refSizeBytes) // absent
        writeUnsignedBe(out, totalCellsBytes.toLong(), offsetSizeBytes)
        writeUnsignedBe(out, 0L, refSizeBytes) // root index 0

        if (hasIndex) {
            var running = 0L
            for (bytes in serializedCells) {
                running += bytes.size
                writeUnsignedBe(out, running, offsetSizeBytes)
            }
        }

        for (bytes in serializedCells) {
            out.write(bytes)
        }

        val payload = out.toByteArray()
        if (!hasCrc32) return payload

        val crc = Crc.crc32c(payload)
        val withCrc = ByteArray(payload.size + 4)
        System.arraycopy(payload, 0, withCrc, 0, payload.size)
        // TON BOC CRC32C is little-endian
        withCrc[payload.size] = (crc and 0xFF).toByte()
        withCrc[payload.size + 1] = ((crc ushr 8) and 0xFF).toByte()
        withCrc[payload.size + 2] = ((crc ushr 16) and 0xFF).toByte()
        withCrc[payload.size + 3] = ((crc ushr 24) and 0xFF).toByte()
        return withCrc
    }

    fun toBocBase64(root: Cell, hasCrc32: Boolean = true): String =
        Base64.getEncoder().encodeToString(toBoc(root, hasCrc32 = hasCrc32))

    fun verifyBocBase64(bocBase64: String): Boolean {
        val bytes = try {
            Base64.getDecoder().decode(bocBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (bytes.size < 10) return false
        for (i in 0..3) {
            if (bytes[i] != BOC_MAGIC[i]) return false
        }
        val flags = bytes[4].toInt() and 0xFF
        val hasCrc = (flags and 0x40) != 0
        if (hasCrc && !hasValidCrc32c(bytes)) {
            return false
        }
        return true
    }

    internal fun hasValidCrc32c(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val expected = Crc.crc32c(bytes, 0, bytes.size - 4)
        val actual = (bytes[bytes.size - 4].toInt() and 0xFF) or
            ((bytes[bytes.size - 3].toInt() and 0xFF) shl 8) or
            ((bytes[bytes.size - 2].toInt() and 0xFF) shl 16) or
            ((bytes[bytes.size - 1].toInt() and 0xFF) shl 24)
        return expected == actual
    }

    private fun topologicalOrder(root: Cell): List<Cell> {
        val visited = LinkedHashSet<String>()
        val postOrder = mutableListOf<Cell>()

        fun dfs(cell: Cell) {
            val h = cell.hashHex()
            if (!visited.add(h)) return
            for (ref in cell.refs) {
                dfs(ref)
            }
            postOrder.add(cell)
        }

        dfs(root)
        return postOrder.asReversed()
    }

    private fun minBytesFor(value: Int): Int {
        var bytes = 1
        var v = value
        while (v > 0xFF) {
            v = v ushr 8
            bytes++
        }
        return bytes
    }

    private fun writeUnsignedBe(out: ByteArrayOutputStream, value: Long, byteCount: Int) {
        for (i in (byteCount - 1) downTo 0) {
            out.write(((value ushr (i * 8)) and 0xFF).toInt())
        }
    }
}
