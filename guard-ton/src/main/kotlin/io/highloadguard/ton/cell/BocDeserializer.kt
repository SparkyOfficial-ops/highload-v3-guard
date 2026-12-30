package io.highloadguard.ton.cell

import java.util.Base64

object BocDeserializer {
    private val BOC_MAGIC = byteArrayOf(0xB5.toByte(), 0xEE.toByte(), 0x9C.toByte(), 0x72.toByte())

    fun fromBocBase64(bocBase64: String): Cell {
        val bytes = try {
            Base64.getDecoder().decode(bocBase64.trim())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid base64 BOC: ${e.message}", e)
        }
        return fromBoc(bytes)
    }

    fun fromBoc(bytes: ByteArray): Cell {
        require(bytes.size >= 10) { "BOC too short: ${bytes.size} bytes" }
        for (i in 0..3) {
            require(bytes[i] == BOC_MAGIC[i]) {
                "Invalid BOC magic: expected B5EE9C72"
            }
        }

        val flags = bytes[4].toInt() and 0xFF
        val hasIdx = (flags and 0x80) != 0
        val hasCrc32c = (flags and 0x40) != 0
        val hasCacheBits = (flags and 0x20) != 0
        val reservedFlags = (flags and 0x18)
        require(reservedFlags == 0) { "Unsupported BOC flags: 0x${flags.toString(16)}" }
        require(!hasCacheBits || hasIdx) { "Invalid BOC: has_cache_bits set without has_idx" }

        val refSizeBytes = flags and 0x07
        require(refSizeBytes in 1..4) { "Invalid BOC ref size: $refSizeBytes" }

        val offsetSizeBytes = bytes[5].toInt() and 0xFF
        require(offsetSizeBytes in 1..8) { "Invalid BOC offset size: $offsetSizeBytes" }

        val endOffset = if (hasCrc32c) {
            require(bytes.size >= 14) { "BOC with CRC32C too short: ${bytes.size}" }
            val expected = Crc.crc32c(bytes, 0, bytes.size - 4)
            val actual = (bytes[bytes.size - 4].toInt() and 0xFF) or
                ((bytes[bytes.size - 3].toInt() and 0xFF) shl 8) or
                ((bytes[bytes.size - 2].toInt() and 0xFF) shl 16) or
                ((bytes[bytes.size - 1].toInt() and 0xFF) shl 24)
            require(expected == actual) { "BOC CRC32C checksum mismatch" }
            bytes.size - 4
        } else {
            bytes.size
        }

        val reader = ByteReader(bytes, 6, endOffset)
        val cellCount = reader.readUnsignedBe(refSizeBytes).toInt()
        require(cellCount > 0) { "BOC must contain at least 1 cell" }
        val rootCount = reader.readUnsignedBe(refSizeBytes).toInt()
        require(rootCount >= 1) { "BOC must contain at least 1 root" }
        val absentCount = reader.readUnsignedBe(refSizeBytes).toInt()
        require(absentCount == 0) { "Absent cells in BOC are not supported (absent=$absentCount)" }
        val totalCellsSize = reader.readUnsignedBe(offsetSizeBytes)

        val rootIndices = IntArray(rootCount) {
            val idx = reader.readUnsignedBe(refSizeBytes).toInt()
            require(idx in 0 until cellCount) { "BOC root index out of range: $idx" }
            idx
        }

        if (hasIdx) {
            val indexBytes = cellCount.toLong() * offsetSizeBytes.toLong()
            require(indexBytes <= reader.remaining()) { "BOC index table truncated" }
            reader.skip(indexBytes.toInt())
        }

        require(totalCellsSize <= reader.remaining().toLong()) {
            "BOC cell data truncated: expected $totalCellsSize bytes, have ${reader.remaining()}"
        }

        val cellsEnd = reader.pos + totalCellsSize.toInt()
        val rawCells = ArrayList<RawCell>(cellCount)

        for (cellIdx in 0 until cellCount) {
            require(reader.pos + 2 <= cellsEnd) { "Truncated cell descriptors at cell $cellIdx" }
            val d1 = reader.readByte()
            val d2 = reader.readByte()

            val refsCount = d1 and 0x07
            require(refsCount <= Cell.MAX_REFS) { "Invalid cell refs count $refsCount at cell $cellIdx" }
            val isExotic = (d1 and 0x08) != 0
            require(!isExotic) { "Exotic cells are not supported (cell $cellIdx)" }
            val hasHashes = (d1 and 0x10) != 0
            val levelMask = d1 ushr 5

            if (hasHashes) {
                val hashCount = Integer.bitCount(levelMask) + 1
                val skipBytes = hashCount * (32 + 2)
                require(reader.pos + skipBytes <= cellsEnd) { "Truncated stored hashes at cell $cellIdx" }
                reader.skip(skipBytes)
            }

            val isPadded = (d2 and 1) != 0
            val dataByteLen = (d2 + 1) ushr 1
            require(reader.pos + dataByteLen <= cellsEnd) { "Truncated cell data at cell $cellIdx" }

            val rawData = reader.readBytes(dataByteLen)
            val bitLength: Int
            if (isPadded) {
                require(dataByteLen > 0) { "Invalid padded empty cell at cell $cellIdx" }
                val lastByte = rawData[dataByteLen - 1].toInt() and 0xFF
                require(lastByte != 0) { "Invalid completion tag (0x00) at cell $cellIdx" }
                val trailingZeros = Integer.numberOfTrailingZeros(lastByte)
                bitLength = dataByteLen * 8 - 1 - trailingZeros
                // clear completion tag bit so stored bytes match CellBuilder format
                val mask = (0xFF shl (trailingZeros + 1)) and 0xFF
                rawData[dataByteLen - 1] = (lastByte and mask).toByte()
            } else {
                bitLength = dataByteLen * 8
            }
            require(bitLength <= Cell.MAX_BITS) { "Cell bitLength exceeds max: $bitLength" }

            val refIndices = IntArray(refsCount) {
                require(reader.pos + refSizeBytes <= cellsEnd) { "Truncated cell refs at cell $cellIdx" }
                val refIdx = reader.readUnsignedBe(refSizeBytes).toInt()
                require(refIdx in (cellIdx + 1) until cellCount) {
                    "Invalid ref index $refIdx from cell $cellIdx (must be topological DAG)"
                }
                refIdx
            }

            rawCells.add(RawCell(bitLength, rawData, refIndices))
        }

        val built = arrayOfNulls<Cell>(cellCount)
        for (i in (cellCount - 1) downTo 0) {
            val raw = rawCells[i]
            val refs = raw.refIndices.map { refIdx -> requireNotNull(built[refIdx]) }
            built[i] = Cell(raw.bitLength, raw.data, refs)
        }

        return requireNotNull(built[rootIndices[0]])
    }

    private class RawCell(
        val bitLength: Int,
        val data: ByteArray,
        val refIndices: IntArray,
    )

    private class ByteReader(
        private val bytes: ByteArray,
        var pos: Int,
        private val limit: Int,
    ) {
        fun remaining(): Int = limit - pos

        fun readByte(): Int {
            require(pos < limit) { "Unexpected end of BOC at offset $pos" }
            return bytes[pos++].toInt() and 0xFF
        }

        fun readBytes(count: Int): ByteArray {
            require(pos + count <= limit) { "Unexpected end of BOC reading $count bytes at offset $pos" }
            val out = bytes.copyOfRange(pos, pos + count)
            pos += count
            return out
        }

        fun skip(count: Int) {
            require(pos + count <= limit) { "Unexpected end of BOC skipping $count bytes at offset $pos" }
            pos += count
        }

        fun readUnsignedBe(byteCount: Int): Long {
            require(pos + byteCount <= limit) { "Unexpected end of BOC reading uint($byteCount) at offset $pos" }
            var acc = 0L
            for (i in 0 until byteCount) {
                acc = (acc shl 8) or (bytes[pos++].toInt() and 0xFF).toLong()
            }
            return acc
        }
    }
}
