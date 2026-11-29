package com.onetapvpn.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class SingboxCoreDiagnosticsTest {
    @Test fun knownFailureKeepsItsReasonWithoutEchoingAddressesOrCredentials() {
        assertEquals(
            "Reality verification failed",
            singboxCoreDiagnostic(
                "connection to [2001:db8::1]:443 via example.com: reality verification failed, token=synthetic"
            )
        )
        assertEquals(
            "Connection reset by peer",
            singboxCoreDiagnostic("read tcp 192.0.2.10:443: connection reset by peer")
        )
    }

    @Test fun unrecognizedMessagesAreReplacedAsAWhole() {
        assertEquals(
            "Core reported a warning or error (details omitted)",
            singboxCoreDiagnostic("uuid=00000000-0000-4000-8000-000000000001 password=synthetic\nexample.net")
        )
    }
}
