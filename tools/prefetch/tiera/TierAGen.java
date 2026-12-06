// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.zip.ZipFile;

/**
 * Generates fastboot2/src/main/resources/prefetch/tier-a.txt (design §6.2.6-§6.2.7, R4 fix 1) from the pinned inputs
 * (tools/prefetch/tiera/inputs.txt, downloaded by gen.sh) and the NeoForge build scan (neoforge-builds.txt).
 * <ul>
 *   <li><b>jecharacters-coremod</b>: for every JustEnoughCharacters build, the WHOLE nested coremod jar (every .class
 *       and META-INF/services/* entry, hashed); builds with equal entries share one set; the set's allowed
 *       {@code Transformer} elements are the providers its services file lists.</li>
 *   <li><b>neoforge-coremods</b>: for one universal jar per distinct nested coremods jar, its entries (.class,
 *       services, .json) and the census: the class names its processors target, computed by running NeoForge's own
 *       {@code NeoForgeCoreMod.createProcessors} and each processor's {@code targets()} (what FML memoizes). The set's
 *       build list comes from the scan.</li>
 * </ul>
 * Run with FML (12.0.12), ASM, asm-tree, Gson, slf4j and log4j-api on the class path, on JDK 25:
 * <pre>java -cp ... TierAGen.java inputs.txt neoforge-builds.txt &lt;jar dir&gt; &lt;out&gt;</pre>
 */
public final class TierAGen {
    static final String JECH = "jecharacters-coremod";
    static final String JECH_JAR = "META-INF/jarjar/JustEnoughCharacters.coremod-neoforge.jar";
    static final String JECH_SERVICES = "META-INF/services/me.towdium.jecharacters.asm.Transformer";
    static final String NF = "neoforge-coremods";

    record Input(String kind, String url, String sha, String label) {
        /** The cached file name (two JustEnoughCharacters builds share a file name). */
        String file() {
            return sha.substring(0, 12) + "-" + url.substring(url.lastIndexOf('/') + 1);
        }
    }

    static final class SetData {
        final Map<String, String> entries;
        final List<String> labels = new ArrayList<>();
        final Set<String> extra = new TreeSet<>(); // elements or census targets

        SetData(Map<String, String> entries) {
            this.entries = entries;
        }
    }

