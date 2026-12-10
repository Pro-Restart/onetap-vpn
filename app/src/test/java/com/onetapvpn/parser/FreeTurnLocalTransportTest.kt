package com.onetapvpn.parser

import java.net.InetAddress
import java.net.ServerSocket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import org.junit.Assert.*
import org.junit.Test

class FreeTurnLocalTransportTest {
    @Test fun normalizesUnspecifiedAddressesAndRejectsExternalAddresses() {
        for (host in listOf("", "0.0.0.0", "::", "127.0.0.1")) {
            assertEquals("127.0.0.1:0", FreeTurnLocalTransport.loopbackAddress(host, 0))
            assertEquals("127.0.0.1:1024", FreeTurnLocalTransport.loopbackAddress(host, 1024))
        }
        for (host in listOf("192.0.2.10", "proxy.example.invalid", "2001:db8::1")) {
            assertNull(FreeTurnLocalTransport.loopbackAddress(host, 10000))
        }
        assertNull(FreeTurnLocalTransport.loopbackAddress("127.0.0.1", 1023))
        assertNull(FreeTurnLocalTransport.loopbackAddress("127.0.0.1", 65536))
    }

    @Test fun nativeBoundaryRejectsWildcardMissingAndExternalProxyAddresses() {
        for (address in listOf("0.0.0.0:0", "[::]:0", ":0", "192.0.2.10:1080", "127.0.0.1:9000")) {
            assertFalse(safe(address))
        }
        assertTrue(safe("127.0.0.1:0"))
        assertFalse(safe("127.0.0.1:0", proxyMode = "tcp"))
        assertFalse(FreeTurnLocalTransport.isSafeTunnel("""{"provider":"direct","tunnel":{"mode":"wg"}}""", false))
    }

    @Test fun kernelAllocatesUnprivilegedLoopbackPortsWhileOtherSocketsAreBound() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { first ->
            ServerSocket(0, 1, loopback).use { second ->
                assertTrue(second.localPort in 1024..65535)
                assertEquals(loopback, second.inetAddress)
                assertNotEquals(first.localPort, second.localPort)
            }
        }
        DatagramSocket(InetSocketAddress(loopback, 0)).use { first ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { second ->
                assertTrue(second.localPort in 1024..65535)
                assertEquals(loopback, second.localAddress)
                assertNotEquals(first.localPort, second.localPort)
            }
        }
    }

    private fun safe(address: String, proxyMode: String = "udp") = FreeTurnLocalTransport.isSafeTunnel(
        """{"provider":"direct","proxy":{"mode":"$proxyMode","listen":"$address"},"tunnel":{"mode":"wg"}}""", false
    )
}
