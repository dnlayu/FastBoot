// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import cpw.mods.cl.JarModuleFinder;
import cpw.mods.cl.ModuleClassLoader;
import cpw.mods.jarhandling.SecureJar;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * The ML package step (design §7.10.5), ported from the v3.2 design harness to drive the PRODUCT's
 * {@link PackageStep} (its {@code define}/{@code bind}, {@link PackageStep.AttrFn}, {@link PackageStep.DefFn}) with the
 * handles {@code MlChecks} resolves, against REAL SecureJarHandler 3.0.8 ({@code ModuleClassLoader},
 * {@code ProtectionDomainHelper}, {@code SecureJar}, {@code JarModuleFinder}) and the running JDK. No Minecraft. The
 * trusted lookup comes from the product's route ladder (the JVM opens {@code java.lang.invoke} only to SJH).
 *
 * <p>World "ref": stock SJH, game threads only. World "p": the same jars (fresh copies: SJH caches CodeSources by URL),
 * three game threads racing two P threads. Modes: {@code V32} (the design: package step last in phase A owning
 * nothing, define + bind under L(Y)), {@code WRONGMF}/{@code NOBIND} (positive controls: no manifest / no binding),
 * {@code V31} (v3.1's Ad10 deferral), {@code NAIVE} (negative control: the step under L(Y), the game's own order),
 * {@code OFF}. {@code adv}: an extra game thread does {@code synchronized (tcl) { Class.forName(n, false, tcl) }} (legal
 * mod code that makes the TCL monitor a non-leaf). Each round compares every package's six attributes, seal and module
 * binding, Package identity, every class's PD, extra packages and {@code package-info}'s annotation. Deadlocks:
 * {@code ThreadMXBean} every 5 ms plus a 5 s no-progress watchdog; whether a P thread is in the cycle.
 *
 * <p>Gates (exit 1 otherwise): V32 0 differences, 0 exceptions, 0 hangs, P defined classes AND packages; V31 0
 * differences; WRONGMF and NOBIND detected in most rounds; V32+adv P in 0 cycles. Mode {@code directed}: the adversary's
 * interleaving forced, 5 rounds each: NAIVE (the step under L(Y)) deadlocks with P in the cycle every time (the wrong-way
 * control), V32 finishes every time. Deadlocked threads of earlier rounds are never counted again (the v3.2 design
 * harness re-counted them, so after its first hang every later round read as "hung"). Mode {@code fixtures}: R4's package fixtures (SJH's helper bytecode;
 * {@code Configuration.findModule(null)}).
 *
 * <p>Usage: PkgHarness &lt;mode&gt; &lt;rounds&gt; [adv] | fixtures &lt;sjh jar&gt;
 */
public final class PkgHarness {
    static final int PKGS_A = 150;
    static final int PKGS_B = 30;
    static final int PER = 4;
    static MethodHandles.Lookup L;
    static MethodHandle getClassBytes;
    static MethodHandle refJar;
    static MethodHandle resolvedRoots;
    static MethodHandle pkgModule;
    static MethodHandle findLoaded;
    static MethodHandle lockOf;
    static MethodHandle defineClass;
    static MethodHandle definePackageArr;
    static PackageStep step;

