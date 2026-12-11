package com.onetapvpn.parser

import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal enum class BundleMode { APP_KEY, PASSWORD }

internal object BundleDecryptor {
    private val magic = "OTVPN1".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val ITERATIONS = 600_000
    private const val APP_KEY = "OneTapVPN OTVPN1 public bundle key"
    const val MAX_PASSWORD_LENGTH = 256
    private val headerSize = magic.size + 1 + SALT_BYTES + NONCE_BYTES

    fun recognizes(bytes: ByteArray): Boolean =
        bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

    fun mode(bytes: ByteArray): BundleMode {
        if (bytes.size > MAX_SUBSCRIPTION_BYTES) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
        if (!recognizes(bytes) || bytes.size <= headerSize + TAG_BITS / 8) invalid()
        return when (bytes[magic.size].toInt()) {
            0 -> BundleMode.APP_KEY
            1 -> BundleMode.PASSWORD
            else -> invalid()
        }
    }

    fun decrypt(bytes: ByteArray, password: CharArray? = null): ByteArray {
        val mode = mode(bytes)
        val passphrase = when (mode) {
            BundleMode.APP_KEY -> APP_KEY.toCharArray()
            BundleMode.PASSWORD -> password?.takeIf { it.size in 1..MAX_PASSWORD_LENGTH }
                ?: throw SubscriptionFailure(SubscriptionError.BUNDLE_PASSWORD_REQUIRED)
        }
        val saltStart = magic.size + 1
        val nonceStart = saltStart + SALT_BYTES
        val spec = PBEKeySpec(passphrase, bytes.copyOfRange(saltStart, nonceStart), ITERATIONS, 256)
        if (mode == BundleMode.APP_KEY) passphrase.fill('\u0000')
        val compressed = try {
            val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                    GCMParameterSpec(TAG_BITS, bytes, nonceStart, NONCE_BYTES))
                cipher.updateAAD(bytes, 0, headerSize)
                cipher.doFinal(bytes, headerSize, bytes.size - headerSize)
            } finally {
                key.fill(0)
            }
        } catch (_: GeneralSecurityException) {
            val error = if (mode == BundleMode.PASSWORD) SubscriptionError.BUNDLE_AUTH_FAILED
                else SubscriptionError.BUNDLE_INVALID
            throw SubscriptionFailure(error)
        } finally {
            spec.clearPassword()
        }
        return try {
            compressed.inputStream().use { readSubscriptionBody(it, "gzip") }
        } catch (_: IOException) {
            invalid()
        } finally {
            compressed.fill(0)
        }
    }

    private fun invalid(): Nothing = throw SubscriptionFailure(SubscriptionError.BUNDLE_INVALID)
}
