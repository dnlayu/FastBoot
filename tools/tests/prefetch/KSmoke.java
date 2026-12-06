// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package fbtest;

import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.Env;
import net.dnlayu.fastboot.prefetch.core.Closure;
import net.dnlayu.fastboot.prefetch.core.MixinReplica;
import net.dnlayu.fastboot.prefetch.core.PLoop;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;
import net.dnlayu.fastboot.prefetch.k.KnotPath;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P2a exit criterion: a non-Minecraft smoke of the K adapter against a REAL Fabric Loader jar (run once per loader
 * build 0.18.0-0.20.1 by run.sh, each in its own JVM with that loader's Mixin and ASM). A real KnotClassLoader is
 * built with a real MinecraftGameProvider and FabricLoaderImpl; the Mixin transformer is a pass-through proxy (the
 * replica is hand-built; the Mixin snapshot is checked against the real Mixin classes in MixinShapes).
 *
 * <p>Checks: KnotPath's handles resolve with exact types (shape), C14 runs over the URL list, the U4 dry run defines
 * FastBoot's probe classes through Knot's own define, and P's loop over a fixture list behaves as the design says:
 * supertypes first; java.* initiated; Mixin targets, package and synthetic names left to the game; the entrypoint-patch
 * bytes used; the log4j branch raw; multi-release variants excluded; Knot's metadata CodeSource reused (identity);
 * Knot's metadata gate deferring and releasing; the signed-jar policy (1.21.x: none; 26.x: Mojang's jar only, through
 * the verified handle published at U8, with a tampered entry rejected); the R-row stop.
 *
 * <p>Usage: KSmoke &lt;work dir&gt; &lt;fastboot prefetch jar&gt; &lt;jarsigner&gt; &lt;keytool&gt;
 */
public final class KSmoke {
    static int passed;
    static String loaderVersion = "?";

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("KSmoke [" + loaderVersion + "] FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    public static void main(String[] args) throws Throwable {
        Path work = Path.of(args[0]);
        Path fbJar = Path.of(args[1]);
        fbJarFile = fbJar;
        Class<?> fli = Class.forName("net.fabricmc.loader.impl.FabricLoaderImpl");
        loaderVersion = String.valueOf(fli.getField("VERSION").get(null));
        System.out.println("== K smoke, Fabric Loader " + loaderVersion + ", Java " + Runtime.version());
        Fixture f = new Fixture(work, args[2], args[3]);
        if (args.length > 4 && args[4].equals("control")) {
            control(f, fbJar);
            return;
        }

        // ---- scenario 1: Fabric 1.21.x (the game jar is unsigned; every signed jar is left to the game)
        Scenario s = new Scenario(f, fbJar, false);
        s.run();
        // ---- scenario 2: Fabric 26.x (Mojang's signed jar is the game jar; read through the verified handle)
        Scenario t = new Scenario(f, fbJar, true);
        t.run();
        // ---- scenario 3: an R-row change (the Mixin transformer replaced) stops P before its next define
        Scenario r = new Scenario(f, fbJar, false);
        r.rowStop();
        // ---- scenario 4: a record launch: JFR jdk.ClassDefine through a real Knot, the filters, the list file
        Scenario rec = new Scenario(f, fbJar, false);
        rec.record(work.resolve("record"));
        System.out.println("K smoke [" + loaderVersion + "]: " + passed + " checks passed");
    }

    /** P3b (G3): bulk fixture size, packages of two classes (Fixtures.bulk). */
    static final int BULK = 140;

