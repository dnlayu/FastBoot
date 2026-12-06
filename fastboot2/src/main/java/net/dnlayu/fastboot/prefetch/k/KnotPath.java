// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.k;

import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.BuildIds;
import net.dnlayu.fastboot.prefetch.core.Closure;
import net.dnlayu.fastboot.prefetch.core.Handles;
import net.dnlayu.fastboot.prefetch.core.PLoop;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/**
 * Path K: Knot, Fabric Loader 0.18.0-0.20.1 (design §5). Location = the first jar in Knot's URL order with the entry;
 * raw bytes = the entrypoint-patch map, else the jar entry; then {@code FabricTransformer.transform} with Knot's
 * frozen inputs (the log4j branch takes raw bytes, as {@code canTransformClass}); CodeSource = Knot's own
 * {@code metadataCache} entry (deferring Y while it is absent); phase B = Knot's package stub, then
 * {@code defineClassFwd}. Mixin is never called: the replica and the freeze lemma stand in for it.
 *
 * <p>Every Knot internal is reached through method handles resolved on M0 with {@code privateLookupIn} (FastBoot is
 * in Knot's unnamed module, Fabric Loader in the app loader's) and exact types. No compile-time Fabric Loader type.
 */
public final class KnotPath extends Adapter {
    static final String KNOT = "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    static final String DELEGATE = "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate";
    static final String METADATA = "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate$Metadata";
    static final String TRANSFORMER = "net.fabricmc.loader.impl.transformer.FabricTransformer";
    static final String LOADER_IMPL = "net.fabricmc.loader.impl.FabricLoaderImpl";
    static final String ENV_TYPE = "net.fabricmc.api.EnvType";
    static final String MIXIN_TRANSFORMER = "org.spongepowered.asm.mixin.transformer.IMixinTransformer";
    static final String DEFINE_FRAME = KNOT + ".defineClassFwd";
    /** A gate for Mojang's jar before its verified handle is published (U8). */
    static final String MOJANG_GATE = PLoop.GATE + "mojang";

    // M0 results, read-only on P
    ClassLoader game;
    Class<?> knotClass;
    Object delegate;
    MethodHandle findLoadedFwd;   // (Object, String) Class
    MethodHandle lockFwd;         // (Object, String) Object
    MethodHandle defineFwd;       // (Object, String, byte[], int, int, CodeSource) Class
    MethodHandle getPackageFwd;   // (Object, String) Package
    MethodHandle definePackageFwd; // (Object, String x7, URL) Package
    MethodHandle transform;       // (boolean, Object, String, byte[]) byte[]
    MethodHandle mixinTransformerOf; // (Object) Object: delegate.mixinTransformer
    MethodHandle codeSourceOf;    // (Object) CodeSource: Metadata.codeSource
    Map<?, ?> metadataCache;
    boolean development;
    Object envType;
    Object mixinTransformer;
    Map<String, byte[]> patched = Collections.emptyMap();
    Collection<?> tweakerTargets;
    /** U6 ran FabricTransformer's stripping branches on M0 (tests). */
    public boolean stripWarmed;
    int tweakerSize;
    List<Path> jarPaths;
    /** metadataCache keys per jar: Knot's normalised (real) path, then the URL's path. */
    Path[] mdKeys;
    Path[] mdKeysAlt;
    String[] mdGates;
    Map<String, Integer> gateJar;
    SignedJars signed = new SignedJars(-1, null);
    Path ownJar;
    /** Ad12 on the raw header (see {@link #finalBytes}). */
    int latestMajor = Integer.MAX_VALUE;
    boolean preview;

    // P state
    private final Object indexLock = new Object();
    private volatile Index index;
    private Index probeIndex;
    private volatile boolean dryRun;

    /** P's view of Knot's jars, built once on P (or, for the dry run, of FastBoot's own jar on M0). */
    static final class Index {
        final HashMap<String, Integer> first = new HashMap<String, Integer>(1 << 16);
        final boolean[] signedJar;
        final Set<String>[] versioned;
        final JarFile[] handles;

        @SuppressWarnings("unchecked")
        Index(int jars) {
            signedJar = new boolean[jars];
            versioned = new Set[jars];
            handles = new JarFile[jars];
        }
    }

