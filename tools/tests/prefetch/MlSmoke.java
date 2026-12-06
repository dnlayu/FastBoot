// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import fbtest.Fixtures;
import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.BuildIds;
import net.dnlayu.fastboot.prefetch.core.Closure;
import net.dnlayu.fastboot.prefetch.core.Env;
import net.dnlayu.fastboot.prefetch.core.MixinReplica;
import net.dnlayu.fastboot.prefetch.core.PLoop;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/**
 * P2c exit criterion: a non-Minecraft smoke of the ML adapter (NeoForge 21.1: FML 4.0.x, ModLauncher 11, SJH 3.0.8)
 * against the REAL loader stack. SJH, ASM and JarJarFileSystems are on the module path (the boot layer, as in
 * production, with {@code --add-opens java.base/java.lang.invoke=cpw.mods.securejarhandler} only); ModLauncher, FML 4,
 * Mixin, the access transformers and NeoForge's coremods library are on the class path. A real
 * {@code TransformingClassLoader} is built over SJH {@code SecureJar} modules with a real {@code TransformStore} (a
 * Java {@code ITransformer} and a REAL JS coremod through {@code CoreModScriptingEngine} + Nashorn) and a real
 * {@code LaunchPluginHandler} (FML 4's dist cleaner, enum extender and SLF4J fixer, the AT plugin over a real engine
 * with one AT line, Mixin's ModLauncher plugin with its real handler and tracker, an extra tier-V plugin).
 *
 * <p>Checks: the route ladder resolves silently (ReflectionFactory rung) and the shapes check; every component is
 * allow-listed (C1); C2/R4 fix 3/C3/C5/C6/C19/C21/C25/C26 hold; the U4 dry run defines FastBoot's probe while another
 * thread holds the TCL's monitor (M0 never takes it); P's admissions (Ad1, Ad5, Ad6 TransformStore/AT/enum/extra
 * plugin, Ad7, Ad9′ incl. R4 finding 9, invalid, R4 fix 3 exclusions); the package step gives exactly the packages a
 * stock world gives (six attributes, no seal, module binding, identity) and the module PD; the Mixin tracker records
 * P's classes; SJH's signer status equals stock's; an R-row change stops P before its package step; and every refusal
 * scenario returns exactly one one-line refusal.
 *
 * <p>Modes ({@code args[0]}): {@code main <work> <jarsigner> <keytool>}; {@code routes} (the ladder alone, in a fresh
 * JVM: run.sh passes {@code -Dfastboot.test.mlRung=Unsafe} and/or {@code --sun-misc-unsafe-memory-access}).
 */
public final class MlSmoke {
    /** P3b (G3): bulk fixture packages (two classes each) in the fixture module. */
    static final int BULK = 140;

