package io.highloadguard.ton.cell

import io.highloadguard.ton.crypto.TonAddress
import java.math.BigInteger

class CellSlice(private val cell: Cell) {
    private val bytes = cell.rawBytes()
    private var bitPos = 0
    private var refPos = 0

    val remainingBits: Int get() = cell.bitLength - bitPos
    val remainingRefs: Int get() = cell.refs.size - refPos

    fun loadBit(): Boolean {
        require(bitPos < cell.bitLength) { "cell slice underflow" }
        val byteIdx = bitPos / 8
        val shift = 7 - (bitPos % 8)
        bitPos++
        return ((bytes[byteIdx].toInt() ushr shift) and 1) != 0
    }

    fun loadUInt(bits: Int): Long {
        require(bits in 0..64) { "uint bits out of range: $bits" }
        var acc = 0L
        repeat(bits) {
            acc = (acc shl 1) or (if (loadBit()) 1L else 0L)
        }
        return acc
    }

    fun loadInt(bits: Int): Long {
        val raw = loadUInt(bits)
        if (bits == 64) return raw
        val signBit = 1L shl (bits - 1)
        return if ((raw and signBit) != 0L) raw - (1L shl bits) else raw
    }

    fun loadBytes(count: Int): ByteArray {
        val out = ByteArray(count)
        for (i in 0 until count) {
            out[i] = loadUInt(8).toByte()
        }
        return out
    }

    fun loadCoins(): BigInteger {
        val byteLen = loadUInt(4).toInt()
        if (byteLen == 0) return BigInteger.ZERO
        return BigInteger(1, loadBytes(byteLen))
    }

    fun loadAddress(): TonAddress? {
        val tag = loadUInt(2).toInt()
        return when (tag) {
            0 -> null
            2 -> {
                val hasAnycast = loadBit()
                require(!hasAnycast) { "anycast addresses are not supported" }
                val wc = loadInt(8).toInt()
                val hash = loadBytes(32)
                TonAddress(wc, hash)
            }
            else -> error("Unsupported address tag: $tag")
        }
    }

    fun loadRef(): Cell {
        require(refPos < cell.refs.size) { "no more refs in slice" }
        return cell.refs[refPos++]
    }
}
