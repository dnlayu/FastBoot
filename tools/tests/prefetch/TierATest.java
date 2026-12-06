// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import net.dnlayu.fastboot.prefetch.core.Pins;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * R4 fix 1 (tier A pins the WHOLE JustEnoughCharacters nested coremod jar) against the real builds, on the product's
 * {@link TierA} and {@link Pins}: for every JEch build of 1.21.9-26.3, the nested jar matches its pinned set and the real
 * {@code JechCoreMod} (constructed over FML 12's {@code FMLPaths}) passes the runtime checks, rule N, and selects its
 * targets through the SPI; a changed class, a removed class, a changed services file and a third-party
 * {@code Transformer} provider are each refused. The mechanical audit (R4's "mechanise the property") holds for every
 * pinned set: each provider's {@code targetClasses()} is {@code getstatic f; areturn} over a static final written only
 * in {@code <clinit>}, or {@code ConfigurableTransformer}'s {@code unmodifiableSet(targets.keySet())} over a final
 * field written only in {@code <init>}; {@code JechCoreMod} and {@code JechClassTransformer} equal the hand-proved
 * bytes (27513a37..., aa468ce7...) in every set.
 *
 * <pre>TierATest &lt;work dir&gt; &lt;JustEnoughCharacters jars...&gt;</pre>
 */
public final class TierATest {
    static int pass;
    static int fail;
    static final String NESTED = "META-INF/jarjar/JustEnoughCharacters.coremod-neoforge.jar";
    static final String CORE = "me.towdium.jecharacters.coremod.JechCoreMod";
    static final TierV.Access ACCESS = new TierV.Access() {
        @Override
        public MethodHandles.Lookup lookup(Class<?> c) throws ReflectiveOperationException {
            return MethodHandles.privateLookupIn(c, MethodHandles.lookup());
        }
    };

    static void check(boolean ok, String what) {
        if (ok) {
            pass++;
            System.out.println("PASS: " + what);
        } else {
            fail++;
            System.out.println("FAIL: " + what);
        }
    }

    public static void main(String[] a) throws Throwable {
        Path work = Path.of(a[0]);
        Files.createDirectories(work);
        Pins pins = Pins.load();
        Class.forName("net.neoforged.fml.loading.FMLPaths").getMethod("loadAbsolutePaths", Path.class)
                .invoke(null, work.resolve("game"));
        Set<String> setsSeen = new HashSet<>();
        for (int i = 1; i < a.length; i++) {
            Path jar = Path.of(a[i]);
            String label = jar.getFileName().toString();
            byte[] nested;
            try (ZipFile z = new ZipFile(jar.toFile())) {
                nested = z.getInputStream(z.getEntry(NESTED)).readAllBytes();
            }
            check(pins.matchJar(TierA.JECH, nested) != null, label + ": the nested coremod jar is a pinned set");
            Path n = work.resolve("n" + i + ".jar");
            Files.write(n, nested);
            Object core = construct(n, null);
            String set;
            try {
                set = TierA.checkJech(core, pins, ACCESS);
            } catch (TierV.Reject e) {
                set = null;
                check(false, label + ": tier A refused: " + e.getMessage());
            }
            check(set != null, label + ": tier A passes (set " + set + "; runtime classes, elements, provider targets)");
            check(TierV.ruleN(core, pnameClass(), ACCESS) == null, label + ": rule N (new ProcessorName(ldc, ldc))");
            check(TierV.verify(core, TierV.CP, ACCESS).refusal != null, label + ": strict tier V refuses JechCoreMod (HashSet): tier A is needed");
            Set<?> targets = (Set<?>) TierA.read(ACCESS, core, "targets");
            String any = targets.isEmpty() ? null : (String) targets.iterator().next();
            check(any != null && TierVTest.Eval.cp(core, any) && !TierVTest.Eval.cp(core, "a.B"),
                    label + ": selects its targets through the SPI (" + targets.size() + " names), not others");
            if (set != null && setsSeen.add(set)) {
                audit(core.getClass().getClassLoader(), pins, set, label);
                negatives(work, i, nested, pins, label);
            }
        }
        check(setsSeen.size() >= 5, "every pinned JustEnoughCharacters set was exercised (" + setsSeen.size() + ")");
        System.out.println("tier A: " + pass + " checks passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static Class<?> pnameClass() throws ClassNotFoundException {
        return Class.forName("net.neoforged.neoforgespi.transformation.ProcessorName");
    }

    static Object construct(Path nested, Path extra) throws Exception {
        URL[] urls = extra == null ? new URL[] {nested.toUri().toURL()} : new URL[] {nested.toUri().toURL(), extra.toUri().toURL()};
        URLClassLoader l = new URLClassLoader(urls, TierATest.class.getClassLoader());
        return Class.forName(CORE, true, l).getConstructor().newInstance();
    }

    /** Changed class, removed class, changed services file, third-party provider: each refused. */
    static void negatives(Path work, int i, byte[] nested, Pins pins, String label) throws Exception {
        byte[] changed = rewrite(nested, "me/towdium/jecharacters/asm/transformers/EqualsTransformer.class", null, true);
        check(pins.matchJar(TierA.JECH, changed) == null, label + ": a changed class is not an audited build");
        byte[] removed = rewrite(nested, "me/towdium/jecharacters/asm/transformers/RegExpTransformer.class", null, false);
        check(pins.matchJar(TierA.JECH, removed) == null, label + ": a removed class is not an audited build");
        byte[] services = rewrite(nested, "META-INF/services/me.towdium.jecharacters.asm.Transformer",
                "me.towdium.jecharacters.asm.transformers.ContainsTransformer\n".getBytes(StandardCharsets.UTF_8), true);
        check(pins.matchJar(TierA.JECH, services) == null, label + ": a changed services file is not an audited build");
        Path ch = work.resolve("changed" + i + ".jar");
        Files.write(ch, changed);
        try {
            TierA.checkJech(construct(ch, null), pins, ACCESS);
            check(false, label + ": the changed jar was accepted at runtime");
        } catch (TierV.Reject e) {
            check(e.getMessage().contains("not an audited"), label + ": runtime whole-jar check refuses the changed jar");
        }
        // a third-party Transformer provider visible to the coremod's loader (R4 finding 1's scenario)
        Path evil = work.resolve("evil" + i + ".jar");
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("evil/EvilTransformer.class", EvilProvider.bytes());
        e.put("META-INF/services/me.towdium.jecharacters.asm.Transformer", "evil.EvilTransformer\n".getBytes(StandardCharsets.UTF_8));
        fbtest.Fixtures.jar(evil, "Manifest-Version: 1.0\r\n\r\n", e);
        Path n = work.resolve("n" + i + ".jar");
        Object core = construct(n, evil);
        try {
            TierA.checkJech(core, pins, ACCESS);
            check(false, label + ": a third-party provider was accepted");
        } catch (TierV.Reject r) {
            check(r.getMessage().contains("evil.EvilTransformer"), label + ": a third-party Transformer provider is refused: " + r.getMessage());
        }
    }

    static byte[] rewrite(byte[] jar, String entry, byte[] replacement, boolean keep) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar)); ZipOutputStream out = new ZipOutputStream(bos)) {
            ZipEntry z;
            while ((z = in.getNextEntry()) != null) {
                byte[] b = in.readAllBytes();
                if (z.getName().equals(entry)) {
                    if (!keep) {
                        continue;
                    }
                    if (replacement != null) {
                        b = replacement;
                    } else {
                        b = b.clone();
                        b[b.length - 1] ^= 1; // a different class file (the last attribute byte)
                    }
                }
                out.putNextEntry(new ZipEntry(z.getName()));
                out.write(b);
                out.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    /** R4's mechanical property for every provider of a set, plus the two hand-proved classes' hashes. */
    static void audit(ClassLoader l, Pins pins, String set, String label) throws Exception {
        java.util.List<String> entries = pins.entries(TierA.JECH, set);
        check(entries.contains("me/towdium/jecharacters/coremod/JechCoreMod.class"), "set " + set + " pins JechCoreMod");
        String text = new String(net.dnlayu.fastboot.prefetch.core.Env.ownResource(Pins.RESOURCE), StandardCharsets.UTF_8);
        check(text.contains("entry\t" + TierA.JECH + "\t" + set + "\tme/towdium/jecharacters/coremod/JechCoreMod.class\t27513a37")
                && text.contains("entry\t" + TierA.JECH + "\t" + set + "\tme/towdium/jecharacters/asm/JechClassTransformer.class\taa468ce7"),
                "set " + set + ": JechCoreMod and JechClassTransformer are the hand-proved bytes (27513a37..., aa468ce7...)");
        for (String prov : providers(l)) {
            Class<?> c = Class.forName(prov, false, l);
            Object[] sel = TierV.selectInClasses(c, "targetClasses", "()Ljava/util/Set;");
            check(sel != null, "set " + set + ": " + prov + ".targetClasses() is declared by a class");
            if (sel == null) {
                continue;
            }
            Class<?> d = (Class<?>) sel[0];
            ClassBytes cb = (ClassBytes) sel[1];
            ClassBytes.Member m = (ClassBytes.Member) sel[2];
            int[] ops = ops(cb, m);
            String shape;
            Set<String> written = new HashSet<>();
            if (ops.length == 2 && ops[0] == 0xb2 && ops[1] == 0xb0) {
                String[] ref = cb.ref(cb.u2(m.codeStart + 1));
                ClassBytes.Member f = cb.field(ref[1], ref[2]);
                boolean ok = ref[0].equals(cb.name) && f != null && (f.access & 0x18) == 0x18;
                written.add(ref[1] + ":" + ref[2]);
                shape = ok ? "getstatic static-final; areturn" : null;
            } else if (ops.length == 5 && ops[0] == 0x2a && ops[1] == 0xb4 && ops[2] == 0xb9 && ops[3] == 0xb8 && ops[4] == 0xb0) {
                String[] get = cb.ref(cb.u2(m.codeStart + 2));
                String[] keys = cb.ref(cb.u2(m.codeStart + 5));
                String[] wrap = cb.ref(cb.u2(m.codeStart + 10));
                ClassBytes.Member f = cb.field(get[1], get[2]);
                boolean ok = get[0].equals(cb.name) && f != null && (f.access & 0x10) != 0 && get[2].equals("Ljava/util/Map;")
                        && (keys[0] + "." + keys[1]).equals("java/util/Map.keySet")
                        && (wrap[0] + "." + wrap[1]).equals("java/util/Collections.unmodifiableSet");
                written.add(get[1] + ":" + get[2]);
                shape = ok ? "unmodifiableSet(final Map field .keySet())" : null;
            } else {
                shape = null;
            }
            String nest;
            try {
                TierV.nestScan(d, cb, written, false);
                nest = null;
            } catch (TierV.Reject r) {
                nest = r.getMessage();
            }
            check(shape != null && nest == null, "set " + set + ": " + prov + ".targetClasses() = " + shape
                    + (nest == null ? ", field written only in the initialiser" : ", " + nest));
        }
    }

    static int[] ops(ClassBytes cb, ClassBytes.Member m) {
        java.util.List<Integer> l = new java.util.ArrayList<>();
        for (int pc = 0; pc < m.codeLength; pc += Insn.length(cb.b, m.codeStart, pc)) {
            l.add(cb.u1(m.codeStart + pc));
        }
        int[] r = new int[l.size()];
        for (int i = 0; i < r.length; i++) {
            r[i] = l.get(i);
        }
        return r;
    }

    static java.util.List<String> providers(ClassLoader l) throws Exception {
        java.util.List<String> out = new java.util.ArrayList<>();
        try (var in = l.getResourceAsStream("META-INF/services/me.towdium.jecharacters.asm.Transformer")) {
            for (String s : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    /** {@code public class evil.EvilTransformer implements Transformer { public Set targetClasses() { return Set.of(); } }} */
    static final class EvilProvider {
        static byte[] bytes() {
            org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
            int pub = org.objectweb.asm.Opcodes.ACC_PUBLIC;
            cw.visit(org.objectweb.asm.Opcodes.V17, pub | org.objectweb.asm.Opcodes.ACC_SUPER, "evil/EvilTransformer", null,
                    "java/lang/Object", new String[] {"me/towdium/jecharacters/asm/Transformer"});
            org.objectweb.asm.MethodVisitor mv = cw.visitMethod(pub, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            mv = cw.visitMethod(pub, "targetClasses", "()Ljava/util/Set;", null, null);
            mv.visitCode();
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESTATIC, "java/util/Set", "of", "()Ljava/util/Set;", true);
            mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            return cw.toByteArray();
        }
    }
}