    static int passed;
    static String tag = "?";
    static MethodHandles.Lookup L;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("MlSmoke [" + tag + "] FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    public static void main(String[] args) throws Throwable {
        tag = "FML " + version("net.neoforged.fml.common.asm.RuntimeDistCleaner") + ", ModLauncher "
                + version("cpw.mods.modlauncher.TransformingClassLoader") + ", Mixin "
                + version("org.spongepowered.asm.launch.MixinLaunchPluginLegacy") + ", ASM "
                + version("org.objectweb.asm.ClassReader") + ", Java " + Runtime.version().feature();
        if (args[0].equals("routes")) {
            routes(args.length > 1 ? args[1] : "silent");
            return;
        }
        Path work = Path.of(args[1]);
        String jarsigner = args[2];
        String keytool = args[3];
        // ---- the route ladder, as M0 runs it: nothing printed (stderr captured), the ReflectionFactory rung
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream oldErr = System.err;
        int[] friendly = new int[1];
        RouteLadder.Result lr;
        System.setErr(new PrintStream(err, true));
        try {
            lr = RouteLadder.obtain(new Count(friendly));
        } finally {
            System.setErr(oldErr);
        }
        check(lr.lookup != null && lr.rung.equals(RouteLadder.REFLECTION_FACTORY) && !lr.friendlyLine && friendly[0] == 0,
                "route ladder: the silent ReflectionFactory rung (helper skipped: " + lr.detail + ")");
        check(err.size() == 0, "route ladder printed nothing (stderr: " + err.size() + " bytes)");
        check(RouteLadder.trusted(lr.lookup), "C15 shape check: lookupClass Object, findLoadedClass + NamedPackage.module resolve");
        L = lr.lookup;

        Fixture fx = new Fixture(work, jarsigner, keytool);
        World w = new World(fx, work.resolve("p"), Variant.NORMAL);
        MlPath ml = new MlPath();
        ml.beforeJdkNotice = new Count(friendly);
        Refusal r = ml.bind(w.tcl);
        check(r == null, "U1 bind: route ladder, SJH handles (exact types), packageLookup/resolvedRoots, pipeline, modules"
                + (r == null ? " (route " + ml.route() + ")" : ": " + r.detail));
        check(ml.jars().contains(w.dir.resolve("fixture.jar").toAbsolutePath()) && ml.jars().contains(w.dir.resolve("fbprobe.jar").toAbsolutePath()),
                "jars(): the game layer's module jars (" + ml.jars().size() + ")");
        Refusal c1 = BuildIds.load().check(ml.components(), ml.componentLoaders(), null);
        check(c1 == null, "C1: ModLauncher, SJH, FML 4, Mixin (+ ModLauncher glue), ASM (+ tree), JarJarFileSystems and the AT"
                + " jars are allow-listed builds" + (c1 == null ? "" : ": " + c1.detail));
        Env env = Env.read();
        String[] list = w.list();
        r = ml.setUp(new Adapter.SetUp(env, w.tcl, w.anchor, list));
        check(r == null, "U6: C2, R4 fix 3, C3, C5, C6, C19, C21, C25, C26 hold" + (r == null ? " (plugins: " + ml.pluginSummary
                + ")" : ": " + r.line() + " [" + r.detail + "]"));
        check(ml.transformTargets.contains("fix.CoreModTarget") && ml.transformTargets.contains("fix.JsTarget"),
                "TransformStore snapshot: the Java ITransformer's and the JS coremod's targets");
        check(ml.atTargets.equals(Set.of("fix.AtTarget")), "AT snapshot: " + ml.atTargets);
        check(ml.enumPrototypes.equals(Set.of("fix.EnumProto")), "enum prototypes snapshot");
        check(ml.excluded.contains("com.example.gen.Gen1") && !ml.excluded.contains("fix.Plain"),
                "C24: the extra tier-V launch plugin selects only its prefix");
        check(ml.mods.get("evilman").excluded != null && ml.mods.get("evilattr").excluded != null
                        && ml.mods.get("fixture").excluded == null,
                "R4 fix 3: a module whose Manifest (" + ml.mods.get("evilman").excluded + ") or entry Attributes ("
                        + ml.mods.get("evilattr").excluded + ") is not the JDK's own class is left to the game");
        check(ml.virtualModules.containsAll(List.of("mixin_synthetic", "thirdparty_virtual")) && ml.virtualModules.size() == 2
                        && !ml.mods.containsKey("mixin_synthetic") && !ml.mods.containsKey("thirdparty_virtual")
                        && ml.admit("org.spongepowered.asm.synthetic.args.Args$1") == Stats.SKIP_OTHER
                        && ml.admit("com.example.generated.Gen") == Stats.SKIP_OTHER,
                "C2 (P3): FML's mixin_synthetic VirtualJar and a third-party provider's module are left to the game ("
                        + ml.virtualModules + ")");
        Path fixJar = w.dir.resolve("fixture.jar").toAbsolutePath();
        check(fixJar.equals(BuildIds.jarOf(w.anchor)) && w.anchor.getProtectionDomain().getCodeSource().getLocation()
                        .getProtocol().equals("union"),
                "C1 (P3): an SJH union code source resolves to its one jar (" + BuildIds.jarOf(w.anchor) + ")");
        check(BuildIds.unionJar("union:" + fixJar.toUri().getRawPath() + "%2312!/") != null
                        && BuildIds.unionJar("union:" + fixJar.toUri().getRawPath() + "%2312_/META-INF/jarjar/x.jar") == null
                        && BuildIds.unionJar("union:" + fixJar.toUri().getRawPath() + "%23!/") == null
                        && BuildIds.unionJar("union:/no/such/file.jar%231!/") == null,
                "C1 (P3): only SJH's single-jar union form maps to a jar file");
        check(ml.mods.get("signedmod").signed && !ml.mods.get("fixture").signed, "Ad7 facts: SJH's security data per module");
        check(ml.mods.get("mrmod").multiRelease.contains("mr.Mr"), "Ad5 facts: SJH's multi-release overrides per module");
        Refusal cl = Closure.initialise(ml.kind(), ml.extraJdkClasses());
        check(cl == null, "U4: closure-ml.txt + Package/VersionInfo/NamedPackage initialise" + (cl == null ? "" : ": " + cl.detail));

        // ---- U4 dry run, while a mod thread holds the TCL's monitor: M0 never takes it (§7.7; R4 finding 12)
        Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (w.tcl) {
                held.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "holds the TCL monitor");
        holder.setDaemon(true);
        holder.start();
        held.await();
        Class<?>[] probe = new Class<?>[1];
        Stats dryStats = new Stats();
        Throwable[] dryErr = new Throwable[1];
        Thread m0 = new Thread(() -> {
            try {
                probe[0] = PLoop.dryRun(ml, env, event, MlPath.PROBE, dryStats);
            } catch (Throwable t) {
                dryErr[0] = t;
            }
        }, "M0");
        m0.start();
        m0.join(20_000);
        boolean done = !m0.isAlive();
        release.countDown();
        holder.join();
        m0.join();
        check(done && dryErr[0] == null, "U4 dry run completed while another thread held the TCL's monitor"
                + (dryErr[0] == null ? "" : ": " + dryErr[0]));
        check(probe[0] != null && probe[0].getClassLoader() == w.tcl && "fbprobe".equals(probe[0].getModule().getName()),
                "U4 dry run: the probe is defined by the TCL into FastBoot's module (" + (probe[0] == null ? "-" : probe[0].getModule()) + ")");
        check(ml.probeLoader.getDefinedPackage("net.dnlayu.fastboot.prefetch.probe") != null && !ml.dryRun,
                "U4: the package step ran against FastBoot's own SJH ModuleClassLoader (call sites linked on M0)");
        System.out.println("   U4 handle pre-warm: " + dryStats.prewarmNanos / 1000L + " us");
        int[] seen = {0};
        List<String> cold = fbtest.Customised.uncustomised(ml, ml.lookup(null), seen);
        check(cold.isEmpty() && seen[0] >= 16, "U4 pre-warm (P3b): all " + seen[0] + " method handles reachable from MlPath"
                + " (package step, ASM parse, tier rows) are customised on M0" + (cold.isEmpty() ? "" : "; not: " + cold));

        // ---- P over the fixture list
        MixinReplica mx = new MixinReplica(new HashSet<>(Set.of("fix.MixinTarget")), new String[0], new HashSet<>(),
                new HashSet<>(), new HashSet<>());
        Stats stats = new Stats();
        PLoop p = new PLoop(ml, mx, list, env, stats, event, System.nanoTime() + 60_000_000_000L, 1);
        p.start();
        long until = System.nanoTime() + 30_000_000_000L;
        while (!(stats.defined.get() == w.definedByP().size() && p.stillDeferred() == 2) && !p.finished()
                && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        check(p.stillDeferred() == 2, "Ad10′: the two entries of a module with no class loaded yet wait for a PD witness (deferred "
                + p.stillDeferred() + ", defined " + stats.defined.get() + ", skips " + stats.skipDetail() + ", errors "
                + stats.errors.get() + " " + stats.firstError + ")");
        p.requestStop(PLoop.RELOAD_DONE); // the render thread at the first overlay completion
        until = System.nanoTime() + 10_000_000_000L;
        while (!p.finished() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        check(p.finished() && p.stopReason() == PLoop.RELOAD_DONE, "P stopped at reload done (stop: " + PLoop.stopName(p.stopReason()) + ")");
        String gate = ml.deferGate("lm.A", null);
        check(gate != null && !ml.gateReady(gate), "Ad10′ gate for latemod is closed");
        for (String n : w.definedByP()) {
            check(ml.findLoaded(n) != null, "P defined " + n);
        }
        for (String n : w.leftToGame()) {
            check(ml.findLoaded(n) == null, "left to the game: " + n);
        }
        check(stats.skips.get(Stats.SKIP_TRANSFORM) == 5, "Ad6: TransformStore (Java + JS coremod), AT target, enum prototype, extra"
                + " plugin (" + stats.skipDetail() + ")");
        check(stats.skips.get(Stats.SKIP_ONLY_IN) == 3, "Ad9′: class-level @OnlyIn, DEDICATED_SERVER, malformed member @OnlyIn (R4 #9)");
        check(stats.skips.get(Stats.SKIP_INVALID) == 1 && stats.skips.get(Stats.SKIP_MIXIN) == 1, "Mixin-invalid and Mixin target");
        check(stats.skips.get(Stats.SKIP_SIGNED) == 1 && stats.skips.get(Stats.SKIP_MULTI_RELEASE) == 1,
                "Ad7 signed entry with a digest, Ad5 multi-release override");
        check(stats.skips.get(Stats.SKIP_OTHER) == 2, "R4 fix 3: the two non-JDK-manifest modules' classes");
        check(stats.skips.get(Stats.SKIP_JAVA) == 1 && stats.skips.get(Stats.SKIP_NOT_IN_LOADER) == 1, "java.* and a parent-loader class");
        check(stats.errors.get() == 0, "no errors (" + stats.firstError + ")");
        Class<?> plain = ml.findLoaded("fix.Plain");
        check(plain.getClassLoader() == w.tcl && "fixture".equals(plain.getModule().getName()), "P's class is in the game layer's module");
        check(plain.getProtectionDomain() == w.anchor.getProtectionDomain(), "P's define used the module's PD (the witness, identity)");
        Set<String> tracked = w.loadedClasses();
        for (String n : w.definedByP()) {
            check(tracked.contains(n), "Mixin tracker: P recorded " + n + " in loadedClasses before its define");
        }

        // ---- the game loads everything (Mixin's plugin set aside: no Mixin service in this JVM); compare with stock
        w.unplugMixin();
        for (String n : w.gameLoads()) {
            Class.forName(n, false, w.tcl);
        }
        check(ml.gateReady(gate), "Ad10′: the gate opens once the game has defined a class of the module (the witness)");
        Throwable bad = null;
        try {
            Class.forName("fix.BadOnlyIn", false, w.tcl);
        } catch (Throwable t) {
            bad = t;
        }
        check(bad != null, "R4 finding 9 reproduced: FML's own dist cleaner throws on a malformed member @OnlyIn ("
                + (bad == null ? "-" : bad.getClass().getSimpleName()) + "); P had left it to the game");
        World stock = new World(fx, work.resolve("stock"), Variant.STOCK);
        for (String n : stock.gameLoads()) {
            Class.forName(n, false, stock.tcl);
        }
        Map<String, String> a = w.packages();
        Map<String, String> b = stock.packages();
        check(a.equals(b), "the package step: every package (six attributes, sealed, module, identity) equals stock's"
                + (a.equals(b) ? " (" + a.size() + " facts)" : ": P " + diff(a, b) + " vs stock " + diff(b, a)));
        Package probePkg = w.tcl.getDefinedPackage("net.dnlayu.fastboot.prefetch.probe");
        Object probeMod = L.findGetter(Class.forName("java.lang.NamedPackage"), "module", Module.class)
                .asType(MethodType.methodType(Module.class, Package.class)).invoke(probePkg);
        check(probePkg != null && probe[0].getPackage() == probePkg && probeMod == probe[0].getModule(),
                "the probe's own package in the TCL is bound to FastBoot's module (no other class of it exists)");
        check(Class.forName("fix.GameOnly", false, w.tcl).getProtectionDomain() == plain.getProtectionDomain(),
                "the game's own later define in the module gets the same PD object P used");
        check(w.signerStatus("signed/S2.class").equals(stock.signerStatus("signed/S2.class")),
                "SJH signer status of a digest-free class in a signed module: P's record = stock's (" + w.signerStatus("signed/S2.class") + ")");
        check(java.lang.reflect.Modifier.isPublic(Class.forName("fix.AtTarget", false, w.tcl).getDeclaredField("hidden").getModifiers()),
                "the AT target got its transform from the game");
        check(Class.forName("fix.OnlyInMember", false, w.tcl).getDeclaredField("clientOnly") != null,
                "member-level @OnlyIn(CLIENT): P defined it, the field is there (the cleaner would keep it)");

        // ---- the R-rows never wait for a non-leaf monitor: Mixin's processors list (held through whole transforms)
        CountDownLatch procsHeld = new CountDownLatch(1);
        CountDownLatch procsRelease = new CountDownLatch(1);
        Thread mixinHolder = new Thread(() -> {
            synchronized (ml.mixinProcessors) {
                procsHeld.countDown();
                try {
                    procsRelease.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "holds Mixin's processors list");
        mixinHolder.setDaemon(true);
        mixinHolder.start();
        procsHeld.await();
        boolean[] rowResult = new boolean[1];
        Thread rowReader = new Thread(() -> {
            try {
                rowResult[0] = ml.rowsChanged();
            } catch (Throwable t) {
                rowResult[0] = true;
            }
        }, "R-rows");
        rowReader.start();
        rowReader.join(5_000);
        boolean rowsReturned = !rowReader.isAlive();
        procsRelease.countDown();
        mixinHolder.join();
        rowReader.join();
        check(rowsReturned, "R-rows are read without Mixin's processors-list monitor (a non-leaf), even while another thread holds it");

        // ---- R-row: the enum extender's prototypes replaced -> P stops before the package step of late.Late
        Field protos = Class.forName(MlChecks.ENUM_EXTENDER).getDeclaredField("prototypes");
        protos.setAccessible(true);
        Object old = protos.get(null);
        protos.set(null, Map.of("fix/Late", List.of()));
        PLoop p2 = new PLoop(ml, mx, new String[] {"late.Late"}, env, new Stats(), event, System.nanoTime() + 60_000_000_000L, 1);
        p2.start();
        until = System.nanoTime() + 10_000_000_000L;
        while (!p2.finished() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        check(p2.stopReason() == PLoop.R_ROW && ml.findLoaded("late.Late") == null && w.tcl.getDefinedPackage("late") == null,
                "R-row: replaced enum prototypes stop P before the package step (late's package not defined)");
        protos.set(null, old);

        // ---- Ad9′ ASM parse (unit): a class newer than the game's ASM, and malformed bytes
        byte[] v69 = Fixtures.classBytes("fix.V69", "java.lang.Object", new String[0], 69);
        int asmMax = asmMaxMajor();
        check(ml.ad9.asmParses(v69) == (69 <= asmMax), "Ad9′: the game's ASM (max class version " + asmMax + ") "
                + (69 <= asmMax ? "parses" : "rejects") + " a Java 25 class file");
        byte[] broken = Fixtures.classBytes("fix.Broken", "java.lang.Object");
        broken = java.util.Arrays.copyOf(broken, broken.length - 4);
        check(!ml.ad9.asmParses(broken), "Ad9′: truncated bytes the game's ASM rejects are left to the game");

        // ---- refusals: each exactly one line
        expectRefusal(fx, work, Variant.STATEFUL_PLUGIN, Refusal.Kind.CLASS_TRANSFORMER, "cases", "C6: an extra launch plugin failing tier V");
        expectRefusal(fx, work, Variant.SUBCLASS_TCL, Refusal.Kind.COMPONENT, "modified NeoForge class loader", "C25: a TransformingClassLoader subclass");
        expectRefusal(fx, work, Variant.THREE_PROCESSORS, Refusal.Kind.MIXIN, "processors", "C5: Mixin's plugin with a third processor");
        expectRefusal(fx, work, Variant.SERVER_DIST, Refusal.Kind.COMPONENT, "dist", "Ad9′: the dist cleaner set for a server");
        {   // P3: a filtered union jar (Sinytra Connector's remapped Fabric mods) is left to the game, not refused
            World fw = new World(fx, work.resolve("filtered"), Variant.FILTERED);
            MlPath fml = new MlPath();
            Refusal fr = fml.bind(fw.tcl);
            if (fr == null) {
                fr = fml.setUp(new Adapter.SetUp(Env.read(), fw.tcl, fw.anchor, fw.list()));
            }
            MlPath.Mod pm = fml.mods.get("plainmod");
            check(fr == null && pm != null && "union path filter".equals(pm.excluded) && fml.mods.get("fixture").excluded == null,
                    "C2 (P3): a filtered union jar is left to the game, the launch keeps prefetch ("
                            + (fr == null ? "on" : fr.line()) + ", plainmod " + (pm == null ? null : pm.excluded) + ")");
        }
        expectRefusal(fx, work, Variant.DIRECTORY, Refusal.Kind.LAYOUT, "development setup", "C2: a directory module");
        expectRefusal(fx, work, Variant.WRONG_PLUGIN_CLASS, Refusal.Kind.COMPONENT, "launch plugin", "C6: an audited plugin name with another class");
        if (System.getProperty("fbtest.connector") != null) {
            connector(fx, work);
        }
        System.setProperty(RouteLadder.FORCE, RouteLadder.HELPER);
        try {
            MlPath noRung = new MlPath();
            Refusal nr = noRung.bind(w.tcl);
            check(nr != null && nr.kind == Refusal.Kind.PRIVILEGE && nr.line().indexOf('\n') < 0,
                    "C15: no rung left (helper only, java.lang.invoke not open to it) -> exactly one line: " + (nr == null ? "none" : nr.line()));
        } finally {
            System.clearProperty(RouteLadder.FORCE);
        }
        check(MlChecks.mergedIntoFml(fx.mergedTcl()) && !MlChecks.mergedIntoFml(w.tcl.getClass()),
                "ML-b detection: a ModLauncher class inside FML's jar (NeoForge 21.8) is recognised");
        check(friendly[0] == 0, "no friendly line in this JVM (the Unsafe rung was never needed)");
        System.out.println("MlSmoke [" + tag + "]: " + passed + " checks passed");
    }

    static String diff(Map<String, String> x, Map<String, String> y) {
        Map<String, String> d = new TreeMap<>();
        for (Map.Entry<String, String> e : x.entrySet()) {
            if (!e.getValue().equals(y.get(e.getKey()))) {
                d.put(e.getKey(), e.getValue());
            }
        }
        return d.toString();
    }

    static int asmMaxMajor() throws Exception {
        int max = 0;
        for (Field f : Opcodes.class.getFields()) {
            if (f.getName().matches("V\\d+") && f.getType() == int.class) {
                max = Math.max(max, f.getInt(null) & 0xffff);
            }
        }
        return max;
    }

    /** P3b: Connector's real plugins from a pinned build (prefetch on, net.minecraft. left to the game) and unpinned. */
    static void connector(Fixture fx, Path work) throws Throwable {
        World cw = new World(fx, work.resolve("connector"), Variant.CONNECTOR);
        MlPath ml = new MlPath();
        Path state = work.resolve("connector-state");
        Refusal r = ml.bind(cw.tcl);
        if (r == null) {
            r = ml.setUp(new Adapter.SetUp(Env.read(), cw.tcl, cw.anchor, cw.list(), state));
        }
        check(r == null && ml.pluginSummary.contains("runtime_enum_extender=connector 2.0.0-beta")
                        && ml.pluginSummary.contains("connector_pre_launch=connector 2.0.0-beta"),
                "C6 (P3b): Connector's real LenientRuntimeEnumExtender and ConnectorPreLaunchPlugin from a pinned build are"
                        + " accepted (" + (r == null ? ml.pluginSummary : r.line() + " [" + r.detail + "]") + ")");
        check(java.util.Arrays.equals(ml.excludedPrefixes, new String[] {"net.minecraft."})
                        && ml.admit("net.minecraft.client.Minecraft") == Stats.SKIP_TRANSFORM && ml.admit("fix.Plain") == Adapter.OK,
                "C6 (P3b): connector_pre_launch's selection (net.minecraft.) is left to the game; other classes stay admitted");
        check(ml.enumPrototypes.contains("fix.EnumProto"), "C6 (P3b): enum prototypes read through NeoForge's own superclass");
        check(Files.readString(state.resolve("prefetch-pins.txt")).contains("2.0.0-beta"),
                "C6 (P3b): the verified Connector build is cached (prefetch-pins.txt)");
        MlPath again = new MlPath();
        Refusal r2 = again.bind(cw.tcl);
        if (r2 == null) {
            r2 = again.setUp(new Adapter.SetUp(Env.read(), cw.tcl, cw.anchor, cw.list(), state));
        }
        check(r2 == null, "C6 (P3b): the second set-up takes the cached verification");
        // C24 counts the prefix: a list that is mostly net.minecraft. classes is refused in one line
        List<String> mostlyGame = new ArrayList<>(List.of(cw.list()));
        int n = mostlyGame.size() + 2;
        for (int i = 0; i <= n; i++) {
            mostlyGame.add("net.minecraft.fake.C" + i);
        }
        MlPath third = new MlPath();
        Refusal r3 = third.bind(cw.tcl);
        if (r3 == null) {
            r3 = third.setUp(new Adapter.SetUp(Env.read(), cw.tcl, cw.anchor, mostlyGame.toArray(new String[0]), state));
        }
        check(r3 != null && r3.kind == Refusal.Kind.CLASS_TRANSFORMER && r3.detail.contains("C24"),
                "C24 (P3b): a list more than half selected by connector_pre_launch -> one line (" + (r3 == null ? "none" : r3.line()) + ")");
        expectRefusal(fx, work, Variant.CONNECTOR_UNPINNED, Refusal.Kind.UNKNOWN_BUILD, "Sinytra Connector",
                "C6 (P3b): Connector's plugins from a jar that is not a pinned build");
    }

    static void expectRefusal(Fixture fx, Path work, Variant v, Refusal.Kind kind, String subject, String what) throws Throwable {
        World w = new World(fx, work.resolve(v.name().toLowerCase()), v);
        MlPath ml = new MlPath();
        Refusal r = ml.bind(w.tcl);
        if (r == null) {
            r = ml.setUp(new Adapter.SetUp(Env.read(), w.tcl, w.anchor, w.list()));
        }
        check(r != null && r.kind == kind && r.line().contains(subject) && r.line().indexOf('\n') < 0,
                what + " -> exactly one line: " + (r == null ? "none" : r.line() + " [" + r.detail + "]"));
    }

    /** {@code routes} mode: the ladder alone in a fresh JVM, with the friendly line and the JDK's notice ordered. */
    static void routes(String expect) throws Throwable {
        int[] friendly = new int[1];
        if (expect.equals("warned")) {
            // another library (LWJGL in practice) already made the JDK print its one notice
            Class<?> uc = Class.forName("sun.misc.Unsafe");
            Field uf = uc.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object u = uf.get(null);
            uc.getMethod("objectFieldOffset", Field.class).invoke(u, Count.class.getDeclaredField("n"));
            System.err.println("(test: an Unsafe memory method was called before FastBoot)");
        }
        RouteLadder.Result r = RouteLadder.obtain(new Count(friendly));
        System.err.flush();
        String state = RouteLadder.memoryAccessOption() + "/" + RouteLadder.memoryAccessWarned();
        System.out.println("ROUTE " + r.rung + " friendly=" + friendly[0] + " memory=" + r.memoryAccess + " state-after=" + state);
        switch (expect) {
            case "silent":
                check(r.lookup != null && friendly[0] == 0, "routes: rung " + r.rung + " resolved silently");
                break;
            case "unsafe":
                check(r.lookup != null && r.rung.equals(RouteLadder.UNSAFE), "routes: the forced Unsafe rung resolves");
                int f = Runtime.version().feature();
                check(friendly[0] == (f >= 24 ? 1 : 0), "routes: the friendly line ran " + friendly[0] + " time(s) on Java " + f
                        + " (only when the JDK prints its notice: " + r.memoryAccess + ")");
                break;
            case "unsafe-any":
                // P2d route matrix: any --sun-misc-unsafe-memory-access value; run.sh checks the friendly line against
                // what the JDK actually printed (one friendly line, first, exactly when the JDK prints its notice)
                check(r.lookup != null && r.rung.equals(RouteLadder.UNSAFE) && friendly[0] <= 1,
                        "routes: the forced Unsafe rung resolves, friendly line at most once (" + r.memoryAccess + ")");
                break;
            case "warned":
                check(r.lookup != null && r.rung.equals(RouteLadder.UNSAFE) && friendly[0] == 0,
                        "routes: notice already printed by someone else -> Unsafe rung, no friendly line (" + r.memoryAccess + ")");
                break;
            case "deny":
                check(r.lookup == null && friendly[0] == 0 && r.detail.toString().contains("C23"),
                        "routes: --sun-misc-unsafe-memory-access=deny skips the Unsafe rung (C23), no friendly line: " + r.detail);
                Refusal one = Refusal.of(Refusal.Kind.PRIVILEGE, "no supported way to reach the class loader", r.detail.toString());
                check(one.line().indexOf('\n') < 0, "routes: the refusal is one line: " + one.line());
                break;
            default:
                throw new IllegalArgumentException(expect);
        }
        System.out.println("MlSmoke routes [" + tag + ", " + expect + "]: " + passed + " checks passed");
    }

    /** The friendly-line stand-in: counts and prints a marker so run.sh can check its order against the JDK notice. */
    static final class Count implements Runnable {
        final int[] n;

        Count(int[] n) {
            this.n = n;
        }

        @Override
        public void run() {
            n[0]++;
            System.err.println("FASTBOOT-FRIENDLY-LINE");
            System.err.flush();
        }
    }

    static String version(String cls) {
        try {
            String s = Class.forName(cls, false, MlSmoke.class.getClassLoader()).getProtectionDomain().getCodeSource().getLocation().getPath();
            return s.substring(s.lastIndexOf('/') + 1);
        } catch (Throwable t) {
            return "?";
        }
    }

    // ------------------------------------------------------------------ fixtures

    enum Variant { NORMAL, STOCK, STATEFUL_PLUGIN, SUBCLASS_TCL, THREE_PROCESSORS, SERVER_DIST, FILTERED, DIRECTORY, WRONG_PLUGIN_CLASS,
        CONNECTOR, CONNECTOR_UNPINNED }

    /**
     * P3b: Sinytra Connector's two REAL launch plugins (LenientRuntimeEnumExtender replacing runtime_enum_extender,
     * ConnectorPreLaunchPlugin as connector_pre_launch), loaded from a pinned Connector jar ({@code fbtest.connector}),
     * or from a copy with one extra entry (not pinned).
     */
    static ClassLoader connectorLoader(boolean pinned, Path dir) throws Exception {
        Path jar = Path.of(System.getProperty("fbtest.connector"));
        if (!pinned) {
            Path copy = dir.resolve("connector-repacked.jar");
            Files.createDirectories(dir);
            try (java.util.zip.ZipFile in = new java.util.zip.ZipFile(jar.toFile());
                    java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(copy))) {
                for (java.util.Enumeration<? extends java.util.zip.ZipEntry> es = in.entries(); es.hasMoreElements(); ) {
                    java.util.zip.ZipEntry e = es.nextElement();
                    out.putNextEntry(new java.util.zip.ZipEntry(e.getName()));
                    out.write(in.getInputStream(e).readAllBytes());
                }
                out.putNextEntry(new java.util.zip.ZipEntry("extra.txt"));
                out.write(1);
            }
            jar = copy;
        }
        return new java.net.URLClassLoader(new java.net.URL[] {jar.toUri().toURL()}, MlSmoke.class.getClassLoader());
    }

    /** The jars, built once. */
    static final class Fixture {
        final Path dir;
        Path fixture;
        Path probe;
        Path mr;
        Path signed;
        Path plainJar;
        Path latemod;
        Path evilman;
        Path evilattr;
        Path merged;

        Fixture(Path work, String jarsigner, String keytool) throws Exception {
            dir = work.resolve("jars");
            Files.createDirectories(dir);
            Map<String, byte[]> fx = Fixtures.classes("fix.Anchor", "java.lang.Object", "fix.sub.Base", "java.lang.Object",
                    "fix.sub.Child", "fix.sub.Base", "fix.sealed.S1", "java.lang.Object", "fix.Plain", "java.lang.Object",
                    "fix.EnumProto", "java.lang.Object", "fix.CoreModTarget", "java.lang.Object", "fix.JsTarget", "java.lang.Object",
                    "fix.Invalid", "java.lang.Object", "fix.MixinTarget", "java.lang.Object", "fix.GameOnly", "java.lang.Object",
                    "com.example.gen.Gen1", "java.lang.Object", "late.Late", "java.lang.Object", "fix.other.O1", "java.lang.Object");
            fx.put("fix/AtTarget.class", withPrivateField("fix.AtTarget", "hidden"));
            fx.put("fix/OnlyInClass.class", onlyIn("fix.OnlyInClass", true, "CLIENT", true));
            fx.put("fix/OnlyInMember.class", onlyIn("fix.OnlyInMember", false, "CLIENT", true));
            fx.put("fix/ServerRef.class", onlyIn("fix.ServerRef", false, "DEDICATED_SERVER", true));
            fx.put("fix/BadOnlyIn.class", onlyIn("fix.BadOnlyIn", false, "CLIENT", false));
            fx.putAll(Fixtures.bulk("fixb", BULK));
            String man = "Manifest-Version: 1.0\r\nAutomatic-Module-Name: fixture\r\nImplementation-Title: Fixture main\r\n"
                    + "Specification-Version: 7\r\nImplementation-Vendor: Main Vendor\r\n\r\n"
                    + "Name: fix/sub/\r\nImplementation-Title: Sub impl\r\nSpecification-Vendor: Sub vendor\r\n\r\n"
                    + "Name: fix/sealed/\r\nSealed: true\r\nImplementation-Version: 9.9\r\n\r\n";
            fixture = Fixtures.jar(dir.resolve("fixture.jar"), man, fx);
            Map<String, byte[]> pr = new LinkedHashMap<>();
            for (String n : new String[] {"net/dnlayu/fastboot/prefetch/probe/Probe.class",
                    "net/dnlayu/fastboot/prefetch/probe/ProbeBase.class"}) {
                try (InputStream in = MlSmoke.class.getResourceAsStream("/" + n)) {
                    pr.put(n, in.readAllBytes());
                }
            }
            pr.put("fbanchor/Anchor.class", Fixtures.classBytes("fbanchor.Anchor", "java.lang.Object"));
            probe = Fixtures.jar(dir.resolve("fbprobe.jar"), "Manifest-Version: 1.0\r\nAutomatic-Module-Name: fbprobe\r\n"
                    + "Implementation-Title: FastBoot\r\n\r\n", pr);
            Map<String, byte[]> m = new LinkedHashMap<>();
            m.put("mr/Mr.class", Fixtures.classBytes("mr.Mr", "java.lang.Object"));
            m.put("META-INF/versions/21/mr/Mr.class", Fixtures.classBytes("mr.Mr", "java.lang.Object"));
            m.put("mrw/W.class", Fixtures.classBytes("mrw.W", "java.lang.Object"));
            mr = Fixtures.jar(dir.resolve("mrmod.jar"), "Manifest-Version: 1.0\r\nAutomatic-Module-Name: mrmod\r\nMulti-Release: true\r\n\r\n", m);
            // a module SJH reads with signing data: S1 signed for real (a digest section), S2 added afterwards (none)
            Path unsigned = Fixtures.jar(dir.resolve("signed-in.jar"), "Manifest-Version: 1.0\r\nAutomatic-Module-Name: signedmod\r\n\r\n",
                    new LinkedHashMap<>(Map.of("signed/S1.class", Fixtures.classBytes("signed.S1", "java.lang.Object"))));
            Path ks = dir.resolve("ks.p12");
            exec(keytool, "-genkeypair", "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12",
                    "-alias", "modsign", "-keyalg", "EC", "-dname", "CN=fastboot test", "-validity", "3650");
            exec(jarsigner, "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12", unsigned.toString(), "modsign");
            signed = dir.resolve("signedmod.jar");
            try (JarFile in = new JarFile(unsigned.toFile(), false);
                 JarOutputStream out = new JarOutputStream(Files.newOutputStream(signed))) {
                for (JarEntry e : java.util.Collections.list(in.entries())) {
                    out.putNextEntry(new JarEntry(e.getName()));
                    try (InputStream s = in.getInputStream(e)) {
                        s.transferTo(out);
                    }
                    out.closeEntry();
                }
                out.putNextEntry(new JarEntry("signed/S2.class"));
                out.write(Fixtures.classBytes("signed.S2", "java.lang.Object"));
                out.closeEntry();
                out.putNextEntry(new JarEntry("signedw/W.class"));
                out.write(Fixtures.classBytes("signedw.W", "java.lang.Object"));
                out.closeEntry();
            }
            evilman = Fixtures.jar(dir.resolve("evilman.jar"), null, new LinkedHashMap<>(Map.of("evil/M1.class",
                    Fixtures.classBytes("evil.M1", "java.lang.Object"))));
            evilattr = Fixtures.jar(dir.resolve("evilattr.jar"), null, new LinkedHashMap<>(Map.of("evila/A1.class",
                    Fixtures.classBytes("evila.A1", "java.lang.Object"))));
            plainJar = Fixtures.jar(dir.resolve("plainmod.jar"), "Manifest-Version: 1.0\r\nAutomatic-Module-Name: plainmod\r\n\r\n",
                    new LinkedHashMap<>(Map.of("pm/P.class", Fixtures.classBytes("pm.P", "java.lang.Object"),
                            "pmw/W.class", Fixtures.classBytes("pmw.W", "java.lang.Object"))));
            latemod = Fixtures.jar(dir.resolve("latemod.jar"), "Manifest-Version: 1.0\r\nAutomatic-Module-Name: latemod\r\n\r\n",
                    Fixtures.classes("lm.A", "java.lang.Object", "lm.B", "java.lang.Object"));
            Map<String, byte[]> mg = new LinkedHashMap<>();
            mg.put("fake/MergedTcl.class", Fixtures.classBytes("fake.MergedTcl", "java.lang.Object"));
            mg.put("net/neoforged/fml/loading/FMLLoader.class", Fixtures.classBytes("net.neoforged.fml.loading.FMLLoader", "java.lang.Object"));
            merged = Fixtures.jar(dir.resolve("fml-9-merged.jar"), "Manifest-Version: 1.0\r\n\r\n", mg);
        }

        Class<?> mergedTcl() throws Exception {
            return Class.forName("fake.MergedTcl", false, new java.net.URLClassLoader(new java.net.URL[] {merged.toUri().toURL()}, null));
        }

        static void exec(String... cmd) throws Exception {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            if (p.waitFor() != 0) {
                throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
            }
        }

        static byte[] withPrivateField(String name, String field) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, name.replace('.', '/'), null, "java/lang/Object", null);
            cw.visitField(Opcodes.ACC_PRIVATE, field, "I", null, null).visitEnd();
            cw.visitEnd();
            return cw.toByteArray();
        }

        /** A class with an @OnlyIn: class-level or on a field; {@code wellFormed} false = no {@code value} (R4 #9). */
        static byte[] onlyIn(String name, boolean classLevel, String dist, boolean wellFormed) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, name.replace('.', '/'), null, "java/lang/Object", null);
            String d = "Lnet/neoforged/api/distmarker/OnlyIn;";
            if (classLevel) {
                AnnotationVisitor av = cw.visitAnnotation(d, true);
                av.visitEnum("value", "Lnet/neoforged/api/distmarker/Dist;", dist);
                av.visitEnd();
            }
            FieldVisitor fv = cw.visitField(Opcodes.ACC_PUBLIC, "clientOnly", "I", null, null);
            if (!classLevel) {
                AnnotationVisitor av = fv.visitAnnotation(d, true);
                if (wellFormed) {
                    av.visitEnum("value", "Lnet/neoforged/api/distmarker/Dist;", dist);
                }
                av.visitEnd();
            }
            fv.visitEnd();
            cw.visitEnd();
            return cw.toByteArray();
        }
    }

    /** A Manifest subclass (R4 fix 3: its getAttributes could load classes inside the TCL's monitor). */
    public static final class EvilManifest extends Manifest {
        @Override
        public Attributes getAttributes(String name) {
            return super.getAttributes(name);
        }
    }

    /** An Attributes subclass inside a plain Manifest (R4 fix 3). */
    public static final class EvilAttributes extends Attributes {
        @Override
        public String getValue(Attributes.Name name) {
            return super.getValue(name);
        }
    }

    /** One game: SJH modules, a TransformStore and plugins, a real TransformingClassLoader. */
    static final class World {
        final Fixture fx;
        final Path dir;
        final Variant v;
        ClassLoader tcl;
        Class<?> anchor;
        Object pluginHandler;
        Object tracker;
        Map<String, Object> jarsByModule = new LinkedHashMap<>();

        World(Fixture fx, Path dir, Variant v) throws Throwable {
            this.fx = fx;
            this.dir = dir;
            this.v = v;
            build();
        }

        String[] list() {
            List<String> l = new ArrayList<>(List.of("fix.Anchor", "signedw.W", "mrw.W", "pmw.W", "fix.sub.Child",
                    "fix.sealed.S1", "fix.Plain", "fix.OnlyInMember", "fix.other.O1",
                    "fix.CoreModTarget", "fix.JsTarget", "fix.AtTarget", "fix.EnumProto", "com.example.gen.Gen1",
                    "fix.OnlyInClass", "fix.ServerRef", "fix.BadOnlyIn", "fix.Invalid", "fix.MixinTarget",
                    "signed.S1", "signed.S2", "mr.Mr", "evil.M1", "evila.A1", "pm.P", "lm.A", "lm.B", "java.lang.String",
                    "org.objectweb.asm.Type", "fbanchor.Anchor"));
            l.addAll(Fixtures.bulkNames("fixb", BULK)); // P3b (G3): every handle invoked well over 127 times on P
            return l.toArray(new String[0]);
        }

        List<String> definedByP() {
            List<String> l = new ArrayList<>(List.of("fix.sub.Base", "fix.sub.Child", "fix.sealed.S1", "fix.Plain",
                    "fix.OnlyInMember", "fix.other.O1", "signed.S2", "pm.P"));
            l.addAll(Fixtures.bulkClasses("fixb", BULK));
            return l;
        }

        List<String> leftToGame() {
            return List.of("fix.CoreModTarget", "fix.JsTarget", "fix.AtTarget", "fix.EnumProto", "com.example.gen.Gen1",
                    "fix.OnlyInClass", "fix.ServerRef", "fix.BadOnlyIn", "fix.Invalid", "fix.MixinTarget", "signed.S1",
                    "mr.Mr", "evil.M1", "evila.A1", "lm.A", "lm.B");
        }

        /** What the game loads after P (both worlds): everything it can load (the invalid class would throw). */
        List<String> gameLoads() {
            List<String> l = new ArrayList<>();
            for (String n : list()) {
                // the invalid class would throw (as stock); the enum prototype fixture is not an extensible enum
                if (!n.equals("fix.Invalid") && !n.equals("fix.EnumProto") && !n.equals("fix.BadOnlyIn") && !n.startsWith("java.") && !n.startsWith("org.")
                        && !n.startsWith("fbanchor")) {
                    l.add(n);
                }
            }
            l.add("fix.GameOnly");
            return l;
        }

        void build() throws Throwable {
            Files.createDirectories(dir);
            // fresh copies per world: SJH caches CodeSources by URL
            List<Object> jars = new ArrayList<>();
            Class<?> secureJar = Class.forName("cpw.mods.jarhandling.SecureJar");
            Class<?> builderC = Class.forName("cpw.mods.jarhandling.JarContentsBuilder");
            Class<?> contentsC = Class.forName("cpw.mods.jarhandling.JarContents");
            MethodHandle from = L.findStatic(secureJar, "from", MethodType.methodType(secureJar, Path[].class));
            MethodHandle fromContents = L.findStatic(secureJar, "from", MethodType.methodType(secureJar, contentsC));
            for (Path src : new Path[] {fx.fixture, fx.probe, fx.mr, fx.signed, fx.plainJar, fx.latemod}) {
                Path c = dir.resolve(src.getFileName());
                Files.copy(src, c, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                if (v == Variant.FILTERED && src == fx.plainJar) {
                    Object b = builderC.getConstructor().newInstance();
                    builderC.getMethod("paths", Path[].class).invoke(b, (Object) new Path[] {c});
                    Class<?> filter = Class.forName("cpw.mods.niofs.union.UnionPathFilter");
                    Object f = Proxy.newProxyInstance(filter.getClassLoader(), new Class<?>[] {filter}, (px, m, a) ->
                            m.getName().equals("test") ? Boolean.TRUE : m.getName().equals("hashCode") ? 1 : m.getName().equals("equals") ? px == a[0] : "filter");
                    builderC.getMethod("pathFilter", filter).invoke(b, f);
                    jars.add(fromContents.invoke(builderC.getMethod("build").invoke(b)));
                } else if (v == Variant.DIRECTORY && src == fx.plainJar) {
                    Path d = dir.resolve("plaindir");
                    Files.createDirectories(d.resolve("pm"));
                    Files.createDirectories(d.resolve("META-INF"));
                    Files.write(d.resolve("pm/P.class"), Fixtures.classBytes("pm.P", "java.lang.Object"));
                    Files.writeString(d.resolve("META-INF/MANIFEST.MF"), "Manifest-Version: 1.0\r\nAutomatic-Module-Name: plainmod\r\n\r\n");
                    jars.add(from.invoke(new Path[] {d}));
                } else {
                    jars.add(from.invoke(new Path[] {c}));
                }
            }
            for (Path src : new Path[] {fx.evilman, fx.evilattr}) {
                Path c = dir.resolve(src.getFileName());
                Files.copy(src, c, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                boolean man = src == fx.evilman;
                Supplier<Manifest> sup = man ? EvilManifest::new : () -> {
                    Manifest m = new Manifest();
                    m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
                    m.getMainAttributes().putValue("Automatic-Module-Name", "evilattr");
                    m.getEntries().put("evila/", new EvilAttributes());
                    return m;
                };
                Object b = builderC.getConstructor().newInstance();
                builderC.getMethod("paths", Path[].class).invoke(b, (Object) new Path[] {c});
                builderC.getMethod("defaultManifest", Supplier.class).invoke(b, sup);
                Object contents = builderC.getMethod("build").invoke(b);
                Class<?> meta = Class.forName("cpw.mods.jarhandling.JarMetadata");
                Class<?> simple = Class.forName("cpw.mods.jarhandling.impl.SimpleJarMetadata");
                Set<String> pkgs = Set.of(man ? "evil" : "evila");
                Supplier<Set<String>> ps = () -> pkgs;
                Object md = L.findConstructor(simple, MethodType.methodType(void.class, String.class, String.class, Supplier.class,
                        List.class)).invoke(man ? "evilman" : "evilattr", "1.0", ps, List.of());
                jars.add(L.findStatic(secureJar, "from", MethodType.methodType(secureJar, contentsC, meta)).invoke(contents, md));
            }
            // P3: FML 4's mixin_synthetic module is an SJH VirtualJar (no files); every real NeoForge 21.1 game has one
            jars.add(Class.forName("cpw.mods.jarhandling.VirtualJar").getConstructor(String.class, Path.class, String[].class)
                    .newInstance("mixin_synthetic", dir.resolve("fixture.jar"), new String[] {"org.spongepowered.asm.synthetic.args"}));
            // P3: a third-party in-memory module (as Sinytra Connector's DummyVirtualJar): a SecureJar whose module data
            // provider is not SJH's class and whose location names no file (Connector: file:///~nonexistent), here a
            // proxy over another VirtualJar
            Object inner = Class.forName("cpw.mods.jarhandling.VirtualJar").getConstructor(String.class, Path.class, String[].class)
                    .newInstance("thirdparty_virtual", dir.resolve("fixture.jar"), new String[] {"com.example.generated"});
            Class<?> mdpI = Class.forName("cpw.mods.jarhandling.SecureJar$ModuleDataProvider");
            Object innerProv = secureJar.getMethod("moduleDataProvider").invoke(inner);
            Object prov = java.lang.reflect.Proxy.newProxyInstance(mdpI.getClassLoader(), new Class<?>[] {mdpI},
                    (px, m, args) -> m.getName().equals("uri") ? java.net.URI.create("file:///~nonexistent") : m.invoke(innerProv, args));
            jars.add(java.lang.reflect.Proxy.newProxyInstance(secureJar.getClassLoader(), new Class<?>[] {secureJar},
                    (px, m, args) -> m.getName().equals("moduleDataProvider") ? prov : m.invoke(inner, args)));
            Object array = java.lang.reflect.Array.newInstance(secureJar, jars.size());
            for (int i = 0; i < jars.size(); i++) {
                java.lang.reflect.Array.set(array, i, jars.get(i));
            }
            Class<?> jmf = Class.forName("cpw.mods.cl.JarModuleFinder");
            ModuleFinder finder = (ModuleFinder) jmf.getMethod("of", array.getClass()).invoke(null, array);
            List<String> roots = new ArrayList<>();
            for (var ref : finder.findAll()) {
                roots.add(ref.descriptor().name());
            }
            Configuration cf = ModuleLayer.boot().configuration().resolveAndBind(finder, ModuleFinder.of(), roots);

            // ModLauncher: TransformStore (+ a Java ITransformer and a JS coremod), LaunchPluginHandler
            Class<?> ts = Class.forName("cpw.mods.modlauncher.TransformStore");
            Object store = ts.getConstructor().newInstance();
            addTransformers(store);
            List<Object> plugins = plugins();
            Class<?> lph = Class.forName("cpw.mods.modlauncher.LaunchPluginHandler");
            pluginHandler = lph.getConstructor(Stream.class).newInstance(plugins.stream());
            Class<?> envC = Class.forName("cpw.mods.modlauncher.Environment");
            Object environment = L.findConstructor(envC, MethodType.methodType(void.class, Class.forName("cpw.mods.modlauncher.Launcher")))
                    .invoke((Object) null);
            Class<?> tclC = v == Variant.SUBCLASS_TCL ? SubTcl.class : Class.forName(MlPath.LOADER);
            ClassLoader loader = (ClassLoader) tclC.getConstructor(ts, lph, envC, Configuration.class, List.class)
                    .newInstance(store, pluginHandler, environment, cf, List.of(ModuleLayer.boot()));
            ModuleLayer.defineModules(cf, List.of(ModuleLayer.boot()), n -> loader);
            tcl = loader;
            if (tracker != null) {
                @SuppressWarnings("unchecked")
                Set<String> inv = (Set<String>) get(tracker, "invalidClasses");
                inv.add("fix.Invalid");
            }
            // before Main HEAD: the game has loaded classes of the modules (PD witnesses; Main's own package). Mixin's
            // plugin is set aside while the GAME loads (its handler needs a running Mixin service; FastBoot never calls it)
            Object mx = unplugMixin();
            anchor = Class.forName("fix.Anchor", false, tcl);
            for (String n : new String[] {"fbanchor.Anchor", "signedw.W", "mrw.W", "pmw.W"}) {
                if (v != Variant.DIRECTORY || !n.equals("pmw.W")) {
                    Class.forName(n, false, tcl);
                }
            }
            replug(mx);
        }

        void addTransformers(Object store) throws Throwable {
            Class<?> ts = store.getClass();
            Class<?> label = Class.forName("cpw.mods.modlauncher.TransformTargetLabel");
            Class<?> xf = Class.forName("cpw.mods.modlauncher.api.ITransformer");
            Class<?> svc = Class.forName("cpw.mods.modlauncher.api.ITransformationService");
            MethodHandle add = L.findVirtual(ts, "addTransformer", MethodType.methodType(void.class, label, xf, svc));
            MethodHandle fromTarget = L.findConstructor(label, MethodType.methodType(void.class, Class.forName(
                    "cpw.mods.modlauncher.api.ITransformer$Target")));
            Object service = Proxy.newProxyInstance(svc.getClassLoader(), new Class<?>[] {svc}, (px, m, a) ->
                    m.getName().equals("hashCode") ? 5 : m.getName().equals("equals") ? px == a[0] : "fbtest");
            // a Java ITransformer (what FML's CoreModFile / an ICoreMod registers), class target fix.CoreModTarget
            Object java = Proxy.newProxyInstance(xf.getClassLoader(), new Class<?>[] {xf}, (px, m, a) -> {
                switch (m.getName()) {
                    case "transform": return a[0];
                    case "castVote": return enumValue(Class.forName("cpw.mods.modlauncher.api.TransformerVoteResult"), "YES");
                    case "targets": return Set.of(target("fix.CoreModTarget"));
                    case "labels": return new String[] {"fbtest"};
                    case "hashCode": return 7;
                    case "equals": return px == a[0];
                    default: return "java coremod";
                }
            });
            for (Object t : (Set<?>) xf.getMethod("targets").invoke(java)) {
                add.invoke(store, fromTarget.invoke(t), java, service);
            }
            // a JS coremod through NeoForge's real coremods engine (Nashorn), as FML 4's CoreModScriptLoader does
            Class<?> engineC = Class.forName("net.neoforged.coremod.CoreModScriptingEngine");
            Object engine = engineC.getConstructor().newInstance();
            Class<?> src = Class.forName("net.neoforged.coremod.ICoreModScriptSource");
            String js = "function initializeCoreMod() { return { 'fbtest': { 'target': { 'type': 'CLASS', 'name': 'fix.JsTarget' },"
                    + " 'transformer': function(cn) { return cn; } } }; }";
            Object source = Proxy.newProxyInstance(src.getClassLoader(), new Class<?>[] {src}, (px, m, a) -> {
                switch (m.getName()) {
                    case "getOwnerId": return "fbtest";
                    case "readCoreMod": return new StringReader(js);
                    case "getAdditionalFile": throw new IOException("none");
                    case "getDebugSource": return "fbtest.js";
                    case "hashCode": return 9;
                    case "equals": return px == a[0];
                    default: return "js";
                }
            });
            engineC.getMethod("loadCoreMod", src).invoke(engine, source);
            for (Object x : (List<?>) engineC.getMethod("initializeCoreMods").invoke(engine)) {
                for (Object t : (Collection<?>) xf.getMethod("targets").invoke(x)) {
                    add.invoke(store, fromTarget.invoke(t), x, service);
                }
            }
        }

        static Object target(String cls) throws Exception {
            Class<?> t = Class.forName("cpw.mods.modlauncher.api.ITransformer$Target");
            return t.getMethod("targetClass", String.class).invoke(null, cls);
        }

        static Object enumValue(Class<?> c, String name) {
            for (Object o : c.getEnumConstants()) {
                if (((Enum<?>) o).name().equals(name)) {
                    return o;
                }
            }
            throw new IllegalArgumentException(name);
        }

        List<Object> plugins() throws Throwable {
            List<Object> out = new ArrayList<>();
            // FML 4's three launch plugins
            Object dist = Class.forName(MlChecks.DIST_CLEANER).getConstructor().newInstance();
            Class<?> distEnum = Class.forName("net.neoforged.api.distmarker.Dist");
            dist.getClass().getMethod("setDistribution", distEnum).invoke(dist, enumValue(distEnum,
                    v == Variant.SERVER_DIST ? "DEDICATED_SERVER" : "CLIENT"));
            out.add(dist);
            Class<?> enumExt = Class.forName(MlChecks.ENUM_EXTENDER);
            Field protos = enumExt.getDeclaredField("prototypes");
            protos.setAccessible(true);
            protos.set(null, Map.of("fix/EnumProto", List.of()));
            if (v == Variant.CONNECTOR || v == Variant.CONNECTOR_UNPINNED) {
                ClassLoader cl = connectorLoader(v == Variant.CONNECTOR, dir.resolve("connector"));
                out.add(Class.forName("org.sinytra.connector.service.hacks.LenientRuntimeEnumExtender", true, cl).getConstructor().newInstance());
                out.add(Class.forName("org.sinytra.connector.service.ConnectorPreLaunchPlugin", true, cl).getConstructor().newInstance());
            } else {
                out.add(enumExt.getConstructor().newInstance());
            }
            out.add(Class.forName(MlChecks.SLF4J_FIXER).getConstructor().newInstance());
            // the AT plugin over a real engine with one AT line
            Object at = Class.forName(MlChecks.AT_SERVICE).getConstructor().newInstance();
            Object engine = at.getClass().getField("engine").get(at);
            Path atFile = dir.resolve("fixture_at.cfg");
            Files.writeString(atFile, "public fix.AtTarget hidden # make it public\n");
            engine.getClass().getMethod("loadATFromPath", Path.class).invoke(engine, atFile);
            out.add(at);
            // Mixin's ModLauncher plugin with its real handler (a pass-through transformer) and tracker
            Object mixin = Class.forName(MlChecks.MIXIN_LEGACY).getConstructor().newInstance();
            Object handler = L.findConstructor(Class.forName(MlChecks.MIXIN_HANDLER), MethodType.methodType(void.class)).invoke();
            tracker = L.findConstructor(Class.forName(MlChecks.MIXIN_TRACKER), MethodType.methodType(void.class)).invoke();
            Class<?> iface = Class.forName("org.spongepowered.asm.mixin.transformer.IMixinTransformer");
            Object transformer = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, (px, m, a) ->
                    m.getName().equals("hashCode") ? 3 : m.getName().equals("equals") ? px == a[0]
                            : m.getName().equals("toString") ? "pass-through Mixin transformer" : Boolean.FALSE);
            set(handler, "transformer", transformer);
            @SuppressWarnings("unchecked")
            List<Object> procs = (List<Object>) get(mixin, "processors");
            procs.add(handler);
            procs.add(tracker);
            if (v == Variant.THREE_PROCESSORS) {
                procs.add(L.findConstructor(Class.forName(MlChecks.MIXIN_TRACKER), MethodType.methodType(void.class)).invoke());
            }
            if (v != Variant.STOCK) {
                out.add(mixin);
            } else {
                tracker = null;
            }
            // an extra boot-layer launch plugin: tier V (a prefix), or stateful (refused)
            out.add(Class.forName(v == Variant.STATEFUL_PLUGIN ? "vcases.MlCases$M3Stateful" : "vcases.MlCases$M1Prefix")
                    .getConstructor().newInstance());
            if (v == Variant.WRONG_PLUGIN_CLASS) {
                out.add(new WrongSlf4j());
                out.removeIf(p -> p.getClass().getName().equals(MlChecks.SLF4J_FIXER));
            }
            return out;
        }

        Object unplugMixin() throws Throwable {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) get(pluginHandler, "plugins");
            return m.remove("mixin");
        }

        void replug(Object mixin) throws Throwable {
            if (mixin != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) get(pluginHandler, "plugins");
                m.put("mixin", mixin);
            }
        }

        @SuppressWarnings("unchecked")
        Set<String> loadedClasses() throws Throwable {
            Set<String> s = (Set<String>) get(tracker, "loadedClasses");
            synchronized (s) {
                return new HashSet<>(s);
            }
        }

        /** Package facts of the fixture modules: six attributes, sealed, the bound module, identity with getDefinedPackage. */
        Map<String, String> packages() throws Throwable {
            Map<String, String> s = new TreeMap<>();
            Class<?> np = Class.forName("java.lang.NamedPackage");
            MethodHandle mod = L.findGetter(np, "module", Module.class).asType(MethodType.methodType(Module.class, Package.class));
            for (String n : gameLoads()) {
                Class<?> c = Class.forName(n, false, tcl);
                Package p = c.getPackage();
                s.put("identity " + n, String.valueOf(p == tcl.getDefinedPackage(c.getPackageName())));
                s.put("pkg " + p.getName(), String.join("|", String.valueOf(p.getSpecificationTitle()),
                        String.valueOf(p.getSpecificationVersion()), String.valueOf(p.getSpecificationVendor()),
                        String.valueOf(p.getImplementationTitle()), String.valueOf(p.getImplementationVersion()),
                        String.valueOf(p.getImplementationVendor()), "sealed=" + p.isSealed(), "module=" + mod.invoke(p)));
                ProtectionDomain pd = c.getProtectionDomain();
                Class<?> a0 = Class.forName(c.getModule().getName().equals("fixture") ? "fix.Anchor" : n, false, tcl);
                s.put("pd " + n, String.valueOf(pd == a0.getProtectionDomain()));
            }
            for (Package p : tcl.getDefinedPackages()) {
                if (!p.getName().equals("net.dnlayu.fastboot.prefetch.probe")) { // FastBoot's own, from the U4 dry run
                    s.putIfAbsent("pkg " + p.getName(), "extra package module=" + mod.invoke(p));
                }
            }
            return s;
        }

        String signerStatus(String entry) throws Throwable {
            for (Object j : ((Map<?, ?>) get(tcl, "resolvedRoots")).values()) {
                Object prov = L.findVirtual(j.getClass(), "jar", MethodType.methodType(Class.forName(MlChecks.MDP))).invoke(j);
                if (!prov.getClass().getName().equals(MlChecks.JMDP)) {
                    continue; // the in-memory modules (P3)
                }
                Object jar = get(prov, "jar");
                if (String.valueOf(L.findVirtual(jar.getClass(), "name", MethodType.methodType(String.class)).invoke(jar)).equals("signedmod")) {
                    return String.valueOf(L.findVirtual(jar.getClass(), "getFileStatus", MethodType.methodType(
                            Class.forName("cpw.mods.jarhandling.SecureJar$Status"), String.class)).invoke(jar, entry));
                }
            }
            return "no signed module";
        }

        static Object get(Object o, String name) throws Throwable {
            for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    if (f.getName().equals(name)) {
                        return L.unreflectGetter(f).invoke(o);
                    }
                }
            }
            throw new NoSuchFieldException(name);
        }

        static void set(Object o, String name, Object value) throws Throwable {
            Field f = o.getClass().getDeclaredField(name);
            L.unreflectSetter(f).invoke(o, value);
        }
    }

    /** C25: a subclass of ModLauncher's TransformingClassLoader. */
    public static final class SubTcl extends cpw.mods.modlauncher.TransformingClassLoader {
        public SubTcl(cpw.mods.modlauncher.TransformStore s, cpw.mods.modlauncher.LaunchPluginHandler h,
                cpw.mods.modlauncher.Environment e, Configuration c, List<ModuleLayer> p) {
            super(s, h, e, c, p);
        }
    }

    /** C6: an audited plugin name ("slf4jfixer") provided by another class. */
    public static final class WrongSlf4j implements cpw.mods.modlauncher.serviceapi.ILaunchPluginService {
        @Override
        public String name() {
            return "slf4jfixer";
        }

        @Override
        public java.util.EnumSet<Phase> handlesClass(org.objectweb.asm.Type t, boolean empty) {
            return java.util.EnumSet.noneOf(Phase.class);
        }
    }
}