    /**
     * P3b (G3) positive control, run in its own JVM under the closure-drift recording: a Knot whose handles never went
     * through U4's pre-warm (its call sites are linked: another Knot's dry run ran first) runs P over the bulk list. The
     * JDK must customise those handles on P, and run.sh requires ClosureDrift to report it: the drift check sees
     * exactly the hazard the pre-warm removes, and the bulk list is large enough to show it.
     */
    static void control(Fixture f, Path fbJar) throws Throwable {
        Scenario warm = new Scenario(f, fbJar, false);
        KnotPath k = warm.setUp();
        Env env = Env.read();
        Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
        check(Closure.initialise(k.kind(), k.extraJdkClasses()) == null, "control: U4 closure");
        check(PLoop.dryRun(k, env, event, "net.dnlayu.fastboot.prefetch.probe.Probe", new Stats()) != null,
                "control: another Knot's dry run linked every call site");
        Scenario cold = new Scenario(f, fbJar, false);
        KnotPath kc = cold.setUp();
        Stats stats = new Stats();
        String[] list = Fixtures.bulkNames("bulk", BULK).toArray(new String[0]);
        PLoop p = new PLoop(kc, new MixinReplica(new HashSet<>(), new String[0], new HashSet<>(), new HashSet<>(),
                new HashSet<>()), list, env, stats, event, System.nanoTime() + 60_000_000_000L, 1);
        p.start();
        long until = System.nanoTime() + 30_000_000_000L;
        while (!p.finished() && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        check(p.finished() && stats.defined.get() == 2L * BULK, "control: P defined the bulk fixture with handles not"
                + " pre-warmed (" + stats.defined + " defined, " + stats.errors + " errors " + stats.firstError + ")");
        System.out.println("K smoke control [" + loaderVersion + "]: " + passed + " checks passed");
    }

    /** The fixture jars, shared by the scenarios. */
    static final class Fixture {
        final Path mod, late, signedJar, mojang, mojangTampered, game, mr, bulk;

        Fixture(Path work, String jarsigner, String keytool) throws Exception {
            Files.createDirectories(work);
            Map<String, byte[]> mod = Fixtures.classes("fix.Base", "java.lang.Object", "fix.Loaded", "java.lang.Object",
                    "fix.Target", "java.lang.Object", "fix.mixins.M", "java.lang.Object", "fix.Patched", "java.lang.Object",
                    "fix.Outer", "java.lang.Object", "fix.Outer$Target", "java.lang.Object",
                    "fix.Gen$0123456789abcdef0123456789abcdef", "java.lang.Object",
                    "org.apache.logging.log4j.fake.F", "java.lang.Object", "fix.Deep4", "fix.Deep3", "fix.Deep3", "fix.Deep2",
                    "fix.Deep2", "fix.Deep1", "fix.Deep1", "java.lang.Object");
            mod.put("fix/Child.class", Fixtures.classBytes("fix.Child", "fix.Base", new String[] {"java.util.function.IntSupplier",
                    "java.util.function.LongSupplier"}, 65));
            mod.put("fix/OnTarget.class", Fixtures.classBytes("fix.OnTarget", "fix.Target"));
            mod.put("fix/Future.class", Fixtures.classBytes("fix.Future", "java.lang.Object", new String[0], 200));
            this.mod = Fixtures.jar(work.resolve("mods/mod.jar"), "Manifest-Version: 1.0\r\n\r\n", mod);
            this.late = Fixtures.jar(work.resolve("mods/late.jar"), null,
                    Fixtures.classes("late.L", "java.lang.Object", "late.Trigger", "java.lang.Object"));
            this.mr = Fixtures.jar(work.resolve("mods/mr.jar"), "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n",
                    new LinkedHashMap<>(Map.of("mr/V.class", Fixtures.classBytes("mr.V", "java.lang.Object"),
                            "mr/W.class", Fixtures.classBytes("mr.W", "java.lang.Object"),
                            "META-INF/versions/21/mr/V.class", Fixtures.classBytes("mr.V", "java.lang.Object"))));
            Map<String, byte[]> bulk = Fixtures.bulk("bulk", BULK);
            bulk.put("bulk/Anchor.class", Fixtures.classBytes("bulk.Anchor", "java.lang.Object"));
            this.bulk = Fixtures.jar(work.resolve("mods/bulk.jar"), null, bulk);
            this.game = Fixtures.jar(work.resolve("game/game-unsigned.jar"), "Manifest-Version: 1.0\r\n\r\n",
                    Fixtures.classes("mc.G", "java.lang.Object"));
            // signed jars, signed for real with jarsigner (aliases decide the .SF names)
            Path ks = work.resolve("test.p12");
            if (!Files.exists(ks)) {
                exec(keytool, "-genkeypair", "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12",
                        "-alias", "mojangcs", "-keyalg", "EC", "-dname", "CN=FastBoot test", "-validity", "3650");
                exec(keytool, "-genkeypair", "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12",
                        "-alias", "modsign", "-keyalg", "EC", "-dname", "CN=FastBoot test mod", "-validity", "3650");
            }
            Path sj = Fixtures.jar(work.resolve("mods/signed.jar"), "Manifest-Version: 1.0\r\n\r\n",
                    Fixtures.classes("signedmod.S", "java.lang.Object"));
            exec(jarsigner, "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12", sj.toString(), "modsign");
            this.signedJar = sj;
            Path mj = Fixtures.jar(work.resolve("game/mojang.jar"), "Manifest-Version: 1.0\r\n\r\n",
                    Fixtures.classes("mj.Main", "java.lang.Object", "mj.M1", "java.lang.Object", "mj.M2", "mj.M1",
                            "mj.Bad", "java.lang.Object"));
            exec(jarsigner, "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12", mj.toString(), "mojangcs");
            this.mojang = mj;
            // the same signed jar with mj/Bad.class modified after signing: the JDK must reject that entry on read
            Path tampered = work.resolve("game/mojang-tampered.jar");
            Map<String, byte[]> entries = new LinkedHashMap<>();
            try (java.util.jar.JarFile jf = new java.util.jar.JarFile(mj.toFile(), false)) {
                for (java.util.Enumeration<java.util.jar.JarEntry> es = jf.entries(); es.hasMoreElements(); ) {
                    java.util.jar.JarEntry e = es.nextElement();
                    byte[] b = jf.getInputStream(e).readAllBytes();
                    if (e.getName().equals("mj/Bad.class")) {
                        b = Fixtures.classBytes("mj.Bad", "java.lang.Object", new String[0], 65, "tampered");
                    }
                    if (!e.getName().equals("META-INF/MANIFEST.MF")) {
                        entries.put(e.getName(), b);
                    }
                }
                StringBuilder man = new StringBuilder();
                java.io.ByteArrayOutputStream mo = new java.io.ByteArrayOutputStream();
                jf.getManifest().write(mo);
                man.append(mo.toString(java.nio.charset.StandardCharsets.UTF_8));
                this.mojangTampered = Fixtures.jar(tampered, man.toString(), entries);
            }
        }
    }

    static void exec(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) {
            throw new IllegalStateException(String.join(" ", cmd) + " failed: " + out);
        }
    }

