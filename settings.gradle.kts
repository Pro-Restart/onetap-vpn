pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("https://maven.pkg.github.com/TrustTunnel/TrustTunnelClient")

                    val packageUser = providers.gradleProperty("gpr.user")
                        .filter { it.isNotBlank() }
                        .orElse(providers.environmentVariable("GPR_USER").filter { it.isNotBlank() })
                        .orNull
                    val packageKey = providers.gradleProperty("gpr.key")
                        .filter { it.isNotBlank() }
                        .orElse(providers.environmentVariable("GPR_KEY").filter { it.isNotBlank() })
                        .orNull

                    if (packageUser != null && packageKey != null) {
                        credentials {
                            username = packageUser
                            password = packageKey
                        }
                    } else {
                        val missing = listOfNotNull(
                            "gpr.user or GPR_USER".takeIf { packageUser == null },
                            "gpr.key or GPR_KEY".takeIf { packageKey == null }
                        )
                        org.gradle.api.logging.Logging.getLogger("TrustTunnelRepository")
                            .warn("Missing GitHub Packages credentials: " + missing.joinToString(", "))
                    }
                }
            }
            filter {
                includeModule("com.adguard.trusttunnel", "trusttunnel-client-android")
            }
        }
    }
}

rootProject.name = "OneTapVPN"
include(":app")
