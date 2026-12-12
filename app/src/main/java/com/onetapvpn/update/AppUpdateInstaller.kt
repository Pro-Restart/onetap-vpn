package com.onetapvpn.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.onetapvpn.BuildConfig
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class UpdateFileProvider : FileProvider()

internal data class ApkProgress(val bytes: Long, val total: Long) {
    val percent: Int get() = (100L * bytes / total).toInt()
}

internal class AppUpdateInstaller(private val context: Context) {
    private val directory get() = File(context.cacheDir, "updates")
    private val downloaded get() = File(directory, "OneTapVPN-update.apk")

    suspend fun download(asset: ReleaseApk, progress: (ApkProgress) -> Unit) {
        directory.mkdirs()
        val pending = File.createTempFile("update-", ".apk", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val connection = connectToAsset(asset.url)
            try {
                var bytes = 0L
                var percent = 0
                progress(ApkProgress(bytes, asset.size))
                connection.inputStream.use { input ->
                    pending.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            bytes += count
                            if (bytes > asset.size) throw IOException("APK exceeds expected size")
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            val next = ApkProgress(bytes, asset.size)
                            if (next.percent != percent) {
                                percent = next.percent
                                progress(next)
                            }
                        }
                    }
                }
                if (bytes != asset.size) throw IOException("Partial APK")
            } finally {
                connection.disconnect()
            }
            if (asset.sha256 != null && digest.digest().joinToString("") { "%02x".format(it) } != asset.sha256) {
                throw IOException("APK checksum mismatch")
            }
            validatePackage(pending)
            currentCoroutineContext().ensureActive()
            android.system.Os.rename(pending.path, downloaded.path)
        } finally {
            pending.delete()
        }
    }

    fun intent(): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", downloaded)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun isReady(): Boolean = downloaded.isFile

    private fun validatePackage(file: File) {
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val info = manager.getPackageArchiveInfo(file.path, flags) ?: throw IOException("Invalid APK")
        if (info.packageName != context.packageName || versionCode(info) <= BuildConfig.VERSION_CODE)
            throw IOException("APK does not update this app")
        @Suppress("DEPRECATION")
        val installed = manager.getPackageInfo(context.packageName, flags)
        if (!matchesSigningIdentity(installed, info)) throw IOException("APK signing certificate mismatch")
    }

    @Suppress("DEPRECATION")
    private fun matchesSigningIdentity(installed: PackageInfo, candidate: PackageInfo): Boolean {
        if (Build.VERSION.SDK_INT < 28) {
            val expected = installed.signatures.orEmpty().toSet()
            return expected.isNotEmpty() && expected == candidate.signatures.orEmpty().toSet()
        }
        val expected = installed.signingInfo?.apkContentsSigners.orEmpty().toSet()
        val signing = candidate.signingInfo ?: return false
        if (expected.isEmpty()) return false
        if (expected == signing.apkContentsSigners.orEmpty().toSet()) return true
        return expected.size == 1 && !signing.hasMultipleSigners() &&
            expected.single() in signing.signingCertificateHistory.orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private fun connectToAsset(initial: URI): HttpsURLConnection {
        var uri = initial
        repeat(5) {
            if (uri.scheme != "https" || uri.rawAuthority !in allowedHosts || uri.rawFragment != null)
                throw IOException("Unexpected APK download host")
            val connection = uri.toURL().openConnection() as HttpsURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            var keep = false
            try {
                when (connection.responseCode) {
                    200 -> {
                        keep = true
                        return connection
                    }
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: throw IOException("Missing download redirect")
                        uri = uri.resolve(location)
                    }
                    else -> throw IOException("APK unavailable")
                }
            } finally {
                if (!keep) connection.disconnect()
            }
        }
        throw IOException("Too many download redirects")
    }

    private companion object {
        val allowedHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}
