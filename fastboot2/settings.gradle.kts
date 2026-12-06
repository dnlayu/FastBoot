// FastBoot 2.x release build: a Stonecutter tree. One source tree (src/) builds
// one jar per loader x version-group node. The legacy modules in the repository
// root are not part of this build. How to add a node: docs/BUILD.md.
pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.neoforged.net/releases") { name = "NeoForged" }
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        maven("https://maven.kikugie.dev/releases") { name = "KikuGie" }
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.9.8"
    // Downloads a JDK 21 / 25 toolchain when none is installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Node name = "<minecraft version>-<loader>". The Minecraft version is the one the
// node compiles against (the oldest of its group, except group C: see the plan).
// Group A = 1.21.1-1.21.11 (Java 21), B = 26.1-26.1.2 (Java 25), C = 26.2-26.3 (Java 25).
val allNodes = listOf(
    "1.21.1-neoforge",  // A, NeoForge (the shipped 2.0 behaviour; the committed source is written for it)
    "1.21.1-fabric",    // A, Fabric (M3)
    "26.1.2-neoforge",  // B, NeoForge (M6; NeoForge 26.1 / 26.1.1 are beta-only)
    "26.1.2-fabric",    // B, Fabric (M6)
    "26.3-neoforge",    // C, NeoForge (M7; built against 26.3, also claims 26.2)
    "26.3-fabric",      // C, Fabric (M7)
)
val vcsNode = "1.21.1-neoforge"

// FASTBOOT_NODES=26.1.2-fabric (comma list) configures only those nodes plus the
// vcs node, so CI can build one node per job and a stub node that does not
// configure yet cannot break the others.
val selected = System.getenv("FASTBOOT_NODES")?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)
val nodes = if (selected.isNullOrEmpty()) allNodes else {
    val unknown = selected - allNodes.toSet()
    require(unknown.isEmpty()) { "FASTBOOT_NODES names unknown nodes $unknown; known: $allNodes" }
    allNodes.filter { it == vcsNode || it in selected }
}

stonecutter {
    create(rootProject) {
        for (node in nodes) version(node, node.substringBeforeLast('-'))
        // build.neoforge.gradle.kts / build.fabric.gradle.kts by the loader part of the name
        mapBuilds { _, node -> "build.${node.project.substringAfterLast('-')}.gradle.kts" }
        vcsVersion = vcsNode
    }
}

rootProject.name = "fastboot"