    /** One real Knot class loader with the fixture jars, and KnotPath over it. */
    static final class Scenario {
        final Fixture f;
        final boolean mojangSigned;
        final ClassLoader knot;
        final Object delegate;
        final Object provider;
        Object passThrough;
        final Path mojangJar;

        Scenario(Fixture f, Path fbJar, boolean v26) throws Throwable {
            this(f, fbJar, v26, f.mojang, v26 ? "mojang-26.jar" : "mojang-121.jar");
        }

        Scenario(Fixture f, Path fbJar, boolean v26, Path mojangSource, String mojangName) throws Throwable {
            this.f = f;
            this.mojangSigned = v26;
            ClassLoader app = KSmoke.class.getClassLoader();
            Class<?> envType = Class.forName("net.fabricmc.api.EnvType", true, app);
            Object client = envType.getField("CLIENT").get(null);
            Class<?> mgp = Class.forName("net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", true, app);
            provider = mgp.getConstructor().newInstance();
            // the game jar(s) the provider reports (26.x: Mojang's signed jar; 1.21.x: an unsigned one)
            @SuppressWarnings("unchecked")
            List<Path> gameJars = (List<Path>) field(provider, "gameJars");
            gameJars.clear();
            mojangJar = copy(mojangSource, mojangName);
            gameJars.add(v26 ? mojangJar : f.game);
            // the entrypoint-patch map, as locateEntrypoints leaves it
            Object gt = provider.getClass().getMethod("getEntrypointTransformer").invoke(provider);
            HashMap<String, byte[]> patched = new HashMap<>();
            patched.put("fix.Patched", Fixtures.classBytes("fix.Patched", "java.lang.Object", new String[0], 65, "patched"));
            setField(gt, "patchedClasses", patched);
            Object loaderImpl = Class.forName("net.fabricmc.loader.impl.FabricLoaderImpl", true, app).getField("INSTANCE").get(null);
            loaderImpl.getClass().getMethod("setGameProvider", Class.forName("net.fabricmc.loader.impl.game.GameProvider", true, app))
                    .invoke(loaderImpl, provider);
            Class<?> knotClass = Class.forName("net.fabricmc.loader.impl.launch.knot.KnotClassLoader", true, app);
            Constructor<?> ctor = knotClass.getDeclaredConstructor(boolean.class, envType,
                    Class.forName("net.fabricmc.loader.impl.game.GameProvider", true, app));
            ctor.setAccessible(true);
            knot = (ClassLoader) ctor.newInstance(false, client, provider);
            delegate = field(knot, "delegate");
            Class<?> mixinIface = Class.forName("org.spongepowered.asm.mixin.transformer.IMixinTransformer", true, app);
            passThrough = Proxy.newProxyInstance(app, new Class<?>[] {mixinIface}, (proxy, m, a) -> {
                if (m.getName().equals("transformClassBytes")) {
                    return a[2];
                }
                if (m.getName().equals("toString")) {
                    return "pass-through Mixin transformer";
                }
                if (m.getName().equals("hashCode")) {
                    return System.identityHashCode(proxy);
                }
                if (m.getName().equals("equals")) {
                    return proxy == a[0];
                }
                Class<?> rt = m.getReturnType();
                return rt == boolean.class ? false : rt == int.class ? 0 : null;
            });
            setField(delegate, "mixinTransformer", passThrough);
            setField(delegate, "transformInitialized", true);
            Method add = knotClass.getMethod("addUrlFwd", URL.class);
            add.setAccessible(true);
            for (Path p : List.of(fbJar, f.mod, f.mr, f.signedJar, mojangJar, f.late, f.bulk)) {
                add.invoke(knot, p.toUri().toURL());
            }
            // Knot loads one class from fb.jar, mod.jar, mr.jar and the game jar: their metadata entries exist (late.jar's
            // not). In the game, Main itself comes from the game jar, so its entry exists before Main HEAD.
            Class.forName("net.dnlayu.fastboot.prefetch.core.Stats", false, knot);
            Class.forName("mj.Main", false, knot);
            Class.forName("fix.Loaded", false, knot);
            Class.forName("mr.W", false, knot);
            Class.forName("bulk.Anchor", false, knot);
        }

