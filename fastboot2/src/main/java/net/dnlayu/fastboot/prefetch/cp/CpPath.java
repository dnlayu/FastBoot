// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.Handles;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.module.ModuleReference;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/**
 * Path CP: FML class processors, NeoForge 21.10-21.11 (FML 10.0.x) and 26.1-26.3 (FML 11.0.x/12.0.x), design §6.
 * Privilege: the {@code --add-opens} helper route ({@link Helper}). Location = FML's own {@code packageLookup}; bytes =
 * FML's own {@code ModuleClassLoader.getClassBytes} (the same reader the game uses); PD =
 * {@code ModuleInfo.protectionDomain}; phase B = {@code ClassLoader.defineClass(String, byte[], int, int, PD)} on the
 * game loader under {@code getClassLoadingLock}, then FML's two statistics counters ({@link FmlCounters}). Every
 * processor in {@code sortedProcessors} is classified on M0 into tier B, S, A or V ({@link Tiers}); one that fits none
 * refuses with one line naming its jar. FastBoot never calls a processor on P.
 *
 * <p>Every FML internal is reached through method handles resolved on M0 from the trusted lookup, with exact types; no
 * compile-time FML type (P2-PLAN §1), so the NeoForge 1.21.x jar loads on FML 4 as well.
 */
public final class CpPath extends Adapter implements TierV.Access {
    static final String LOADER = "net.neoforged.fml.classloading.transformation.TransformingClassLoader";
    static final String MCL = "net.neoforged.fml.classloading.ModuleClassLoader";
    static final String MODULE_INFO = "net.neoforged.fml.classloading.ModuleClassLoader$ModuleInfo";
    static final String CLASS_TRANSFORMER = "net.neoforged.fml.classloading.transformation.ClassTransformer";
    static final String PROCESSOR_SET = "net.neoforged.fml.classloading.transformation.ClassProcessorSet";
    /** The game's define frame (recorder filter): {@code ModuleClassLoader.readerToClass} calls {@code defineClass}. */
    static final String DEFINE_FRAME = MCL + ".readerToClass";
    static final String PROBE = "net.dnlayu.fastboot.prefetch.probe.Probe";
    static final String PROBE_BASE = "net.dnlayu.fastboot.prefetch.probe.ProbeBase";

    // ---- M0 results, read-only on P
    ClassLoader game;
    Class<?> tclClass;
    ClassLoader fmlLoader;
    /** Dropped after U5 ({@link #afterStart}): nothing on P uses it. */
    MethodHandles.Lookup impl;
    MethodHandle findLoadedH;   // (ClassLoader, String) Class
    MethodHandle lockH;         // (ClassLoader, String) Object
    MethodHandle defineH;       // (ClassLoader, String, byte[], int, int, ProtectionDomain) Class
    MethodHandle classBytesH;   // (Object, String) byte[]: ModuleClassLoader.getClassBytes(ModuleInfo, String)
    MethodHandle pdH;           // (Object) ProtectionDomain
    MethodHandle fallbackH;     // (Object) ClassLoader: ModuleClassLoader.fallbackClassLoader (not final)
    MethodHandle transformerOf; // (Object) Object: TransformingClassLoader.classTransformer
    MethodHandle processorsOf;  // (Object) Object: ClassTransformer.processors
    MethodHandle sortedOf;      // (Object) Object: ClassProcessorSet.sortedProcessors
    Map<?, ?> packageLookup;
    Map<?, ?> parentLoaders;
    Object classTransformer;
    Object processorSet;
    Object sortedProcessors;
    List<Path> jarPaths;
    /** ModuleInfo -> its jar file (null: not a plain jar; its classes are never admitted). */
    final IdentityHashMap<Object, Path> moduleJar = new IdentityHashMap<Object, Path>();
    // tier and admission data (filled by Tiers at U6)
    Set<String> atTargets = Collections.emptySet();
    Set<String> enumPrototypes = Collections.emptySet();
    Set<String> tierS = Collections.emptySet();
    Set<String> excluded = Collections.emptySet();
    Set<String> generatedPackages = Collections.emptySet();
    Set<?> invalidClasses = Collections.emptySet();
    Object mixinTransformer;
    Object mixinProcessor;
    Object atEngine;
    Object atServiceProcessor;
    Object atEngineImpl;
    Object atFilesTargets;
    int atFilesSize;
    MethodHandle atFilesTargetsOf; // (Object) Object: AccessTransformerFiles.targetedClassCache
    Object atFiles;
    Object enumMap;
    MethodHandle enumMapOf;     // () Object: RuntimeEnumExtender.prototypes (static, not final)
    /** Tier S: processor, FML's declared memo field getter ((Object) Object), the memo value at U6. */
    Object[] sProcs = new Object[0];
    MethodHandle[] sGetters = new MethodHandle[0];
    Object[] sMemos = new Object[0];
    /** Tier V/A values the verdicts depend on. */
    TierV.Row[] rows = new TierV.Row[0];
    /** Tier A: JEch {@code targets} sets and their sizes at U6. */
    Object[] aSets = new Object[0];
    int[] aSizes = new int[0];
    FmlCounters counters;
    /** Classification summary for DEBUG (tier per processor name). */
    String tiers = "";

