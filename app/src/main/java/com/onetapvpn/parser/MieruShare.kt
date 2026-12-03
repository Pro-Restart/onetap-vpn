package com.onetapvpn.parser

import com.google.protobuf.CodedInputStream
import java.util.Base64

// The standard mieru:// export is base64-encoded ClientConfig protobuf.
// Field numbers match Mieru v3.39.0 pkg/appctl/proto/{clientcfg,base}.proto.
internal object MieruShare {
    val multiplexing = listOf("MULTIPLEXING_DEFAULT", "MULTIPLEXING_OFF", "MULTIPLEXING_LOW",
        "MULTIPLEXING_MIDDLE", "MULTIPLEXING_HIGH")
    val handshakeModes = listOf("HANDSHAKE_DEFAULT", "HANDSHAKE_STANDARD", "HANDSHAKE_NO_WAIT")

    fun decode(link: String): List<Map<String, Any>> {
        val payload = link.substringAfter("://").substringBefore('#')
        return fields(Base64.getDecoder().decode(payload)).messages(1).flatMap(::decodeProfile)
    }

    private fun decodeProfile(profile: Fields): List<Map<String, Any>> {
        val user = profile.messages(2).lastOrNull() ?: return emptyList()
        val username = user.text(1) ?: return emptyList()
        val password = user.text(2) ?: return emptyList()
        val level = profile.messages(5).lastOrNull()?.number(1)?.let(multiplexing::getOrNull)
        val handshake = profile.number(6)?.let(handshakeModes::getOrNull)
        val pattern = profile.bytes(7)?.let { Base64.getEncoder().encodeToString(it) }
        return profile.messages(3).flatMap { server ->
            val host = server.text(2)?.takeIf(String::isNotBlank) ?: server.text(1) ?: return@flatMap emptyList()
            server.messages(3).mapNotNull { binding ->
                val transport = when (binding.number(2)) {
                    1 -> "UDP"
                    2 -> "TCP"
                    else -> return@mapNotNull null
                }
                buildMap {
                    put("type", "mieru")
                    put("server", host)
                    put("transport", transport)
                    put("username", username)
                    put("password", password)
                    binding.text(3)?.takeIf(String::isNotBlank)?.let { put("port-range", it) }
                        ?: binding.number(1)?.let { put("port", it) }
                    level?.let { put("multiplexing", it) }
                    handshake?.let { put("handshake-mode", it) }
                    pattern?.let { put("traffic-pattern", it) }
                }
            }
        }
    }

    private class Fields(private val values: Map<Int, List<Any>>) {
        fun number(field: Int) = values[field]?.lastOrNull() as? Int
        fun bytes(field: Int) = values[field]?.lastOrNull() as? ByteArray
        fun text(field: Int) = bytes(field)?.decodeToString(throwOnInvalidSequence = true)
        fun messages(field: Int) = values[field].orEmpty().filterIsInstance<ByteArray>().map(::fields)
    }

    private fun fields(bytes: ByteArray): Fields {
        val input = CodedInputStream.newInstance(bytes)
        val values = mutableMapOf<Int, MutableList<Any>>()
        while (!input.isAtEnd) {
            val tag = input.readTag()
            val value = when (tag and 7) {
                0 -> input.readUInt64().let { if (it in 0..Int.MAX_VALUE.toLong()) it.toInt() else it }
                2 -> input.readByteArray()
                1, 5 -> { require(input.skipField(tag)); continue }
                else -> error("invalid protobuf wire type")
            }
            values.getOrPut(tag ushr 3) { mutableListOf() }.add(value)
        }
        return Fields(values)
    }
}
