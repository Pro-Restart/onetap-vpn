package com.onetapvpn.engine

import com.onetapvpn.singbox.go.Seq
import com.onetapvpn.singbox.libbox.CommandServer
import com.onetapvpn.singbox.libbox.CommandServerHandler
import com.onetapvpn.singbox.libbox.Libbox
import com.onetapvpn.singbox.libbox.PlatformInterface
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibboxBindingTest {
    @Test fun dispatcherBindingUsesTheIsolatedApiPackagedInTheAar() {
        assertSame(AndroidSingboxRuntime, SingboxRuntimeBinding.runtime)
        val types = mapOf(
            "com.onetapvpn.singbox.go.Seq" to Seq::class.java,
            "com.onetapvpn.singbox.libbox.Libbox" to Libbox::class.java,
            "com.onetapvpn.singbox.libbox.CommandServer" to CommandServer::class.java,
            "com.onetapvpn.singbox.libbox.PlatformInterface" to PlatformInterface::class.java
        )
        for ((name, type) in types) {
            assertEquals(name, type.name)
            assertSame(type, Class.forName(name, false, type.classLoader))
        }
        assertEquals(String::class.java, Libbox::class.java.getMethod("version").returnType)
        assertEquals(Void.TYPE, Libbox::class.java.getMethod("checkConfig", String::class.java).returnType)
        assertEquals(
            CommandServer::class.java,
            Libbox::class.java.getMethod(
                "newCommandServer", CommandServerHandler::class.java, PlatformInterface::class.java
            ).returnType
        )
        val archive = File(requireNotNull(System.getProperty("onetap.libbox.archive")))
        ZipFile(archive).use { aar ->
            val classes = ZipInputStream(aar.getInputStream(aar.getEntry("classes.jar"))).use { jar ->
                generateSequence { jar.nextEntry }.map { it.name }.toSet()
            }
            assertTrue(types.keys.all { it.replace('.', '/') + ".class" in classes })
            assertTrue(classes.none { it.startsWith("go/") && it.endsWith(".class") })
            assertTrue(listOf("arm64-v8a", "armeabi-v7a", "x86_64").any { aar.getEntry("jni/$it/libbox.so") != null })
        }
    }
}
