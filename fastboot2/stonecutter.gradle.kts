plugins {
    id("dev.kikugie.stonecutter")
    // Loader plugins, applied by build.neoforge.gradle.kts / build.fabric.gradle.kts.
    // Both Loom ids come from the same artifact: -remap for obfuscated 1.21.x, plain for 26.x.
    id("net.neoforged.moddev") version "2.0.148" apply false
    id("net.fabricmc.fabric-loom-remap") version "1.18.4" apply false
    id("net.fabricmc.fabric-loom") version "1.18.4" apply false
}

// The version the committed source is written for. Keep it at 1.21.1-neoforge:
// that node must compile the source exactly as written (class-identical to M1).
stonecutter active "1.21.1-neoforge"

stonecutter parameters {
    // //? if fabric { ... } / //? if neoforge { ... }
    constants.match(current.project.substringAfterLast('-'), "fabric", "neoforge")

    // Fabric 1.21.x runs on intermediary names: its mixins must be remapped (refmap).
    // NeoForge (Mojang names at runtime) and every 26.x node (unobfuscated) keep remap = false.
    replacements.string(current.project.endsWith("-fabric") && current.parsed < "26.1", "mixin_remap") {
        replace("remap = false", "remap = true")
    }

    // 26.2 moved screen / overlay access from Minecraft to Minecraft.gui (mc.gui.screen(), overlay(),
    // setOverlay(); checked in the 26.2 and 26.3 client jars in M7). The source handles it with
    // same-line `/*? if <26.2 */` conditions at each call site. M2-M6 had named string replacements
    // here instead, never compiled until M7: in the first 26.3 build Stonecutter 0.9.8 left every
    // mc.screen / mc.getOverlay() unchanged (18 compile errors), so they were removed.
}

// Builds every configured node: ./gradlew chiseledBuild
tasks.register("chiseledBuild") {
    group = "build"
    description = "Builds the jar of every Stonecutter node"
    dependsOn(stonecutter.versions.map { ":${it.project}:build" })
}
