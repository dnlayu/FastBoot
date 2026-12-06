// Shared by every fbval node. Jar: fbval-<loader>-<node minecraft>-<version>.jar
val fbvalVersion = property("fbval_version") as String
val nodeLoader = project.name.substringAfterLast('-')
val nodeMinecraft = project.name.substringBeforeLast('-')

version = fbvalVersion
group = "net.dnlayu"

extensions.configure<BasePluginExtension> {
    archivesName.set("fbval-$nodeLoader-$nodeMinecraft")
}

extensions.configure<JavaPluginExtension> {
    toolchain.languageVersion.set(JavaLanguageVersion.of((property("java_version") as String).toInt()))
}

val otherLoaders = listOf("neoforge", "fabric") - nodeLoader
extensions.getByType<SourceSetContainer>().named("main") {
    java { otherLoaders.forEach { exclude("net/dnlayu/fbval/$it/**") } }
}

val templateKeys = listOf("fbval_version", "minecraft_version_range", "neo_version_range",
    "fabric_minecraft_predicate", "java_version")
val templateProps = templateKeys.associateWith { (findProperty(it) as String?) ?: "" }
tasks.named<ProcessResources>("processResources") {
    inputs.properties(templateProps)
    filesMatching(listOf("META-INF/neoforge.mods.toml", "fabric.mod.json")) {
        expand(templateProps)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
    manifest.attributes.keys.removeIf { it.startsWith("Stonecutter-") }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
