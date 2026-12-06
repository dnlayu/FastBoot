// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Generates fastboot2/src/main/resources/prefetch/allow-list.txt (design §4 C1, A1) from the SHA-256-pinned loader
 * component jars (tools/prefetch/jars-*.txt). JDK only; independent of the product's hashing on purpose (JCA
 * SHA-256 here, FastBoot's own Sha256 at runtime): tools/tests/prefetch/BuildIdsTest checks they agree on every jar.
 *
 * <pre>java AllowList.java &lt;jar dir&gt; &lt;out file&gt;</pre>
 *
 * The component definitions below are the audited entry sets: the classes whose code P runs or whose behaviour
 * FastBoot replicates (A1: Knot's forwarding methods and delegate, FabricTransformer and what it calls, the game
 * provider's entrypoint patches and builtin transforms, the class tweaker; Mixin's transformer, processor, config,
 * coprocessors and environment; ASM's core; on path CP, FML's class loading and processor pipeline and the
 * access-transformer engine/list/parser).
 */
public final class AllowList {
    record Component(String id, String display, Pattern jar, List<String> prefixes) {
    }

    static final List<Component> COMPONENTS = List.of(
            new Component("fabric-loader", "Fabric Loader", Pattern.compile("fabric-loader-([0-9][^-]*)\\.jar"), List.of(
                    "net/fabricmc/loader/impl/launch/knot/",
                    "net/fabricmc/loader/impl/transformer/",
                    "net/fabricmc/loader/impl/game/patch/",
                    "net/fabricmc/loader/impl/game/GameProvider",
                    "net/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider",
                    "net/fabricmc/loader/impl/launch/FabricLauncherBase",
                    "net/fabricmc/loader/impl/launch/MappingConfiguration",
                    "net/fabricmc/loader/impl/FabricLoaderImpl",
                    "net/fabricmc/loader/impl/lib/classtweaker/",
                    "net/fabricmc/api/EnvType")),
            new Component("mixin", "Mixin", Pattern.compile("sponge-mixin-([0-9.]+)\\+mixin.*\\.jar"), List.of(
                    "org/spongepowered/asm/mixin/transformer/MixinTransformer",
                    "org/spongepowered/asm/mixin/transformer/MixinProcessor",
                    "org/spongepowered/asm/mixin/transformer/MixinConfig",
                    "org/spongepowered/asm/mixin/transformer/MixinCoprocessor",
                    "org/spongepowered/asm/mixin/MixinEnvironment")),
            new Component("asm", "ASM", Pattern.compile("asm-([0-9.]+)\\.jar"), List.of("org/objectweb/asm/")),
            // path CP (design §6): FML's class loading, transformation pipeline and statistics, the processor SPI,
            // its built-in processors, the Mixin processors, the jar readers getClassBytes uses, the guardian (C8)
            new Component("fml-loader", "NeoForge's loader (FML)", Pattern.compile("loader-(1[0-9]\\.[0-9.]+)\\.jar"), List.of(
                    "net/neoforged/fml/classloading/",
                    "net/neoforged/neoforgespi/transformation/",
                    "net/neoforged/fml/common/asm/",
                    "net/neoforged/fml/loading/mixin/",
                    "net/neoforged/fml/jarcontents/",
                    "net/neoforged/fml/loading/ClassLoadingGuardian",
                    "net/neoforged/fml/loading/FMLLoader")),
            new Component("accesstransformers", "NeoForge's access transformers",
                    Pattern.compile("accesstransformers-(1[1-9]\\.[0-9.]+)\\.jar"), List.of(
                    "net/neoforged/accesstransformer/AccessTransformerEngineImpl",
                    "net/neoforged/accesstransformer/AccessTransformerList")),
            new Component("at-parser", "NeoForge's access-transformer parser", Pattern.compile("at-parser-([0-9.]+)\\.jar"),
                    List.of("net/neoforged/accesstransformer/parser/AccessTransformerFiles")),
            // path ML (design §7): ModLauncher's pipeline (ClassTransformer, TransformStore, LaunchPluginHandler, the
            // TransformingClassLoader C25 pins), SJH's class loader, package helper, jar and union file system (P runs
            // getClassBytes, verifyAndGetSigners, tryDefinePackage, trySetPackageModule, definePackage(String[])), FML
            // 4's launch plugins and Mixin glue (the 23 files the v3 mechanical audit compared across 4.0.24-7.0.13),
            // Mixin's ModLauncher plugin/handler/tracker (only the builds NeoForge 21.1 ships), ASM's tree (Ad9′'s
            // parse runs it on P), JarJarFileSystems (jij: modules, C26) and the access-transformer plugin + engine
            new Component("modlauncher", "ModLauncher", Pattern.compile("modlauncher-([0-9.]+)\\.jar"),
                    List.of("cpw/mods/modlauncher/")),
            new Component("securejarhandler", "SecureJarHandler", Pattern.compile("securejarhandler-([0-9.]+)\\.jar"),
                    List.of("cpw/mods/cl/", "cpw/mods/jarhandling/", "cpw/mods/niofs/union/", "cpw/mods/util/")),
            new Component("fml-ml", "NeoForge's loader (FML)", Pattern.compile("loader-([4-9]\\.[0-9.]+)\\.jar"), List.of(
                    "net/neoforged/fml/common/asm/",
                    "net/neoforged/fml/loading/log4j/",
                    "net/neoforged/fml/loading/mixin/",
                    "net/neoforged/fml/loading/FMLServiceProvider",
                    "net/neoforged/fml/loading/CoreModScriptLoader",
                    "net/neoforged/fml/loading/ModDirTransformerDiscoverer",
                    "net/neoforged/fml/loading/moddiscovery/CoreModFile",
                    "net/neoforged/fml/loading/moddiscovery/locators/Production",
                    "net/neoforged/neoforgespi/coremod/")),
            new Component("mixin-ml", "Mixin", Pattern.compile("sponge-mixin-(0\\.14\\.0|0\\.15\\.2|0\\.16\\.4)\\+mixin.*\\.jar"),
                    List.of("org/spongepowered/asm/launch/MixinLaunchPlugin", "org/spongepowered/asm/service/modlauncher/")),
            new Component("asm-tree", "ASM", Pattern.compile("asm-tree-([0-9.]+)\\.jar"), List.of("org/objectweb/asm/tree/")),
            new Component("jarjar-fs", "JarJarFileSystems", Pattern.compile("JarJarFileSystems-([0-9.]+)\\.jar"),
                    List.of("net/neoforged/jarjar/nio/")),
            new Component("at-modlauncher", "NeoForge's access transformers", Pattern.compile("at-modlauncher-(10\\.[0-9.]+)\\.jar"),
                    List.of("net/neoforged/accesstransformer/ml/")),
            new Component("at-engine-ml", "NeoForge's access transformers", Pattern.compile("accesstransformers-(10\\.[0-9.]+)\\.jar"),
                    List.of("net/neoforged/accesstransformer/AccessTransformerEngineImpl",
                            "net/neoforged/accesstransformer/parser/AccessTransformerList")));

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        List<Path> jars = new ArrayList<>();
        try (var s = Files.list(dir)) {
            s.filter(p -> p.toString().endsWith(".jar")).sorted().forEach(jars::add);
        }
        StringBuilder out = new StringBuilder();
        out.append("# FastBoot prefetch allow-list (design §4 C1). Generated by tools/prefetch/allowlist/gen.sh; do not edit.\n");
        out.append("# component <id> <name> <audited entry prefixes>; build <id> <labels> <digest of the audited entries>\n");
        for (Component c : COMPONENTS) {
            out.append("component\t").append(c.id()).append('\t').append(c.display()).append('\t')
                    .append(String.join(",", c.prefixes())).append('\n');
        }
        for (Component c : COMPONENTS) {
            Map<String, List<String>> byDigest = new LinkedHashMap<>();
            Map<String, String> sorted = new TreeMap<>(AllowList::versionOrder);
            for (Path j : jars) {
                Matcher m = c.jar().matcher(j.getFileName().toString());
                if (m.matches()) {
                    sorted.put(m.group(1), digest(j, c.prefixes()));
                }
            }
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                byDigest.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
            }
            for (Map.Entry<String, List<String>> e : byDigest.entrySet()) {
                out.append("build\t").append(c.id()).append('\t').append(String.join(",", e.getValue())).append('\t')
                        .append(e.getKey()).append('\n');
            }
            System.out.println(c.id() + ": " + sorted.size() + " builds, " + byDigest.size() + " distinct audited sets");
        }
        Files.writeString(Path.of(args[1]), out.toString());
    }

    static int versionOrder(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int u = i < x.length ? Integer.parseInt(x[i]) : 0, v = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (u != v) {
                return Integer.compare(u, v);
            }
        }
        return 0;
    }

    /** name '\n' hex(sha256(bytes)) '\n' over the audited .class entries sorted by name; SHA-256 of that, hex. */
    static String digest(Path jar, List<String> prefixes) throws Exception {
        try (JarFile jf = new JarFile(jar.toFile(), false)) {
            List<String> names = new ArrayList<>();
            for (Enumeration<JarEntry> es = jf.entries(); es.hasMoreElements(); ) {
                String n = es.nextElement().getName();
                if (n.endsWith(".class") && prefixes.stream().anyMatch(n::startsWith)) {
                    names.add(n);
                }
            }
            Collections.sort(names);
            MessageDigest all = MessageDigest.getInstance("SHA-256");
            for (String n : names) {
                byte[] b;
                try (InputStream in = jf.getInputStream(jf.getJarEntry(n))) {
                    b = in.readAllBytes();
                }
                String h = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
                all.update((n + "\n" + h + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            return HexFormat.of().formatHex(all.digest());
        }
    }
}
