// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.ClassFile;
import net.dnlayu.fastboot.prefetch.core.Handles;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;
import net.dnlayu.fastboot.prefetch.cp.TierV;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/**
 * Path ML: ModLauncher 11 + SecureJarHandler 3 (NeoForge 21.1, FML 4.0.x; ML-a), design §7. Privilege: the route
 * ladder ({@link RouteLadder}). Location = SJH's own {@code packageLookup}/{@code resolvedRoots}; bytes = SJH's own
 * {@code ModuleClassLoader.getClassBytes(reader, ref, name)}; PD = the module's constant PD taken from a class the game
 * already loaded from that module (Ad10′ witness); phase A ends with the package step ({@link PackageStep}); phase B =
 * the Mixin tracker's two operations in the game's order, {@code ClassLoader.defineClass(…, PD)} under
 * {@code getClassLoadingLock}, then SJH's {@code trySetPackageModule}. M0 checks (U6, {@link MlChecks}): C2 and R4
 * fix 3 per module, C3, C5, C6/C24 ({@link ExtraPlugins}), C19, C21, C25, C26; snapshots for Ad6 and the R-rows.
 *
 * <p>No compile-time loader type: everything is reached through method handles resolved on M0 with exact types from
 * the trusted lookup, so the NeoForge 1.21.x jar (ML + CP) loads on FML 4 and FML 10 alike.
 */
public final class MlPath extends Adapter implements TierV.Access {
    static final String LOADER = "cpw.mods.modlauncher.TransformingClassLoader";
    static final String MCL = "cpw.mods.cl.ModuleClassLoader";
    static final String PDH = "cpw.mods.cl.ProtectionDomainHelper";
    /** The game's define frame (recorder filter): SJH's {@code readerToClass} calls {@code defineClass}. */
    static final String DEFINE_FRAME = MCL + ".readerToClass";
    static final String PROBE = "net.dnlayu.fastboot.prefetch.probe.Probe";
    static final String PROBE_BASE = "net.dnlayu.fastboot.prefetch.probe.ProbeBase";
    /** FastBoot's own classes the game has loaded by Main HEAD: PD witnesses for FastBoot's module (the U4 dry run). */
    static final String[] OWN_WITNESSES = {"net.dnlayu.fastboot.prefetch.ml.MlPath", "net.dnlayu.fastboot.prefetch.Prefetch",
            "net.dnlayu.fastboot.FastBoot"};

    // ---- M0 results, read-only on P (published by U7's thread start)
    ClassLoader game;
    Class<?> tclClass;
    Class<?> mclClass;
    /** The loader that defines ModLauncher and SJH (the boot layer). */
    ClassLoader bootLoader;
    /** Dropped at {@link #afterStart}: nothing on P uses it. */
    MethodHandles.Lookup impl;
    RouteLadder.Result ladder;
    MethodHandle findLoadedH;   // (ClassLoader, String) Class
    MethodHandle lockH;         // (ClassLoader, String) Object
    MethodHandle defineH;       // (ClassLoader, String, byte[], int, int, ProtectionDomain) Class
    MethodHandle classBytesH;   // (ClassLoader, ModuleReader, ModuleReference, String) byte[]
    MethodHandle fallbackH;     // (Object) ClassLoader: ModuleClassLoader.fallbackClassLoader (not final)
    Map<?, ?> packageLookup;    // package -> ResolvedModule
    Map<?, ?> resolvedRoots;    // module name -> JarModuleReference
    Map<?, ?> parentLoaders;    // package -> ClassLoader
    List<Path> jarPaths;
    /** C2 (P3): game-layer modules not served by SJH's own Jar (in-memory or re-wrapped), left to the game (not in {@link #mods}). */
    final java.util.List<String> virtualModules = new java.util.ArrayList<String>();
    /** Module name -> facts (C2, R4 fix 3, Ad5, Ad7, witness). */
    final Map<String, Mod> mods = new HashMap<String, Mod>();

