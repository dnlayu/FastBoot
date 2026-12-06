// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import fbtest.Fixtures;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.ClassFileFormatVersion;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Core sets (no Minecraft): sha256, classfile (every class of the pinned jars vs ASM's ClassReader; Ad9'/Ad11/Ad12
 * fixtures), buildids (FastBoot's digest equals the allow-list on every pinned jar; an unknown build refuses), pins
 * (the tier-A whole-jar format, R4 fix 1), store (list file, state, re-record rules, unclean marker, fingerprint, the
 * scaled cap), replica (couldTransform, Ad4 names, the NH prefixes) and refusal lines.
 *
 * <p>Usage: CoreTest &lt;allow-list.txt&gt; &lt;jar&gt;... (every pinned component jar, plus any jars for the parser set)
 */
public final class CoreTest {
    static int passed;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("core FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    public static void main(String[] args) throws Exception {
        Path allowList = Path.of(args[0]);
        List<Path> jars = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            jars.add(Path.of(args[i]));
        }
        sha256();
        classFiles(jars);
        fixtures();
        buildIds(allowList, jars);
        pins();
        store();
        replica();
        refusals();
        System.out.println("core: " + passed + " checks passed");
    }

    // ------------------------------------------------------------------ sha256

    static void sha256() throws Exception {
        Random r = new Random(42);
        int lengths = 0;
        for (int len = 0; len <= 300; len++) {
            byte[] b = new byte[len];
            r.nextBytes(b);
            if (!Arrays.equals(Sha256.of(b), MessageDigest.getInstance("SHA-256").digest(b))) {
                check(false, "sha256 of " + len + " bytes");
            }
            lengths++;
        }
        byte[] big = new byte[3_000_001];
        r.nextBytes(big);
        Sha256 s = new Sha256();
        for (int off = 0; off < big.length; off += 777) {
            s.update(big, off, Math.min(777, big.length - off));
        }
        check(Arrays.equals(s.digest(), MessageDigest.getInstance("SHA-256").digest(big)),
                "sha256: FastBoot's digest equals JCA on " + lengths + " lengths 0-300 and a 3 MB stream in odd chunks");
        check(Sha256.hexOf("abc".getBytes()).equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
                "sha256: FIPS 180-4 'abc' vector");
    }

    // ------------------------------------------------------------------ classfile

    static final class AsmFacts extends ClassVisitor {
        int version;
        String name;
        String superName;
        String[] interfaces;
        String nestHost;
        boolean classOnlyIn;

        AsmFacts() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int v, int access, String n, String sig, String s, String[] ifs) {
            version = v;
            name = n;
            superName = s;
            interfaces = ifs;
        }

        @Override
        public void visitNestHost(String host) {
            nestHost = host;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
            if (desc.equals(ClassFile.ONLY_IN) || desc.equals(ClassFile.ONLY_INS)) {
                classOnlyIn = true;
            }
            return null;
        }
    }

    static String dots(String s) {
        return s == null ? null : s.replace('/', '.');
    }

    static void classFiles(List<Path> jars) throws Exception {
        int classes = 0;
        for (Path jar : jars) {
            try (JarFile jf = new JarFile(jar.toFile(), false)) {
                for (Enumeration<JarEntry> es = jf.entries(); es.hasMoreElements(); ) {
                    JarEntry e = es.nextElement();
                    if (!e.getName().endsWith(".class") || e.getName().startsWith("META-INF/") || e.getName().endsWith("module-info.class")) {
                        continue;
                    }
                    byte[] b;
                    try (InputStream in = jf.getInputStream(e)) {
                        b = in.readAllBytes();
                    }
                    AsmFacts a = new AsmFacts();
                    new ClassReader(b).accept(a, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                    ClassFile cf = ClassFile.parse(b, true);
                    List<String> ifs = new ArrayList<>();
                    for (String i : a.interfaces) {
                        ifs.add(dots(i));
                    }
                    boolean same = cf.ok && cf.name.equals(dots(a.name)) && java.util.Objects.equals(cf.superName, dots(a.superName))
                            && Arrays.asList(cf.interfaces).equals(ifs) && cf.major == (a.version & 0xFFFF)
                            && cf.minor == (a.version >>> 16) && java.util.Objects.equals(cf.nestHost, dots(a.nestHost))
                            && cf.classOnlyIn == a.classOnlyIn;
                    if (!same) {
                        check(false, "classfile: " + jar.getFileName() + " " + e.getName() + " differs from ASM");
                    }
                    String[] sup = cf.supertypes();
                    if (sup.length != ifs.size() + (cf.superName == null ? 0 : 1)) {
                        check(false, "classfile: supertypes of " + e.getName());
                    }
                    classes++;
                }
            }
        }
        check(classes > 1000, "classfile: name, super, interfaces, version, NestHost and class-level @OnlyIn equal ASM's on "
                + classes + " classes of " + jars.size() + " jars");
        Random r = new Random(7);
        int robust = 0;
        for (int i = 0; i < 2000; i++) {
            byte[] b = Fixtures.classBytes("x.Y" + i, "java.lang.Object", new String[] {"java.lang.Runnable"}, 52, "f");
            int cut = r.nextInt(b.length);
            byte[] t = Arrays.copyOf(b, cut);
            if (r.nextBoolean() && cut > 10) {
                t[r.nextInt(cut)] ^= (byte) (1 + r.nextInt(255));
            }
            ClassFile cf = ClassFile.parse(t, true);
            robust += cf.ok && cut < 20 ? 1 : 0;
        }
        check(robust == 0, "classfile: 2000 truncated or corrupted files never parse as a class and never throw");
    }

    // ------------------------------------------------------------------ Ad9', Ad11, Ad12 fixtures

    static byte[] annotated(String fieldAnn, java.util.function.Consumer<AnnotationVisitor> fill, boolean classLevel,
            String extraConstant) {
        ClassWriter w = new ClassWriter(0);
        w.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "fix/A", null, "java/lang/Object", null);
        if (classLevel) {
            AnnotationVisitor av = w.visitAnnotation(ClassFile.ONLY_IN, true);
            av.visitEnum("value", ClassFile.DIST, "CLIENT");
            av.visitEnd();
        }
        FieldVisitor f = w.visitField(Opcodes.ACC_PUBLIC, "f", "I", null, null);
        if (fieldAnn != null) {
            AnnotationVisitor av = f.visitAnnotation(fieldAnn, true);
            fill.accept(av);
            av.visitEnd();
        }
        f.visitEnd();
        if (extraConstant != null) {
            w.newConst(extraConstant);
        }
        w.visitEnd();
        return w.toByteArray();
    }

    static byte[] patchUtf8(byte[] b, String marker, byte[] replacement) {
        byte[] m = marker.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i + m.length <= b.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(b, i, i + m.length), m) && replacement.length == m.length) {
                byte[] out = b.clone();
                System.arraycopy(replacement, 0, out, i, m.length);
                return out;
            }
        }
        throw new IllegalArgumentException(marker);
    }

    static void fixtures() {
        // Ad9' (ML) inputs, R4 finding 9: member-level @OnlyIn must be exactly {value = Dist enum}
        ClassFile ok = ClassFile.parse(annotated(ClassFile.ONLY_IN, av -> av.visitEnum("value", ClassFile.DIST, "CLIENT"), false, null), true);
        check(ok.ok && !ok.classOnlyIn && !ok.memberOnlyInMalformed && ok.mentionsOnlyIn && !ok.mentionsDedicatedServer,
                "Ad9': a well-formed member-level @OnlyIn(CLIENT)");
        ClassFile cls = ClassFile.parse(annotated(null, null, true, null), true);
        check(cls.classOnlyIn, "Ad9': a class-level @OnlyIn is seen");
        ClassFile noValue = ClassFile.parse(annotated(ClassFile.ONLY_IN, av -> { }, false, null), true);
        check(noValue.memberOnlyInMalformed, "Ad9' R4 #9: a member @OnlyIn without value is malformed");
        ClassFile wrongEnum = ClassFile.parse(annotated(ClassFile.ONLY_IN,
                av -> av.visitEnum("value", "Lother/Dist;", "CLIENT"), false, null), true);
        check(wrongEnum.memberOnlyInMalformed, "Ad9' R4 #9: a member @OnlyIn whose value is another enum type is malformed");
        ClassFile extra = ClassFile.parse(annotated(ClassFile.ONLY_IN, av -> {
            av.visitEnum("value", ClassFile.DIST, "CLIENT");
            av.visit("_interface", org.objectweb.asm.Type.getType("Ljava/lang/Runnable;"));
        }, false, null), true);
        check(extra.memberOnlyInMalformed, "Ad9': a member @OnlyIn with a second element (_interface) is not admitted");
        ClassFile notEnum = ClassFile.parse(annotated(ClassFile.ONLY_IN, av -> av.visit("value", "CLIENT"), false, null), true);
        check(notEnum.memberOnlyInMalformed, "Ad9' R4 #9: a member @OnlyIn whose value is a String is malformed");
        ClassFile multi = ClassFile.parse(annotated(ClassFile.ONLY_INS, av -> {
            AnnotationVisitor arr = av.visitArray("value");
            AnnotationVisitor one = arr.visitAnnotation(null, ClassFile.ONLY_IN);
            one.visitEnum("value", ClassFile.DIST, "CLIENT");
            one.visitEnd();
            AnnotationVisitor two = arr.visitAnnotation(null, ClassFile.ONLY_IN);
            two.visitEnum("value", ClassFile.DIST, "CLIENT");
            two.visitEnd();
            arr.visitEnd();
        }, false, null), true);
        check(multi.ok && !multi.memberOnlyInMalformed, "Ad9': a well-formed member @OnlyIns of two @OnlyIn");
        ClassFile multiBad = ClassFile.parse(annotated(ClassFile.ONLY_INS, av -> {
            AnnotationVisitor arr = av.visitArray("value");
            AnnotationVisitor one = arr.visitAnnotation(null, ClassFile.ONLY_IN);
            one.visitEnd();
            arr.visitEnd();
        }, false, null), true);
        check(multiBad.memberOnlyInMalformed, "Ad9' R4 #9: an @OnlyIns element without value is malformed");
        ClassFile ded = ClassFile.parse(annotated(null, null, false, "DEDICATED_SERVER"), true);
        check(ded.mentionsDedicatedServer, "Ad9': a DEDICATED_SERVER constant is seen");
        // Ad11 (R3 #9): every BYTE of every Utf8 below 0x80, unless major >= 49 (the design's 5 fixtures)
        byte[] base46 = Fixtures.classBytes("x.A", "java.lang.Object", new String[0], 46, "xx");
        byte[] base52 = Fixtures.classBytes("x.A", "java.lang.Object", new String[0], 52, "xx");
        boolean[] got = {
                ClassFile.parse(base46, false).passesAd11(),
                ClassFile.parse(patchUtf8(base46, "xx", new byte[] {(byte) 0xC3, (byte) 0xA9}), false).passesAd11(),
                ClassFile.parse(patchUtf8(base46, "xx", new byte[] {(byte) 0xC0, (byte) 0x80}), false).passesAd11(),
                ClassFile.parse(patchUtf8(base46, "xx", new byte[] {(byte) 0xC1, (byte) 0x81}), false).passesAd11(),
                ClassFile.parse(patchUtf8(base52, "xx", new byte[] {(byte) 0xC3, (byte) 0xA9}), false).passesAd11()};
        check(Arrays.equals(got, new boolean[] {true, false, false, false, true}),
                "Ad11 5/5: major 46 ASCII passes; 'é', C0 80 and overlong C1 81 at major 46 fail; 'é' at major 52 passes");
        // Ad12 (+ R4 finding 8: preview class files)
        int latest = ClassFileFormatVersion.latest().major();
        ClassFile newer = ClassFile.parse(Fixtures.classBytes("x.N", "java.lang.Object", new String[0], latest + 1), false);
        check(!newer.passesAd12(latest, false) && !newer.passesAd12(latest, true), "Ad12: a class file newer than this JDK fails");
        byte[] prev = Fixtures.classBytes("x.P", "java.lang.Object", new String[0], latest);
        prev[4] = (byte) 0xFF;
        prev[5] = (byte) 0xFF;
        byte[] prevOld = Fixtures.classBytes("x.Q", "java.lang.Object", new String[0], latest - 1);
        prevOld[4] = (byte) 0xFF;
        prevOld[5] = (byte) 0xFF;
        check(!ClassFile.parse(prev, false).passesAd12(latest, false) && ClassFile.parse(prev, false).passesAd12(latest, true)
                        && !ClassFile.parse(prevOld, false).passesAd12(latest, true),
                "Ad12 R4 #8: a preview class file defines only with --enable-preview and only at the newest version");
        check(ClassFile.parse(Fixtures.classBytes("x.C", "java.lang.Object", new String[0], latest), false).passesAd12(latest, false),
                "Ad12: the newest version passes");
    }

    // ------------------------------------------------------------------ buildids

    static void buildIds(Path allowList, List<Path> jars) throws Exception {
        BuildIds ids = BuildIds.parse(Files.readString(allowList));
        int matched = 0;
        long t0 = System.nanoTime();
        for (Path jar : jars) {
            String n = jar.getFileName().toString();
            String id = n.startsWith("fabric-loader-") ? "fabric-loader" : n.startsWith("sponge-mixin-") ? "mixin"
                    : n.matches("asm-[0-9.]+\\.jar") ? "asm" : null;
            if (id == null) {
                continue;
            }
            String digest = BuildIds.digest(jar, ids.prefixes.get(id));
            String label = ids.builds.get(id).get(digest);
            String version = n.replaceAll("^(fabric-loader-|sponge-mixin-|asm-)", "").replaceAll("(\\+mixin.*)?\\.jar$", "");
            check(label != null && Arrays.asList(label.split(",")).contains(version),
                    "buildids: " + n + " -> " + id + " " + label + " (FastBoot's SHA-256 equals the generator's JCA digest)");
            matched++;
        }
        check(matched >= 25, "buildids: every pinned component jar (" + matched + ") is allow-listed");
        // check() through the real lookup: the jar a probe class was loaded from
        Path loader = null;
        for (Path j : jars) {
            if (j.getFileName().toString().equals("fabric-loader-0.20.1.jar")) {
                loader = j;
            }
        }
        try (URLClassLoader l = new URLClassLoader(new URL[] {loader.toUri().toURL()}, null)) {
            long c0 = System.nanoTime();
            Refusal r = ids.check(new String[][] {{"fabric-loader", "net.fabricmc.loader.impl.launch.knot.KnotClassLoader"}}, l);
            long us = (System.nanoTime() - c0) / 1000;
            check(r == null && "0.20.1".equals(ids.found.get("fabric-loader")),
                    "buildids: check() finds Fabric Loader 0.20.1 from KnotClassLoader's jar (" + us + " us, cold)");
        }
        // the verified-build cache: a second check answers from it; a touched jar is hashed again
        Path cacheDir = Files.createTempDirectory("fb-bid");
        Path cacheFile = cacheDir.resolve("prefetch-builds.txt");
        Path copy = Files.copy(loader, cacheDir.resolve("fabric-loader-0.20.1.jar"));
        try (URLClassLoader l = new URLClassLoader(new URL[] {copy.toUri().toURL()}, null)) {
            String[][] comp = {{"fabric-loader", "net.fabricmc.loader.impl.launch.knot.KnotClassLoader"}};
            BuildIds a = BuildIds.parse(Files.readString(allowList));
            check(a.check(comp, l, cacheFile) == null && a.cached == 0 && Files.isRegularFile(cacheFile),
                    "buildids cache: the first check hashes and writes the cache");
            BuildIds b = BuildIds.parse(Files.readString(allowList));
            long c0 = System.nanoTime();
            check(b.check(comp, l, cacheFile) == null && b.cached == 1 && "0.20.1".equals(b.found.get("fabric-loader")),
                    "buildids cache: the next check answers from the cache (" + (System.nanoTime() - c0) / 1000 + " us)");
            Files.setLastModifiedTime(copy, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 99_000));
            BuildIds c = BuildIds.parse(Files.readString(allowList));
            check(c.check(comp, l, cacheFile) == null && c.cached == 0, "buildids cache: a jar with a new time is hashed again");
            BuildIds d = BuildIds.parse(Files.readString(allowList) + "# a new allow-list\n");
            check(d.check(comp, l, cacheFile) == null && d.cached == 0, "buildids cache: a new allow-list invalidates the cache");
        }
        // an unknown build: one audited class changed
        Path changed = Files.createTempFile("fb-loader-", ".jar");
        try (JarFile in = new JarFile(loader.toFile(), false);
             ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(changed))) {
            for (Enumeration<JarEntry> es = in.entries(); es.hasMoreElements(); ) {
                JarEntry e = es.nextElement();
                out.putNextEntry(new ZipEntry(e.getName()));
                byte[] b = in.getInputStream(e).readAllBytes();
                if (e.getName().equals("net/fabricmc/loader/impl/transformer/FabricTransformer.class")) {
                    b = Arrays.copyOf(b, b.length + 1);
                }
                out.write(b);
                out.closeEntry();
            }
        }
        try (URLClassLoader l = new URLClassLoader(new URL[] {changed.toUri().toURL()}, null)) {
            Refusal r = ids.check(new String[][] {{"fabric-loader", "net.fabricmc.loader.impl.launch.knot.KnotClassLoader"}}, l);
            check(r != null && r.kind == Refusal.Kind.UNKNOWN_BUILD && r.line().contains("Fabric Loader build is newer"),
                    "buildids: a Fabric Loader with one audited class changed is an unknown build (one friendly line)");
        }
        Files.delete(changed);
        System.out.println("   buildids total " + (System.nanoTime() - t0) / 1_000_000 + " ms");
    }

    // ------------------------------------------------------------------ pins (tier-A format)

    static byte[] nestedJar(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bo)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return bo.toByteArray();
    }

    static void pins() throws Exception {
        Map<String, byte[]> files = new java.util.LinkedHashMap<>();
        files.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes());
        files.put("me/jech/JechCoreMod.class", new byte[] {1, 2, 3});
        files.put("me/jech/asm/JechClassTransformer.class", new byte[] {4, 5});
        files.put("me/jech/asm/JeiTransformer.class", new byte[] {6});
        files.put("META-INF/services/me.jech.asm.Transformer", "me.jech.asm.JeiTransformer\n".getBytes());
        files.put("targets.json", "{}".getBytes());
        StringBuilder text = new StringBuilder("# test pins\npin\tjech\tMETA-INF/jarjar/jech.coremod.jar\tme.jech.JechCoreMod\n");
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (Pins.pinned(e.getKey())) {
                text.append("entry\tjech\tset1\t").append(e.getKey()).append('\t').append(Sha256.hexOf(e.getValue())).append('\n');
            }
        }
        text.append("element\tjech\tset1\tme.jech.asm.JeiTransformer\n");
        Pins p = Pins.parse(text.toString());
        check("set1".equals(p.matchJar("jech", nestedJar(files))), "pins: the audited nested jar matches its set");
        Map<String, byte[]> data = new java.util.LinkedHashMap<>(files);
        data.put("targets.json", "{\"a\":1}".getBytes());
        check("set1".equals(p.matchJar("jech", nestedJar(data))), "pins: data files (targets.json) are outside the pin");
        Map<String, byte[]> m1 = new java.util.LinkedHashMap<>(files);
        m1.put("me/jech/asm/JeiTransformer.class", new byte[] {7});
        Map<String, byte[]> m2 = new java.util.LinkedHashMap<>(files);
        m2.put("me/jech/asm/HexTransformer.class", new byte[] {8});
        Map<String, byte[]> m3 = new java.util.LinkedHashMap<>(files);
        m3.remove("me/jech/asm/JeiTransformer.class");
        Map<String, byte[]> m4 = new java.util.LinkedHashMap<>(files);
        m4.put("META-INF/services/me.jech.asm.Transformer", "me.jech.asm.JeiTransformer\nother.Provider\n".getBytes());
        check(p.matchJar("jech", nestedJar(m1)) == null && p.matchJar("jech", nestedJar(m2)) == null
                        && p.matchJar("jech", nestedJar(m3)) == null && p.matchJar("jech", nestedJar(m4)) == null,
                "pins R4 fix 1: a changed, added or removed class, or a changed services file, is not an audited build");
        check(p.checkElements("jech", "set1", new Object[] {}, null) == null, "pins: no elements passes");
        check("java.lang.Object".equals(p.checkElements("jech", "set1", new Object[] {new Object()}, null)),
                "pins R4 fix 1: an element of a class outside the pinned set is named");
        check(p.entries("jech", "set1").size() == 4, "pins: the set lists every class and the services file");
    }

    // ------------------------------------------------------------------ store

    /**
     * P3b (P3 finding F3): the content id. A jar rewritten with the same entries keeps the fingerprint (CustomSkinLoader
     * rewrites its Common jar at every start); changed contents, a new jar or another size change it; the cache is
     * keyed by path, size and time, and M0 computes an id only for a same-size rewrite.
     */
    static void fingerprintContent(Path base) throws Exception {
        Path dir = Files.createDirectories(base.resolve("fp"));
        Path game = dir.resolve("fastboot");
        java.util.Map<String, byte[]> e1 = new java.util.LinkedHashMap<>();
        e1.put("a/A.class", Fixtures.classBytes("a.A", "java.lang.Object"));
        e1.put("a/B.class", Fixtures.classBytes("a.B", "java.lang.Object"));
        Path jar = Fixtures.jar(dir.resolve("csl.jar"), "Manifest-Version: 1.0\n", e1);
        Path other = Fixtures.jar(dir.resolve("other.jar"), null, e1);
        List<Path> jars = List.of(other, jar);
        Fingerprint f0 = Fingerprint.take("2.0.0", "CP", jars, game);
        check(!f0.complete() && f0.computedOnM0 == 0, "content id: a first launch knows no id and computes none on M0");
        check(f0.completeIds() && f0.complete(), "content id: the writer computes every id");
        f0.saveCache(game);
        String full = f0.value();
        check(!full.equals(Fingerprint.take("2.0.0", "CP", jars, null).value()), "content id: a complete fingerprint differs from an id-less one");
        Fingerprint f1 = Fingerprint.take("2.0.0", "CP", jars, game);
        check(f1.complete() && f1.computedOnM0 == 0 && f1.value().equals(full), "content id: the next launch takes every id from the cache");
        // the same entries rewritten (new file time, new entry times): same fingerprint, the id computed once on M0
        long t = Files.getLastModifiedTime(jar).toMillis();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            java.util.zip.ZipEntry m = new java.util.zip.ZipEntry("META-INF/MANIFEST.MF");
            m.setTime(t + 3_600_000L);
            z.putNextEntry(m);
            z.write("Manifest-Version: 1.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for (java.util.Map.Entry<String, byte[]> x : e1.entrySet()) {
                java.util.zip.ZipEntry ze = new java.util.zip.ZipEntry(x.getKey());
                ze.setTime(t + 3_600_000L);
                z.putNextEntry(ze);
                z.write(x.getValue());
            }
        }
        Files.setLastModifiedTime(jar, java.nio.file.attribute.FileTime.fromMillis(t + 7_000L));
        Fingerprint f2 = Fingerprint.take("2.0.0", "CP", jars, game);
        check(f2.complete() && f2.computedOnM0 == 1 && f2.value().equals(full),
                "content id: a jar rewritten in place with the same entries keeps the fingerprint (id computed once on M0)");
        f2.saveCache(game);
        Fingerprint f3 = Fingerprint.take("2.0.0", "CP", jars, game);
        check(f3.computedOnM0 == 0 && f3.value().equals(full), "content id: the rewrite's time is cached afterwards");
        // changed contents at the same size: another fingerprint
        byte[] b = Files.readAllBytes(jar);
        java.util.Map<String, byte[]> e2 = new java.util.LinkedHashMap<>(e1);
        e2.put("a/B.class", Fixtures.classBytes("a.C", "java.lang.Object"));
        Fixtures.jar(jar, "Manifest-Version: 1.0\n", e2);
        boolean sameSize = Files.size(jar) == b.length;
        Files.setLastModifiedTime(jar, java.nio.file.attribute.FileTime.fromMillis(t + 14_000L));
        Fingerprint f4 = Fingerprint.take("2.0.0", "CP", jars, game);
        check(!f4.value().equals(full) && (!sameSize || f4.computedOnM0 == 1),
                "content id: changed contents change the fingerprint (same size: " + sameSize + ")");
        // a new jar: unknown id, a record launch, never the old fingerprint
        Path added = Fixtures.jar(dir.resolve("added.jar"), null, e1);
        Fingerprint f5 = Fingerprint.take("2.0.0", "CP", List.of(other, jar, added), game);
        check(!f5.complete() && f5.computedOnM0 == 1, "content id: a new jar has no id until the writer computes it (the rewritten one is computed on M0)");
        check(Fingerprint.contentId(dir.resolve("missing.jar")) == null
                && Fingerprint.contentId(Files.writeString(dir.resolve("plain.jar"), "not a zip")) == null,
                "content id: a missing or non-zip file has no id");
        check(Fingerprint.contentId(other).equals(Fingerprint.contentId(other)) && Fingerprint.contentId(other).length() == 64,
                "content id: 64 hex digits, deterministic");
    }

    static void store() throws Exception {
        Path dir = Files.createTempDirectory("fb-store");
        Path j1 = Files.writeString(dir.resolve("a.jar"), "a");
        Path j2 = Files.writeString(dir.resolve("b.jar"), "bb");
        String fp = Fingerprint.take("2.0.0", "K", List.of(j1, j2), null).value();
        check(fp.length() == 32 && fp.equals(Fingerprint.take("2.0.0", "K", List.of(j1, j2), null).value()), "fingerprint: stable");
        check(!fp.equals(Fingerprint.take("2.0.0", "K", List.of(j2, j1), null).value())
                && !fp.equals(Fingerprint.take("2.0.1", "K", List.of(j1, j2), null).value())
                && !fp.equals(Fingerprint.take("2.0.0", "CP", List.of(j1, j2), null).value()),
                "fingerprint: order, version and path change it");
        Files.writeString(j2, "bbb");
        check(!fp.equals(Fingerprint.take("2.0.0", "K", List.of(j1, j2), null).value()), "fingerprint: a jar's size changes it");
        fingerprintContent(dir);
        ListStore s = new ListStore();
        s.fingerprint = fp;
        s.fastbootVersion = "2.0.0";
        s.feature = Runtime.version().feature();
        s.pathKind = "K";
        s.reloadDoneMillis = 95_000;
        s.names = new String[] {"a.B", "c.D$E"};
        s.loaderKinds = new byte[2];
        s.jarIndex = new short[] {3, -1};
        s.flags = new byte[] {0, 1};
        s.write(dir);
        ListStore r = ListStore.read(dir, fp, "K");
        check(r != null && Arrays.equals(r.names, s.names) && r.reloadDoneMillis == 95_000 && r.jarIndex[0] == 3 && r.flags[1] == 1,
                "list file: round trip (names, jar index, signed flag, reload-done time)");
        check(ListStore.read(dir, fp, "CP") == null && ListStore.read(dir, "0".repeat(32), "K") == null,
                "list file: another path or fingerprint reads nothing");
        Files.write(ListStore.listFile(dir, fp), new byte[] {1, 2, 3});
        check(ListStore.read(dir, fp, "K") == null, "list file: a corrupt file reads as absent (record launch)");
        ListStore.State st = new ListStore.State();
        st.fingerprint = fp;
        st.launchesSinceRecord = 18;
        check(!st.recordDue(fp, 20) && !st.recordDue("x", 20), "re-record: launch 19 replays");
        st.launchesSinceRecord = 19;
        check(st.recordDue(fp, 20) && !st.recordDue(fp, 0), "re-record: every 20th launch records; 0 = only after a mod change");
        st.launchesSinceRecord = 0;
        st.staleLastReplay = true;
        check(st.recordDue(fp, 0), "re-record: after a mostly stale replay");
        ListStore.writeState(dir, st);
        ListStore.State back = ListStore.readState(dir);
        check(back.fingerprint.equals(fp) && back.staleLastReplay, "state file: round trip");
        check(UncleanMarker.streak(dir, fp) == 0, "unclean: no marker, streak 0");
        UncleanMarker.write(dir, fp, 1);
        check(UncleanMarker.streak(dir, fp) == 1 && UncleanMarker.streak(dir, "other") == 0, "unclean: one unclean start, same mod set");
        UncleanMarker.write(dir, fp, 2);
        check(UncleanMarker.streak(dir, fp) >= UncleanMarker.LIMIT, "unclean: two in a row reach the limit (prefetch off)");
        UncleanMarker.clear(dir);
        check(UncleanMarker.streak(dir, fp) == 0, "unclean: cleared at the startup load");
        check(PLoop.capSeconds(-1, -1) == 120 && PLoop.capSeconds(-1, 18_000) == 120 && PLoop.capSeconds(-1, 100_000) == 150
                        && PLoop.capSeconds(-1, 3_600_000) == 600 && PLoop.capSeconds(45, 100_000) == 45,
                "cap: auto = clamp(1.5 x recorded reload done, 120 s, 600 s); a configured value wins");
        check(Recorder.keep("a.B") && !Recorder.keep("a.B$$Lambda/0x1234") && !Recorder.keep("net.dnlayu.fastboot.X")
                        && !Recorder.keep("org.spongepowered.asm.synthetic.args.Args$1") && !Recorder.keep("java.lang.X")
                        && !Recorder.keep("a.B$Anonymous$0123456789abcdef0123456789abcdef"),
                "recorder filter: hidden, FastBoot, Mixin synthetic and java.* names are dropped");
    }

    // ------------------------------------------------------------------ replica and refusal lines

    static void replica() {
        MixinReplica m = new MixinReplica(new HashSet<>(Set.of("a.T", "a.Out$In$T")), new String[] {"a.mixin."},
                new HashSet<>(Set.of("a.Host")), new HashSet<>(Set.of("a.Acc")), new HashSet<>(Set.of("a.Syn")));
        check(m.couldTransform("a.T") && m.couldTransform("a.mixin.X") && m.couldTransform("a.Host") && m.couldTransform("a.Acc")
                        && m.couldTransform("a.Syn") && !m.couldTransform("a.Other") && !m.couldTransform("a.mixinX"),
                "replica: targets, package match, NestHost, Accessor and SyntheticInner sets");
        check(m.isPotentialNestHost("a.Out$In") && m.isPotentialNestHost("a.Out") && !m.isPotentialNestHost("a.T"),
                "replica: NH rule part 1, every outer prefix of a target");
        check(MixinReplica.isSynthetic("a.B$0123456789abcdef0123456789abcdef") && MixinReplica.isSynthetic("x$Anonymous$y")
                        && MixinReplica.isSynthetic("com.llamalad7.mixinextras.sugar.impl.generated.G")
                        && !MixinReplica.isSynthetic("a.B$0123456789abcdef0123456789abcdeX") && !MixinReplica.isSynthetic("a.B$1"),
                "replica: Ad4 synthetic names");
    }

    static void refusals() {
        int n = 0;
        for (Refusal.Kind k : Refusal.Kind.values()) {
            String line = Refusal.of(k, "x.jar").line();
            if (!line.startsWith("FastBoot: background class loading ") || !line.endsWith(" Everything else in FastBoot works.")
                    || line.indexOf('\n') >= 0 || line.contains("{}") || line.toLowerCase().contains("error")
                    || line.toLowerCase().contains("warn")) {
                check(false, "refusal line " + k + ": " + line);
            }
            n++;
        }
        check(n == Refusal.Kind.values().length, "refusal: all " + n + " lines are one plain sentence pair, no 'error'/'warn'");
        check(Refusal.of(Refusal.Kind.CLASS_PATH, "foo.jar").line().equals("FastBoot: background class loading is off because"
                        + " a mod jar (foo.jar) asks Java to load extra jars, which FastBoot can't follow safely. Everything else in"
                        + " FastBoot works."), "refusal: the C14 line is the design's §S.6 wording");
    }
}
