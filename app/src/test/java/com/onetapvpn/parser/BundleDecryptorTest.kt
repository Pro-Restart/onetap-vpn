package com.onetapvpn.parser

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BundleDecryptorTest {
    @Test fun roundTripsBothModes() {
        val source = "tt://synthetic#Пример\n".toByteArray()
        val password = "Пароль🔒".toCharArray()
        val automatic = encrypt(source)
        val protected = encrypt(source, password)
        assertEquals(BundleMode.APP_KEY, BundleDecryptor.mode(automatic))
        assertEquals(BundleMode.PASSWORD, BundleDecryptor.mode(protected))
        assertArrayEquals(source, BundleDecryptor.decrypt(automatic))
        assertArrayEquals(source, BundleDecryptor.decrypt(protected, password))
        assertEquals(SubscriptionError.BUNDLE_PASSWORD_REQUIRED, failure { BundleDecryptor.decrypt(protected) })
        assertEquals(SubscriptionError.BUNDLE_AUTH_FAILED,
            failure { BundleDecryptor.decrypt(protected, "wrong".toCharArray()) })
    }

    @Test fun rejectsTamperingMalformedHeadersAndExcessiveExpansion() {
        val valid = encrypt("tt://synthetic".toByteArray())
        val tampered = valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val wrongVersion = valid.copyOf().apply { this[5] = '2'.code.toByte() }
        val unknownMode = valid.copyOf().apply { this[6] = 2 }
        for (invalid in listOf(tampered, wrongVersion, unknownMode, valid.copyOf(35))) {
            assertEquals(SubscriptionError.BUNDLE_INVALID, failure { BundleDecryptor.decrypt(invalid) })
        }
        val oversized = encrypt(ByteArray(MAX_SUBSCRIPTION_BYTES + 1))
        assertEquals(SubscriptionError.TOO_LARGE, failure { BundleDecryptor.decrypt(oversized) })
    }

    @Test fun opensBundlesGeneratedByPythonAndWebCrypto() {
        // Generated with the two shipped tools using synthetic links.
        val python = "T1RWUE4xAGXg7GRfyeJGRki2605Q20f5NMDLSTKoCmxfarIDJzE6M0B9hQeB2C+Gurgo3S5EiO5u8iLUsEj4CMUSrL8LhIhSQxXj6Axh0QijLyGCJN/iFse4A7eq"
        val browser = "T1RWUE4xAaA/MCaB4gHXfWsW/TiAJEO3XXNdB5G/WSwp/VEiOYzYDX1TukJDxieme0qGbMJYPMxCMyDSODFIopAR3KprM6dMRZXy3STnvDcrw09E+d607mzd6inqGQ=="
        val decoder = Base64.getDecoder()
        assertEquals("tt://synthetic#Python\n", BundleDecryptor.decrypt(decoder.decode(python)).decodeToString())
        assertEquals("tt://synthetic#Browser\n",
            BundleDecryptor.decrypt(decoder.decode(browser), "Пароль🔒".toCharArray()).decodeToString())
    }

    @Test fun importsProtectedBundleAndConfirmsHttpWithoutAskingForPasswordAgain() = runBlocking {
        val password = "synthetic-password".toCharArray()
        val bundle = encrypt("tt://synthetic#Direct\nhttp://example.com/subscription\n".toByteArray(), password)
        val wrongAttempt = "wrong".toCharArray()
        val correctAttempt = password.copyOf()
        val prompts = mutableListOf<Boolean>()
        var consent = false
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            assertTrue(consent)
            assertEquals("example.com", uri.host)
            SubscriptionExchange.Body("tt://synthetic#From URL".toByteArray())
        })
        val report = importer.loadFile(bundle, requestPassword = { retry ->
            prompts += retry
            if (retry) correctAttempt else wrongAttempt
        }, confirmHttp = {
            consent = true
            true
        })
        assertEquals(listOf(false, true), prompts)
        assertEquals(listOf("Direct", "From URL"), report.profiles.map { it.label })
        assertTrue(wrongAttempt.all { it == '\u0000' })
        assertTrue(correctAttempt.all { it == '\u0000' })
    }

    @Test fun extensionRequiresBundleAndPasswordCanBeCancelled() = runBlocking {
        val plain = "tt://synthetic".toByteArray()
        assertEquals(SubscriptionError.BUNDLE_INVALID, failure { SubscriptionImporter().loadFile(plain, bundleFile = true) })
        val protected = encrypt(plain, "synthetic-password".toCharArray())
        assertEquals(SubscriptionError.IMPORT_CANCELLED,
            failure { SubscriptionImporter().loadFile(protected, requestPassword = { null }) })
    }

    @Test fun detectsRemoteBundleWithoutExtensionAndImportsItsSubscriptionLinks() = runBlocking {
        val url = "https://example.com/subscription"
        val bundle = encrypt("tt://synthetic#Bundle\nhttps://example.com/extra".toByteArray(), "sample".toCharArray())
        val password = "sample".toCharArray()
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            SubscriptionExchange.Body(if (uri.toString() == url) bundle else "tt://synthetic#Extra".toByteArray())
        })
        val report = importer.loadFile(" # Comment\n$url\n".toByteArray(), requestPassword = { password })
        assertEquals(url, report.sourceUrl)
        assertEquals(listOf("Bundle", "Extra"), report.profiles.map { it.label })
        assertTrue(password.all { it == '\u0000' })
    }

    private inline fun failure(action: () -> Unit): SubscriptionError {
        try {
            action()
        } catch (failure: SubscriptionFailure) {
            return failure.reason
        }
        error("Expected a subscription failure")
    }
}

internal fun encrypt(source: ByteArray, password: CharArray? = null): ByteArray {
    val salt = ByteArray(16) { it.toByte() }
    val nonce = ByteArray(12) { (it + 16).toByte() }
    val header = "OTVPN1".toByteArray() + byteArrayOf(if (password == null) 0 else 1) + salt + nonce
    val compressed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(source) } }
    val spec = PBEKeySpec(password ?: "OneTapVPN OTVPN1 public bundle key".toCharArray(), salt, 600_000, 256)
    val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.encoded, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(header)
    return header + cipher.doFinal(compressed.toByteArray())
}
