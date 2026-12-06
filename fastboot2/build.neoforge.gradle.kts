// NeoForge nodes (ModDevGradle). Shared logic: gradle/common.gradle.kts.
plugins {
    id("net.neoforged.moddev")
}

apply(from = rootProject.file("gradle/common.gradle.kts"))

val modId = property("mod_id") as String
// Read here: inside tasks.jar { } a bare property() would look on the task.
val modAuthors = property("mod_authors") as String
val modVersion = property("mod_version") as String

neoForge {
    version = property("neo_version") as String

    // Parameter names for 1.21.x; 26.x ships unobfuscated with real names.
    findProperty("parchment_mappings_version")?.let { mappings ->
        parchment {
            mappingsVersion = mappings as String
            minecraftVersion = property("parchment_minecraft_version") as String
        }
    }

    runs {
        register("client") {
            client()
            systemProperty("fastboot.enabled", System.getProperty("fastboot.enabled", "true"))
        }
    }

    mods {
        register(modId) {
            sourceSet(sourceSets.main.get())
        }
    }
}

sourceSets.main {
    resources {
        exclude("fabric.mod.json")
        exclude("prefetch/closure-k.txt")
    }
    // Prefetch (P2-PLAN §2): NeoForge jars never carry path K; the 1.21.x jar carries ML (21.1-21.8) and CP
    // (21.10/21.11), the 26.x jars only CP.
    java { exclude("net/dnlayu/fastboot/prefetch/k/**") }
    // NeoForgeLoadingOverlay (and its own fade timestamp) exists only in NeoForge 1.21.x.
    if (stonecutter.current.parsed >= "26.1") {
        java {
            exclude("net/dnlayu/fastboot/neoforge/v121/**")
            exclude("net/dnlayu/fastboot/mixin/client/neoforge/**")
            exclude("net/dnlayu/fastboot/prefetch/ml/**")
        }
        resources { exclude("prefetch/closure-ml.txt") }
    }
}

tasks.jar {
    manifest {
        attributes(
            "Specification-Title" to modId,
            "Specification-Vendor" to modAuthors,
            "Specification-Version" to "1",
            "Implementation-Title" to modId,
            "Implementation-Version" to modVersion,
            "Implementation-Vendor" to modAuthors,
            "MixinConfigs" to "fastboot.mixins.json",
        )
    }
}
