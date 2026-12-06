// FastBoot groundwork validation mod (fbval): a test-only mod, never shipped. Same Stonecutter
// setup and node list as the release build (fastboot2/settings.gradle.kts); CI fails
// if the two node lists differ. Built with the release build's wrapper:
//   ../../../fastboot2/gradlew -p . :1.21.1-neoforge:build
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
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Keep equal to fastboot2/settings.gradle.kts allNodes (CI compares them).
val allNodes = listOf(
    "1.21.1-neoforge",
    "1.21.1-fabric",
    "26.1.2-neoforge",
    "26.1.2-fabric",
    "26.3-neoforge",
    "26.3-fabric",
)
val vcsNode = "1.21.1-neoforge"

// FASTBOOT_NODES=26.1.2-fabric (comma list): configure only those nodes plus the vcs node.
val selected = System.getenv("FASTBOOT_NODES")?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)
val nodes = if (selected.isNullOrEmpty()) allNodes else {
    val unknown = selected - allNodes.toSet()
    require(unknown.isEmpty()) { "FASTBOOT_NODES names unknown nodes $unknown; known: $allNodes" }
    allNodes.filter { it == vcsNode || it in selected }
}

stonecutter {
    create(rootProject) {
        for (node in nodes) version(node, node.substringBeforeLast('-'))
        mapBuilds { _, node -> "build.${node.project.substringAfterLast('-')}.gradle.kts" }
        vcsVersion = vcsNode
    }
}

rootProject.name = "fbval"
