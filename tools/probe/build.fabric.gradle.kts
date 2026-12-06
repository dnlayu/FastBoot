// Fabric probe nodes (Loom): remapping Loom with Mojang mappings below 26.1, plain Loom from 26.1.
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
    // No Fabric API: the probe never depends on the pack under test.
}

extensions.getByType<SourceSetContainer>().named("main") {
    resources { exclude("META-INF/neoforge.mods.toml") }
}
