// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import fbtest.Fixtures;
import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.BuildIds;
import net.dnlayu.fastboot.prefetch.core.Closure;
import net.dnlayu.fastboot.prefetch.core.Env;
import net.dnlayu.fastboot.prefetch.core.MixinReplica;
import net.dnlayu.fastboot.prefetch.core.PLoop;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;

import java.io.InputStream;
import java.io.StringReader;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipFile;

/**
 * P2b exit criterion: a non-Minecraft smoke of the CP adapter against the REAL FML loader jar of one NeoForge line
 * (run.sh runs it per FML build 10.0.32/10.0.36/11.0.13/11.0.15/11.0.16/12.0.12/12.0.16, each with the NeoForge
 * universal jar whose nested coremods that line ships). A real {@code TransformingClassLoader} is built over fixture
 * module jars with a real {@code ClassProcessorSet}: FML's own built-ins (the access-transformer service over a real
 * engine with one AT line, the enum extender, the simple-processors group, the Mixin processors with a pass-through
 * transformer), NeoForge's own nested coremods (their real provider), a mod tier-S and a mod tier-V processor.
 *
 * <p>Checks: the helper route and every handle resolve with exact types (bind), the components are allow-listed (C1),
 * every processor is classified (tiers B/S/V, rule N, C18 census, C20, C5, C8), the closure initialises, the U4 dry
 * run defines FastBoot's probe through FML's own define into the game layer, P's loop admits/skips the fixture list as
 * the design says (Ad1, Ad5, Ad6 AT/enum/tier S/tier V/invalid, Ad7) with the module's own protection domain, FML's
 * statistics after P + the game equal what the game alone would have counted (no double count), an R-row change stops
 * P, and every refusal scenario returns exactly one one-line refusal. {@code noopens}: the helper route refuses when
 * the JVM runs without {@code --add-opens java.base/java.lang.invoke=ALL-UNNAMED}.
 *
 * <p>Usage: CpSmoke &lt;work dir&gt; &lt;NeoForge universal jar&gt; [CustomSkinLoader jar] [I18nUpdateMod jar] | noopens
 */
public final class CpSmoke {
    /** P3b (G3): bulk fixture packages (two classes each) in the fixture module. */
    static final int BULK = 140;