    // ---- P state: per-module facts (Ad7 signature files, Ad5 multi-release variants), built lazily on P
    private final Object factsLock = new Object();
    private final ConcurrentHashMap<Object, Object> facts = new ConcurrentHashMap<Object, Object>();
    private static final Object EXCLUDED = new Object();

    @Override
    public String kind() {
        return "CP";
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
        return new String[][] {{"fml-loader", LOADER}, {"mixin", "org.spongepowered.asm.mixin.transformer.MixinProcessor"},
                {"asm", "org.objectweb.asm.ClassReader"},
                {"accesstransformers", "net.neoforged.accesstransformer.AccessTransformerEngineImpl"},
                {"at-parser", "net.neoforged.accesstransformer.parser.AccessTransformerFiles"}};
    }

    @Override
    public ClassLoader componentLoader() {
        return fmlLoader;
    }

    @Override
    public ClassLoader[] componentLoaders() {
        ClassLoader mixin = mixinTransformer == null ? fmlLoader : mixinTransformer.getClass().getClassLoader();
        ClassLoader at = atEngineImpl == null ? fmlLoader : atEngineImpl.getClass().getClassLoader();
        return new ClassLoader[] {fmlLoader, mixin, fmlLoader, at, atFiles == null ? at : atFiles.getClass().getClassLoader()};
    }

