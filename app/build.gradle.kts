import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val libboxArchive = layout.projectDirectory.file("libs/libbox.aar").asFile
val hasIsolatedLibbox = libboxArchive.isFile && ZipFile(libboxArchive).use { archive ->
    val classes = archive.getEntry("classes.jar") ?: return@use false
    ZipInputStream(archive.getInputStream(classes)).use { entries ->
        val requiredBindings = mutableSetOf(
            "com/onetapvpn/singbox/go/Seq.class",
            "com/onetapvpn/singbox/libbox/Libbox.class",
            "com/onetapvpn/singbox/libbox/CommandServer.class",
            "com/onetapvpn/singbox/libbox/PlatformInterface.class"
        )
        var hasConflictingClasses = false
        while (true) {
            val entry = entries.nextEntry ?: break
            requiredBindings.remove(entry.name)
            if (entry.name.startsWith("go/") && entry.name.endsWith(".class")) hasConflictingClasses = true
        }
        requiredBindings.isEmpty() && !hasConflictingClasses &&
            listOf("arm64-v8a", "armeabi-v7a", "x86_64").any { archive.getEntry("jni/$it/libbox.so") != null }
    }
}

android {
    namespace = "com.onetapvpn"
    compileSdk = 35

    if (hasIsolatedLibbox) {
        sourceSets.getByName("main").java.srcDir("src/singbox/java")
        sourceSets.getByName("test").java.srcDir("src/singboxTest/java")
        testOptions.unitTests.all { it.systemProperty("onetap.libbox.archive", libboxArchive.absolutePath) }
    } else {
        sourceSets.getByName("main").java.srcDir("src/noSingbox/java")
    }

    defaultConfig {
        applicationId = "com.onetapvpn"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

val freeTurnArchive = layout.buildDirectory.file("freeturn/v4.2.1/freeturn.aar")
val prepareFreeTurnAar = tasks.register("prepareFreeTurnAar") {
    val expected = "00664779fb72bf1015e8675db7c074354a93c04919a93a7643129c47d68df02c"
    val url = "https://github.com/hackdiaz-dev/free-turn-proxy/releases/download/v4.2.1/freeturn.aar"
    val offline = gradle.startParameter.isOffline
    outputs.file(freeTurnArchive)
    outputs.upToDateWhen { false }

    doLast {
        val archive = freeTurnArchive.get().asFile
        fun verified(file: File): Boolean {
            if (!file.isFile) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count == -1) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) } == expected
        }

        if (!verified(archive)) {
            if (offline) {
                throw GradleException("FreeTurn v4.2.1 needs a verified AAR at ${archive.path} for an offline build.")
            }
            archive.parentFile.mkdirs()
            val pending = temporaryDir.resolve("freeturn.aar")
            try {
                val connection = URI(url).toURL().openConnection().apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                }
                connection.getInputStream().use { input ->
                    pending.outputStream().use { output -> input.copyTo(output) }
                }
                check(verified(pending)) { "Unexpected SHA-256 for the FreeTurn AAR." }
                pending.copyTo(archive, overwrite = true)
            } finally {
                pending.delete()
            }
        }
    }
}

dependencies {
    if (hasIsolatedLibbox) implementation(files(libboxArchive))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")

    implementation("com.wireguard.android:tunnel:1.0.20230706")

    implementation("com.adguard.trusttunnel:trusttunnel-client-android:1.3.0")
    implementation("com.akuleshov7:ktoml-core:0.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.apache.httpcomponents.core5:httpcore5:5.3.4")
    implementation("org.yaml:snakeyaml:2.6")
    implementation(files(freeTurnArchive).builtBy(prepareFreeTurnAar))

implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
