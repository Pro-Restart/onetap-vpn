import java.net.URI
import java.io.RandomAccessFile
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val mihomoArchive = layout.projectDirectory.file("libs/mihomo.aar").asFile
val hasMihomo = mihomoArchive.isFile

val libboxArchive = layout.projectDirectory.file("libs/libbox.aar").asFile
val hasIsolatedLibbox = libboxArchive.isFile && ZipFile(libboxArchive).use { archive ->
    val classes = archive.getEntry("classes.jar") ?: return@use false
    ZipInputStream(archive.getInputStream(classes)).use { entries ->
        var foundRuntime = false
        var foundApi = false
        var hasConflictingClasses = false
        while (true) {
            val entry = entries.nextEntry ?: break
            when {
                entry.name == "com/onetapvpn/singbox/go/Seq.class" -> foundRuntime = true
                entry.name == "com/onetapvpn/singbox/libbox/Libbox.class" -> foundApi = true
                entry.name.startsWith("go/") && entry.name.endsWith(".class") -> hasConflictingClasses = true
            }
        }
        foundRuntime && foundApi && !hasConflictingClasses
    }
}

val signingOverrides = Properties().apply {
    val propertiesFile = rootProject.file("keystore.properties")
    if (propertiesFile.isFile) propertiesFile.inputStream().use(::load)
}
fun releaseSecret(env: String, property: String): String? =
    providers.environmentVariable(env).orNull?.takeIf(String::isNotBlank)
        ?: signingOverrides.getProperty(property)?.takeIf(String::isNotBlank)

val customReleasePath = releaseSecret("RELEASE_STORE_FILE", "storeFile")
val localSigningDir = File(gradle.gradleUserHomeDir, "onetap-release")
val releaseStore = customReleasePath?.let(rootProject::file) ?: File(localSigningDir, "onetap-local.p12")
val localPasswordFile = File(localSigningDir, "onetap-local.password")
val buildRelease = gradle.startParameter.taskNames.any {
    val task = it.substringAfterLast(':')
    task.contains("release", ignoreCase = true) || task in setOf("assemble", "build", "bundle")
}
if (buildRelease && customReleasePath == null) {
    check(!providers.environmentVariable("CI").isPresent) { "CI release requires explicit signing credentials." }
    localSigningDir.mkdirs()
    RandomAccessFile(File(localSigningDir, "signing.lock"), "rw").use { lock ->
        lock.channel.lock().use {
            if (!releaseStore.isFile) {
                val password = if (localPasswordFile.isFile) localPasswordFile.readText().trim() else {
                    val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
                    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).also(localPasswordFile::writeText)
                }
                check(password.isNotBlank()) { "Local signing password is empty." }
                val envName = "ONETAP_LOCAL_KEY_PASSWORD"
                val pending = File(localSigningDir, "onetap-local.pending.p12")
                if (pending.isFile) check(pending.delete())
                val process = ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/keytool").absolutePath,
                    "-genkeypair", "-noprompt", "-storetype", "PKCS12", "-keystore", pending.path,
                    "-storepass:env", envName, "-keypass:env", envName, "-alias", "onetap-release",
                    "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000", "-dname", "CN=OneTap VPN Local Release"
                ).redirectErrorStream(true).apply { environment()[envName] = password }.start()
                process.inputStream.use { it.copyTo(OutputStream.nullOutputStream()) }
                check(process.waitFor() == 0 && pending.renameTo(releaseStore)) { "Could not generate local release signing key." }
            }
        }
    }
}
val localReleasePassword = if (customReleasePath == null && localPasswordFile.isFile)
    localPasswordFile.readText().trim() else null
val releaseStorePassword = releaseSecret("RELEASE_STORE_PASSWORD", "storePassword") ?: localReleasePassword
val releaseKeyAlias = releaseSecret("RELEASE_KEY_ALIAS", "keyAlias") ?: if (customReleasePath == null) "onetap-release" else null
val releaseKeyPassword = releaseSecret("RELEASE_KEY_PASSWORD", "keyPassword") ?: localReleasePassword
if (buildRelease) {
    check(releaseStore.isFile && releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
        "Release signing requires a keystore, store password, alias and key password."
    }
}

android {
    namespace = "com.onetapvpn"
    sourceSets.getByName("main").java.srcDir(if (hasMihomo) "src/mihomo/java" else "src/withoutMihomo/java")
    compileSdk = 35
    if (hasIsolatedLibbox) sourceSets.getByName("main").java.srcDir("src/singbox/java")

    defaultConfig {
        applicationId = "com.onetapvpn"
        minSdk = 26
        targetSdk = 34
        resourceConfigurations += listOf("ru", "en")
        versionCode = providers.gradleProperty("onetapReleaseVersionCode").orElse("1000001").get().toInt()
        versionName = providers.gradleProperty("onetapReleaseVersion").orElse("1.0.1").get()
    }

    signingConfigs {
        create("release") {
            storeFile = releaseStore
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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

val freeTurnRepository = "hackdiaz-dev/free-turn-proxy"
val freeTurnVersion = "v5.1.0"
val freeTurnArchive = layout.buildDirectory.file("freeturn/$freeTurnVersion/freeturn.aar")
val prepareFreeTurnAar = tasks.register("prepareFreeTurnAar") {
    val expected = "35a1949381ba1625ab2c59e77515deeb7512e96c1de7b558073d4b5ff2513bcf"
    val url = "https://github.com/$freeTurnRepository/releases/download/$freeTurnVersion/freeturn.aar"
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
                throw GradleException("FreeTurn $freeTurnVersion needs a verified AAR at ${archive.path} for an offline build.")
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
    if (hasMihomo) implementation(files(mihomoArchive))
    implementation("org.snakeyaml:snakeyaml-engine:2.9")
    implementation("com.google.protobuf:protobuf-javalite:3.25.5")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")

    implementation("com.wireguard.android:tunnel:1.0.20260102")

    implementation("com.adguard.trusttunnel:trusttunnel-client-android:1.3.0")
    implementation("com.akuleshov7:ktoml-core:0.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.apache.httpcomponents.core5:httpcore5:5.3.4")
    implementation(files(freeTurnArchive).builtBy(prepareFreeTurnAar))

implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
