// Same toolchain and Loom as the fastboot2 Fabric 1.21.1 node. Gradle runs on JDK 25
// (Loom 1.18 needs it); the classes are Java 21.
plugins {
    id("net.fabricmc.fabric-loom-remap") version "1.18.4"
}

version = "1.0.0"
group = "net.dnlayu"
base { archivesName.set("bench-agent-fabric-1.21.1") }

java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }

dependencies {
    "minecraft"("com.mojang:minecraft:1.21.1")
    "mappings"(loom.officialMojangMappings())
    "modImplementation"("net.fabricmc:fabric-loader:0.20.1")
    // No Fabric API: vanilla-class mixins only, so the agent never depends on the pack.
}

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