    public static void main(String[] a) throws Throwable {
        RouteLadder.Result route = RouteLadder.obtain(null);
        if (route.lookup == null) {
            throw new AssertionError("no trusted lookup: " + route.detail);
        }
        L = route.lookup;
        if (a[0].equals("fixtures")) {
            fixtures(Path.of(a[1]));
            System.exit(0);
        }
        if (a[0].equals("directed")) {
            init();
            directed();
            return;
        }
        String mode = a[0];
        int rounds = Integer.parseInt(a[1]);
        boolean adversary = a.length > 2 && a[2].equals("adv");
        init();
        Path base = Files.createTempDirectory("fbpkg");
        Path master = base.resolve("master");
        Files.createDirectories(master);
        writeJars(master);
        List<String> list = new ArrayList<>();
        for (int k = 0; k < PKGS_A; k++) {
            for (int j = 0; j < PER; j++) {
                list.add("a.p" + k + ".C" + j);
            }
        }
        for (int k = 0; k < PKGS_B; k++) {
            for (int j = 0; j < PER; j++) {
                list.add("b.q" + k + ".C" + j);
            }
        }
        int hung = 0;
        int pInCycle = 0;
        int diffs = 0;
        int exc = 0;
        int okRounds = 0;
        long pDefined = 0;
        long pPkgs = 0;
        Random rnd = new Random(1234);
        for (int r = 0; r < rounds; r++) {
            Map<String, String> ref = null;
            if (!adversary) {
                ref = snapshot(runWorld(copy(master, base.resolve("r" + r + "ref")), list, "OFF", false, rnd.nextLong()).tcl, list);
            }
            World w = runWorld(copy(master, base.resolve("r" + r + mode)), list, mode, adversary, rnd.nextLong());
            if (w.hung) {
                hung++;
                if (w.pInCycle) {
                    pInCycle++;
                }
                continue;
            }
            okRounds++;
            exc += w.errors.get();
            pDefined += w.pDefined.get();
            pPkgs += w.pPkgs.get();
            if (ref != null) {
                Map<String, String> got = snapshot(w.tcl, list);
                if (!got.equals(ref)) {
                    diffs++;
                    if (diffs <= 2) {
                        for (String k : ref.keySet()) {
                            if (!Objects.equals(ref.get(k), got.get(k))) {
                                System.out.println("  DIFF " + k + ": ref=" + ref.get(k) + " p=" + got.get(k));
                                break;
                            }
                        }
                    }
                }
            }
        }
        String line = String.format("pkg [Java %s] mode=%s%s rounds=%d | hung=%d (P in cycle %d) | ok=%d: state diffs vs stock=%d,"
                        + " exceptions=%d, P defined %.0f classes and %.0f packages per round (of %d, %d)", Runtime.version().feature(),
                mode, adversary ? "+adversary" : "", rounds, hung, pInCycle, okRounds, diffs, exc,
                okRounds == 0 ? 0.0 : (double) pDefined / okRounds, okRounds == 0 ? 0.0 : (double) pPkgs / okRounds, list.size(),
                PKGS_A + PKGS_B);
        System.out.println(line);
        String gate = gate(mode, adversary, rounds, hung, pInCycle, okRounds, diffs, exc, pDefined, pPkgs);
        System.out.println(gate == null ? "PASS: pkg gate for " + mode + (adversary ? "+adversary" : "") : "FAIL: " + gate);
        System.out.flush();
        Runtime.getRuntime().halt(gate == null ? 0 : 1); // hung rounds leave deadlocked daemon threads behind
    }

    static String gate(String mode, boolean adv, int rounds, int hung, int pInCycle, int ok, int diffs, int exc, long pDef, long pPkgs) {
        switch (mode + (adv ? "+adv" : "")) {
            case "V32":
                return hung == 0 && diffs == 0 && exc == 0 && pDef > 0 && pPkgs > 0 ? null
                        : "V32 must give stock's state with no hang or exception, and P must define classes and packages";
            case "V31":
                return hung == 0 && diffs == 0 && exc == 0 ? null : "V31 must give stock's state";
            case "WRONGMF":
            case "NOBIND":
                return diffs * 10 >= ok * 7 && ok > 0 ? null : mode + " (a positive control) must be detected in most rounds";
            case "V32+adv":
                return pInCycle == 0 && exc == 0 ? null : "V32: P must never be in a deadlock cycle";
            case "NAIVE+adv":
                // informational: random rounds rarely close a cycle once earlier rounds' deadlocked threads are not
                // counted again; the deterministic wrong-way control is mode 'directed' (NAIVE must deadlock)
                return null;
            case "OFF+adv":
                return pInCycle == 0 ? null : "OFF has no P thread";
            default:
                return null;
        }
    }

