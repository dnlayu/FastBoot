plugins {
    id("dev.kikugie.stonecutter")
    id("net.neoforged.moddev") version "2.0.148" apply false
    id("net.fabricmc.fabric-loom-remap") version "1.18.4" apply false
    id("net.fabricmc.fabric-loom") version "1.18.4" apply false
}

stonecutter active "1.21.1-neoforge"

stonecutter parameters {
    constants.match(current.project.substringAfterLast('-'), "fabric", "neoforge")
    // Fabric 1.21.x runs on intermediary names: its mixins are remapped. NeoForge and 26.x are not.
    replacements.string(current.project.endsWith("-fabric") && current.parsed < "26.1", "mixin_remap") {
        replace("remap = false", "remap = true")
    }
    // 26.2 moved screen / overlay access from Minecraft to Minecraft.gui (mc.gui.screen(), overlay(),
    // setOverlay(); checked in the 26.2 and 26.3 client jars in M7). The source handles it with
    // same-line `/*? if <26.2 */` conditions at each call site. M2-M6 had named string replacements
    // here instead, never compiled until M7: in the first 26.3 build Stonecutter 0.9.8 left every
    // mc.screen / mc.getOverlay() unchanged (18 compile errors), so they were removed.
}

tasks.register("chiseledBuild") {
    group = "build"
    description = "Builds the fbval jar of every Stonecutter node"
    dependsOn(stonecutter.versions.map { ":${it.project}:build" })
}
