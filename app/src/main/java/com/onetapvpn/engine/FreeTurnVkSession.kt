package com.onetapvpn.engine

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.onetapvpn.BuildConfig
import com.freeturn.core.mobile.Mobile
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object FreeTurnVkSession {
    class Session(val cookies: String, val userAgent: String, val account: VkAccountProfile? = null)

    private fun directory(context: Context) = context.noBackupFilesDir.resolve("freeturn-vk")
    private fun sessionFile(context: Context) = AtomicFile(directory(context).resolve("verified-session"))
    private fun lockFile(context: Context) = RandomAccessFile(
        context.noBackupFilesDir.resolve("freeturn-vk.lock"), "rw"
    )

    fun parse(input: String, userAgent: String = ""): Session? {
        val value = input.trim()
        if (value.length !in 1..16_384) return null
        if (!value.startsWith('{')) {
            val header = if (value.startsWith("Cookie:", ignoreCase = true)) value.substringAfter(':').trim() else value
            return merge(listOf(header), userAgent)
        }
        val sdk = runCatching { Json.parseToJsonElement(value) }.getOrNull() as? JsonObject ?: return null
        val cookies = (sdk["cookies"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val ua = (sdk["ua"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        return merge(listOf(cookies), userAgent.ifEmpty { ua })
    }

    fun merge(headers: Iterable<String>, userAgent: String): Session? {
        if (userAgent.length > 1024 || userAgent.any(Char::isISOControl)) return null
        val cookies = linkedMapOf<String, String>()
        for (header in headers) {
            if (header.length > 16_384 || header.any(Char::isISOControl)) return null
            for (part in header.split(';')) {
                val pair = part.trim()
                if (pair.isEmpty()) continue
                val name = pair.substringBefore('=')
                if ('=' !in pair || !cookieName.matches(name)) return null
                val value = pair.substringAfter('=')
                if (value.isNotEmpty()) cookies.putIfAbsent(name, value)
            }
        }
        if (sessionCookieNames.none(cookies::containsKey)) return null
        val header = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
        return header.takeIf { it.length <= 16_384 }?.let { Session(it, userAgent) }
    }

    fun available(context: Context) = read(context) != null

    fun read(context: Context): Session? = try {
        sessionFile(context).openRead().bufferedReader().use { reader ->
            decodeRecord(reader)
        }
    } catch (_: Exception) {
        null
    }

    internal fun decodeRecord(reader: java.io.BufferedReader): Session? {
        val userAgent = reader.readLine().orEmpty()
        val session = parse(reader.readLine().orEmpty(), userAgent) ?: return null
        return Session(session.cookies, session.userAgent, reader.readLine()?.let(VkAccountProfile::decode))
    }

    internal fun encodeRecord(session: Session): String =
        "${session.userAgent}\n${session.cookies}\n${session.account?.encode().orEmpty()}"

    private var sdkInitialized = false

    fun save(context: Context, session: Session): Boolean = edit(context) {
        diagnostic("save: initializing SDK state directory")
        val stateDir = sdkDirectory(context)
        Mobile.setLogBuffer(false)
        Mobile.setStateDir(stateDir.absolutePath)
        sdkInitialized = true
        try {
            diagnostic("setVKSession cookieKeys=${diagnosticCookieKeys(session.cookies)}")
            try {
                Mobile.setVKSession(session.cookies, session.userAgent)
            } catch (failure: Exception) {
                val safeMessage = failure.message?.takeIf { it == "vk: empty or invalid cookies" }
                diagnostic("setVKSession failed: ${safeMessage ?: failure.javaClass.simpleName}")
                throw failure
            }
            diagnostic("setVKSession success")
            val hasSession = Mobile.hasVKSession()
            diagnostic("hasVKSession=$hasSession")
            check(hasSession)
            writeVerifiedSession(context, session)
            diagnostic("verified session backup saved")
        } catch (_: Exception) {
            runCatching { Mobile.clearVKSession() }
            runCatching { stateDir.deleteRecursively() }
            error("VK session rejected")
        }
    }

    internal fun diagnosticCookieKeys(header: String): String =
        header.split(';').map { it.substringBefore('=').trim() }.distinct()
            .joinToString(",") { if (it in sessionCookieNames) it else "<other>" }

    private fun diagnostic(message: String) {
        if (BuildConfig.DEBUG) Log.d("VkSessionManager", message)
    }

    private fun writeVerifiedSession(context: Context, session: Session) {
        val file = sessionFile(context)
        val stream = file.startWrite()
        try {
            stream.write(encodeRecord(session).toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (_: Exception) {
            file.failWrite(stream)
            error("VK session write failed")
        }
    }

    // Called only by the worker while it owns the lease.
    fun invalidate(context: Context) {
        sessionFile(context).delete()
    }

    fun clear(context: Context): Boolean = edit(context) {
        if (sdkInitialized) Mobile.clearVKSession()
        check(clearLocalData(directory(context)))
    }

    internal fun clearLocalData(directory: File): Boolean = directory.deleteRecursively()

    private fun edit(context: Context, operation: () -> Unit): Boolean = try {
        lockFile(context).use { file ->
            val lock = file.channel.tryLock()
            if (lock == null) {
                diagnostic("session storage busy")
                false
            } else lock.use {
                operation()
                true
            }
        }
    } catch (failure: Exception) {
        diagnostic("session operation failed: ${failure.javaClass.simpleName}")
        false
    } catch (failure: LinkageError) {
        diagnostic("SDK unavailable: ${failure.javaClass.simpleName}")
        false
    }

    // Retain the lock for the lifetime of the private worker process.
    private var workerLease: Pair<RandomAccessFile, FileLock>? = null

    fun lockWorker(context: Context): File {
        val file = lockFile(context)
        try {
            val lock = file.channel.tryLock() ?: throw FreeTurnFailure(FreeTurnError.AUTH)
            val stateDir = sdkDirectory(context)
            workerLease = file to lock
            return stateDir
        } catch (_: Exception) {
            file.close()
            throw FreeTurnFailure(FreeTurnError.AUTH)
        }
    }

    private fun sdkDirectory(context: Context): File {
        val root = context.noBackupFilesDir.canonicalFile
        val directory = directory(context).canonicalFile
        val sdk = directory.resolve("sdk").canonicalFile
        check(directory.parentFile == root && sdk.parentFile == directory)
        return sdk
    }

    private val sessionCookieNames = setOf("remixsid", "remixnsid", "remixstid", "remixat", "remixrt", "remixlg")
    private val cookieName = Regex("[A-Za-z0-9_.-]+")
}
