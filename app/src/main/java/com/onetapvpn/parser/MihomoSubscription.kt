package com.onetapvpn.parser

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal object MihomoSubscription {
    fun download(value: String): String {
        var next = URI(value.trim())
        val deadline = System.nanoTime() + 20_000_000_000L
        repeat(4) {
            require(System.nanoTime() < deadline)
            require(next.scheme.equals("https", ignoreCase = true) && next.host != null && next.userInfo == null)
            val connection = next.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.useCaches = false
                connection.setRequestProperty("Accept", "application/yaml, text/yaml, text/plain")
                when (connection.responseCode) {
                    200 -> {
                        require(connection.contentLengthLong <= MihomoProfiles.MAX_INPUT_BYTES)
                        return connection.inputStream.use { readText(it, deadline) }
                    }
                    301, 302, 303, 307, 308 ->
                        next = next.resolve(requireNotNull(connection.getHeaderField("Location")))
                    else -> error("subscription request failed")
                }
            } finally {
                connection.disconnect()
            }
        }
        error("too many redirects")
    }

    fun readText(input: InputStream): String = readText(input, Long.MAX_VALUE)

    private fun readText(input: InputStream, deadline: Long): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            require(System.nanoTime() < deadline)
            val read = input.read(buffer)
            if (read == -1) break
            require(output.size() + read <= MihomoProfiles.MAX_INPUT_BYTES)
            output.write(buffer, 0, read)
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    }
}
