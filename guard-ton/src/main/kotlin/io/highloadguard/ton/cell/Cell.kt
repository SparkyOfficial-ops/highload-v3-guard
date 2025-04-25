package io.highloadguard.ton.cell

import io.highloadguard.ton.crypto.TonAddress
import java.math.BigInteger
import java.security.MessageDigest

class Cell(
    val bitLength: Int,
    private val data: ByteArray,
    val refs: List<Cell> = emptyList(),
) {
    init {
        require(bitLength in 0..MAX_BITS) { "cell bitLength out of range: $bitLength" }
        require(refs.size <= MAX_REFS) { "cell cannot have more than $MAX_REFS refs" }
    }

    val maxDepth: Int by lazy {
        if (refs.isEmpty()) 0 else refs.maxOf { it.maxDepth } + 1
    }

    fun rawBytes(): ByteArray = data.copyOf()

    fun descriptors(): ByteArray {
        val d1 = refs.size and 0xFF
        val d2 = ((bitLength / 8) + ((bitLength + 7) / 8)) and 0xFF
        return byteArrayOf(d1.toByte(), d2.toByte())
    }

    fun paddedData(): ByteArray {
        val byteLen = (bitLength + 7) / 8
        val out = ByteArray(byteLen)
        if (byteLen > 0) {
            System.arraycopy(data, 0, out, 0, minOf(data.size, byteLen))
        }
        val rem = bitLength % 8
        if (rem != 0) {
            val mask = (0xFF shl (8 - rem)) and 0xFF
            val tag = 1 shl (7 - rem)
            out[byteLen - 1] = ((out[byteLen - 1].toInt() and mask) or tag).toByte()
        }
        return out
    }

    fun hash(): ByteArray = cachedHash.copyOf()

    private val cachedHash: ByteArray by lazy {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(descriptors())
        md.update(paddedData())
        for (ref in refs) {
            val depth = ref.maxDepth
            md.update(((depth ushr 8) and 0xFF).toByte())
            md.update((depth and 0xFF).toByte())
        }
        for (ref in refs) {
            md.update(ref.cachedHash)
        }
        md.digest()
    }

    fun hashHex(): String = cachedHash.joinToString("") { "%02x".format(it) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Cell) return false
        return cachedHash.contentEquals(other.cachedHash)
    }

    override fun hashCode(): Int = cachedHash.contentHashCode()

    companion object {
        const val MAX_BITS = 1023
        const val MAX_REFS = 4
        val EMPTY = Cell(0, ByteArray(0), emptyList())
    }
}

class CellBuilder {
    private val buf = ByteArray((Cell.MAX_BITS + 7) / 8)
    private var bitLen = 0
    private val refs = mutableListOf<Cell>()

    val bitsUsed: Int get() = bitLen
    val remainingBits: Int get() = Cell.MAX_BITS - bitLen
    val refsCount: Int get() = refs.size

    fun storeBit(bit: Boolean): CellBuilder = apply {
        require(bitLen + 1 <= Cell.MAX_BITS) { "cell bit overflow" }
        if (bit) {
            val byteIdx = bitLen / 8
            val bitOffset = 7 - (bitLen % 8)
            buf[byteIdx] = (buf[byteIdx].toInt() or (1 shl bitOffset)).toByte()
        }
        bitLen++
    }

    fun storeUInt(value: Long, bits: Int): CellBuilder = apply {
        require(bits in 0..64) { "uint bits out of range: $bits" }
        require(value >= 0L || bits == 64) { "uint value must be >= 0: $value" }
        require(bitLen + bits <= Cell.MAX_BITS) { "cell bit overflow" }
        for (i in (bits - 1) downTo 0) {
            storeBit(((value ushr i) and 1L) != 0L)
        }
    }

    fun storeInt(value: Long, bits: Int): CellBuilder = apply {
        require(bits in 1..64) { "int bits out of range: $bits" }
        require(bitLen + bits <= Cell.MAX_BITS) { "cell bit overflow" }
        for (i in (bits - 1) downTo 0) {
            storeBit(((value ushr i) and 1L) != 0L)
        }
    }

    fun storeBytes(bytes: ByteArray): CellBuilder = apply {
        require(bitLen + bytes.size * 8 <= Cell.MAX_BITS) { "cell bit overflow" }
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            for (i in 7 downTo 0) {
                storeBit(((v ushr i) and 1) != 0)
            }
        }
    }

    fun storeCoins(amountNano: Long): CellBuilder = apply {
        require(amountNano >= 0L) { "coins must be >= 0: $amountNano" }
        storeCoins(BigInteger.valueOf(amountNano))
    }

    fun storeCoins(amount: BigInteger): CellBuilder = apply {
        require(amount >= BigInteger.ZERO) { "coins must be >= 0" }
        if (amount == BigInteger.ZERO) {
            storeUInt(0L, 4)
            return@apply
        }
        val raw = amount.toByteArray()
        val trimmed = if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
        require(trimmed.size <= 15) { "coins value exceeds 120-bit VarUInteger 16" }
        storeUInt(trimmed.size.toLong(), 4)
        storeBytes(trimmed)
    }

    fun storeAddressNone(): CellBuilder = apply {
        storeUInt(0L, 2) // addr_none$00
    }

    fun storeAddress(address: TonAddress?): CellBuilder = apply {
        if (address == null) {
            storeAddressNone()
            return@apply
        }
        // addr_std$10 anycast:0 workchain:int8 hash:bits256
        storeUInt(2L, 2)
        storeBit(false)
        storeInt(address.workchain.toLong(), 8)
        storeBytes(address.hashPart)
    }

    fun storeRef(cell: Cell): CellBuilder = apply {
        require(refs.size < Cell.MAX_REFS) { "cell ref overflow (max ${Cell.MAX_REFS})" }
        refs.add(cell)
    }

    fun storeMaybeRef(cell: Cell?): CellBuilder = apply {
        if (cell == null) {
            storeBit(false)
        } else {
            storeBit(true)
            storeRef(cell)
        }
    }

    fun build(): Cell {
        val byteLen = (bitLen + 7) / 8
        return Cell(bitLen, buf.copyOf(byteLen), refs.toList())
    }
}
