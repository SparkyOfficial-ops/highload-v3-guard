package io.highloadguard.ton.crypto

import io.highloadguard.ton.TonAddressValidator
import io.highloadguard.ton.cell.Crc
import java.util.Base64

data class TonAddress(
    val workchain: Int,
    val hashPart: ByteArray,
) {
    init {
        require(workchain in -128..127) { "invalid workchain: $workchain" }
        require(hashPart.size == 32) { "address hashPart must be 32 bytes, got ${hashPart.size}" }
    }

    fun toRawString(): String =
        "$workchain:${hashPart.joinToString("") { "%02x".format(it) }}"

    fun toUserFriendly(bounceable: Boolean = true, testOnly: Boolean = false, urlSafe: Boolean = true): String {
        var tag = if (bounceable) 0x11 else 0x51
        if (testOnly) tag = tag or 0x80
        val raw = ByteArray(36)
        raw[0] = tag.toByte()
        raw[1] = workchain.toByte()
        System.arraycopy(hashPart, 0, raw, 2, 32)
        val crc = Crc.crc16Ccitt(raw, 0, 34)
        raw[34] = ((crc ushr 8) and 0xFF).toByte()
        raw[35] = (crc and 0xFF).toByte()
        val encoder = if (urlSafe) Base64.getUrlEncoder() else Base64.getEncoder()
        return encoder.encodeToString(raw)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TonAddress) return false
        return workchain == other.workchain && hashPart.contentEquals(other.hashPart)
    }

    override fun hashCode(): Int = 31 * workchain + hashPart.contentHashCode()

    override fun toString(): String = toUserFriendly()

    companion object : TonAddressValidator {
        override fun isValid(address: String): Boolean = parseOrNull(address) != null

        fun parse(input: String): TonAddress =
            parseOrNull(input) ?: throw IllegalArgumentException("Invalid TON address: $input")

        fun parseOrNull(input: String): TonAddress? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null
            if (':' in trimmed) return parseRaw(trimmed)
            return parseUserFriendly(trimmed)
        }

        private fun parseRaw(raw: String): TonAddress? {
            val parts = raw.split(':')
            if (parts.size != 2) return null
            val wc = parts[0].toIntOrNull() ?: return null
            if (wc !in -128..127) return null
            val hex = parts[1]
            if (hex.length != 64) return null
            val bytes = ByteArray(32)
            for (i in 0 until 32) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return TonAddress(wc, bytes)
        }

        private fun parseUserFriendly(encoded: String): TonAddress? {
            val normalized = encoded.replace('-', '+').replace('_', '/')
            val bytes = try {
                Base64.getDecoder().decode(normalized)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (bytes.size != 36) return null
            val tag = bytes[0].toInt() and 0xFF
            val baseTag = tag and 0x7F
            if (baseTag != 0x11 && baseTag != 0x51) return null

            val expectedCrc = Crc.crc16Ccitt(bytes, 0, 34)
            val actualCrc = ((bytes[34].toInt() and 0xFF) shl 8) or (bytes[35].toInt() and 0xFF)
            if (expectedCrc != actualCrc) return null

            val wc = bytes[1].toInt()
            val hash = bytes.copyOfRange(2, 34)
            return TonAddress(wc, hash)
        }
    }
}