    /** The handles, resolved as MlChecks does (the product's PackageStep gets the same shapes). */
    static void init() throws Throwable {
        Class<?> pdh = Class.forName("cpw.mods.cl.ProtectionDomainHelper");
        getClassBytes = L.findVirtual(ModuleClassLoader.class, "getClassBytes", MethodType.methodType(byte[].class,
                ModuleReader.class, ModuleReference.class, String.class));
        MethodHandle tdp = L.findStatic(pdh, "tryDefinePackage", MethodType.methodType(Package.class, ClassLoader.class,
                String.class, Manifest.class, Function.class, Function.class)).asType(MethodType.genericMethodType(5));
        MethodHandle tspm = L.findStatic(pdh, "trySetPackageModule", MethodType.methodType(void.class, Package.class,
                Module.class)).asType(MethodType.methodType(void.class, Object.class, Object.class));
        definePackageArr = L.findSpecial(ModuleClassLoader.class, "definePackage", MethodType.methodType(Package.class,
                String[].class), ModuleClassLoader.class).asType(MethodType.genericMethodType(2));
        step = new PackageStep(tdp, tspm);
        defineClass = L.findVirtual(ClassLoader.class, "defineClass", MethodType.methodType(Class.class, String.class, byte[].class,
                int.class, int.class, ProtectionDomain.class));
        findLoaded = L.findVirtual(ClassLoader.class, "findLoadedClass", MethodType.methodType(Class.class, String.class));
        lockOf = L.findVirtual(ClassLoader.class, "getClassLoadingLock", MethodType.methodType(Object.class, String.class));
        resolvedRoots = L.findGetter(ModuleClassLoader.class, "resolvedRoots", Map.class);
        pkgModule = L.findGetter(Class.forName("java.lang.NamedPackage"), "module", Module.class)
                .asType(MethodType.methodType(Module.class, Package.class));
        Class<?> jmr = Class.forName("cpw.mods.cl.JarModuleFinder$JarModuleReference");
        refJar = L.findVirtual(jmr, "jar", MethodType.methodType(SecureJar.ModuleDataProvider.class));
        // U4: P's closure (the two function classes, the package classes) initialised before P exists
        Class.forName("java.lang.Package$VersionInfo", true, null);
        new PackageStep.AttrFn(null).apply("x/");
    }

    static final class World {
        ModuleClassLoader tcl;
        Configuration cf;
        PackageStep.DefFn def;
        volatile boolean stop;
        volatile boolean hung;
        volatile boolean pInCycle;
        final AtomicInteger errors = new AtomicInteger();
        final AtomicInteger pDefined = new AtomicInteger();
        final AtomicInteger pPkgs = new AtomicInteger();
        final Map<String, ProtectionDomain> witness = new ConcurrentHashMap<>();
        final Map<String, PackageStep.AttrFn> attrs = new ConcurrentHashMap<>();
    }

    static Path copy(Path master, Path dir) throws Exception {
        Files.createDirectories(dir);
        for (String n : List.of("moda.jar", "modb.jar")) {
            Files.copy(master.resolve(n), dir.resolve(n));
        }
        return dir;
    }