    public static void main(String[] args) throws Exception {
        List<Input> inputs = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t");
            inputs.add(new Input(f[0], f[1], f[2], f[3]));
        }
        Map<String, List<String>> nfBuilds = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(args[1]))) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t");
            nfBuilds.computeIfAbsent(f[2], k -> new ArrayList<>()).add(f[0]);
        }
        Path dir = Path.of(args[2]);
        Map<String, SetData> jech = new TreeMap<>();
        Map<String, SetData> nf = new TreeMap<>();
        for (Input in : inputs) {
            Path jar = dir.resolve(in.file());
            if (in.kind().equals("jech")) {
                byte[] nested = nested(jar, JECH_JAR);
                Map<String, String> entries = entries(nested, false);
                String set = setName(entries);
                SetData d = jech.computeIfAbsent(set, k -> new SetData(entries));
                d.labels.add(in.label() + " sha256 " + in.sha().substring(0, 12));
                String services = new String(entryBytes(nested, JECH_SERVICES), StandardCharsets.UTF_8);
                for (String s : services.split("\n")) {
                    s = s.trim();
                    if (!s.isEmpty() && !s.startsWith("#")) {
                        d.extra.add(s);
                    }
                }
            } else if (in.kind().equals("neoforge")) {
                String name;
                byte[] nested;
                try (ZipFile z = new ZipFile(jar.toFile())) {
                    name = z.stream().map(e -> e.getName())
                            .filter(n -> n.startsWith("META-INF/jarjar/") && n.contains("coremods") && n.endsWith(".jar"))
                            .findFirst().orElseThrow();
                    nested = z.getInputStream(z.getEntry(name)).readAllBytes();
                }
                Map<String, String> entries = entries(nested, true);
                String digest = digest(entries);
                String set = digest.substring(0, 12);
                SetData d = new SetData(entries);
                List<String> builds = nfBuilds.get(digest);
                if (builds == null || !builds.contains(in.label())) {
                    throw new IllegalStateException(in.label() + ": coremods digest " + digest + " not in the scan");
                }
                d.labels.add(range(builds) + " (" + builds.size() + " builds)");
                d.extra.addAll(census(nested));
                if (nf.put(set, d) != null) {
                    throw new IllegalStateException("two inputs for coremods set " + set);
                }
            }
        }
        for (String digest : nfBuilds.keySet()) {
            if (!nf.containsKey(digest.substring(0, 12))) {
                throw new IllegalStateException("no input jar for coremods set " + digest + " " + nfBuilds.get(digest));
            }
        }
        StringBuilder out = new StringBuilder();
        out.append("# FastBoot prefetch tier-A pins (design §6.2.6-§6.2.7, R4 fix 1: the WHOLE nested coremod jar). Format: core/Pins.java.\n");
        out.append("# Generated by tools/prefetch/tiera/gen.sh from tools/prefetch/tiera/inputs.txt; do not edit. Any changed, added or\n");
        out.append("# removed class or services file is a new set and needs a review (hand proof, NOTES-P2b.md §2).\n");
        out.append("pin\t").append(JECH).append("\tJustEnoughCharacters.coremod-neoforge.jar\tme.towdium.jecharacters.coremod.JechCoreMod\n");
        write(out, JECH, jech, "element");
        out.append("pin\t").append(NF).append("\tnet.neoforged.neoforge-coremods.jar\tnet.neoforged.neoforge.coremods.NeoForgeCoreMod\n");
        write(out, NF, nf, "target");
        Files.writeString(Path.of(args[3]), out.toString());
        System.out.println("tier-a: " + jech.size() + " JustEnoughCharacters sets, " + nf.size() + " NeoForge coremods sets");
    }

    static void write(StringBuilder out, String id, Map<String, SetData> sets, String extraKind) {
        for (Map.Entry<String, SetData> e : sets.entrySet()) {
            for (String l : e.getValue().labels) {
                out.append("build\t").append(id).append('\t').append(e.getKey()).append('\t').append(l).append('\n');
            }
            for (Map.Entry<String, String> en : new TreeMap<>(e.getValue().entries).entrySet()) {
                out.append("entry\t").append(id).append('\t').append(e.getKey()).append('\t').append(en.getKey()).append('\t')
                        .append(en.getValue()).append('\n');
            }
            for (String x : e.getValue().extra) {
                out.append(extraKind).append('\t').append(id).append('\t').append(e.getKey()).append('\t').append(x).append('\n');
            }
        }
    }

    static String range(List<String> versions) {
        return versions.size() == 1 ? versions.get(0) : versions.get(0) + ".." + versions.get(versions.size() - 1);
    }

    static byte[] nested(Path jar, String entry) throws Exception {
        try (ZipFile z = new ZipFile(jar.toFile())) {
            return z.getInputStream(z.getEntry(entry)).readAllBytes();
        }
    }

    static byte[] entryBytes(byte[] jar, String name) throws Exception {
        try (JarInputStream in = new JarInputStream(new ByteArrayInputStream(jar), false)) {
            JarEntry e;
            while ((e = in.getNextJarEntry()) != null) {
                if (e.getName().equals(name)) {
                    return in.readAllBytes();
                }
            }
        }
        throw new IllegalStateException("no " + name);
    }

    /** Pinned entries: every .class and META-INF/services/* (plus .json for NeoForge's coremods), name -> sha256. */
    static Map<String, String> entries(byte[] jar, boolean json) throws Exception {
        Map<String, String> m = new TreeMap<>();
        try (JarInputStream in = new JarInputStream(new ByteArrayInputStream(jar), false)) {
            JarEntry e;
            while ((e = in.getNextJarEntry()) != null) {
                String n = e.getName();
                if (e.isDirectory() || !(n.endsWith(".class") || n.startsWith("META-INF/services/") || json && n.endsWith(".json"))) {
                    continue;
                }
                if (m.put(n, sha(in.readAllBytes())) != null) {
                    throw new IllegalStateException("duplicate entry " + n);
                }
            }
        }
        return m;
    }

    static String digest(Map<String, String> entries) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Map.Entry<String, String> e : new TreeMap<>(entries).entrySet()) {
            md.update((e.getKey() + "\t" + e.getValue() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static String setName(Map<String, String> entries) throws Exception {
        return digest(entries).substring(0, 12);
    }

    static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /** Runs NeoForge's own provider and every processor's targets(): the class names FML memoizes. */
    static Set<String> census(byte[] nestedJar) throws Exception {
        Path tmp = Files.createTempFile("coremods", ".jar");
        try {
            Files.write(tmp, nestedJar);
            try (URLClassLoader l = new URLClassLoader(new URL[] {tmp.toUri().toURL()}, TierAGen.class.getClassLoader())) {
                Class<?> provider = Class.forName("net.neoforged.neoforge.coremods.NeoForgeCoreMod", true, l);
                Class<?> ctx = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessorProvider$Context", true, l);
                Class<?> col = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessorProvider$Collector", true, l);
                List<Object> procs = new ArrayList<>();
                Object collector = Proxy.newProxyInstance(l, new Class<?>[] {col}, (p, m, a) -> {
                    if (m.getName().equals("add")) {
                        procs.add(a[0]);
                    }
                    return null;
                });
                Object instance = provider.getConstructor().newInstance();
                provider.getMethod("createProcessors", ctx, col).invoke(instance, ctx.getConstructor().newInstance(), collector);
                Set<String> out = new TreeSet<>();
                for (Object p : procs) {
                    Method targets = p.getClass().getMethod("targets");
                    for (Object t : (Collection<?>) targets.invoke(p)) {
                        out.add((String) t.getClass().getMethod("className").invoke(t));
                    }
                }
                return out;
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
