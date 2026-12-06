// Fabric 1.21.1 bench agent: a test-harness mod for the M3 Fabric benchmark (never shipped).
pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "bench-agent-fabric"
