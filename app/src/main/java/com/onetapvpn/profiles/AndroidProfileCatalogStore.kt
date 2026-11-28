package com.onetapvpn.profiles

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.core.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException

internal class AndroidProfileCatalogStore(private val context: Context) : ProfileCatalogStore {
    override suspend fun load(): CatalogResult<ProfileCatalog?> = access { base ->
        val source = try {
            AtomicFile(base).openRead()
        } catch (missing: FileNotFoundException) {
            if (exists(base) || exists(backup(base)) || exists(temporary(base))) throw missing
            return@access CatalogResult.Success(null)
        }
        source.use { stream ->
            val size = stream.channel.size()
            if (size > MAX_FILE_BYTES) return@access CatalogResult.Failure(CatalogError.TOO_LARGE)
            if (size < HEADER_BYTES + TAG_BYTES) return@access invalidSnapshot()

            val input = DataInputStream(stream)
            val header = ByteArray(HEADER_BYTES).also { input.readFully(it) }
            if (!header.startsWith(MAGIC)) return@access invalidSnapshot()
            if (header[MAGIC.size] != FORMAT_VERSION) {
                return@access CatalogResult.Failure(CatalogError.UNSUPPORTED_VERSION)
            }
            val encrypted = ByteArray(size.toInt() - HEADER_BYTES).also { input.readFully(it) }
            if (input.read() != -1) return@access invalidSnapshot()

            val key = openKeyStore().getKey(KEY_ALIAS, null) as? SecretKey
                ?: return@access CatalogResult.Failure(CatalogError.STORAGE_UNAVAILABLE)
            val iv = header.copyOfRange(MAGIC.size + 1, HEADER_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, iv))
                updateAAD(header)
            }
            val plaintext = cipher.doFinal(encrypted)
            try {
                ProfileCatalogCodec.decode(plaintext.decodeToString(throwOnInvalidSequence = true))
            } finally {
                plaintext.fill(0)
            }
        }
    }

    override suspend fun save(catalog: ProfileCatalog): CatalogResult<Unit> = access { base ->
        val plaintext = ProfileCatalogCodec.encode(catalog).encodeToByteArray()
        try {
            if (plaintext.size > MAX_FILE_BYTES - HEADER_BYTES - TAG_BYTES) {
                return@access CatalogResult.Failure(CatalogError.TOO_LARGE)
            }
            val cipher = encryptionCipher(canReplaceKey = !exists(base) && !exists(backup(base)))
            val iv = cipher.iv
            check(iv.size == IV_BYTES)
            val header = MAGIC + byteArrayOf(FORMAT_VERSION) + iv
            cipher.updateAAD(header)
            writeSnapshot(base, header, cipher.doFinal(plaintext))
            CatalogResult.Success(Unit)
        } finally {
            plaintext.fill(0)
        }
    }

    override suspend fun clear(): CatalogResult<Unit> = access { base ->
        val files = listOf(temporary(base), backup(base), base)
        files.forEach { Files.deleteIfExists(it.toPath()) }
        if (files.any(::exists)) throw IOException()
        CatalogResult.Success(Unit)
    }

    private fun writeSnapshot(base: File, header: ByteArray, encrypted: ByteArray) {
        val file = AtomicFile(base)
        val stream = file.startWrite()
        try {
            stream.write(header)
            stream.write(encrypted)
            // AtomicFile can log sync failures without reporting them to the caller.
            stream.fd.sync()
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        file.finishWrite(stream)

        // A failed rename can leave the staging file alongside the last committed snapshot.
        if (exists(temporary(base)) || exists(backup(base))) throw IOException()
        FileInputStream(base).use { committed ->
            val committedHeader = ByteArray(header.size)
            if (committed.channel.size() != (header.size + encrypted.size).toLong()) throw IOException()
            DataInputStream(committed).readFully(committedHeader)
            if (!committedHeader.contentEquals(header)) throw IOException()
        }
    }

    private fun encryptionCipher(canReplaceKey: Boolean): Cipher {
        val keyStore = openKeyStore()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            val existing = keyStore.getKey(KEY_ALIAS, null)
            val key = when {
                existing is SecretKey -> existing
                existing == null && canReplaceKey -> generateKey()
                else -> throw UnrecoverableKeyException()
            }
            cipher.init(Cipher.ENCRYPT_MODE, key)
        } catch (failure: KeyPermanentlyInvalidatedException) {
            if (!canReplaceKey) throw failure
            keyStore.deleteEntry(KEY_ALIAS)
            cipher.init(Cipher.ENCRYPT_MODE, generateKey())
        } catch (failure: UnrecoverableKeyException) {
            if (!canReplaceKey) throw failure
            keyStore.deleteEntry(KEY_ALIAS)
            cipher.init(Cipher.ENCRYPT_MODE, generateKey())
        }
        return cipher
    }

    private fun openKeyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun generateKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        .apply {
            init(KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()

    private fun <T> access(operation: (File) -> CatalogResult<T>): CatalogResult<T> = synchronized(lock) {
        try {
            val directory = requireNotNull(context.noBackupFilesDir)
            check(directory.isDirectory)
            operation(File(directory, "imported-profiles.enc"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: AEADBadTagException) {
            invalidSnapshot()
        } catch (_: Exception) {
            CatalogResult.Failure(CatalogError.STORAGE_UNAVAILABLE)
        }
    }

    private fun exists(file: File): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    private fun invalidSnapshot() = CatalogResult.Failure(CatalogError.INVALID_SNAPSHOT)

    private fun ByteArray.startsWith(prefix: ByteArray) = prefix.indices.all { this[it] == prefix[it] }

    private fun temporary(base: File) = File(base.path + ".new")
    private fun backup(base: File) = File(base.path + ".bak")

    private companion object {
        private val lock = Any()
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "onetapvpn.imported-profiles"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private val MAGIC = byteArrayOf(0x4f, 0x54, 0x50)
        private const val FORMAT_VERSION: Byte = 1
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        private const val HEADER_BYTES = 3 + 1 + IV_BYTES
        // The 1 MiB import can expand with JSON escaping and metadata on short, repeated links.
        private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    }
}