    // ModLauncher pipeline and plugins (C19, R-rows)
    MethodHandle transformerOf;  // (Object) Object: TransformingClassLoader.classTransformer
    MethodHandle pluginsOf;      // (Object) Object: LaunchPluginHandler.plugins
    Object classTransformer;
    Object pluginHandler;
    Map<?, ?> plugins;
    int pluginsSize;
    Set<?> needsSet;
    int needsSize;
    Set<String> transformTargets = Collections.emptySet();
    MethodHandle atTargetsOf;    // (Object) Object: the AT engine's getTargets()
    Object atEngine;
    Object atSet;
    int atSize;
    Set<String> atTargets = Collections.emptySet();
    MethodHandle enumMapOf;      // () Object: RuntimeEnumExtender.prototypes (static, not final)
    Object enumMap;
    Set<String> enumPrototypes = Collections.emptySet();
    MethodHandle distOf;         // (Object) Object: RuntimeDistCleaner.dist
    Object distCleaner;
    Object dist;
    // Mixin plugin (C5)
    Object mixinPlugin;
    List<?> mixinProcessors;
    int mixinProcessorsSize;
    Object mixinHandler;
    MethodHandle handlerTransformerOf; // (Object) Object
    Object mixinTransformer;
    Set<String> invalidClasses;
    Set<String> loadedClasses;
    int invalidSize;
    // extra launch plugins (C6, C24)
    Set<String> excluded = Collections.emptySet();
    /** C6 (P3b): class-name prefixes a pinned third-party plugin selects (Connector: "net.minecraft."), left to the game. */
    String[] excludedPrefixes = new String[0];
    /** U6: {@code <gameDir>/fastboot} (the pinned-build cache), or null. */
    java.nio.file.Path stateDir;
    TierV.Row[] rows = new TierV.Row[0];
    String pluginSummary = "";
    // P's tools
    Ad9Prime ad9;
    PackageStep pkg;
    PackageStep.DefFn defFn;
    MethodHandle verifySignersH; // (Object, String, byte[]) Object: ModuleDataProvider.verifyAndGetSigners
    // U4 dry run: the package step against FastBoot's own SJH loader, never the TCL's monitor (§7.7, R4 finding 12)
    ClassLoader probeLoader;
    PackageStep.DefFn probeDefFn;
    volatile boolean dryRun;

    /** Per-module facts, built on M0. {@code pd} is the only field P writes (benign race: every writer writes PD_m). */
    static final class Mod {
        final String name;
        final ModuleReference ref;
        Object provider;
        Manifest manifest;
        PackageStep.AttrFn attrs;
        boolean signed;
        Set<String> multiRelease = Collections.emptySet();
        /** Null, or why the module's classes are left to the game (R4 fix 3). */
        String excluded;
        String[] candidates = new String[0];
        volatile ProtectionDomain pd;

        Mod(String name, ModuleReference ref) {
            this.name = name;
            this.ref = ref;
        }
    }

    @Override
    public String kind() {
        return "ML-a";
    }

    @Override
    public int minFeature() {
        return 21;
    }

    @Override
    public int maxFeature() {
        return 25;
    }

    @Override
    public String[][] components() {
        return new String[][] {{"modlauncher", LOADER}, {"securejarhandler", MCL},
                {"fml-ml", "net.neoforged.fml.common.asm.RuntimeDistCleaner"},
                {"mixin", "org.spongepowered.asm.mixin.transformer.MixinProcessor"},
                {"mixin-ml", "org.spongepowered.asm.service.modlauncher.ModLauncherClassTracker"},
                {"asm", "org.objectweb.asm.ClassReader"}, {"asm-tree", "org.objectweb.asm.tree.ClassNode"},
                {"jarjar-fs", "net.neoforged.jarjar.nio.layzip.LayeredZipFileSystemProvider"},
                {"at-modlauncher", "net.neoforged.accesstransformer.ml.AccessTransformerService"},
                {"at-engine-ml", "net.neoforged.accesstransformer.AccessTransformerEngineImpl"}};
    }