    @Override
    public String kind() {
        return "K";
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
        return new String[][] {{"fabric-loader", KNOT}, {"mixin", "org.spongepowered.asm.mixin.transformer.MixinProcessor"},
                {"asm", "org.objectweb.asm.ClassReader"}};
    }

    @Override
    public ClassLoader componentLoader() {
        return game == null ? null : game.getClass().getClassLoader();
    }

    @Override
    public MethodHandles.Lookup lookup(Class<?> target) throws ReflectiveOperationException {
        return MethodHandles.privateLookupIn(target, MethodHandles.lookup());
    }

    @Override
    public String gameLoaderClassName() {
        return KNOT;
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

    /** Binds the game loader; enough for {@link #jars()} (the fingerprint) before the full set-up. */
    @Override
    public Refusal bind(ClassLoader gameLoader) throws Throwable {
        game = gameLoader;
        knotClass = gameLoader.getClass();
        if (!knotClass.getName().equals(KNOT)) {
            return Refusal.of(Refusal.Kind.LOADER, knotClass.getName());
        }
        MethodHandles.Lookup lk = lookup(knotClass);
        Field urlField = Handles.field(knotClass, "urlLoader");
        Object urlLoader = lk.unreflectGetter(urlField).invoke(gameLoader);
        if (!(urlLoader instanceof URLClassLoader)) {
            return Refusal.of(Refusal.Kind.COMPONENT, "Knot URL loader", "C15: urlLoader is " + urlLoader);
        }
        List<Path> paths = new ArrayList<Path>();
        for (URL u : ((URLClassLoader) urlLoader).getURLs()) {
            if (!"file".equals(u.getProtocol())) {
                return Refusal.of(Refusal.Kind.LAYOUT, "a non-file class path entry", "C2: " + u);
            }
            Path p = Paths.get(u.toURI());
            if (!Files.isRegularFile(p)) {
                return Refusal.of(Refusal.Kind.LAYOUT, "a development environment", "C2: not a jar: " + u);
            }
            paths.add(p);
        }
        jarPaths = Collections.unmodifiableList(paths);
        return null;
    }

    @Override
    public List<Path> jars() {
        return jarPaths == null ? Collections.<Path>emptyList() : jarPaths;
    }

    @Override
    public Refusal setUp(Adapter.SetUp s) throws Throwable {
        if (jarPaths == null) {
            Refusal r = bind(s.game);
            if (r != null) {
                return r;
            }
        }
        ClassLoader fl = knotClass.getClassLoader();
        MethodHandles.Lookup lk = lookup(knotClass);
        latestMajor = s.env.latestMajor;
        preview = s.env.preview;
        try {
            findLoadedFwd = lk.findVirtual(knotClass, "findLoadedClassFwd", MethodType.methodType(Class.class, String.class))
                    .asType(MethodType.methodType(Class.class, Object.class, String.class));
            lockFwd = lk.findVirtual(knotClass, "getClassLoadingLockFwd", MethodType.methodType(Object.class, String.class))
                    .asType(MethodType.methodType(Object.class, Object.class, String.class));
            defineFwd = lk.findVirtual(knotClass, "defineClassFwd", MethodType.methodType(Class.class, String.class,
                    byte[].class, int.class, int.class, CodeSource.class))
                    .asType(MethodType.methodType(Class.class, Object.class, String.class, byte[].class, int.class, int.class,
                            CodeSource.class));
            getPackageFwd = lk.findVirtual(knotClass, "getPackageFwd", MethodType.methodType(Package.class, String.class))
                    .asType(MethodType.methodType(Package.class, Object.class, String.class));
            definePackageFwd = lk.findVirtual(knotClass, "definePackageFwd", MethodType.methodType(Package.class,
                    String.class, String.class, String.class, String.class, String.class, String.class, String.class, URL.class))
                    .asType(MethodType.methodType(Package.class, Object.class, String.class, String.class, String.class,
                            String.class, String.class, String.class, String.class, URL.class));
            Class<?> delegateClass = Handles.type(DELEGATE, fl);
            delegate = Handles.getter(lk, knotClass, "delegate", delegateClass).invoke(game);
            if (delegate == null || delegate.getClass() != delegateClass) {
                return shape("delegate is " + delegate);
            }
            MethodHandles.Lookup dl = lookup(delegateClass);
            Object cache = Handles.getter(dl, delegateClass, "metadataCache", Map.class).invoke(delegate);
            if (!(cache instanceof ConcurrentHashMap)) {
                return shape("metadataCache is " + cache);
            }
            metadataCache = (Map<?, ?>) cache;
            development = (Boolean) Handles.getter(dl, delegateClass, "isDevelopment", boolean.class).invoke(delegate);
            if (development) {
                return Refusal.of(Refusal.Kind.LAYOUT, "a development environment", "C2: Knot isDevelopment");
            }
            Class<?> envClass = Handles.type(ENV_TYPE, fl);
            envType = Handles.getter(dl, delegateClass, "envType", envClass).invoke(delegate);
            boolean initialised = (Boolean) Handles.getter(dl, delegateClass, "transformInitialized", boolean.class)
                    .invoke(delegate);
            if (!initialised) {
                return Refusal.of(Refusal.Kind.MIXIN, "Knot transformers not initialised", "C4: transformInitialized false");
            }
            Map<?, ?> prefixes = (Map<?, ?>) Handles.getter(dl, delegateClass, "allowedPrefixes", Map.class).invoke(delegate);
            if (!prefixes.isEmpty()) {
                return Refusal.of(Refusal.Kind.COMPONENT, "Knot class restrictions", "C10: allowedPrefixes " + prefixes.size());
            }
            Class<?> mixinIface = Handles.type(MIXIN_TRANSFORMER, fl);
            mixinTransformerOf = Handles.getter(dl, delegateClass, "mixinTransformer", mixinIface)
                    .asType(MethodType.methodType(Object.class, Object.class));
            mixinTransformer = mixinTransformerOf.invokeExact(delegate);
            if (mixinTransformer == null) {
                return Refusal.of(Refusal.Kind.MIXIN, "no Mixin transformer", "C5: Knot mixinTransformer null");
            }
            Class<?> mdClass = Handles.type(METADATA, fl);
            codeSourceOf = Handles.getter(lookup(mdClass), mdClass, "codeSource", CodeSource.class)
                    .asType(MethodType.methodType(CodeSource.class, Object.class));
            Class<?> ft = Handles.type(TRANSFORMER, fl);
            transform = lookup(ft).findStatic(ft, "transform", MethodType.methodType(byte[].class, boolean.class, envClass,
                    String.class, byte[].class)).asType(MethodType.methodType(byte[].class, boolean.class, Object.class,
                    String.class, byte[].class));
            // Entrypoint-patch map: filled by locateEntrypoints before Main, frozen afterwards (v2 §4.1).
            Object provider = lookup(delegateClass).unreflectGetter(Handles.field(delegateClass, "provider")).invoke(delegate);
            Object gameTransformer = call(provider, "getEntrypointTransformer");
            if (gameTransformer != null) {
                Field pf = Handles.field(gameTransformer.getClass(), "patchedClasses");
                Map<?, ?> pm = (Map<?, ?>) lookup(pf.getDeclaringClass()).unreflectGetter(pf).invoke(gameTransformer);
                if (pm != null) {
                    HashMap<String, byte[]> copy = new HashMap<String, byte[]>();
                    for (Map.Entry<?, ?> e : pm.entrySet()) {
                        copy.put((String) e.getKey(), (byte[]) e.getValue());
                    }
                    patched = copy;
                }
            }
            // Class-tweaker (access widener) targets: an R-row (identity and size).
            Class<?> loaderImpl = Handles.type(LOADER_IMPL, fl);
            Object instance = loaderImpl.getField("INSTANCE").get(null);
            Object tweaker = call(instance, "getClassTweaker");
            Object targets = call(tweaker, "getTargets");
            if (!(targets instanceof Collection) || !targets.getClass().getName().startsWith("java.util.")) {
                return shape("class tweaker targets are " + (targets == null ? null : targets.getClass().getName()));
            }
            tweakerTargets = (Collection<?>) targets;
            tweakerSize = tweakerTargets.size();
            // Mojang's signed client jar (26.x): the game provider's game jar, signed with MOJANGCS.SF.
            Path gameJar = (Path) call(provider, "getGameJar");
            int mojang = -1;
            if (gameJar != null && SignedJars.isMojangSigned(gameJar)) {
                for (int i = 0; i < jarPaths.size(); i++) {
                    if (Files.isSameFile(jarPaths.get(i), gameJar)) {
                        mojang = i;
                        break;
                    }
                }
            }
            signed = new SignedJars(mojang, mojang < 0 ? null : jarPaths.get(mojang));
        } catch (Handles.ShapeException e) {
            return shape(e.getMessage());
        } catch (NoSuchFieldException | NoSuchMethodException | ClassNotFoundException | IllegalAccessException e) {
            return shape(e.toString());
        }
        if (!game.isRegisteredAsParallelCapable()) {
            return Refusal.of(Refusal.Kind.COMPONENT, "Knot", "C3: not parallel-capable");
        }
        // metadataCache keys and gates per jar
        int n = jarPaths.size();
        mdKeys = new Path[n];
        mdKeysAlt = new Path[n];
        mdGates = new String[n];
        gateJar = new HashMap<String, Integer>();
        for (int i = 0; i < n; i++) {
            Path p = jarPaths.get(i);
            mdKeysAlt[i] = p;
            try {
                mdKeys[i] = p.toRealPath();
            } catch (IOException e) {
                mdKeys[i] = p.toAbsolutePath().normalize();
            }
            mdGates[i] = PLoop.GATE + "md:" + i;
            gateJar.put(mdGates[i], Integer.valueOf(i));
        }
        CodeSource own = KnotPath.class.getProtectionDomain().getCodeSource();
        if (own != null && own.getLocation() != null && "file".equals(own.getLocation().getProtocol())) {
            Path o = Paths.get(own.getLocation().toURI());
            for (Path p : jarPaths) {
                if (Files.isSameFile(p, o)) {
                    ownJar = p;
                }
            }
        }
        // C14 over every Knot jar, in search order (Mojang's jar: main-section shortcut, R4 fix 2 item 4).
        C14.Verdict c14 = C14.check(jarPaths, signed.mojangPath);
        if (c14 != null) {
            return Refusal.of(Refusal.Kind.CLASS_PATH, c14.jar == null ? "Java option" : c14.jar.getFileName().toString(),
                    "C14: " + c14.reason);
        }
        return warmTransformer(fl);
    }

    /**
     * U6 (P3b, G3 item 4; P3 saw {@code ClassStripper$1} loaded on P on Fabric 26.3): {@code FabricTransformer.transform}
     * loads classes and links lambdas lazily on its stripping branch (EnvironmentStrippingData's three annotation
     * lambdas, ClassStripper and its field-instruction visitor, ASM's writer). M0 initialises every class of Fabric
     * Loader's transformer package and of ASM's core package (the jars the game resolves them from), then runs the
     * transform on {@link StripProbe}'s classes, which take every stripping branch. The class-tweaker branch is never
     * taken on P: its targets are left to the game ({@link #admit}).
     */
    private Refusal warmTransformer(ClassLoader fl) throws Throwable {
        List<String> names = new ArrayList<String>();
        Class<?> ft = Handles.type(TRANSFORMER, fl);
        Class<?> asm = Handles.type("org.objectweb.asm.ClassReader", fl);
        if (!Closure.classesIn(BuildIds.jarOf(ft), "net/fabricmc/loader/impl/transformer/", names)
                || !Closure.classesIn(BuildIds.jarOf(asm), "org/objectweb/asm/", names)) {
            return Refusal.of(Refusal.Kind.LAYOUT, "a development environment", "U6: transformer or ASM classes not listable");
        }
        Refusal r = Closure.initialiseClasses(fl, names);
        if (r != null) {
            return r;
        }
        byte[] strip = StripProbe.bytes(StripProbe.STRIP);
        byte[] out = (byte[]) transform.invokeExact(development, envType, StripProbe.STRIP, strip);
        try {
            out = (byte[]) transform.invokeExact(development, envType, StripProbe.SERVER_ONLY,
                    StripProbe.bytes(StripProbe.SERVER_ONLY));
        } catch (RuntimeException expected) {
            // "Cannot load class ... in environment type CLIENT": what the game would throw too
        }
        // the game-class branch (a Minecraft name: no stripping) needs no warm-up: Knot ran it for Main itself
        stripWarmed = out != null;
        return null;
    }

    private static Refusal shape(String detail) {
        return Refusal.of(Refusal.Kind.COMPONENT, "Fabric Loader internals", "C15 shape: " + detail);
    }

    @Override
    public Object mixinTransformer() {
        return mixinTransformer;
    }

    @Override
    public void afterStart() {
        signed.warm(null);
    }

    // ------------------------------------------------------------------ U4 dry run

    @Override
    public Refusal prepareDryRun(String probePackage) throws Throwable {
        if (ownJar == null) {
            return Refusal.of(Refusal.Kind.LAYOUT, "FastBoot is not loaded from a jar", "U4: own jar not in Knot's URLs");
        }
        int own = jarPaths.indexOf(ownJar);
        Index probe = new Index(jarPaths.size());
        JarFile jf = new JarFile(ownJar.toFile(), false, ZipFile.OPEN_READ, Runtime.version());
        probe.handles[own] = jf;
        String prefix = probePackage.replace('.', '/').concat("/");
        Enumeration<JarEntry> es = jf.entries();
        while (es.hasMoreElements()) {
            String e = es.nextElement().getName();
            if (e.startsWith(prefix) && e.endsWith(".class")) {
                probe.first.put(e, Integer.valueOf(own));
            }
        }
        probeIndex = probe;
        dryRun = true;
        return null;
    }

    /** Ends the dry run: P builds its own index from here on. */
    @Override
    public void endDryRun() {
        dryRun = false;
        Index p = probeIndex;
        probeIndex = null;
        if (p != null) {
            for (JarFile jf : p.handles) {
                if (jf != null) {
                    try {
                        jf.close();
                    } catch (IOException ignored) {
                        // read-only handle
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ P

    private Index index() throws IOException {
        if (dryRun) {
            return probeIndex;
        }
        Index idx = index;
        if (idx != null) {
            return idx;
        }
        synchronized (indexLock) {
            idx = index;
            if (idx == null) {
                idx = build();
                index = idx;
            }
            return idx;
        }
    }

    /** Opens every Knot jar without verification (P-private handles) and indexes its class entries; first jar wins. */
    private Index build() {
        int n = jarPaths.size();
        Index idx = new Index(n);
        for (int i = 0; i < n; i++) {
            JarFile jf;
            try {
                jf = new JarFile(jarPaths.get(i).toFile(), false, ZipFile.OPEN_READ, Runtime.version());
            } catch (IOException e) {
                continue; // Knot can't read it either; its names stay unindexed (not admitted)
            }
            boolean multiRelease = jf.isMultiRelease();
            Enumeration<JarEntry> es = jf.entries();
            while (es.hasMoreElements()) {
                String e = es.nextElement().getName();
                if (e.startsWith("META-INF/")) {
                    if (C14.isSignatureFile(e)) {
                        idx.signedJar[i] = true;
                    } else if (multiRelease && e.startsWith("META-INF/versions/") && e.endsWith(".class")) {
                        int s = e.indexOf('/', 18);
                        if (s > 0) {
                            if (idx.versioned[i] == null) {
                                idx.versioned[i] = new HashSet<String>();
                            }
                            idx.versioned[i].add(e.substring(s + 1));
                        }
                    }
                    continue;
                }
                if (e.endsWith(".class") && !idx.first.containsKey(e)) {
                    idx.first.put(e, Integer.valueOf(i));
                }
            }
            if (idx.signedJar[i] || i == signed.mojangIndex) {
                try {
                    jf.close(); // signed jars: never read through an unverified handle
                } catch (IOException ignored) {
                    // read-only handle
                }
            } else {
                idx.handles[i] = jf;
            }
        }
        return idx;
    }

    static String entryName(String binaryName) {
        return binaryName.replace('.', '/').concat(".class");
    }

    private int locate(String name) throws IOException {
        Integer j = index().first.get(entryName(name));
        return j == null ? -1 : j.intValue();
    }

    @Override
    public Class<?> findLoaded(String name) throws Throwable {
        return (Class<?>) findLoadedFwd.invokeExact((Object) game, name);
    }

    @Override
    public Object loadingLock(String name) throws Throwable {
        return (Object) lockFwd.invokeExact((Object) game, name);
    }

    @Override
    public int admit(String name) throws Throwable {
        if (name.startsWith("java.")) {
            return Stats.SKIP_JAVA;
        }
        int j = locate(name);
        if (j < 0) {
            return Stats.SKIP_NOT_IN_LOADER;
        }
        Index idx = index();
        if (idx.signedJar[j] && j != signed.mojangIndex) {
            return Stats.SKIP_SIGNED;
        }
        if (j == signed.mojangIndex && signed.excluded()) {
            return Stats.SKIP_SIGNED;
        }
        Set<String> v = idx.versioned[j];
        if (v != null && v.contains(entryName(name))) {
            return Stats.SKIP_MULTI_RELEASE;
        }
        if (tweakerTargets.contains(name.replace('.', '/'))) {
            // P3b (G3): a class-tweaker (access widener) target goes through the tweaker's own visitors in
            // FabricTransformer; that branch is left to the game so P never runs it (U6 warms only the stripping one)
            return Stats.SKIP_TRANSFORM;
        }
        return OK;
    }

    private byte[] raw(String name) throws Throwable {
        int j = locate(name);
        if (j < 0) {
            return null;
        }
        JarFile jf = j == signed.mojangIndex ? signed.handle() : index().handles[j];
        if (jf == null) {
            return null;
        }
        JarEntry e = jf.getJarEntry(entryName(name));
        if (e == null) {
            return null;
        }
        try (InputStream in = jf.getInputStream(e)) { // Mojang's jar: the JDK verifies the entry on read
            return in.readAllBytes();
        }
    }

    @Override
    public byte[] finalBytes(String name) throws Throwable {
        if (name.startsWith("org.apache.logging.log4j")) {
            return raw(name); // canTransformClass is false: raw bytes, no patch, no FabricTransformer, no Mixin
        }
        byte[] b = patched.get(name);
        if (b == null) {
            b = raw(name);
        }
        if (b == null) {
            return null;
        }
        if (b.length >= 8 && !versionDefines(b)) {
            // Ad12 before FabricTransformer: its ASM would throw on such a file, and the transform keeps the version,
            // so P's own parse of these bytes skips the class by Ad12 instead of counting an error.
            return b;
        }
        return (byte[]) transform.invokeExact(development, envType, name, b);
    }

    private boolean versionDefines(byte[] b) {
        int minor = ((b[4] & 0xff) << 8) | (b[5] & 0xff);
        int major = ((b[6] & 0xff) << 8) | (b[7] & 0xff);
        return major <= latestMajor && (minor != 0xFFFF || preview && major == latestMajor);
    }

    @Override
    public void initiate(String name) throws Throwable {
        Class.forName(name, false, game);
    }

    private CodeSource codeSource(int j) throws Throwable {
        Object md = metadataCache.get(mdKeys[j]);
        if (md == null) {
            md = metadataCache.get(mdKeysAlt[j]);
        }
        return md == null ? null : (CodeSource) codeSourceOf.invokeExact(md);
    }

    private boolean hasMetadata(int j) {
        return metadataCache.get(mdKeys[j]) != null || metadataCache.get(mdKeysAlt[j]) != null;
    }

    @Override
    public String earlyGate(String name) throws Throwable {
        return signed.mojangIndex >= 0 && !signed.published() && locate(name) == signed.mojangIndex ? MOJANG_GATE : null;
    }

    @Override
    public String deferGate(String name, net.dnlayu.fastboot.prefetch.core.ClassFile cf) throws Throwable {
        int j = locate(name);
        return hasMetadata(j) ? null : mdGates[j];
    }

    @Override
    public boolean gateReady(String gate) throws Throwable {
        if (MOJANG_GATE.equals(gate)) {
            return signed.published();
        }
        Integer j = gateJar.get(gate);
        return j != null && hasMetadata(j.intValue());
    }

    @Override
    public boolean rowsChanged() throws Throwable {
        Object current = (Object) mixinTransformerOf.invokeExact(delegate);
        return current != mixinTransformer || tweakerTargets.size() != tweakerSize;
    }

    @Override
    public Class<?> define(String name, byte[] bytes) throws Throwable {
        int j = locate(name);
        CodeSource cs = codeSource(j);
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            // Knot's package stub (KnotClassDelegate.tryLoadClass), with its race handling
            String pkg = name.substring(0, dot);
            if ((Package) getPackageFwd.invokeExact((Object) game, pkg) == null) {
                try {
                    Package ignored = (Package) definePackageFwd.invokeExact((Object) game, pkg, (String) null,
                            (String) null, (String) null, (String) null, (String) null, (String) null, (URL) null);
                } catch (IllegalArgumentException e) {
                    if ((Package) getPackageFwd.invokeExact((Object) game, pkg) == null) {
                        throw e;
                    }
                }
            }
        }
        return (Class<?>) defineFwd.invokeExact((Object) game, name, bytes, 0, bytes.length, cs);
    }

    /**
     * U4 pre-warm (P3b, G3), at the end of the dry run (probe index), on M0: every handle P invokes, through
     * {@link #findLoaded}, {@link #loadingLock}, {@link #rowsChanged}, {@link #codeSource}, {@link #finalBytes} and
     * {@link #define}'s descriptors, {@link Adapter#PREWARM_ROUNDS} times. Reads of the probe; the package definition
     * hits the probe's existing package ({@code IllegalArgumentException}, nothing added); the define gets no bytes
     * ({@code NullPointerException} from the JDK's native define, before the VM sees a class).
     */
    @Override
    public void prewarm(String probe) throws Throwable {
        String pkg = probe.substring(0, probe.lastIndexOf('.'));
        int j = locate(probe);
        Object md = metadataCache.get(mdKeys[j]);
        if (md == null) {
            md = metadataCache.get(mdKeysAlt[j]);
        }
        byte[] b = raw(probe);
        if (md == null || b == null) {
            throw new IllegalStateException("pre-warm: probe metadata or bytes missing");
        }
        for (int i = 0; i < PREWARM_ROUNDS; i++) {
            Class<?> c = (Class<?>) findLoadedFwd.invokeExact((Object) game, probe);
            Object lock = (Object) lockFwd.invokeExact((Object) game, probe);
            Object current = (Object) mixinTransformerOf.invokeExact(delegate);
            CodeSource cs = (CodeSource) codeSourceOf.invokeExact(md);
            byte[] t = (byte[]) transform.invokeExact(development, envType, probe, b);
            Package p = (Package) getPackageFwd.invokeExact((Object) game, pkg);
            try {
                Package ignored = (Package) definePackageFwd.invokeExact((Object) game, pkg, (String) null,
                        (String) null, (String) null, (String) null, (String) null, (String) null, (URL) null);
                throw new IllegalStateException("pre-warm: package " + pkg + " was not defined yet");
            } catch (IllegalArgumentException expected) {
                // ClassLoader.definePackage: already defined
            }
            try {
                Class<?> none = (Class<?>) defineFwd.invokeExact((Object) game, (String) null, (byte[]) null, 0, 0,
                        (CodeSource) null);
                throw new IllegalStateException("pre-warm: a define without bytes returned");
            } catch (NullPointerException expected) {
                // ClassLoader.defineClass1: no bytes
            }
        }
    }

    @Override
    public void close() {
        Index idx = index;
        if (idx != null) {
            for (JarFile jf : idx.handles) {
                if (jf != null) {
                    try {
                        jf.close();
                    } catch (IOException ignored) {
                        // read-only handle
                    }
                }
            }
        }
        signed.close();
    }

    @Override
    public int recordedJarIndex(String name) {
        try {
            return locate(name);
        } catch (IOException e) {
            return -1;
        }
    }

    @Override
    public boolean recordedSigned(String name) {
        try {
            int j = locate(name);
            return j >= 0 && index().signedJar[j];
        } catch (IOException e) {
            return false;
        }
    }

    /** M0: obj.name() through a full-privilege lookup on the method's declaring class (impl classes may be non-public). */
    private Object call(Object obj, String name) throws Throwable {
        java.lang.reflect.Method m = obj.getClass().getMethod(name);
        return lookup(m.getDeclaringClass()).unreflect(m).invoke(obj);
    }
}