    static World runWorld(Path dir, List<String> list, String mode, boolean adversary, long seed) throws Throwable {
        World w = new World();
        SecureJar ja = SecureJar.from(dir.resolve("moda.jar"));
        SecureJar jb = SecureJar.from(dir.resolve("modb.jar"));
        w.cf = ModuleLayer.boot().configuration().resolve(JarModuleFinder.of(ja, jb), ModuleFinder.of(), Set.of("moda", "modb"));
        w.tcl = new ModuleClassLoader("TEST-" + mode, w.cf, List.of(ModuleLayer.boot()));
        ModuleLayer.defineModules(w.cf, List.of(ModuleLayer.boot()), m -> w.tcl);
        w.def = new PackageStep.DefFn(definePackageArr, w.tcl);
        // the game has loaded one class of each module before Main HEAD (the PD witnesses)
        Class.forName("a.p0.C0", false, w.tcl);
        Class.forName("b.q0.C0", false, w.tcl);
        List<Thread> threads = new ArrayList<>();
        AtomicInteger progress = new AtomicInteger();
        Random rnd = new Random(seed);
        int games = 3;
        for (int g = 0; g < games; g++) {
            long s = rnd.nextLong();
            threads.add(daemon("G-" + g, () -> {
                Random r = new Random(s);
                List<String> order = new ArrayList<>(list);
                if (r.nextBoolean()) {
                    Collections.rotate(order, r.nextInt(order.size()));
                }
                for (String n : order) {
                    if (w.stop) {
                        return;
                    }
                    try {
                        if (r.nextInt(8) == 0) {
                            LockSupport.parkNanos(r.nextInt(40_000));
                        }
                        Class.forName(n, false, w.tcl);
                        progress.incrementAndGet();
                    } catch (Throwable t) {
                        w.errors.incrementAndGet();
                        System.out.println("  game error " + n + ": " + t);
                    }
                }
            }));
        }
        if (!mode.equals("OFF")) {
            for (int p = 0; p < 2; p++) {
                List<String> mine = new ArrayList<>();
                for (int i = p; i < list.size(); i += 2) {
                    mine.add(list.get(i));
                }
                threads.add(daemon("P-" + p, () -> pLoop(w, mine, mode)));
            }
        }
        if (adversary) {
            long s = rnd.nextLong();
            threads.add(daemon("ADV", () -> {
                Random r = new Random(s);
                while (!w.stop) {
                    String n = list.get(r.nextInt(list.size()));
                    try {
                        synchronized (w.tcl) {
                            Class.forName(n, false, w.tcl);
                        }
                    } catch (Throwable t) {
                        w.errors.incrementAndGet();
                    }
                    LockSupport.parkNanos(r.nextInt(30_000));
                    if (progress.get() >= list.size() * games) {
                        return;
                    }
                }
            }));
        }
        for (Thread t : threads) {
            t.start();
        }
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        long last = System.nanoTime();
        int lastProg = -1;
        while (anyAlive(threads)) {
            Thread.sleep(5);
            long[] dl = fresh(mx.findDeadlockedThreads());
            if (dl != null) {
                w.hung = true;
                // keep looking for 200 ms: a second cycle (one with a P thread) may close behind the first
                long end = System.nanoTime() + 200_000_000L;
                while (!w.pInCycle) {
                    for (ThreadInfo ti : mx.getThreadInfo(dl == null ? new long[0] : dl)) {
                        if (ti != null && ti.getThreadName().startsWith("P-")) {
                            w.pInCycle = true;
                        }
                    }
                    if (System.nanoTime() > end) {
                        break;
                    }
                    Thread.sleep(5);
                    dl = fresh(mx.findDeadlockedThreads());
                }
                long[] all = mx.findDeadlockedThreads();
                if (all != null) {
                    for (long id : all) {
                        STALE.add(id); // stays deadlocked forever: never count it for a later round
                    }
                }
                break;
            }
            int pr = progress.get();
            if (pr != lastProg) {
                lastProg = pr;
                last = System.nanoTime();
            } else if (System.nanoTime() - last > 5_000_000_000L) {
                w.hung = true;
                break;
            }
        }
        w.stop = true;
        for (Thread t : threads) {
            if (!w.hung) {
                t.join(2000);
            }
        }
        return w;
    }

    /** Threads deadlocked in earlier rounds (daemon threads that never wake up). */
    static final Set<Long> STALE = ConcurrentHashMap.newKeySet();

    /** The deadlocked threads of THIS round: earlier rounds' are excluded (the v3.2 design harness counted them again). */
    static long[] fresh(long[] dl) {
        if (dl == null) {
            return null;
        }
        long[] out = java.util.Arrays.stream(dl).filter(id -> !STALE.contains(id)).toArray();
        return out.length == 0 ? null : out;
    }

    static boolean anyAlive(List<Thread> threads) {
        for (Thread t : threads) {
            if (t.isAlive() && !t.getName().equals("ADV")) {
                return true;
            }
        }
        return false;
    }

    static Thread daemon(String n, Runnable r) {
        Thread t = new Thread(r, n);
        t.setDaemon(true);
        return t;
    }

    static void pLoop(World w, List<String> mine, String mode) {
        ArrayDeque<String> todo = new ArrayDeque<>(mine);
        int spins = 0;
        while (!todo.isEmpty() && !w.stop && spins < 200_000) {
            String y = todo.poll();
            try {
                Integer res = pStep(w, y, mode);
                if (res == null) {
                    todo.add(y);
                    spins++;
                    if (spins % 64 == 0) {
                        LockSupport.parkNanos(200_000);
                    }
                }
            } catch (Throwable t) {
                w.errors.incrementAndGet();
                System.out.println("  P error " + y + ": " + t);
            }
        }
    }

