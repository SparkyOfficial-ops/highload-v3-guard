package io.highloadguard.ton.crypto

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

class Ed25519KeyPair(
    private val privateKey: PrivateKey,
    val publicKey: PublicKey,
) {
    fun seedBytes(): ByteArray {
        val encoded = privateKey.encoded
        // PKCS#8 Ed25519 PrivateKeyInfo ends with the 32 raw seed bytes
        return encoded.copyOfRange(encoded.size - 32, encoded.size)
    }

    fun publicKeyBytes(): ByteArray {
        val encoded = publicKey.encoded
        // X.509 Ed25519 SubjectPublicKeyInfo ends with the 32 raw public key bytes
        return encoded.copyOfRange(encoded.size - 32, encoded.size)
    }

    fun sign(message: ByteArray): ByteArray {
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(privateKey)
        sig.update(message)
        return sig.sign()
    }

    fun verify(message: ByteArray, signature: ByteArray): Boolean {
        val sig = Signature.getInstance("Ed25519")
        sig.initVerify(publicKey)
        sig.update(message)
        return sig.verify(signature)
    }

    companion object {
        private val PKCS8_PREFIX = byteArrayOf(
            0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06,
            0x03, 0x2B, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
        )
        private val X509_PREFIX = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65,
            0x70, 0x03, 0x21, 0x00,
        )

        fun generate(): Ed25519KeyPair {
            val kpg = KeyPairGenerator.getInstance("Ed25519")
            val kp: KeyPair = kpg.generateKeyPair()
            return Ed25519KeyPair(kp.private, kp.public)
        }

        fun fromRawSeedAndPublic(seed32: ByteArray, public32: ByteArray): Ed25519KeyPair {
            require(seed32.size == 32) { "Ed25519 seed must be 32 bytes" }
            require(public32.size == 32) { "Ed25519 public key must be 32 bytes" }
            val kf = KeyFactory.getInstance("Ed25519")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(PKCS8_PREFIX + seed32))
            val pub = kf.generatePublic(X509EncodedKeySpec(X509_PREFIX + public32))
            val pair = Ed25519KeyPair(priv, pub)
            val probe = KEY_CHECK_PROBE
            require(pair.verify(probe, pair.sign(probe))) {
                "Ed25519 private seed and public key do not match"
            }
            return pair
        }

        private val KEY_CHECK_PROBE = "highload-v3-guard-ed25519-check".toByteArray()

        fun fromHex(seedHex: String, publicHex: String): Ed25519KeyPair =
            fromRawSeedAndPublic(decodeHex(seedHex), decodeHex(publicHex))

        private fun decodeHex(hex: String): ByteArray {
            val clean = hex.trim().removePrefix("0x")
            require(clean.length % 2 == 0) { "odd hex string length" }
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
