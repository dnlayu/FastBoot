// NeoForge fbval nodes (ModDevGradle). Shared logic: gradle/common.gradle.kts.
plugins {
    id("net.neoforged.moddev")
}

apply(from = rootProject.file("gradle/common.gradle.kts"))

neoForge {
    version = property("neo_version") as String
    mods {
        register("fbval") {
            sourceSet(sourceSets.main.get())
        }
    }
}

sourceSets.main {
    resources { exclude("fabric.mod.json") }
}