    /** One P step through the product's PackageStep. null = deferred, 0 = nothing to do, 1 = defined. */
    @SuppressWarnings("unchecked")
    static Integer pStep(World w, String y, String mode) throws Throwable {
        ModuleClassLoader tcl = w.tcl;
        if ((Class<?>) findLoaded.invoke((ClassLoader) tcl, y) != null) {
            return 0;
        }
        String pkg = PackageStep.packageOf(y);
        String modName = y.startsWith("a.") ? "moda" : "modb";
        ProtectionDomain pd = witness(w, modName);
        if (pd == null) {
            return null;
        }
        ModuleReference ref = ((Map<String, ModuleReference>) resolvedRoots.invoke(tcl)).get(modName);
        byte[] bytes;
        try (ModuleReader reader = ref.open()) {
            bytes = (byte[]) getClassBytes.invoke(tcl, reader, ref, y); // phase A: SJH's byte function
        }
        // the module's own final Manifest, as readerToClass's modroot.jar().getManifest()
        Manifest mf = ((SecureJar.ModuleDataProvider) refJar.invoke(ref)).getManifest();
        PackageStep.AttrFn attrs = w.attrs.computeIfAbsent(modName, k -> new PackageStep.AttrFn(mf));
        switch (mode) {
            case "V31": // v3.1's Ad10: wait for the game to define and bind the package
                Package p = tcl.getDefinedPackage(pkg);
                if (p == null || !((Module) pkgModule.invoke(p)).isNamed()) {
                    return null;
                }
                break;
            case "V32":
            case "NOBIND":
                if (step.define(tcl, y, mf, attrs, w.def)) { // the product's step: last in phase A, owning nothing
                    w.pPkgs.incrementAndGet();
                }
                break;
            case "WRONGMF": // positive control: no manifest
                if (step.define(tcl, y, null, new PackageStep.AttrFn(null), w.def)) {
                    w.pPkgs.incrementAndGet();
                }
                break;
            default:
                break;
        }
        synchronized ((Object) lockOf.invoke((ClassLoader) tcl, y)) { // phase B: L(Y)
            if ((Class<?>) findLoaded.invoke((ClassLoader) tcl, y) != null) {
                return 0;
            }
            if (mode.equals("NAIVE") && step.define(tcl, y, mf, attrs, w.def)) { // negative control: under L(Y)
                w.pPkgs.incrementAndGet();
            }
            Class<?> c = (Class<?>) defineClass.invoke((ClassLoader) tcl, y, bytes, 0, bytes.length, pd);
            if (!mode.equals("NOBIND")) {
                step.bind(c); // SJH's trySetPackageModule, as readerToClass does
            }
            w.pDefined.incrementAndGet();
            return 1;
        }
    }

    static ProtectionDomain witness(World w, String mod) throws Throwable {
        ProtectionDomain pd = w.witness.get(mod);
        if (pd == null) {
            Class<?> c = (Class<?>) findLoaded.invoke((ClassLoader) w.tcl, mod.equals("moda") ? "a.p0.C0" : "b.q0.C0");
            if (c != null && c.getModule().getName().equals(mod)) {
                pd = c.getProtectionDomain();
                w.witness.put(mod, pd);
            }
        }
        return pd;
    }