    @Override
    public MethodHandles.Lookup lookup(Class<?> target) throws ReflectiveOperationException {
        MethodHandles.Lookup l = impl;
        if (l == null) {
            throw new IllegalAccessException("CP trusted lookup already dropped");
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

    // ------------------------------------------------------------------ U1: bind

    /** U1: the helper route, the handles P needs, FML's module map (enough for {@link #jars()}) and the processors. */
    @Override
    public Refusal bind(ClassLoader gameLoader) throws Throwable {
        game = gameLoader;
        tclClass = gameLoader.getClass();
        if (!tclClass.getName().equals(LOADER)) {
            return Refusal.of(Refusal.Kind.LOADER, tclClass.getName());
        }
        fmlLoader = tclClass.getClassLoader();
        impl = Helper.trustedLookup();
        if (impl == null) {
            return Refusal.of(Refusal.Kind.LAYOUT, "the launcher does not pass NeoForge's usual Java options",
                    "C15: java.lang.invoke is not open to unnamed modules (--add-opens java.base/java.lang.invoke=ALL-UNNAMED"
                            + " missing)");
        }
        try {
            findLoadedH = impl.findVirtual(ClassLoader.class, "findLoadedClass", MethodType.methodType(Class.class, String.class));
            lockH = impl.findVirtual(ClassLoader.class, "getClassLoadingLock", MethodType.methodType(Object.class, String.class));
            defineH = impl.findVirtual(ClassLoader.class, "defineClass", MethodType.methodType(Class.class, String.class,
                    byte[].class, int.class, int.class, ProtectionDomain.class));
            Class<?> mcl = Handles.type(MCL, fmlLoader);
            if (!mcl.isAssignableFrom(tclClass) || tclClass.getSuperclass() != mcl) {
                return shape("TransformingClassLoader does not extend ModuleClassLoader directly");
            }
            Class<?> mi = Handles.type(MODULE_INFO, fmlLoader);
            classBytesH = impl.findStatic(mcl, "getClassBytes", MethodType.methodType(byte[].class, mi, String.class))
                    .asType(MethodType.methodType(byte[].class, Object.class, String.class));
            pdH = impl.findGetter(mi, "protectionDomain", ProtectionDomain.class)
                    .asType(MethodType.methodType(ProtectionDomain.class, Object.class));
            MethodHandle refH = impl.findGetter(mi, "moduleReference", ModuleReference.class)
                    .asType(MethodType.methodType(ModuleReference.class, Object.class));
            packageLookup = (Map<?, ?>) impl.findGetter(mcl, "packageLookup", Map.class).invoke(gameLoader);
            parentLoaders = (Map<?, ?>) impl.findGetter(mcl, "parentLoaders", Map.class).invoke(gameLoader);
            fallbackH = impl.findGetter(mcl, "fallbackClassLoader", ClassLoader.class)
                    .asType(MethodType.methodType(ClassLoader.class, Object.class));
            if (packageLookup == null || packageLookup.getClass() != HashMap.class || parentLoaders == null
                    || parentLoaders.getClass() != HashMap.class) {
                return shape("packageLookup/parentLoaders are not plain HashMaps");
            }
            Class<?> ct = Handles.type(CLASS_TRANSFORMER, fmlLoader);
            Class<?> ps = Handles.type(PROCESSOR_SET, fmlLoader);
            transformerOf = impl.findGetter(tclClass, "classTransformer", ct).asType(MethodType.methodType(Object.class, Object.class));
            processorsOf = impl.findGetter(ct, "processors", ps).asType(MethodType.methodType(Object.class, Object.class));
            sortedOf = impl.findGetter(ps, "sortedProcessors", List.class).asType(MethodType.methodType(Object.class, Object.class));
            classTransformer = (Object) transformerOf.invokeExact((Object) gameLoader);
            processorSet = (Object) processorsOf.invokeExact(classTransformer);
            sortedProcessors = (Object) sortedOf.invokeExact(processorSet);
            if (classTransformer == null || classTransformer.getClass() != ct || processorSet == null
                    || processorSet.getClass() != ps || !(sortedProcessors instanceof List)) {
                return shape("class processor pipeline");
            }
            // modules -> jars (the fingerprint, Ad7/Ad5 facts)
            TreeSet<String> sorted = new TreeSet<String>();
            for (Object info : packageLookup.values()) {
                if (moduleJar.containsKey(info)) {
                    continue;
                }
                ModuleReference ref = (ModuleReference) refH.invokeExact(info);
                Path p = null;
                Optional<URI> loc = ref.location();
                if (loc.isPresent() && "file".equals(loc.get().getScheme())) {
                    Path q = Paths.get(loc.get());
                    if (Files.isRegularFile(q)) {
                        p = q;
                        sorted.add(q.toString());
                    }
                }
                moduleJar.put(info, p);
            }
            List<Path> paths = new ArrayList<Path>();
            for (String s : sorted) {
                paths.add(Paths.get(s));
            }
            jarPaths = Collections.unmodifiableList(paths);
            return Tiers.bindProcessors(this);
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
        if (!game.isRegisteredAsParallelCapable()) {
            return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's class loader", "C3: not parallel-capable");
        }
        String[] eval = new String[s.list.length + 2];
        System.arraycopy(s.list, 0, eval, 0, s.list.length);
        eval[s.list.length] = PROBE;
        eval[s.list.length + 1] = PROBE_BASE;
        try {
            return Tiers.setUp(this, eval, s.list.length);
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
        impl = null; // U3: the trusted lookup is dropped once set-up (and U5's snapshot) is over
    }

    @Override
    public Refusal prepareDryRun(String probePackage) {
        // FastBoot's own module is in the game layer: the probe goes through FML's packageLookup like any class.
        Object info = packageLookup.get(probePackage);
        if (info == null || moduleJar.get(info) == null) {
            return Refusal.of(Refusal.Kind.LAYOUT, "FastBoot is not loaded from a jar", "U4: probe package not in a jar module");
        }
        return null;
    }

    // ------------------------------------------------------------------ P

    static String packageOf(String name) {
        int d = name.lastIndexOf('.');
        return d <= 0 ? null : name.substring(0, d);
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
        String pkg = packageOf(name);
        if (pkg == null) {
            return Stats.SKIP_NOT_IN_LOADER;
        }
        Object info = packageLookup.get(pkg);
        if (info == null) {
            return Stats.SKIP_NOT_IN_LOADER; // Ad1: a parent loader's class (tier 1)
        }
        if (generatedPackages.contains(pkg)) {
            return Stats.SKIP_TRANSFORM;
        }
        Object f = moduleFacts(info);
        if (f == EXCLUDED) {
            return Stats.SKIP_SIGNED; // Ad7 (or a module that is not a plain jar)
        }
        if (f != null && ((Set<?>) f).contains(name)) {
            return Stats.SKIP_MULTI_RELEASE; // Ad5
        }
        if (atTargets.contains(name) || enumPrototypes.contains(name) || tierS.contains(name) || excluded.contains(name)
                || invalidClasses.contains(name)) {
            return Stats.SKIP_TRANSFORM; // Ad6
        }
        return OK;
    }

    /** P-side, once per module: EXCLUDED, null (nothing special) or the set of multi-release variant class names. */
    private Object moduleFacts(Object info) {
        Object f = facts.get(info);
        if (f != null) {
            return f == Boolean.FALSE ? null : f;
        }
        synchronized (factsLock) {
            f = facts.get(info);
            if (f == null) {
                f = scan(moduleJar.get(info));
                facts.put(info, f);
            }
        }
        return f == Boolean.FALSE ? null : f;
    }

    private static Object scan(Path jar) {
        if (jar == null) {
            return EXCLUDED;
        }
        try {
            JarFile jf = new JarFile(jar.toFile(), false, ZipFile.OPEN_READ, Runtime.version());
            try {
                Set<String> mr = null;
                boolean multi = jf.isMultiRelease();
                Enumeration<JarEntry> es = jf.entries();
                while (es.hasMoreElements()) {
                    String e = es.nextElement().getName();
                    if (!e.startsWith("META-INF/")) {
                        continue;
                    }
                    if (isSignatureFile(e)) {
                        return EXCLUDED;
                    }
                    if (multi && e.startsWith("META-INF/versions/") && e.endsWith(".class")) {
                        int s = e.indexOf('/', 18);
                        if (s > 0) {
                            if (mr == null) {
                                mr = new HashSet<String>();
                            }
                            mr.add(e.substring(s + 1, e.length() - 6).replace('/', '.'));
                        }
                    }
                }
                return mr == null ? Boolean.FALSE : mr;
            } finally {
                jf.close();
            }
        } catch (IOException | RuntimeException e) {
            return EXCLUDED;
        }
    }

    /** Ad7 (design §6.3): the JDK's signature-related files (a verifier exists only when one is present). */
    static boolean isSignatureFile(String entryName) {
        String n = entryName.toUpperCase(Locale.ROOT);
        if (!n.startsWith("META-INF/") || n.indexOf('/', 9) >= 0) {
            return false;
        }
        return n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC")
                || n.startsWith("META-INF/SIG-");
    }

    @Override
    public byte[] finalBytes(String name) throws Throwable {
        String pkg = packageOf(name);
        Object info = pkg == null ? null : packageLookup.get(pkg);
        if (info == null) {
            return null;
        }
        // FML's own reader: the bytes the game's readerToClass would pass to the processors; an admitted class is
        // selected by none, so ClassTransformer.transform would return this very array (§6.6).
        return (byte[]) classBytesH.invokeExact(info, name);
    }

    @Override
    public boolean parentHas(String name) throws Throwable {
        String pkg = packageOf(name);
        if (pkg == null || packageLookup.containsKey(pkg)) {
            return false;
        }
        Object l = parentLoaders.get(pkg);
        ClassLoader loader = l instanceof ClassLoader ? (ClassLoader) l : (ClassLoader) fallbackH.invokeExact((Object) game);
        return loader != null && (Class<?>) findLoadedH.invokeExact(loader, name) != null;
    }

    @Override
    public void initiate(String name) throws Throwable {
        Class.forName(name, false, game);
    }

    @Override
    public boolean rowsChanged() throws Throwable {
        if ((Object) transformerOf.invokeExact((Object) game) != classTransformer
                || (Object) processorsOf.invokeExact(classTransformer) != processorSet
                || (Object) sortedOf.invokeExact(processorSet) != sortedProcessors) {
            return true;
        }
        if (atFilesTargetsOf != null) {
            Object t = (Object) atFilesTargetsOf.invokeExact(atFiles);
            if (t != atFilesTargets || ((Set<?>) t).size() != atFilesSize) {
                return true;
            }
        }
        if (enumMapOf != null && (Object) enumMapOf.invokeExact() != enumMap) {
            return true;
        }
        for (int i = 0; i < sProcs.length; i++) {
            Object ref = (Object) sGetters[i].invokeExact(sProcs[i]);
            if (((java.util.concurrent.atomic.AtomicReference<?>) ref).get() != sMemos[i]) {
                return true;
            }
        }
        for (TierV.Row row : rows) {
            if (row.changed()) {
                return true;
            }
        }
        for (int i = 0; i < aSets.length; i++) {
            if (((Set<?>) aSets[i]).size() != aSizes[i]) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean beforeDefine(String name) {
        // FMLMixinClassProcessor.handlesClass throws NoClassDefFoundError for an invalid class: leave it to the game
        return !invalidClasses.contains(name);
    }

    @Override
    public Class<?> define(String name, byte[] bytes) throws Throwable {
        Object info = packageLookup.get(packageOf(name));
        ProtectionDomain pd = (ProtectionDomain) pdH.invokeExact(info);
        return (Class<?>) defineH.invokeExact(game, name, bytes, 0, bytes.length, pd);
    }

    @Override
    public void afterDefine(String name, Class<?> defined) {
        counters.count();
    }

    /**
     * U4 pre-warm (P3b, G3), at the end of the dry run, on M0: every handle P invokes ({@link #findLoaded},
     * {@link #loadingLock}, {@link #finalBytes}, {@link #parentHas}, {@link #rowsChanged} with its tier rows,
     * {@link #define}), through those call sites' descriptors, {@link Adapter#PREWARM_ROUNDS} times. Reads of the
     * probe and of the R-row fields; the define gets no bytes ({@code NullPointerException} from the JDK's native
     * define, before the VM sees a class). FML's statistics are not touched ({@link FmlCounters} runs no handle).
     */
    @Override
    public void prewarm(String probe) throws Throwable {
        Object info = packageLookup.get(packageOf(probe));
        if (info == null) {
            throw new IllegalStateException("pre-warm: probe package not in the game layer");
        }
        for (int i = 0; i < PREWARM_ROUNDS; i++) {
            Class<?> c = (Class<?>) findLoadedH.invokeExact(game, probe);
            Object lock = (Object) lockH.invokeExact(game, probe);
            byte[] b = (byte[]) classBytesH.invokeExact(info, probe);
            ClassLoader fallback = (ClassLoader) fallbackH.invokeExact((Object) game);
            ProtectionDomain pd = (ProtectionDomain) pdH.invokeExact(info);
            Object t = (Object) transformerOf.invokeExact((Object) game);
            t = (Object) processorsOf.invokeExact(classTransformer);
            t = (Object) sortedOf.invokeExact(processorSet);
            if (atFilesTargetsOf != null) {
                t = (Object) atFilesTargetsOf.invokeExact(atFiles);
            }
            if (enumMapOf != null) {
                t = (Object) enumMapOf.invokeExact();
            }
            for (int k = 0; k < sProcs.length; k++) {
                t = (Object) sGetters[k].invokeExact(sProcs[k]);
            }
            try {
                Class<?> none = (Class<?>) defineH.invokeExact(game, (String) null, (byte[]) null, 0, 0, (ProtectionDomain) null);
                throw new IllegalStateException("pre-warm: a define without bytes returned");
            } catch (NullPointerException expected) {
                // ClassLoader.defineClass1: no bytes
            }
        }
        for (TierV.Row row : rows) {
            row.prewarm();
        }
    }
}
