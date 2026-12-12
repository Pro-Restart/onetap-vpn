package com.onetapvpn.parser

import java.net.URLEncoder
import org.junit.Assert.*
import org.junit.Test

class ExternalImportTest {
    @Test fun parsesHttpsGatewayAndRejectsLookalikeRoutes() {
        val link = "https://example.com/config.otvpn?token=a%2Bb&hint=x+y"
        val query = "?url=" + URLEncoder.encode(link, "UTF-8")
        val route = "https://bridge.geniigg.ru:8642/api_v3/keygen/open.html"
        assertEquals(ExternalImport.Subscription(link), parseExternalImport(route + query))
        assertEquals(ExternalImport.Subscription(link), parseExternalImport(route.replace(":8642", "") + query))
        assertEquals(ExternalImport.Subscription(link), parseExternalImport(route.replace(":8642", ":443") + query))
        for (wrong in listOf(route.replace(":8642", ":65536"), route.replace("bridge.geniigg.ru", "example.com"),
            route + "/other", route.replace("https://", "https://user@"))) {
            assertNull(parseExternalImport(wrong + query))
        }
        assertNull(parseExternalImport(route + query + "&url=duplicate"))
    }

    @Test fun parsesBothSchemesAndDecodesTheSubscriptionOnce() {
        val link = "https://example.com/sub/demo.otvpn?key=a%2Bb&hint=x+y"
        val encoded = URLEncoder.encode(link, "UTF-8")
        for (scheme in listOf("kyssnet", "otvpn")) {
            assertEquals(ExternalImport.Subscription(link), parseExternalImport("$scheme://import?url=$encoded"))
        }
        assertEquals(ExternalImport.Subscription(link), parseExternalImport(link))
    }

    @Test fun rejectsAmbiguousAndUnsafeTargets() {
        val bad = listOf(
            "kyssnet://other?url=https%3A%2F%2Fexample.com",
            "kyssnet://import?url=https%3A%2F%2Fexample.com&url=https%3A%2F%2Fexample.net",
            "otvpn://import?url=file%3A%2F%2F%2Ftmp%2Fsample.otvpn",
            "kyssnet://import?url=https%3A%2F%2Falice%40example.com",
            "kyssnet://import?url=https%3A%2F%2Fexample.com#fragment",
            "https://example.com/path?file=sample.otvpn",
            "file://example.com/sample.otvpn",
            "kyssnet://import/other?url=https%3A%2F%2Fexample.com"
        )
        bad.forEach { assertNull(it, parseExternalImport(it)) }
    }

    @Test fun classifiesBundleUrisIncludingOpaqueProviderPaths() {
        assertEquals(ExternalImport.Bundle, parseExternalImport("content://example.provider/document/123"))
        assertEquals(ExternalImport.Bundle, parseExternalImport("file:///storage/emulated/0/Download/sample.OTVPN"))
        assertNull(parseExternalImport("file:///storage/emulated/0/Download/sample.txt"))
    }
}