    static Map<String, String> snapshot(ModuleClassLoader tcl, List<String> list) throws Throwable {
        Map<String, String> s = new TreeMap<>();
        Map<String, ProtectionDomain> pdOf = new HashMap<>();
        for (String n : list) {
            Class<?> c = Class.forName(n, false, tcl);
            Package p = c.getPackage();
            if (p != tcl.getDefinedPackage(PackageStep.packageOf(n))) {
                s.put("pkg-identity " + n, "differs");
            }
            String mod = c.getModule().getName();
            ProtectionDomain pd = pdOf.computeIfAbsent(mod, k -> c.getProtectionDomain());
            if (pd != c.getProtectionDomain()) {
                s.put("pd " + n, "not the module PD");
            }
            s.put("pkg " + p.getName(), String.join("|", String.valueOf(p.getSpecificationTitle()),
                    String.valueOf(p.getSpecificationVersion()), String.valueOf(p.getSpecificationVendor()),
                    String.valueOf(p.getImplementationTitle()), String.valueOf(p.getImplementationVersion()),
                    String.valueOf(p.getImplementationVendor()), "sealed=" + p.isSealed(), "module=" + pkgModule.invoke(p)));
        }
        for (Package p : tcl.getDefinedPackages()) {
            s.putIfAbsent("pkg " + p.getName(), "extra package " + pkgModule.invoke(p));
        }
        Package p0 = Class.forName("a.p0.C0", false, tcl).getPackage();
        s.put("package-info a.p0", "deprecated=" + p0.isAnnotationPresent(Deprecated.class));
        return s;
    }

    static void writeJars(Path dir) throws Exception {
        Manifest ma = new Manifest();
        Attributes m = ma.getMainAttributes();
        m.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        m.putValue("Automatic-Module-Name", "moda");
        m.put(Attributes.Name.SPECIFICATION_TITLE, "A-spec");
        m.put(Attributes.Name.IMPLEMENTATION_VERSION, "1.2.3");
        m.put(Attributes.Name.IMPLEMENTATION_VENDOR, "Main Vendor");
        for (int k = 0; k < PKGS_A; k += 3) {
            Attributes s = new Attributes();
            s.put(Attributes.Name.IMPLEMENTATION_TITLE, "P" + k + " impl");
            s.put(Attributes.Name.SPECIFICATION_VERSION, String.valueOf(9 + k));
            if (k % 2 == 0) {
                s.put(Attributes.Name.SEALED, "true");
                s.put(Attributes.Name.IMPLEMENTATION_VENDOR, "Sealed Vendor " + k);
            }
            ma.getEntries().put("a/p" + k + "/", s);
        }
        try (JarOutputStream jo = new JarOutputStream(Files.newOutputStream(dir.resolve("moda.jar")), ma)) {
            for (int k = 0; k < PKGS_A; k++) {
                for (int j = 0; j < PER; j++) {
                    put(jo, "a/p" + k + "/C" + j, false);
                }
            }
            put(jo, "a/p0/package-info", true);
        }
        Manifest mb = new Manifest();
        mb.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mb.getMainAttributes().putValue("Automatic-Module-Name", "modb");
        try (JarOutputStream jo = new JarOutputStream(Files.newOutputStream(dir.resolve("modb.jar")), mb)) {
            for (int k = 0; k < PKGS_B; k++) {
                for (int j = 0; j < PER; j++) {
                    put(jo, "b/q" + k + "/C" + j, false);
                }
            }
        }
    }

