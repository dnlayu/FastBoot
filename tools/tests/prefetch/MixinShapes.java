// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package fbtest;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;

/**
 * The shapes MixinSnapshot (C4, U5) reads, on every allow-listed FabricMC Mixin build (0.14.0, 0.15.2, 0.16.4 for
 * NeoForge 21.1 on path ML, with the ModLauncher glue; 0.16.5, 0.17.0-0.17.5): each
 * field exists with the expected type, the environment API exists, and MixinProcessor constructs only the
 * coprocessors the snapshot knows (any other makes the snapshot refuse). Loads classes without initialising them.
 * Usage: MixinShapes &lt;sponge-mixin jar&gt;...
 */
public final class MixinShapes {
    static int passed;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("mixin shapes FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    static Field field(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    return f;
                }
            }
        }
        return null;
    }

    static boolean has(Class<?> c, String name, Class<?> type) {
        Field f = field(c, name);
        return f != null && !Modifier.isStatic(f.getModifiers()) && type.isAssignableFrom(f.getType());
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) {
            Path jar = Path.of(a);
            String v = jar.getFileName().toString().replaceAll("^sponge-mixin-|\\+mixin.*$", "");
            try (URLClassLoader l = new URLClassLoader(new URL[] {jar.toUri().toURL()}, MixinShapes.class.getClassLoader())) {
                String t = "org.spongepowered.asm.mixin.transformer.";
                Class<?> transformer = Class.forName(t + "MixinTransformer", false, l);
                Class<?> processor = Class.forName(t + "MixinProcessor", false, l);
                Class<?> config = Class.forName(t + "MixinConfig", false, l);
                Class<?> env = Class.forName("org.spongepowered.asm.mixin.MixinEnvironment", false, l);
                check(field(transformer, "processor") != null && field(transformer, "processor").getType() == processor,
                        v + ": MixinTransformer.processor is the MixinProcessor");
                check(has(processor, "currentEnvironment", env) && field(processor, "transformedCount").getType() == int.class
                                && field(processor, "errorState").getType() == boolean.class && has(processor, "configs", List.class)
                                && has(processor, "coprocessors", Collection.class),
                        v + ": MixinProcessor currentEnvironment/transformedCount/errorState/configs/coprocessors");
                check(has(config, "mixinPackage", String.class) && has(config, "mixinMapping", Map.class),
                        v + ": MixinConfig mixinPackage/mixinMapping");
                Method m1 = env.getMethod("getCurrentEnvironment");
                Method m2 = env.getMethod("getActiveTransformer");
                Method m3 = env.getMethod("getCompatibilityLevel");
                Method m4 = env.getMethod("getPhase");
                check(Modifier.isStatic(m1.getModifiers()) && !Modifier.isStatic(m2.getModifiers()) && Modifier.isStatic(m3.getModifiers())
                                && m4 != null && Class.forName("org.spongepowered.asm.util.LanguageFeatures", false, l)
                                .getField("METHODS_IN_INTERFACES").getType() == int.class
                                && m3.getReturnType().getMethod("supports", int.class).getReturnType() == boolean.class,
                        v + ": MixinEnvironment API and LanguageFeatures.METHODS_IN_INTERFACES");
                Set<String> known = Set.of("MixinCoprocessorPassthrough", "MixinCoprocessorSyntheticInner",
                        "MixinCoprocessorAccessor", "MixinCoprocessorNestHost");
                Set<String> made = new TreeSet<>();
                byte[] b;
                try (ZipFile z = new ZipFile(jar.toFile())) {
                    b = z.getInputStream(z.getEntry("org/spongepowered/asm/mixin/transformer/MixinProcessor.class")).readAllBytes();
                }
                String text = new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
                java.util.regex.Matcher mm = java.util.regex.Pattern.compile("MixinCoprocessor[A-Za-z]+").matcher(text);
                while (mm.find()) {
                    if (!mm.group().equals("MixinCoprocessors")) {
                        made.add(mm.group());
                    }
                }
                check(known.containsAll(made) && made.contains("MixinCoprocessorNestHost") && made.contains("MixinCoprocessorAccessor"),
                        v + ": MixinProcessor names only known coprocessors " + made);
                Class<?> nh = Class.forName(t + "MixinCoprocessorNestHost", false, l);
                Class<?> acc = Class.forName(t + "MixinCoprocessorAccessor", false, l);
                check(has(nh, "nestHosts", Map.class) && has(acc, "accessorMixins", Map.class),
                        v + ": NestHost.nestHosts and Accessor.accessorMixins are maps");
                if (made.contains("MixinCoprocessorSyntheticInner")) {
                    Class<?> si = Class.forName(t + "MixinCoprocessorSyntheticInner", false, l);
                    check(has(si, "syntheticInnerClasses", Collection.class), v + ": SyntheticInner.syntheticInnerClasses");
                }
                if (v.startsWith("0.14.") || v.startsWith("0.15.")) {
                    // no couldTransformClass before 0.16: on ML the replica stands for applyMixins' no-change condition
                    Method apply = processor.getDeclaredMethod("applyMixins", env, String.class,
                            Class.forName("org.objectweb.asm.tree.ClassNode", false, l));
                    check(Modifier.isSynchronized(apply.getModifiers()), v + ": applyMixins is synchronized on the processor");
                } else {
                    Method could = processor.getDeclaredMethod("couldTransformClass", env, String.class);
                    check(Modifier.isSynchronized(could.getModifiers()), v + ": couldTransformClass is synchronized on the processor");
                }
                if (v.startsWith("0.14.") || v.startsWith("0.15.") || v.equals("0.16.4")) {
                    mlShapes(v, l);
                }
            }
        }
        System.out.println("mixin shapes: " + passed + " checks passed");
    }

    /**
     * Path ML (NeoForge 21.1 ships 0.14.0, 0.15.2, 0.16.4): what MlChecks reads (C5) and P writes. The ModLauncher
     * plugin's {@code processors} list, the handler's {@code transformer}, the tracker's two sets, and the tracker's
     * {@code handlesClass}/{@code processClass} doing exactly one {@code contains} under {@code invalidClasses} and one
     * {@code add} under {@code loadedClasses} (P replicates those two operations in phase B). Needs ModLauncher on the
     * class path (the classes implement its SPI).
     */
    static void mlShapes(String v, ClassLoader l) throws Exception {
        String s = "org.spongepowered.asm.";
        Class<?> legacy = Class.forName(s + "launch.MixinLaunchPluginLegacy", false, l);
        Class<?> plugin = Class.forName(s + "launch.MixinLaunchPlugin", false, l);
        Class<?> handler = Class.forName(s + "service.modlauncher.MixinTransformationHandler", false, l);
        Class<?> tracker = Class.forName(s + "service.modlauncher.ModLauncherClassTracker", false, l);
        Field procs = legacy.getDeclaredField("processors");
        check(procs.getType() == List.class && Modifier.isFinal(procs.getModifiers()) && plugin.getSuperclass() == legacy,
                v + " (ML): MixinLaunchPluginLegacy.processors is a final List; MixinLaunchPlugin extends it");
        check(handler.getDeclaredField("transformer").getType().getName().equals(s + "mixin.transformer.IMixinTransformer"),
                v + " (ML): MixinTransformationHandler.transformer is the IMixinTransformer");
        Field inv = tracker.getDeclaredField("invalidClasses");
        Field loaded = tracker.getDeclaredField("loadedClasses");
        check(inv.getType() == Set.class && loaded.getType() == Set.class && Modifier.isFinal(inv.getModifiers())
                && Modifier.isFinal(loaded.getModifiers()), v + " (ML): tracker invalidClasses/loadedClasses are final Sets");
        Method hc = tracker.getDeclaredMethod("handlesClass", Class.forName("org.objectweb.asm.Type", false, l), boolean.class, String.class);
        check(!Modifier.isSynchronized(hc.getModifiers()), v + " (ML): tracker.handlesClass takes only the invalidClasses monitor");
    }
}