    @Override
    public ClassLoader componentLoader() {
        return bootLoader;
    }

    @Override
    public ClassLoader[] componentLoaders() {
        ClassLoader[] l = new ClassLoader[components().length];
        java.util.Arrays.fill(l, bootLoader);
        l[2] = loaderOf(plugin("runtimedistcleaner"));
        l[3] = loaderOf(mixinPlugin);
        l[4] = loaderOf(mixinPlugin);
        l[5] = classTransformer == null ? bootLoader : classTransformer.getClass().getClassLoader();
        l[6] = l[5];
        l[7] = MlChecks.jarJarLoader(bootLoader);
        l[8] = loaderOf(plugin("accesstransformer"));
        l[9] = loaderOf(atEngine);
        return l;
    }

    private ClassLoader loaderOf(Object o) {
        return o == null ? bootLoader : o.getClass().getClassLoader();
    }

    Object plugin(String name) {
        return plugins == null ? null : plugins.get(name);
    }

    @Override
    public MethodHandles.Lookup lookup(Class<?> target) throws ReflectiveOperationException {
        MethodHandles.Lookup l = impl;
        if (l == null) {
            throw new IllegalAccessException("ML trusted lookup already dropped");
        }
        return l;
    }

    @Override
    public String gameLoaderClassName() {
        return LOADER;
    }

