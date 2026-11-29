package com.onetapvpn.engine

// Logcat receives only fixed diagnoses. Kernel messages can contain arbitrary peer data.
internal fun singboxCoreDiagnostic(message: String): String {
    val text = message.lowercase()
    return when {
        "reality verification failed" in text -> "Reality verification failed"
        "nil keysharekeys" in text || "nil ecdhekey" in text -> "Reality TLS key share unavailable"
        "nil auth_key" in text -> "Reality authentication key unavailable"
        "unrecognized name" in text -> "TLS peer rejected the server name"
        "certificate" in text && ("tls:" in text || "x509:" in text) -> "TLS certificate rejected"
        "first record does not look like a tls handshake" in text -> "Peer did not return a TLS record"
        "connection reset by peer" in text -> "Connection reset by peer"
        "connection refused" in text -> "Connection refused"
        "network is unreachable" in text || "no route to host" in text -> "Network route unavailable"
        "i/o timeout" in text || "deadline exceeded" in text || "timed out" in text -> "Connection timed out"
        "no such host" in text -> "DNS name lookup failed"
        "unexpected eof" in text || text.trimEnd().endsWith(": eof") || text == "eof" -> "Peer closed the connection"
        "handshake" in text -> "Handshake failed"
        "context canceled" in text -> "Connection canceled"
        else -> "Core reported a warning or error (details omitted)"
    }
}