        static Path copy(Path p, String name) throws Exception {
            Path t = p.resolveSibling(name);
            Files.copy(p, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return t;
        }

        KnotPath setUp() throws Throwable {
            KnotPath k = new KnotPath();
            Refusal r = k.bind(knot);
            check(r == null, "bind: Knot's URL list read (" + k.jars().size() + " jars)");
            r = k.setUp(new Adapter.SetUp(Env.read(), knot, null, new String[0]));
            check(r == null, "set-up: every handle resolved with exact types, C3/C10 passed, C14 allowed"
                    + (r == null ? "" : " -- refused: " + r.kind + " " + r.detail));
            check(k.mixinTransformer() == passThrough, "U5 input: the delegate's Mixin transformer");
            return k;
        }

        void run() throws Throwable {
            String tag = mojangSigned ? "26.x" : "1.21.x";
            KnotPath k = setUp();
            Env env = Env.read();
            Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
            // U4 as Prefetch does it: the static closure + the JDK part first (P2d: the closure drift check needs it)
            Refusal cl = Closure.initialise(k.kind(), k.extraJdkClasses());
            check(cl == null, tag + " U4: closure-k.txt initialises" + (cl == null ? "" : ": " + cl.detail));
            Stats dry = new Stats();
            Class<?> probe = PLoop.dryRun(k, env, event, "net.dnlayu.fastboot.prefetch.probe.Probe", dry);
            System.out.println("   " + tag + " U4 handle pre-warm: " + dry.prewarmNanos / 1000L + " us");
            check(probe != null && probe.getClassLoader() == knot && probe.getSuperclass().getClassLoader() == knot,
                    tag + " U4 dry run: Probe and ProbeBase defined by Knot through P's phase A + B");
            check(Class.forName("net.dnlayu.fastboot.prefetch.probe.Probe", false, knot) == probe,
                    tag + " the dry-run class is the one Knot's loadClass returns");
            // P3b (G3): the U4 pre-warm ran (inside the dry run) and left every handle P can invoke customised
            check(k.stripWarmed, tag + " U6: FabricTransformer's stripping branches ran on M0 (synthetic classes)");
            int[] seen = {0};
            List<String> cold = Customised.uncustomised(k, Customised.implLookup(), seen);
            check(cold.isEmpty() && seen[0] >= 8, tag + " U4 pre-warm: all " + seen[0] + " method handles reachable from KnotPath"
                    + " are customised on M0" + (cold.isEmpty() ? "" : "; not: " + cold));

            Set<String> targets = new HashSet<>(List.of("fix.Target", "fix.Outer$Target"));
            MixinReplica mx = new MixinReplica(targets, new String[] {"fix.mixins."}, new HashSet<>(), new HashSet<>(),
                    new HashSet<>());
            List<String> names = new ArrayList<>(List.of("fix.Child", "fix.Target", "fix.OnTarget", "fix.mixins.M",
                    "fix.Patched", "fix.Outer", "fix.Gen$0123456789abcdef0123456789abcdef", "org.apache.logging.log4j.fake.F",
                    "fix.Deep4", "mr.V", "signedmod.S", "mj.M2", "mj.M1", "late.L", "missing.X", "java.lang.Thread",
                    "fix.Future", "fix.Loaded"));
            names.addAll(Fixtures.bulkNames("bulk", BULK)); // P3b: every handle invoked well over 127 times on P
            String[] list = names.toArray(new String[0]);
            Stats stats = new Stats();
            PLoop p = new PLoop(k, mx, list, env, stats, event, System.nanoTime() + 60_000_000_000L, 1);
            p.start();
            // U8 after P started (26.x warms Mojang's jar); then the game "loads" from late.jar and fix.Target
            Thread.sleep(150);
            k.afterStart();
            Thread.sleep(100);
            Class.forName("late.Trigger", false, knot);
            Class.forName("fix.Target", false, knot);
            long until = System.nanoTime() + 20_000_000_000L;
            while (!p.finished() && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            System.out.println("   " + tag + " stats: defined " + stats.defined + ", already " + stats.alreadyLoaded + ", deferrals "
                    + stats.deferrals + ", released " + stats.released + ", errors " + stats.errors + " (" + stats.firstError
                    + "), skipped " + stats.skipDetail());
            check(p.finished() && p.stopReason() == PLoop.LIST_DONE, tag + " P stopped: list and deferred queue empty ("
                    + PLoop.stopName(p.stopReason()) + ")");
            Map<String, Object> mdCache = (Map<String, Object>) field(delegate, "metadataCache");
            check(definedByKnot("fix.Child") && definedByKnot("fix.Base"), tag + " supertypes first: fix.Base then fix.Child");
            check(stats.initiated.get() >= 1, tag + " java.* supertypes initiated through Knot (" + stats.initiated.get() + ")");
            check(!loaded("fix.mixins.M") && stats.skips.get(Stats.SKIP_MIXIN) >= 2,
                    tag + " Mixin targets and the mixin package left to the game");
            check(definedByKnot("fix.OnTarget"), tag + " a class whose superclass is a Mixin target waits for the game, then defines");
            check(!loaded("fix.Outer") && stats.skips.get(Stats.SKIP_NEST_HOST) == 1, tag + " NH rule: the outer class of a target is left to the game");
            check(stats.skips.get(Stats.SKIP_SYNTHETIC) == 1, tag + " Ad4 synthetic name left to the game");
            Class<?> patched = Class.forName("fix.Patched", false, knot);
            check(patched.getClassLoader() == knot && hasField(patched, "patched"), tag + " the entrypoint-patch bytes are the ones defined");
            check(definedByKnot("org.apache.logging.log4j.fake.F"), tag + " log4j branch: raw bytes defined");
            check(definedByKnot("fix.Deep4") && definedByKnot("fix.Deep1"), tag + " a supertype chain is defined bottom-up");
            boolean bulkOk = true;
            for (String n : Fixtures.bulkClasses("bulk", BULK)) {
                bulkOk &= definedByKnot(n);
            }
            check(bulkOk, tag + " the bulk fixture (" + 2 * BULK + " classes, " + BULK + " packages) defined by P");
            check(!loaded("mr.V") && stats.skips.get(Stats.SKIP_MULTI_RELEASE) == 1, tag + " Ad5: a multi-release variant is left to the game");
            check(!loaded("signedmod.S") && stats.skips.get(Stats.SKIP_SIGNED) >= 1, tag + " a signed mod jar is left to the game");
            if (mojangSigned) {
                check(definedByKnot("mj.M1") && definedByKnot("mj.M2"), "26.x Mojang's signed jar: read through the verified handle after U8");
                check(codeSourceIs(Class.forName("mj.M1", false, knot), mdCache, mojangJar), "26.x Mojang class: Knot's own CodeSource object");
            } else {
                check(!loaded("mj.M1") && !loaded("mj.M2"), "1.21.x: a signed jar (even MOJANGCS) is left to the game");
            }
            check(definedByKnot("late.L"), tag + " metadata gate: late.jar's class deferred, released after Knot read the jar");
            check(stats.skips.get(Stats.SKIP_NOT_IN_LOADER) == 1,
                    tag + " a class in no Knot jar is left alone (" + stats.skipDetail() + ")");
            check(!loaded("fix.Future") && stats.skips.get(Stats.SKIP_AD12) == 1, tag + " Ad12: a class file newer than this JDK is skipped");
            check(stats.errors.get() == 0, tag + " no errors (" + stats.firstError + ")");
            check(codeSourceIs(Class.forName("fix.Child", false, knot), mdCache, f.mod), tag + " CodeSource is Knot's own metadata object");
            check(Class.forName("fix.Child", false, knot).getPackage() != null, tag + " Knot's package stub defined the package");
            if (mojangSigned) {
                tamperedEntry();
            }
        }

        /** 26.x: a Mojang jar whose entry was modified after signing: the verified read throws; P counts it, skips it. */
        void tamperedEntry() throws Throwable {
            Scenario s = new Scenario(f, fbJarFile, true, f.mojangTampered, "mojang-26-tampered.jar");
            KnotPath k = s.setUp();
            Env env = Env.read();
            Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
            MixinReplica mx = new MixinReplica(new HashSet<>(), new String[0], new HashSet<>(), new HashSet<>(), new HashSet<>());
            Stats stats = new Stats();
            PLoop p = new PLoop(k, mx, new String[] {"mj.Bad", "mj.M1"}, env, stats, event, System.nanoTime() + 60_000_000_000L, 1);
            p.start();
            k.afterStart();
            long until = System.nanoTime() + 20_000_000_000L;
            while (!p.finished() && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            check(stats.errors.get() == 1 && stats.firstError != null && stats.firstError.startsWith("java.lang.SecurityException")
                            && !s.loaded("mj.Bad") && s.definedByKnot("mj.M1"),
                    "26.x a tampered Mojang entry: SecurityException counted and skipped, the intact entry defined ("
                            + stats.firstError + ", " + stats.skipDetail() + ")");
        }

        void rowStop() throws Throwable {
            KnotPath k = setUp();
            Env env = Env.read();
            Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
            MixinReplica mx = new MixinReplica(new HashSet<>(), new String[0], new HashSet<>(), new HashSet<>(), new HashSet<>());
            Stats stats = new Stats();
            Object other = Proxy.newProxyInstance(KSmoke.class.getClassLoader(), passThrough.getClass().getInterfaces(),
                    (proxy, m, a) -> m.getName().equals("transformClassBytes") ? a[2] : null);
            setField(delegate, "mixinTransformer", other);
            PLoop p = new PLoop(k, mx, new String[] {"fix.Base"}, env, stats, event, System.nanoTime() + 60_000_000_000L, 1);
            p.start();
            long until = System.nanoTime() + 20_000_000_000L;
            while (!p.finished() && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            check(p.stopReason() == PLoop.R_ROW && !loaded("fix.Base"), "R-row: a replaced Mixin transformer stops P before the define");
        }

        Class<?> findLoaded(String n) throws Throwable {
            Method m = knot.getClass().getMethod("findLoadedClassFwd", String.class);
            m.setAccessible(true);
            return (Class<?>) m.invoke(knot, n);
        }

        boolean loaded(String n) throws Throwable {
            return findLoaded(n) != null;
        }

        void record(Path dir) throws Throwable {
            KnotPath k = new KnotPath();
            check(k.bind(knot) == null, "record: bind only (no set-up on a record launch)");
            // a first launch: no jar id cache, so the M0 fingerprint is incomplete (P3b content ids)
            net.dnlayu.fastboot.prefetch.core.Fingerprint fp0 = net.dnlayu.fastboot.prefetch.core.Fingerprint.take("2.0.0-test",
                    "K", k.jars(), dir);
            check(!fp0.complete() && fp0.computedOnM0 == 0, "record: first launch: jar ids unknown on M0, none computed on M0");
            String incomplete = fp0.value();
            net.dnlayu.fastboot.prefetch.core.Recorder rec = new net.dnlayu.fastboot.prefetch.core.Recorder(k, dir,
                    fp0, "2.0.0-test", System.nanoTime());
            check(rec.start() == null, "record: the in-process JFR recording starts");
            for (String n : List.of("fix.Base", "fix.Child", "fix.Deep1", "fix.Deep2", "late.L")) {
                Class.forName(n, false, knot);
            }
            Class.forName("net.dnlayu.fastboot.prefetch.core.Refusal", false, knot); // FastBoot's own: filtered out
            Thread.sleep(50);
            rec.finish(System.nanoTime());
            long until = System.nanoTime() + 30_000_000_000L;
            while (rec.result == null && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            // the next launch: every id from the cache, no jar opened, the fingerprint the writer filed the list under
            net.dnlayu.fastboot.prefetch.core.Fingerprint fp1 = net.dnlayu.fastboot.prefetch.core.Fingerprint.take("2.0.0-test",
                    "K", k.jars(), dir);
            check(fp1.complete() && fp1.computedOnM0 == 0 && !fp1.value().equals(incomplete),
                    "record: the writer computed every jar id; the next launch's fingerprint is complete from the cache");
            net.dnlayu.fastboot.prefetch.core.ListStore list = net.dnlayu.fastboot.prefetch.core.ListStore.read(dir,
                    fp1.value(), "K");
            List<String> names = list == null ? List.of() : Arrays.asList(list.names);
            check(list != null && names.containsAll(List.of("fix.Base", "fix.Child", "fix.Deep1", "fix.Deep2", "late.L"))
                            && names.indexOf("fix.Base") < names.indexOf("fix.Child")
                            && names.stream().noneMatch(x -> x.startsWith("net.dnlayu.fastboot.")),
                    "record: Knot's defines (own define frame on the stack) in define order, FastBoot's filtered (" + rec.result
                            + ": " + names + ")");
            int base = names.indexOf("fix.Base");
            check(list.jarIndex[base] >= 0 && list.flags[base] == 0 && list.reloadDoneMillis >= 0,
                    "record: jar index, signed flag and the reload-done time are stored");
        }

        boolean definedByKnot(String n) throws Throwable {
            Class<?> c = findLoaded(n);
            return c != null && c.getClassLoader() == knot;
        }
    }

    static Path fbJarFile;

    static boolean hasField(Class<?> c, String name) {
        return Arrays.stream(c.getDeclaredFields()).anyMatch(x -> x.getName().equals(name));
    }

    static boolean codeSourceIs(Class<?> c, Map<?, ?> mdCache, Path jar) throws Throwable {
        Object md = mdCache.get(jar.toRealPath());
        if (md == null) {
            return false;
        }
        CodeSource expected = (CodeSource) field(md, "codeSource");
        return c.getProtectionDomain().getCodeSource() == expected;
    }

    static Object field(Object o, String name) throws Exception {
        for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                // up
            }
        }
        throw new NoSuchFieldException(name);
    }

    static void setField(Object o, String name, Object v) throws Exception {
        for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, v);
                return;
            } catch (NoSuchFieldException e) {
                // up
            }
        }
        throw new NoSuchFieldException(name);
    }
}
