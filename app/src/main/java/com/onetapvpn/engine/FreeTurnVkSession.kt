package com.onetapvpn.engine

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock

internal object FreeTurnVkSession {
    class Session(val cookies: String, val userAgent: String)

    private fun directory(context: Context) = context.noBackupFilesDir.resolve("freeturn-vk")
    private fun sessionFile(context: Context) = AtomicFile(directory(context).resolve("session"))
    private fun lockFile(context: Context) = RandomAccessFile(
        context.noBackupFilesDir.resolve("freeturn-vk.lock"), "rw"
    )

    fun parse(input: String, userAgent: String): Session? {
        if (input.length !in 1..16_384 || userAgent.length > 1024 ||
            input.any(Char::isISOControl) || userAgent.any(Char::isISOControl)) return null
        val pairs = input.split(';').map(String::trim).filter(String::isNotEmpty)
        val session = pairs.singleOrNull { it.substringBefore('=') == "remixsid" }
        if (session?.substringAfter('=', "")?.isNotBlank() != true ||
            pairs.any { '=' !in it || !it.substringBefore('=').matches(cookieName) }) return null
        return Session(pairs.joinToString("; "), userAgent)
    }

    fun available(context: Context) = read(context) != null

    fun read(context: Context): Session? = try {
        sessionFile(context).openRead().bufferedReader().use { reader ->
            val userAgent = reader.readLine().orEmpty()
            parse(reader.readLine().orEmpty(), userAgent)
        }
    } catch (_: Exception) {
        null
    }

    fun save(context: Context, session: Session): Boolean = edit(context) {
        check(directory(context).resolve("sdk").deleteRecursively())
        val file = sessionFile(context)
        val stream = file.startWrite()
        try {
            stream.write("${session.userAgent}\n${session.cookies}".toByteArray(Charsets.UTF_8))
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
        check(directory(context).deleteRecursively())
    }

    private fun edit(context: Context, operation: () -> Unit): Boolean = try {
        lockFile(context).use { file ->
            val lock = file.channel.tryLock()
            if (lock == null) false else lock.use { operation(); true }
        }
    } catch (_: Exception) {
        false
    }

    // Retain the lock for the lifetime of the private worker process.
    private var workerLease: Pair<RandomAccessFile, FileLock>? = null

    fun lockWorker(context: Context): File {
        val file = lockFile(context)
        try {
            val lock = file.channel.tryLock() ?: throw FreeTurnFailure(FreeTurnError.AUTH)
            val stateDir = directory(context).resolve("sdk").canonicalFile
            check(stateDir.parentFile == directory(context).absoluteFile)
            workerLease = file to lock
            return stateDir
        } catch (_: Exception) {
            file.close()
            throw FreeTurnFailure(FreeTurnError.AUTH)
        }
    }

    private val cookieName = Regex("[A-Za-z0-9_.-]+")
}
