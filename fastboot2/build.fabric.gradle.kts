// Fabric nodes (Loom). Shared logic: gradle/common.gradle.kts.
//
// 1.21.x is obfuscated: the remapping Loom (net.fabricmc.fabric-loom-remap) with
// Mojang mappings, mixins remapped to intermediary through a refmap.
// 26.x ships unobfuscated: the plain Loom (net.fabricmc.fabric-loom), no mappings,
// no remapping. Both ids are one artifact, declared in stonecutter.gradle.kts.
import net.fabricmc.loom.api.LoomGradleExtensionAPI

val unobfuscated = stonecutter.current.parsed >= "26.1"
apply(plugin = if (unobfuscated) "net.fabricmc.fabric-loom" else "net.fabricmc.fabric-loom-remap")
apply(from = rootProject.file("gradle/common.gradle.kts"))

val loom = the<LoomGradleExtensionAPI>()

dependencies {
    "minecraft"("com.mojang:minecraft:${property("minecraft_version")}")
    if (unobfuscated) {
        "implementation"("net.fabricmc:fabric-loader:${property("fabric_loader_version")}")
    } else {
        "mappings"(loom.officialMojangMappings())
        "modImplementation"("net.fabricmc:fabric-loader:${property("fabric_loader_version")}")
    }
    // No Fabric API: every hook is a vanilla-class mixin (plan §2.4).
}

// The NeoForge metadata is NeoForge-only. Prefetch: Fabric jars carry only path K (P2-PLAN §2).
extensions.getByType<SourceSetContainer>().named("main") {
    resources {
        exclude("META-INF/neoforge.mods.toml")
        exclude("prefetch/closure-cp.txt", "prefetch/closure-ml.txt", "prefetch/tier-a.txt")
    }
    java {
        exclude("net/dnlayu/fastboot/prefetch/cp/**")
        exclude("net/dnlayu/fastboot/prefetch/ml/**")
    }
}