    @Override
    public boolean isOwnDefine(List<String> frames) {
        for (String f : frames) {
            if (f.equals(DEFINE_FRAME)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String[] extraJdkClasses() {
        return new String[] {"java.lang.Package", "java.lang.Package$VersionInfo", "java.lang.NamedPackage"};
    }

    /** The rung that worked and whether the friendly line ran (DEBUG, tests). */
    public String route() {
        return ladder == null ? "none" : ladder.rung + (ladder.friendlyLine ? " (friendly line)" : "")
                + (ladder.memoryAccess.isEmpty() ? "" : " [" + ladder.memoryAccess + "]");
    }

    // ------------------------------------------------------------------ U1: bind

    /** U1: the route ladder, the handles P needs, SJH's module maps (enough for {@link #jars()}) and the pipeline. */
    @Override
    public Refusal bind(ClassLoader gameLoader) throws Throwable {
        game = gameLoader;
        tclClass = gameLoader.getClass();
        if (!tclClass.getName().equals(LOADER)) {
            for (Class<?> k = tclClass.getSuperclass(); k != null; k = k.getSuperclass()) {
                if (k.getName().equals(LOADER)) {
                    // C25 (R4 fix 3): a subclass could override what the package step and phase B rely on
                    return Refusal.of(Refusal.Kind.COMPONENT, "a modified NeoForge class loader", "C25: game loader is "
                            + tclClass.getName() + ", a subclass of " + LOADER);
                }
            }
            return Refusal.of(Refusal.Kind.LOADER, tclClass.getName());
        }
        bootLoader = tclClass.getClassLoader();
        if (MlChecks.mergedIntoFml(tclClass)) {
            // NeoForge 21.8 (FML 9 carries ModLauncher itself): ML-b is not built in 2.0
            return Refusal.of(Refusal.Kind.LOADER, "NeoForge 21.8", "ML-b: ModLauncher inside FML's own jar");
        }
        ladder = RouteLadder.obtain(beforeJdkNotice);
        impl = ladder.lookup;
        if (impl == null) {
            return Refusal.of(Refusal.Kind.PRIVILEGE, "no supported way to reach the class loader",
                    "C15/C23: every rung failed: " + ladder.detail);
        }
        try {
            findLoadedH = impl.findVirtual(ClassLoader.class, "findLoadedClass", MethodType.methodType(Class.class, String.class));
            lockH = impl.findVirtual(ClassLoader.class, "getClassLoadingLock", MethodType.methodType(Object.class, String.class));
            defineH = impl.findVirtual(ClassLoader.class, "defineClass", MethodType.methodType(Class.class, String.class,
                    byte[].class, int.class, int.class, ProtectionDomain.class));
            mclClass = Handles.type(MCL, bootLoader);
            if (tclClass.getSuperclass() != mclClass || mclClass.getSuperclass() != ClassLoader.class) {
                return shape("C25: TransformingClassLoader does not extend SJH's ModuleClassLoader directly");
            }
            classBytesH = impl.findVirtual(mclClass, "getClassBytes", MethodType.methodType(byte[].class, ModuleReader.class,
                    ModuleReference.class, String.class)).asType(MethodType.methodType(byte[].class, ClassLoader.class,
                    ModuleReader.class, ModuleReference.class, String.class));
            packageLookup = (Map<?, ?>) impl.findGetter(mclClass, "packageLookup", Map.class).invoke(gameLoader);
            resolvedRoots = (Map<?, ?>) impl.findGetter(mclClass, "resolvedRoots", Map.class).invoke(gameLoader);
            parentLoaders = (Map<?, ?>) impl.findGetter(mclClass, "parentLoaders", Map.class).invoke(gameLoader);
            fallbackH = impl.findGetter(mclClass, "fallbackClassLoader", ClassLoader.class)
                    .asType(MethodType.methodType(ClassLoader.class, Object.class));
            if (packageLookup == null || packageLookup.getClass() != HashMap.class || resolvedRoots == null
                    || resolvedRoots.getClass() != HashMap.class || parentLoaders == null
                    || parentLoaders.getClass() != HashMap.class) {
                return shape("packageLookup/resolvedRoots/parentLoaders are not plain HashMaps");
            }
            Refusal r = MlChecks.pipeline(this);
            if (r != null) {
                return r;
            }
            jarPaths = MlChecks.jarPaths(this);
            return null;
        } catch (Handles.ShapeException e) {
            return shape(e.getMessage());
        } catch (NoSuchFieldException | NoSuchMethodException | ClassNotFoundException | IllegalAccessException
                | ClassCastException e) {
            return shape(e.toString());
        }
    }

    static Refusal shape(String detail) {
        return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's class loader internals", "C15 shape: " + detail);
    }

    @Override
    public List<Path> jars() {
        return jarPaths == null ? Collections.<Path>emptyList() : jarPaths;
    }

    // ------------------------------------------------------------------ U2/U3/U6

    @Override
    public Refusal setUp(Adapter.SetUp s) throws Throwable {
        if (jarPaths == null) {
            Refusal r = bind(s.game);
            if (r != null) {
                return r;
            }
        }
        stateDir = s.dir;
        String[] eval = new String[s.list.length + 2];
        System.arraycopy(s.list, 0, eval, 0, s.list.length);
        eval[s.list.length] = PROBE;
        eval[s.list.length + 1] = PROBE_BASE;
        try {
            return MlChecks.setUp(this, s, eval, s.list.length);
        } catch (Handles.ShapeException e) {
            return shape(e.getMessage());
        } catch (NoSuchFieldException | NoSuchMethodException | ClassNotFoundException | IllegalAccessException
                | ClassCastException e) {
            return shape(e.toString());
        }
    }

    @Override
    public Object mixinTransformer() {
        return mixinTransformer;
    }

    @Override
    public void afterStart() {
        impl = null; // the trusted lookup is dropped once set-up (and U5's snapshot) is over
    }

    /**
     * U4: FastBoot's probe is a class of FastBoot's own game-layer module (its PD witness is FastBoot's own loaded
     * classes). The dry run defines it into the TCL through P's own code, except that the package step targets
     * {@link #probeLoader}, a fresh SJH {@code ModuleClassLoader} only FastBoot can see: every call site of the step is
     * linked on M0 while M0 never takes the TCL's monitor (§7.7; R4 finding 12.1).
     */
    @Override
    public Refusal prepareDryRun(String probePackage) {
        Object m = packageLookup.get(probePackage);
        Mod mod = m == null ? null : mods.get(MlChecks.moduleName(m));
        if (mod == null || mod.excluded != null || probeLoader == null) {
            return Refusal.of(Refusal.Kind.LAYOUT, "FastBoot is not loaded from a jar", "U4: probe package not in a game-layer module");
        }
        dryRun = true;
        return null;
    }

    @Override
    public void endDryRun() {
        dryRun = false;
    }

    // ------------------------------------------------------------------ P

    static String packageOf(String name) {
        return PackageStep.packageOf(name);
    }

    private Mod modOf(String name) {
        String p = packageOf(name);
        Object m = p == null ? null : packageLookup.get(p);
        return m == null ? null : mods.get(MlChecks.moduleName(m));
    }

    @Override
    public Class<?> findLoaded(String name) throws Throwable {
        return (Class<?>) findLoadedH.invokeExact(game, name);
    }

    @Override
    public Object loadingLock(String name) throws Throwable {
        return (Object) lockH.invokeExact(game, name);
    }

    @Override
    public int admit(String name) throws Throwable {
        if (name.startsWith("java.")) {
            return Stats.SKIP_JAVA;
        }
        for (String px : excludedPrefixes) {
            if (name.startsWith(px)) {
                return Stats.SKIP_TRANSFORM; // C6 (P3b): selected by a pinned third-party launch plugin
            }
        }
        String p = packageOf(name);
        Object m = p == null ? null : packageLookup.get(p);
        if (m == null) {
            return Stats.SKIP_NOT_IN_LOADER; // Ad1: a parent loader's class (tier 1)
        }
        Mod mod = mods.get(MlChecks.moduleName(m));
        if (mod == null || mod.excluded != null) {
            return Stats.SKIP_OTHER; // C2 / R4 fix 3: the module is left to the game
        }
        if (mod.signed && hasDigest(mod.manifest, name)) {
            return Stats.SKIP_SIGNED; // Ad7
        }
        if (mod.multiRelease.contains(name)) {
            return Stats.SKIP_MULTI_RELEASE; // Ad5
        }
        if (transformTargets.contains(name) || atTargets.contains(name) || enumPrototypes.contains(name)
                || excluded.contains(name)) {
            return Stats.SKIP_TRANSFORM; // Ad6: TransformStore (coremods, JS and Java), AT, enum, tier-V extras
        }
        synchronized (invalidClasses) {
            if (invalidClasses.contains(name)) {
                return Stats.SKIP_INVALID;
            }
        }
        return OK;
    }

    /** Ad7: the class's manifest section in a module with security data names a digest. */
    static boolean hasDigest(Manifest manifest, String name) {
        if (manifest == null) {
            return false;
        }
        Attributes a = manifest.getAttributes(name.replace('.', '/').concat(".class"));
        if (a == null) {
            return false;
        }
        for (Object k : a.keySet()) {
            if (String.valueOf(k).toUpperCase(java.util.Locale.ROOT).endsWith("-DIGEST")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public byte[] finalBytes(String name) throws Throwable {
        Mod mod = modOf(name);
        if (mod == null) {
            return null;
        }
        // SJH's own reader, as loadFromModule/readerToClass: a fresh reader over the module's provider (its close is a
        // no-op). An admitted class is selected by no transform, so ClassTransformer.transform returns this array.
        ModuleReader r = mod.ref.open();
        try {
            return (byte[]) classBytesH.invokeExact(game, r, mod.ref, name);
        } finally {
            r.close();
        }
    }

    @Override
    public int phaseA(String name, byte[] bytes, ClassFile cf) throws Throwable {
        ClassFile full = cf.mentionsOnlyIn ? ClassFile.parse(bytes, true) : null;
        if (!Ad9Prime.annotationsPass(cf, full) || !ad9.asmParses(bytes)) {
            return Stats.SKIP_ONLY_IN; // Ad9′
        }
        Mod mod = modOf(name);
        if (mod.signed) {
            // §7.5: SJH's own verifyAndGetSigners on the digest-free path records the status the game would record
            Object signers = (Object) verifySignersH.invokeExact(mod.provider, name.replace('.', '/').concat(".class"), bytes);
            if (signers != null) {
                return Stats.SKIP_SIGNED; // digest-free entries never have signers; anything else stays with the game
            }
        }
        return OK;
    }

    @Override
    public boolean parentHas(String name) throws Throwable {
        String p = packageOf(name);
        if (p == null || packageLookup.containsKey(p)) {
            return false;
        }
        Object l = parentLoaders.get(p);
        ClassLoader loader = l instanceof ClassLoader ? (ClassLoader) l : (ClassLoader) fallbackH.invokeExact((Object) game);
        return loader != null && (Class<?>) findLoadedH.invokeExact(loader, name) != null;
    }

    @Override
    public void initiate(String name) throws Throwable {
        Class.forName(name, false, game);
    }

    /** Ad10′: a PD witness for Y's module (a class of the module the game already defined), else defer on it. */
    @Override
    public String deferGate(String name, ClassFile cf) throws Throwable {
        Mod mod = modOf(name);
        return witness(mod) != null ? null : String.valueOf(net.dnlayu.fastboot.prefetch.core.PLoop.GATE).concat(mod.name);
    }

    @Override
    public boolean gateReady(String gate) throws Throwable {
        Mod mod = mods.get(gate.substring(1));
        return mod != null && witness(mod) != null;
    }

    private ProtectionDomain witness(Mod mod) throws Throwable {
        ProtectionDomain pd = mod.pd;
        if (pd != null) {
            return pd;
        }
        for (String c : mod.candidates) {
            Class<?> k = (Class<?>) findLoadedH.invokeExact(game, c);
            if (k != null && k.getClassLoader() == game && mod.name.equals(k.getModule().getName())) {
                pd = k.getProtectionDomain();
                mod.pd = pd;
                return pd;
            }
        }
        return null;
    }

    /**
     * The package step, last in phase A (§7.6 step 8; §7.10): R-rows, the tracker's invalid check, then SJH's own
     * {@code tryDefinePackage} if the package is undefined. P owns nothing here; nothing sits between this and phase B.
     */
    @Override
    public int lastPhaseA(String name, ClassFile cf) throws Throwable {
        if (rowsChanged()) {
            return STOP;
        }
        synchronized (invalidClasses) {
            if (invalidClasses.contains(name)) {
                return Stats.SKIP_INVALID;
            }
        }
        Mod mod = modOf(name);
        if (dryRun) {
            pkg.define(probeLoader, name, mod.manifest, mod.attrs, probeDefFn);
        } else {
            pkg.define(game, name, mod.manifest, mod.attrs, defFn);
        }
        return OK;
    }

    @Override
    public boolean rowsChanged() throws Throwable {
        if ((Object) transformerOf.invokeExact((Object) game) != classTransformer) {
            return true;
        }
        Object pl = (Object) pluginsOf.invokeExact(pluginHandler);
        if (pl != plugins || plugins.size() != pluginsSize || needsSet.size() != needsSize) {
            return true;
        }
        if (atTargetsOf != null) {
            Object t = (Object) atTargetsOf.invokeExact(atEngine);
            if (t != atSet || ((Set<?>) t).size() != atSize) {
                return true;
            }
        }
        if (enumMapOf != null && (Object) enumMapOf.invokeExact() != enumMap) {
            return true;
        }
        if (distOf != null && (Object) distOf.invokeExact(distCleaner) != dist) {
            return true;
        }
        if ((Object) handlerTransformerOf.invokeExact(mixinHandler) != mixinTransformer) {
            return true;
        }
        // a lock-free read (§3.3): Mixin holds this list's monitor for its whole transform, which can load classes, so
        // it is NOT a leaf and P never takes it on P (only M0 does, owning nothing, at U6)
        if (mixinProcessors.size() != mixinProcessorsSize) {
            return true;
        }
        // invalidClasses' monitor is a leaf (its holders only call contains/add or build a JDK error, §7.5)
        synchronized (invalidClasses) {
            if (invalidClasses.size() != invalidSize) {
                return true;
            }
        }
        for (TierV.Row row : rows) {
            if (row.changed()) {
                return true;
            }
        }
        return false;
    }

    /** Phase B under L(Y): the game's tracker operations in the game's order (§7.5): invalid check, then the load record. */
    @Override
    public boolean beforeDefine(String name) {
        synchronized (invalidClasses) {
            if (invalidClasses.contains(name)) {
                return false;
            }
        }
        synchronized (loadedClasses) {
            loadedClasses.add(name);
        }
        return true;
    }

    @Override
    public Class<?> define(String name, byte[] bytes) throws Throwable {
        ProtectionDomain pd = modOf(name).pd;
        return (Class<?>) defineH.invokeExact(game, name, bytes, 0, bytes.length, pd);
    }

    @Override
    public void afterDefine(String name, Class<?> defined) throws Throwable {
        pkg.bind(defined);
    }

    /**
     * U4 pre-warm (P3b, G3), at the end of the dry run (package step against FastBoot's own probe loader), on M0:
     * every handle P invokes ({@link #findLoaded}, {@link #loadingLock}, {@link #finalBytes}, {@link #phaseA}'s ASM
     * parse and SJH signer record, {@link #parentHas}, {@link #rowsChanged} with its tier rows, the package step,
     * {@link #define}, {@link #afterDefine}), through those call sites' descriptors, {@link Adapter#PREWARM_ROUNDS}
     * times. Reads of the probe; SJH's signer record of FastBoot's own unsigned module (null, nothing recorded); the
     * package step on the probe loader (see {@link PackageStep#prewarm}); the define gets no bytes
     * ({@code NullPointerException} from the JDK's native define, before the VM sees a class).
     */
    @Override
    public void prewarm(String probe) throws Throwable {
        Mod mod = modOf(probe);
        Class<?> defined = (Class<?>) findLoadedH.invokeExact(game, probe);
        if (mod == null || defined == null || !dryRun) {
            throw new IllegalStateException("pre-warm: probe module, class or dry run missing");
        }
        String cname = probe.replace('.', '/').concat(".class");
        byte[] bytes;
        ModuleReader r = mod.ref.open();
        try {
            bytes = (byte[]) classBytesH.invokeExact(game, r, mod.ref, probe);
            // later reads: a name the module does not have (SJH returns an empty array; nothing is read from the jar)
            String absent = probe.concat("$FastBootPrewarm");
            for (int i = 0; i < PREWARM_ROUNDS; i++) {
                Class<?> c = (Class<?>) findLoadedH.invokeExact(game, probe);
                Object lock = (Object) lockH.invokeExact(game, probe);
                byte[] b = (byte[]) classBytesH.invokeExact(game, r, mod.ref, absent);
                Object signers = (Object) verifySignersH.invokeExact(mod.provider, cname, bytes);
                ClassLoader fallback = (ClassLoader) fallbackH.invokeExact((Object) game);
                Object t = (Object) transformerOf.invokeExact((Object) game);
                t = (Object) pluginsOf.invokeExact(pluginHandler);
                if (atTargetsOf != null) {
                    t = (Object) atTargetsOf.invokeExact(atEngine);
                }
                if (enumMapOf != null) {
                    t = (Object) enumMapOf.invokeExact();
                }
                if (distOf != null) {
                    t = (Object) distOf.invokeExact(distCleaner);
                }
                t = (Object) handlerTransformerOf.invokeExact(mixinHandler);
                try {
                    Class<?> none = (Class<?>) defineH.invokeExact(game, (String) null, (byte[]) null, 0, 0,
                            (ProtectionDomain) null);
                    throw new IllegalStateException("pre-warm: a define without bytes returned");
                } catch (NullPointerException expected) {
                    // ClassLoader.defineClass1: no bytes
                }
            }
        } finally {
            r.close();
        }
        ad9.prewarm(bytes);
        pkg.prewarm(probeLoader, probe, mod.manifest, mod.attrs, probeDefFn, defined);
        for (TierV.Row row : rows) {
            row.prewarm();
        }
    }
}