    static void put(JarOutputStream jo, String name, boolean pkgInfo) throws Exception {
        ClassWriter cw = new ClassWriter(0);
        if (pkgInfo) {
            cw.visit(Opcodes.V17, Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_SYNTHETIC, name, null, "java/lang/Object", null);
            cw.visitAnnotation("Ljava/lang/Deprecated;", true).visitEnd();
        } else {
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, name, null, "java/lang/Object", null);
        }
        cw.visitEnd();
        jo.putNextEntry(new JarEntry(name + ".class"));
        jo.write(cw.toByteArray());
        jo.closeEntry();
    }

    // ------------------------------------------------------------------ the directed adversary (deterministic)

    /**
     * The adversary's exact interleaving, forced: a mod thread holds the TCL's monitor and then loads Y; P holds L(Y)
     * (NAIVE: the package step under L(Y), the game's own order) or owns nothing (V32: the step last in phase A) when it
     * asks for the monitor. NAIVE must deadlock with P in the cycle (the wrong-way control); V32 must finish.
     */
    static void directed() throws Throwable {
        Path base = Files.createTempDirectory("fbpkgd");
        Path master = base.resolve("master");
        Files.createDirectories(master);
        writeJars(master);
        for (String mode : new String[] {"NAIVE", "V32"}) {
            for (int round = 0; round < 5; round++) {
                World w = new World();
                Path dir = copy(master, base.resolve(mode + round));
                SecureJar ja = SecureJar.from(dir.resolve("moda.jar"));
                SecureJar jb = SecureJar.from(dir.resolve("modb.jar"));
                w.cf = ModuleLayer.boot().configuration().resolve(JarModuleFinder.of(ja, jb), ModuleFinder.of(), Set.of("moda", "modb"));
                w.tcl = new ModuleClassLoader("DIRECTED-" + mode, w.cf, List.of(ModuleLayer.boot()));
                ModuleLayer.defineModules(w.cf, List.of(ModuleLayer.boot()), m -> w.tcl);
                w.def = new PackageStep.DefFn(definePackageArr, w.tcl);
                Class.forName("a.p0.C0", false, w.tcl);
                String y = "a.p7.C1";
                java.util.concurrent.CountDownLatch advHolds = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch pReady = new java.util.concurrent.CountDownLatch(1);
                Thread adv = daemon("ADV", () -> {
                    synchronized (w.tcl) {
                        advHolds.countDown();
                        try {
                            pReady.await();
                            LockSupport.parkNanos(20_000_000L);
                            Class.forName(y, false, w.tcl);
                        } catch (Throwable t) {
                            w.errors.incrementAndGet();
                            System.out.println("  ADV error: " + t);
                        }
                    }
                });
                Thread p = daemon("P-0", () -> {
                    try {
                        advHolds.await();
                        String modName = "moda";
                        ProtectionDomain pd = witness(w, modName);
                        @SuppressWarnings("unchecked")
                        ModuleReference ref = ((Map<String, ModuleReference>) resolvedRoots.invoke(w.tcl)).get(modName);
                        byte[] bytes;
                        try (ModuleReader reader = ref.open()) {
                            bytes = (byte[]) getClassBytes.invoke(w.tcl, reader, ref, y);
                        }
                        Manifest mf = ((SecureJar.ModuleDataProvider) refJar.invoke(ref)).getManifest();
                        PackageStep.AttrFn attrs = new PackageStep.AttrFn(mf);
                        if (mode.equals("V32")) {
                            pReady.countDown();
                            step.define(w.tcl, y, mf, attrs, w.def); // owning nothing
                        }
                        synchronized ((Object) lockOf.invoke((ClassLoader) w.tcl, y)) {
                            if (mode.equals("NAIVE")) {
                                pReady.countDown();
                                step.define(w.tcl, y, mf, attrs, w.def); // holding L(Y)
                            }
                            if ((Class<?>) findLoaded.invoke((ClassLoader) w.tcl, y) == null) {
                                step.bind((Class<?>) defineClass.invoke((ClassLoader) w.tcl, y, bytes, 0, bytes.length, pd));
                            }
                        }
                    } catch (Throwable t) {
                        w.errors.incrementAndGet();
                        System.out.println("  P error: " + t);
                    }
                });
                adv.start();
                p.start();
                ThreadMXBean mx = ManagementFactory.getThreadMXBean();
                boolean pCycle = false;
                long end = System.nanoTime() + 3_000_000_000L;
                while ((adv.isAlive() || p.isAlive()) && System.nanoTime() < end && !pCycle) {
                    Thread.sleep(5);
                    long[] dl = mx.findDeadlockedThreads();
                    if (dl != null) {
                        for (ThreadInfo ti : mx.getThreadInfo(dl)) {
                            if (ti != null && ti.getThreadId() == p.getId()) { // this round's P (earlier rounds stay deadlocked)
                                pCycle = true;
                            }
                        }
                    }
                }
                boolean finished = !adv.isAlive() && !p.isAlive();
                if (mode.equals("NAIVE")) {
                    check(pCycle && !finished, "directed adversary, NAIVE round " + round + ": P (holding L(Y), asking for the TCL's"
                            + " monitor) is in a deadlock cycle with the mod thread (the wrong-way control deadlocks)");
                } else {
                    Class<?> c = (Class<?>) findLoaded.invoke((ClassLoader) w.tcl, y);
                    check(finished && !pCycle && w.errors.get() == 0 && c != null && c.getPackage() == w.tcl.getDefinedPackage("a.p7"),
                            "directed adversary, V32 round " + round + ": P (owning nothing) waits for the monitor; both finish, Y and"
                                    + " its package defined once");
                }
            }
        }
        System.out.println("pkg directed [Java " + Runtime.version().feature() + "]: " + checks + " checks passed");
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    // ------------------------------------------------------------------ R4's package fixtures (review-r4/r4/pkg)

    static int checks;

    static void check(boolean ok, String what) {
        if (!ok) {
            System.out.println("FAIL: pkg fixtures: " + what);
            System.out.flush();
            Runtime.getRuntime().halt(1);
        }
        checks++;
        System.out.println("PASS: " + what);
    }

    /**
     * R4 §2.1 (sjh-3.0.8-ProtectionDomainHelper.javap.txt): SJH's helper has exactly 3 monitorenters (csCache, pdCache,
     * the loader); {@code tryDefinePackage} is static and not synchronized, and its only monitor is its first
     * parameter; inside it the only calls are the JDK's {@code getDefinedPackage}, {@code String} operations,
     * {@code Function.apply}, {@code Manifest.getMainAttributes} and {@code Attributes.getValue} (R4 fix 3's objects).
     * R4 finding 5 (FindNull.java): {@code Configuration.findModule(null)} throws a NullPointerException, the path an
     * unbound package's annotation read takes through SJH's {@code findClass(null, …)}.
     */
    static void fixtures(Path sjh) throws Exception {
        ClassNode cn = new ClassNode();
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(sjh.toFile());
             InputStream in = jf.getInputStream(jf.getJarEntry("cpw/mods/cl/ProtectionDomainHelper.class"))) {
            new ClassReader(in).accept(cn, 0);
        }
        int monitors = 0;
        MethodNode tdp = null;
        for (MethodNode m : cn.methods) {
            for (AbstractInsnNode i : m.instructions) {
                if (i.getOpcode() == Opcodes.MONITORENTER) {
                    monitors++;
                }
            }
            if (m.name.equals("tryDefinePackage")) {
                tdp = m;
            }
        }
        check(monitors == 3, "SJH 3.0.8 ProtectionDomainHelper: exactly 3 monitorenters (csCache, pdCache, the loader)");
        check(tdp != null && (tdp.access & Opcodes.ACC_STATIC) != 0 && (tdp.access & Opcodes.ACC_SYNCHRONIZED) == 0,
                "tryDefinePackage is static and not synchronized");
        int inner = 0;
        boolean loaderMonitor = false;
        Set<String> calls = new java.util.TreeSet<>();
        for (AbstractInsnNode i : tdp.instructions) {
            if (i.getOpcode() == Opcodes.MONITORENTER) {
                inner++;
                AbstractInsnNode prev = i.getPrevious();
                while (prev != null && prev.getOpcode() < 0) {
                    prev = prev.getPrevious();
                }
                // javac: aload_0; dup; astore_N; monitorenter
                loaderMonitor = prev != null && prev.getOpcode() == Opcodes.ASTORE;
            }
            if (i instanceof org.objectweb.asm.tree.MethodInsnNode mi) {
                calls.add(mi.owner + "." + mi.name);
            }
        }
        check(inner == 1 && loaderMonitor, "tryDefinePackage's only monitor is the loader parameter (synchronized (classLoader))");
        Set<String> allowed = Set.of("java/lang/ClassLoader.getDefinedPackage", "java/lang/String.substring",
                "java/lang/String.lastIndexOf", "java/lang/String.replace", "java/lang/String.concat",
                "java/util/function/Function.apply", "java/util/jar/Manifest.getMainAttributes",
                "java/util/jar/Attributes.getValue");
        check(allowed.containsAll(calls), "tryDefinePackage calls only " + calls + " (JDK + the two function objects)");
        Throwable t = null;
        try {
            Configuration.empty().findModule(null);
        } catch (Throwable e) {
            t = e;
        }
        check(t instanceof NullPointerException, "Configuration.findModule(null) throws NullPointerException (R4 finding 5)");
        System.out.println("pkg fixtures [Java " + Runtime.version().feature() + "]: " + checks + " checks passed");
    }
}