    static int passed;
    static String tag = "?";
    static final String PROBE = "net.dnlayu.fastboot.prefetch.probe.Probe";

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("CpSmoke [" + tag + "] FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    public static void main(String[] args) throws Throwable {
        if (args[0].equals("noopens")) {
            tag = "no --add-opens";
            check(Helper.trustedLookup() == null, "without the --add-opens option the helper route refuses (fail-closed)");
            Refusal r = Refusal.of(Refusal.Kind.LAYOUT, "the launcher does not pass NeoForge's usual Java options", "C15");
            check(r.line().indexOf('\n') < 0, "  -> one line: " + r.line());
            System.out.println("CpSmoke [" + tag + "]: " + passed + " checks passed");
            return;
        }
        Path work = Path.of(args[0]);
        Path universal = Path.of(args[1]);
        Class<?> spi = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessor");
        tag = "FML " + jarVersion(spi) + ", " + universal.getFileName();
        check(Helper.trustedLookup() != null, "helper route: java.lang.invoke is open to a fresh unnamed module");

        World w = new World(work, universal);
        w.build(new ArrayList<>(), false, null);
        CpPath cp = new CpPath();
        check(cp.bind(w.tcl) == null, "U1 bind: helper route, FML handles (exact types), packageLookup, processors");
        check(cp.jars().contains(w.fixture) && cp.jars().contains(w.probeJar), "jars(): the game layer's module jars");
        Refusal c1 = BuildIds.load().check(cp.components(), cp.componentLoaders(), null);
        check(c1 == null, "C1: FML, Mixin, ASM and the access-transformer jars are allow-listed builds" + (c1 == null ? "" : ": " + c1.detail));
        Env env = Env.read();
        String[] list = w.list();
        Refusal r = cp.setUp(new Adapter.SetUp(env, w.tcl, CpSmoke.class, list));
        check(r == null, "U6: every processor classified, C5/C8/C18/C20 hold" + (r == null ? ": " + cp.tiers : ": " + r.detail));
        check(cp.tiers.contains("=S") && cp.tiers.contains("=V") && cp.tiers.contains("=B"), "tiers B, S and V present");
        check(cp.atTargets.contains("fix.AtTarget"), "AT snapshot: fix.AtTarget");
        check(cp.enumPrototypes.contains("fix.EnumProto"), "enum prototypes snapshot");
        check(cp.tierS.contains("fix.STarget") && cp.tierS.containsAll(w.census), "tier-S union: the mod's target and NeoForge's census");
        check(cp.excluded.contains("fix.v.Gen1") && !cp.excluded.contains("fix.Plain"), "C24: tier V selects only its prefix");
        Refusal cl = Closure.initialise("CP", null);
        check(cl == null, "U4: closure-cp.txt initialises" + (cl == null ? "" : ": " + cl.detail));
        Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
        Counters before = Counters.read(w);
        Stats dry = new Stats();
        Class<?> probe = PLoop.dryRun(cp, env, event, PROBE, dry);
        System.out.println("   U4 handle pre-warm: " + dry.prewarmNanos / 1000L + " us");
        int[] seen = {0};
        java.util.List<String> cold = fbtest.Customised.uncustomised(cp, cp.lookup(null), seen);
        check(cold.isEmpty() && seen[0] >= 10, "U4 pre-warm (P3b): all " + seen[0] + " method handles reachable from CpPath"
                + " (incl. tier rows) are customised on M0" + (cold.isEmpty() ? "" : "; not: " + cold));
        check(probe != null && probe.getClassLoader() == w.tcl && "fbprobe".equals(probe.getModule().getName()),
                "U4 dry run: the probe is defined by FML's loader into the game layer (module " + (probe == null ? "-" : probe.getModule()) + ")");
        Counters afterDry = Counters.read(w);
        check(afterDry.loaded - before.loaded == 2 && afterDry.allPotentialDelta(before, 2),
                "FML counters replicated for the 2 probe classes (LOADED +2, POTENTIAL +2 per processor)");

        // ---- P over the fixture list
        MixinReplica mx = new MixinReplica(new HashSet<>(Set.of("fix.MixinTarget")), new String[0], new HashSet<>(),
                new HashSet<>(), new HashSet<>());
        Stats stats = new Stats();
        PLoop p = new PLoop(cp, mx, list, env, stats, event, System.nanoTime() + 60_000_000_000L, 1);
        p.start();
        long until = System.nanoTime() + 30_000_000_000L;
        while (!p.finished() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        check(p.finished() && p.stopReason() == PLoop.LIST_DONE, "P ran the list to the end (stop: " + PLoop.stopName(p.stopReason()) + ")");
        String[] defined = {"fix.Plain", "fix.Base", "fix.Child", "fix.Other"};
        for (String n : defined) {
            check(cp.findLoaded(n) != null, "P defined " + n);
        }
        boolean bulkOk = true;
        for (String n : Fixtures.bulkClasses("fixb", BULK)) {
            bulkOk &= cp.findLoaded(n) != null;
        }
        check(bulkOk, "P defined the bulk fixture (" + 2 * BULK + " classes in " + BULK + " packages; every handle > 127 calls)");
        Class<?> plain = cp.findLoaded("fix.Plain");
        check(plain.getClassLoader() == w.tcl && "fixture".equals(plain.getModule().getName()), "P's class is in the game layer's module");
        String[] left = {"fix.AtTarget", "fix.STarget", "fix.v.Gen1", "fix.EnumProto", "fix.Invalid", "fix.MixinTarget",
                "signed.S1", "mr.Mr"};
        for (String n : left) {
            check(cp.findLoaded(n) == null, "left to the game: " + n);
        }
        check(stats.skips.get(Stats.SKIP_TRANSFORM) == 5, "Ad6: AT target, tier S, tier V, enum prototype, invalid class (" + stats.skipDetail() + ")");
        check(stats.skips.get(Stats.SKIP_SIGNED) == 1 && stats.skips.get(Stats.SKIP_MULTI_RELEASE) == 1,
                "Ad7 signed module, Ad5 multi-release variant");
        check(stats.skips.get(Stats.SKIP_JAVA) == 1 && stats.skips.get(Stats.SKIP_NOT_IN_LOADER) == 1, "java.* and a parent-loader class");
        check(stats.errors.get() == 0, "no errors (" + stats.firstError + ")");
        Counters afterP = Counters.read(w);
        long byP = stats.defined.get();
        check(afterP.loaded - afterDry.loaded == byP && afterP.allPotentialDelta(afterDry, (int) byP),
                "FML counters: +" + byP + " per class P defined, nothing else");
        check(afterP.transformsEqual(before), "TRANSFORMS_BY_PROCESSOR untouched by P");
        // the game loads everything now: P's classes are found loaded (no second count), the rest go through FML
        // (FML's Mixin processor asks MixinEnvironment: bootstrap Mixin over FML's own service, -Dmixin.service)
        Class.forName("org.spongepowered.asm.launch.MixinBootstrap").getMethod("init").invoke(null);
        int gameLoads = 0;
        for (String n : list) {
            if (n.startsWith("fix.") || n.startsWith("signed.") || n.startsWith("mr.")) {
                if (n.equals("fix.Invalid") || n.equals("fix.MixinTarget") || n.equals("fix.EnumProto")) {
                    continue;
                }
                boolean wasLoaded = cp.findLoaded(n) != null;
                Class<?> c = Class.forName(n, false, w.tcl);
                check(c.getClassLoader() == w.tcl, "the game loads " + n);
                if (!wasLoaded) {
                    gameLoads++;
                }
            }
        }
        Counters afterGame = Counters.read(w);
        check(afterGame.loaded - afterP.loaded >= gameLoads && afterGame.allPotentialDelta(afterP, afterGame.loaded - afterP.loaded),
                "the game counts only what it loads itself (" + gameLoads + " classes, " + (afterGame.loaded - afterP.loaded) + " transform calls)");
        Class<?> gameOther = Class.forName("fix.GameOnly", false, w.tcl);
        check(gameOther.getProtectionDomain() == plain.getProtectionDomain(), "P's define used FML's ModuleInfo.protectionDomain (identity)");
        check(Modifier.isPublicField(Class.forName("fix.AtTarget", false, w.tcl), "hidden"), "the AT target got its transform from the game");

        // ---- R-row: the enum extender's prototypes replaced -> P stops before its next define
        Field protos = Class.forName("net.neoforged.fml.common.asm.enumextension.RuntimeEnumExtender").getDeclaredField("prototypes");
        protos.setAccessible(true);
        Object old = protos.get(null);
        protos.set(null, Map.of("fix/Late", List.of()));
        PLoop p2 = new PLoop(cp, mx, new String[] {"fix.Late"}, env, new Stats(), event, System.nanoTime() + 60_000_000_000L, 1);
        p2.start();
        until = System.nanoTime() + 10_000_000_000L;
        while (!p2.finished() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        check(p2.stopReason() == PLoop.R_ROW && cp.findLoaded("fix.Late") == null, "R-row: replaced enum prototypes stop P before the define");
        protos.set(null, old);

        // ---- refusals: each exactly one one-line refusal
        refusal(work, universal, "csl", args.length > 2 ? args[2] : null, "customskinloader.bootstrap.neoforge.v2.TransformerBootstrap",
                Refusal.Kind.CLASS_TRANSFORMER, "CustomSkinLoader");
        refusal(work, universal, "i18n", args.length > 3 ? args[3] : null, "i18nupdatemod.neoforgeloader.NeoForgePackProcessor",
                Refusal.Kind.CLASS_TRANSFORMER, "I18nUpdateMod");
        // a NeoForge coremods jar that is not an audited build (one class changed)
        World tampered = new World(work.resolve("tampered"), universal);
        tampered.tamperCoremods = true;
        tampered.build(new ArrayList<>(), false, null);
        expectRefusal(tampered, Refusal.Kind.UNKNOWN_BUILD, "NeoForge", "C18: a changed NeoForge coremods jar");
        // FastBoot's AT cache installed over the engine: recognised (C20), targets cross-checked
        World cached = new World(work.resolve("atcache"), universal);
        cached.build(new ArrayList<>(), true, null);
        CpPath c2 = new CpPath();
        check(c2.bind(cached.tcl) == null && (c2.atEngine != c2.atEngineImpl) != cached.cacheNotApplicable,
                cached.cacheNotApplicable ? "C20: no AT cache on this FML (the plain engine)" : "C20: FastBoot's AT cache proxy recognised at bind");
        Refusal r2 = c2.setUp(new Adapter.SetUp(env, cached.tcl, CpSmoke.class, cached.list()));
        check(r2 == null && c2.atTargets.contains("fix.AtTarget"), "C20: snapshot through the cache equals the engine's" + (r2 == null ? "" : ": " + r2.detail));
        // a foreign proxy over the AT engine
        World foreign = new World(work.resolve("foreign"), universal);
        foreign.build(new ArrayList<>(), false, "foreign");
        CpPath c3 = new CpPath();
        Refusal r3 = c3.bind(foreign.tcl);
        check(r3 != null && r3.kind == Refusal.Kind.COMPONENT && r3.line().indexOf('\n') < 0, "C20: a foreign engine proxy refuses in one line: "
                + (r3 == null ? "-" : r3.line()));
        // the class-loading guardian letting another loader through
        World guarded = new World(work.resolve("guardian"), universal);
        guarded.guardianAllows = ClassLoader.getPlatformClassLoader();
        guarded.build(new ArrayList<>(), false, null);
        expectRefusal(guarded, Refusal.Kind.COMPONENT, "guardian", "C8: a guardian that allows another loader");
        System.out.println("CpSmoke [" + tag + "]: " + passed + " checks passed");
    }

    static final class Modifier {
        static boolean isPublicField(Class<?> c, String name) throws Exception {
            return java.lang.reflect.Modifier.isPublic(c.getDeclaredField(name).getModifiers());
        }
    }

    static void refusal(Path work, Path universal, String name, String jar, String cls, Refusal.Kind kind, String what)
            throws Throwable {
        if (jar == null) {
            return;
        }
        World w = new World(work.resolve(name), universal);
        List<Object> extra = new ArrayList<>();
        extra.add(TierVTest.realInstance(Path.of(jar), cls, CpSmoke.class.getClassLoader()));
        w.build(extra, false, null);
        expectRefusal(w, kind, Path.of(jar).getFileName().toString(), what + " refuses");
    }

    static void expectRefusal(World w, Refusal.Kind kind, String subject, String what) throws Throwable {
        CpPath cp = new CpPath();
        Refusal r = cp.bind(w.tcl);
        if (r == null) {
            r = cp.setUp(new Adapter.SetUp(Env.read(), w.tcl, CpSmoke.class, w.list()));
        }
        check(r != null && r.kind == kind && r.line().contains(subject) && r.line().indexOf('\n') < 0,
                what + " -> exactly one line: " + (r == null ? "none" : r.line() + " [" + r.detail + "]"));
    }

    static String jarVersion(Class<?> c) {
        String s = c.getProtectionDomain().getCodeSource().getLocation().getPath();
        return s.substring(s.lastIndexOf('/') + 1);
    }

    /** FML's statistics, read reflectively. */
    static final class Counters {
        int loaded;
        Map<Object, Integer> potential = new LinkedHashMap<>();
        Map<Object, Integer> transforms = new LinkedHashMap<>();
        List<Object> names;

        static Counters read(World w) throws Exception {
            Class<?> st = Class.forName("net.neoforged.fml.classloading.transformation.ClassTransformStatistics");
            Counters c = new Counters();
            c.loaded = ((AtomicInteger) get(st, "LOADED_CLASS_COUNT")).get();
            c.potential.putAll((Map<?, ?>) get(st, "POTENTIAL_BY_PROCESSOR") instanceof Map<?, ?> m ? cast(m) : Map.of());
            c.transforms.putAll(cast((Map<?, ?>) get(st, "TRANSFORMS_BY_PROCESSOR")));
            c.names = w.names;
            return c;
        }

        @SuppressWarnings("unchecked")
        static Map<Object, Integer> cast(Map<?, ?> m) {
            return (Map<Object, Integer>) m;
        }

        static Object get(Class<?> c, String f) throws Exception {
            Field x = c.getDeclaredField(f);
            x.setAccessible(true);
            return x.get(null);
        }

        boolean allPotentialDelta(Counters before, int delta) {
            for (Object n : names) {
                int a = potential.getOrDefault(n, 0);
                int b = before.potential.getOrDefault(n, 0);
                if (a - b != delta) {
                    System.out.println("  potential[" + n + "] " + b + " -> " + a + ", expected +" + delta);
                    return false;
                }
            }
            return !names.isEmpty();
        }

        boolean transformsEqual(Counters before) {
            return transforms.equals(before.transforms);
        }
    }

    /** One game: fixture module jars, a processor set and a real TransformingClassLoader. */
    static final class World {
        final Path dir;
        final Path universal;
        Path fixture;
        Path probeJar;
        ClassLoader tcl;
        Set<String> census = new HashSet<>();
        List<Object> names = new ArrayList<>();
        boolean tamperCoremods;
        /** FML 12.0.16+: the groundwork AT cache stays out of the way (handlesClass no longer calls getTargets()). */
        boolean cacheNotApplicable;
        ClassLoader guardianAllows;

        World(Path dir, Path universal) {
            this.dir = dir;
            this.universal = universal;
        }

        String[] list() {
            List<String> l = new ArrayList<>(List.of("fix.Child", "fix.Plain", "fix.AtTarget", "fix.STarget", "fix.v.Gen1",
                    "fix.EnumProto", "fix.Invalid", "fix.MixinTarget", "fix.Other", "signed.S1", "mr.Mr", "java.lang.String",
                    "org.objectweb.asm.Type"));
            l.addAll(Fixtures.bulkNames("fixb", BULK)); // P3b (G3): every handle invoked well over 127 times on P
            return l.toArray(new String[0]);
        }

        void build(List<Object> extra, boolean atCache, String foreignProxy) throws Throwable {
            Files.createDirectories(dir);
            Map<String, byte[]> fx = Fixtures.classes("fix.Base", "java.lang.Object", "fix.Child", "fix.Base", "fix.Plain",
                    "java.lang.Object", "fix.STarget", "java.lang.Object", "fix.v.Gen1", "java.lang.Object", "fix.EnumProto",
                    "java.lang.Object", "fix.Invalid", "java.lang.Object", "fix.MixinTarget", "java.lang.Object", "fix.Other",
                    "java.lang.Object", "fix.GameOnly", "java.lang.Object", "fix.Late", "java.lang.Object");
            fx.put("fix/AtTarget.class", AtFixture.bytes());
            fx.putAll(Fixtures.bulk("fixb", BULK));
            fixture = Fixtures.jar(dir.resolve("fixture.jar"), "Manifest-Version: 1.0\r\n\r\n", fx);
            Path signed = Fixtures.jar(dir.resolve("signedmod.jar"), "Manifest-Version: 1.0\r\n\r\n",
                    new LinkedHashMap<>(Map.of("signed/S1.class", Fixtures.classBytes("signed.S1", "java.lang.Object"),
                            "META-INF/SIGNER.SF", "Signature-Version: 1.0\r\n\r\n".getBytes())));
            Map<String, byte[]> mr = new LinkedHashMap<>();
            mr.put("mr/Mr.class", Fixtures.classBytes("mr.Mr", "java.lang.Object"));
            mr.put("META-INF/versions/21/mr/Mr.class", Fixtures.classBytes("mr.Mr", "java.lang.Object"));
            Path mrJar = Fixtures.jar(dir.resolve("mrmod.jar"), "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n", mr);
            Map<String, byte[]> pr = new LinkedHashMap<>();
            for (String n : new String[] {"net/dnlayu/fastboot/prefetch/probe/Probe.class",
                    "net/dnlayu/fastboot/prefetch/probe/ProbeBase.class"}) {
                try (InputStream in = CpSmoke.class.getResourceAsStream("/" + n)) {
                    pr.put(n, in.readAllBytes());
                }
            }
            probeJar = Fixtures.jar(dir.resolve("fbprobe.jar"), "Manifest-Version: 1.0\r\n\r\n", pr);
            // processors
            ClassLoader app = CpSmoke.class.getClassLoader();
            List<Object> procs = new ArrayList<>();
            Object engine = Class.forName("net.neoforged.accesstransformer.api.AccessTransformerEngine")
                    .getMethod("newEngine").invoke(null);
            engine.getClass().getMethod("loadAT", java.io.Reader.class, String.class).invoke(engine,
                    new StringReader("public fix.AtTarget hidden # make it public\n"), "fixture_at.cfg");
            Class<?> atService = Class.forName("net.neoforged.fml.common.asm.AccessTransformerService");
            Class<?> engineApi = Class.forName("net.neoforged.accesstransformer.api.AccessTransformerEngine");
            Object service = atService.getConstructor(engineApi).newInstance(engine);
            if (atCache) {
                Method install = Class.forName("net.dnlayu.fastboot.neoforge.AtTargetsCache")
                        .getDeclaredMethod("install", Object.class, int.class);
                install.setAccessible(true);
                Object status = install.invoke(null, service, Runtime.version().feature());
                cacheNotApplicable = String.valueOf(status).startsWith("not applicable (this FML checks");
                check(String.valueOf(status).startsWith("installed") || String.valueOf(status).startsWith("active")
                        || cacheNotApplicable, "AT cache for the C20 scenario: " + status);
            }
            if (foreignProxy != null) {
                Field ef = atService.getDeclaredField("engine");
                ef.setAccessible(true);
                Object real = ef.get(service);
                ef.set(service, Proxy.newProxyInstance(engineApi.getClassLoader(), new Class<?>[] {engineApi},
                        (px, m, a) -> m.invoke(real, a)));
            }
            procs.add(service);
            Class<?> enumExt = Class.forName("net.neoforged.fml.common.asm.enumextension.RuntimeEnumExtender");
            Field protos = enumExt.getDeclaredField("prototypes");
            protos.setAccessible(true);
            protos.set(null, Map.of("fix/EnumProto", List.of()));
            procs.add(enumExt.getConstructor().newInstance());
            procs.add(Class.forName("net.neoforged.fml.common.asm.SimpleProcessorsGroup").getConstructor().newInstance());
            Object tracker = mixinProcessors(procs);
            procs.add(new Procs.ModS());
            procs.add(new Procs.ModV());
            procs.addAll(coremods());
            procs.addAll(extra);
            Class<?> setClass = Class.forName("net.neoforged.fml.classloading.transformation.ClassProcessorSet");
            Class<?> ids = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessorIds");
            Object builder = setClass.getMethod("builder").invoke(null);
            Class<?> bc = builder.getClass();
            Class<?> pnClass = Class.forName("net.neoforged.neoforgespi.transformation.ProcessorName");
            bc.getMethod("markMarker", pnClass).invoke(builder, ids.getField("SIMPLE_PROCESSORS_GROUP").get(null));
            bc.getMethod("markMarker", pnClass).invoke(builder, ids.getField("COMPUTING_FRAMES").get(null));
            bc.getMethod("addProcessors", java.util.Collection.class).invoke(builder, procs);
            Object set = bc.getMethod("build").invoke(builder);
            Field pf = setClass.getDeclaredField("processors");
            pf.setAccessible(true);
            Object frames = ids.getField("COMPUTING_FRAMES").get(null);
            for (Object k : ((Map<?, ?>) pf.get(set)).keySet()) {
                if (!k.equals(frames)) {
                    names.add(k);
                }
            }
            // the game layer
            ModuleFinder finder = ModuleFinder.of(fixture, signed, mrJar, probeJar);
            Configuration cf = Configuration.resolveAndBind(finder, List.of(ModuleLayer.boot().configuration()), ModuleFinder.of(),
                    List.of("fixture", "signedmod", "mrmod", "fbprobe"));
            Class<?> tclClass = Class.forName(CpPath.LOADER);
            Class<?> auditClass = Class.forName("net.neoforged.fml.classloading.transformation.ClassProcessorAuditLog");
            ClassLoader loader = (ClassLoader) tclClass.getConstructor(setClass, auditClass, Configuration.class, List.class,
                    ClassLoader.class).newInstance(set, auditClass.getConstructor().newInstance(), cf, List.of(ModuleLayer.boot()), app);
            ModuleLayer.defineModules(cf, List.of(ModuleLayer.boot()), n -> loader);
            tcl = loader;
            // the invalid class, the FML loader instance (C8)
            Field inv = tracker.getClass().getDeclaredField("invalidClasses");
            inv.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<String> invalid = (Set<String>) inv.get(tracker);
            invalid.add("fix.Invalid");
            fmlLoader(loader);
            // memos as by Main HEAD: FML has asked every processor about some class
            Class<?> ctx = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessor$SelectionContext");
            Class<?> type = Class.forName("org.objectweb.asm.Type");
            Object c = ctx.getConstructor(type, boolean.class).newInstance(type.getMethod("getObjectType", String.class)
                    .invoke(null, "net/minecraft/client/main/Main"), false);
            Method handles = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessor").getMethod("handlesClass", ctx);
            for (Object proc : (List<?>) getField(set, "sortedProcessors")) {
                if (!proc.getClass().getName().startsWith("net.neoforged.fml.loading.mixin.")) {
                    try {
                        handles.invoke(proc, c);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        // a refusal-scenario processor may need a running game; FastBoot never calls it
                    }
                }
            }
        }

        Object getField(Object o, String n) throws Exception {
            Field f = o.getClass().getDeclaredField(n);
            f.setAccessible(true);
            return f.get(o);
        }

        /** FML's Mixin processors with a pass-through transformer and a real class tracker / synthetic registry. */
        Object mixinProcessors(List<Object> procs) throws Exception {
            Class<?> iface = Class.forName("org.spongepowered.asm.mixin.transformer.IMixinTransformer");
            Class<?> regClass = Class.forName("org.spongepowered.asm.mixin.transformer.SyntheticClassRegistry");
            var rc = regClass.getDeclaredConstructor();
            rc.setAccessible(true);
            Object registry = rc.newInstance();
            Class<?> extClass = Class.forName("org.spongepowered.asm.mixin.transformer.ext.Extensions");
            Object extensions = extClass.getConstructor(Class.forName("org.spongepowered.asm.service.ISyntheticClassRegistry"))
                    .newInstance(registry);
            Object transformer = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, (px, m, a) -> {
                switch (m.getName()) {
                    case "getExtensions":
                        return extensions;
                    case "couldTransformClass":
                    case "transformClass":
                        return Boolean.FALSE;
                    case "toString":
                        return "pass-through Mixin transformer";
                    case "hashCode":
                        return System.identityHashCode(px);
                    case "equals":
                        return px == a[0];
                    default:
                        return null;
                }
            });
            Class<?> trackerClass = Class.forName("net.neoforged.fml.loading.mixin.FMLClassTracker");
            var tc = trackerClass.getDeclaredConstructor();
            tc.setAccessible(true);
            Object tracker = tc.newInstance();
            Object unsafe = unsafe();
            Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
            Class<?> serviceClass = Class.forName("net.neoforged.fml.loading.mixin.FMLMixinService");
            Object service = alloc.invoke(unsafe, serviceClass);
            Field mt = serviceClass.getDeclaredField("mixinTransformer");
            mt.setAccessible(true);
            mt.set(service, transformer);
            for (String n : new String[] {"net.neoforged.fml.loading.mixin.FMLMixinClassProcessor",
                    "net.neoforged.fml.loading.mixin.FMLMixinGeneratingClassProcessor"}) {
                Class<?> k;
                try {
                    k = Class.forName(n);
                } catch (ClassNotFoundException e) {
                    continue; // the generating processor is FML 12+
                }
                Object proc = alloc.invoke(unsafe, k);
                for (Field f : k.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    switch (f.getName()) {
                        case "transformer" -> f.set(proc, transformer);
                        case "classTracker" -> f.set(proc, tracker);
                        case "registry" -> f.set(proc, registry);
                        case "service" -> f.set(proc, service);
                        default -> { }
                    }
                }
                procs.add(proc);
            }
            return tracker;
        }

        /** NeoForge's own nested coremods, through their real provider (from their own class loader). */
        List<Object> coremods() throws Exception {
            String name;
            byte[] nested;
            try (ZipFile z = new ZipFile(universal.toFile())) {
                name = z.stream().map(e -> e.getName()).filter(n -> n.startsWith("META-INF/jarjar/") && n.contains("coremods"))
                        .findFirst().orElseThrow();
                nested = z.getInputStream(z.getEntry(name)).readAllBytes();
            }
            if (tamperCoremods) {
                nested = Tamper.addClass(nested);
            }
            Path jar = dir.resolve(name.substring(name.lastIndexOf('/') + 1));
            Files.write(jar, nested);
            URLClassLoader l = new URLClassLoader(new URL[] {jar.toUri().toURL()}, CpSmoke.class.getClassLoader());
            Class<?> provider = Class.forName("net.neoforged.neoforge.coremods.NeoForgeCoreMod", true, l);
            Class<?> ctx = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessorProvider$Context");
            Class<?> col = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessorProvider$Collector");
            List<Object> out = new ArrayList<>();
            Object collector = Proxy.newProxyInstance(col.getClassLoader(), new Class<?>[] {col}, (px, m, a) -> {
                if (m.getName().equals("add")) {
                    out.add(a[0]);
                }
                return null;
            });
            provider.getMethod("createProcessors", ctx, col).invoke(provider.getConstructor().newInstance(),
                    ctx.getConstructor().newInstance(), collector);
            for (Object p : out) {
                for (Object t : (java.util.Collection<?>) p.getClass().getMethod("targets").invoke(p)) {
                    census.add((String) t.getClass().getMethod("className").invoke(t));
                }
            }
            return out;
        }

        /** FMLLoader.current (C8 reads its owned resources), with a guardian when the scenario asks for one. */
        void fmlLoader(ClassLoader game) throws Exception {
            Class<?> fl = Class.forName("net.neoforged.fml.loading.FMLLoader");
            java.lang.invoke.MethodHandles.Lookup lk = java.lang.invoke.MethodHandles.privateLookupIn(fl,
                    java.lang.invoke.MethodHandles.lookup());
            @SuppressWarnings("unchecked")
            java.util.concurrent.atomic.AtomicReference<Object> ref = (java.util.concurrent.atomic.AtomicReference<Object>)
                    lk.findStaticVarHandle(fl, "current", java.util.concurrent.atomic.AtomicReference.class).get();
            Object unsafe = unsafe();
            Object loader = unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, fl);
            Field owned = fl.getDeclaredField("ownedResources");
            owned.setAccessible(true);
            List<Object> res = new ArrayList<>();
            Class<?> gc = Class.forName("net.neoforged.fml.loading.ClassLoadingGuardian");
            Object guardian = unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, gc);
            Field allowed = gc.getDeclaredField("allowedClassLoader");
            allowed.setAccessible(true);
            allowed.set(guardian, guardianAllows != null ? guardianAllows : game);
            res.add(guardian);
            owned.set(loader, res);
            Field dist = fl.getDeclaredField("dist"); // FML's Mixin service asks for the side when Mixin bootstraps
            dist.setAccessible(true);
            dist.set(loader, Enum.valueOf(dist.getType().asSubclass(Enum.class), "CLIENT"));
            ref.set(loader);
        }
    }

    static Object unsafe() throws Exception {
        Field u = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        u.setAccessible(true);
        return u.get(null);
    }

    /** A copy of a jar with one extra class: no longer an audited build. */
    static final class Tamper {
        static byte[] addClass(byte[] jar) throws Exception {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(jar));
                 java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(bos)) {
                java.util.zip.ZipEntry e;
                while ((e = in.getNextEntry()) != null) {
                    out.putNextEntry(new java.util.zip.ZipEntry(e.getName()));
                    out.write(in.readAllBytes());
                    out.closeEntry();
                }
                out.putNextEntry(new java.util.zip.ZipEntry("net/neoforged/neoforge/coremods/Extra.class"));
                out.write(Fixtures.classBytes("net.neoforged.neoforge.coremods.Extra", "java.lang.Object"));
                out.closeEntry();
            }
            return bos.toByteArray();
        }
    }

    /** fix.AtTarget with a private field "hidden" (the fixture AT line makes it public). */
    static final class AtFixture {
        static byte[] bytes() {
            org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
            cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_SUPER,
                    "fix/AtTarget", null, "java/lang/Object", null);
            cw.visitField(org.objectweb.asm.Opcodes.ACC_PRIVATE, "hidden", "I", null, null).visitEnd();
            cw.visitEnd();
            return cw.toByteArray();
        }
    }
}
