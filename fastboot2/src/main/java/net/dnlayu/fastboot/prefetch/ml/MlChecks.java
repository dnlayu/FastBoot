// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.BuildIds;
import net.dnlayu.fastboot.prefetch.core.Closure;
import net.dnlayu.fastboot.prefetch.core.Handles;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.cp.TierV;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.module.Configuration;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.spi.FileSystemProvider;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Path ML's set-up checks and snapshots, M0 only (U1, U3, U6; design §4, §7). Every loader internal is reached with the
 * trusted lookup by name, with its declared type checked (C15); a different shape is a one-line refusal, never an
 * error.
 * <ul>
 *   <li><b>C2 + R4 fix 3</b> per game-layer module: SJH's {@code JarModuleReference} → {@code Jar$JarModuleDataProvider}
 *       → {@code Jar} → {@code JarContentsImpl} → {@code UnionFileSystem} with no path filter and only regular jar
 *       files (or JarJarFileSystems' {@code jij:} roots) as base paths (else: refuse, a development layout); the
 *       module's {@code Manifest} is exactly {@code java.util.jar.Manifest} and its main attributes and every entry's
 *       attributes are exactly {@code java.util.jar.Attributes} (else: the module is left to the game). These are the
 *       only objects the package step calls inside the loader's monitor.</li>
 *   <li><b>C25</b>: the game loader's runtime class is exactly ModLauncher's {@code TransformingClassLoader} (hash-pinned
 *       through the allow-list), its superclass exactly SJH's {@code ModuleClassLoader}, whose superclass is
 *       {@code ClassLoader}; neither declares the 8-argument {@code definePackage}, only SJH's declares
 *       {@code definePackage(String[])}; {@code ProtectionDomainHelper} comes from SJH's jar.</li>
 *   <li><b>C26</b>: every installed file-system provider is the JDK's own, SJH's union provider or JarJarFileSystems'.</li>
 *   <li><b>C3, C5, C6, C19, C21, C24</b> and the Ad6 snapshots ({@code TransformStore}, AT, enum prototypes).</li>
 * </ul>
 */
final class MlChecks {
    static final String JMR = "cpw.mods.cl.JarModuleFinder$JarModuleReference";
    static final String MDP = "cpw.mods.jarhandling.SecureJar$ModuleDataProvider";
    static final String JMDP = "cpw.mods.jarhandling.impl.Jar$JarModuleDataProvider";
    /**
     * SJH's in-memory module (no files): FML 4 adds one, {@code mixin_synthetic}, for the classes Mixin generates. P3 found
     * it in every real NeoForge 21.1 game; C2 leaves such a module to the game (none of its classes is admitted).
     */
    static final String VJMDP = "cpw.mods.jarhandling.VirtualJar$VirtualJarModuleDataProvider";
    static final String JAR = "cpw.mods.jarhandling.impl.Jar";
    static final String JCI = "cpw.mods.jarhandling.impl.JarContentsImpl";
    static final String UFS = "cpw.mods.niofs.union.UnionFileSystem";
    static final String UFSP = "cpw.mods.niofs.union.UnionFileSystemProvider";
    static final String CT = "cpw.mods.modlauncher.ClassTransformer";
    static final String TS = "cpw.mods.modlauncher.TransformStore";
    static final String LPH = "cpw.mods.modlauncher.LaunchPluginHandler";
    static final String[] JARJAR = {"net.neoforged.jarjar.nio.layzip.LayeredZipFileSystemProvider",
            "net.neoforged.jarjar.nio.pathfs.PathFileSystemProvider"};
    static final String MIXIN_LEGACY = "org.spongepowered.asm.launch.MixinLaunchPluginLegacy";
    static final String MIXIN_PLUGIN = "org.spongepowered.asm.launch.MixinLaunchPlugin";
    static final String MIXIN_HANDLER = "org.spongepowered.asm.service.modlauncher.MixinTransformationHandler";
    static final String MIXIN_TRACKER = "org.spongepowered.asm.service.modlauncher.ModLauncherClassTracker";
    static final String DIST_CLEANER = "net.neoforged.fml.common.asm.RuntimeDistCleaner";
    static final String ENUM_EXTENDER = "net.neoforged.fml.common.asm.enumextension.RuntimeEnumExtender";
    static final String SLF4J_FIXER = "net.neoforged.fml.loading.log4j.SLF4JFixerLaunchPluginService";
    static final String AT_SERVICE = "net.neoforged.accesstransformer.ml.AccessTransformerService";
    /** The five audited launch plugins of ML-a: name -> class (design §7.4). "mixin" also accepts MixinLaunchPlugin. */
    static final String[][] AUDITED = {{"mixin", MIXIN_LEGACY}, {"runtimedistcleaner", DIST_CLEANER},
            {"runtime_enum_extender", ENUM_EXTENDER}, {"accesstransformer", AT_SERVICE}, {"slf4jfixer", SLF4J_FIXER}};
    static final int WITNESS_CANDIDATES = 64;

    private MlChecks() {
    }

    static String moduleName(Object resolvedModule) {
        return ((ResolvedModule) resolvedModule).name();
    }

    /** ML-b: FML 9 merged ModLauncher into its own jar, so the TCL's jar also carries FML's loader classes. */
    static boolean mergedIntoFml(Class<?> tcl) {
        Path jar = jarOf(tcl);
        if (jar == null) {
            return false;
        }
        try (JarFile jf = new JarFile(jar.toFile(), false)) {
            return jf.getEntry("net/neoforged/fml/loading/FMLLoader.class") != null;
        } catch (Exception e) {
            return false;
        }
    }

    static Path jarOf(Class<?> c) {
        try {
            // P3: file: jars and SJH's single-jar union URIs (BootstrapLauncher's MC-BOOTSTRAP layer in a real game)
            return BuildIds.jarOf(c);
        } catch (Exception e) {
            return null;
        }
    }

    /** The loader JarJarFileSystems' provider was loaded by (C26; its component's build id). */
    static ClassLoader jarJarLoader(ClassLoader fallback) {
        for (FileSystemProvider p : FileSystemProvider.installedProviders()) {
            if (p.getClass().getName().equals(JARJAR[0])) {
                return p.getClass().getClassLoader();
            }
        }
        return fallback;
    }

    /** A getter for the field declared by {@code owner} with exactly the declared type {@code typeName}; (Object) Object. */
    static MethodHandle getter(MlPath ml, Class<?> owner, String name, String typeName) throws ReflectiveOperationException,
            Handles.ShapeException {
        Field f = owner.getDeclaredField(name);
        if (Modifier.isStatic(f.getModifiers()) || !f.getType().getName().equals(typeName)) {
            throw new Handles.ShapeException(owner.getName() + "." + name + " is " + f.getType().getName());
        }
        return ml.impl.unreflectGetter(f).asType(MethodType.methodType(Object.class, Object.class));
    }

    static MethodHandle staticGetter(MlPath ml, Class<?> owner, String name, String typeName)
            throws ReflectiveOperationException, Handles.ShapeException {
        Field f = owner.getDeclaredField(name);
        if (!Modifier.isStatic(f.getModifiers()) || !f.getType().getName().equals(typeName)) {
            throw new Handles.ShapeException(owner.getName() + "." + name + " is " + f.getType().getName());
        }
        return ml.impl.unreflectGetter(f).asType(MethodType.methodType(Object.class));
    }

    static Object read(MlPath ml, Object o, Class<?> owner, String name, String typeName) throws Throwable {
        return (Object) getter(ml, owner, name, typeName).invokeExact(o);
    }

    /** Exactly the class {@code name} as {@code loader} resolves it. */
    static boolean exactly(Object o, String name, ClassLoader loader) {
        if (o == null || !o.getClass().getName().equals(name)) {
            return false;
        }
        try {
            return o.getClass() == Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ U1 (bind)

    /** U1: ModLauncher's pipeline, the plugin map and the per-module walk (C2, R4 fix 3, Ad5, Ad7 facts). */
    static Refusal pipeline(MlPath ml) throws Throwable {
        ClassLoader boot = ml.bootLoader;
        Class<?> ct = Handles.type(CT, boot);
        Class<?> ts = Handles.type(TS, boot);
        Class<?> lph = Handles.type(LPH, boot);
        ml.transformerOf = getter(ml, ml.tclClass, "classTransformer", CT);
        ml.classTransformer = (Object) ml.transformerOf.invokeExact((Object) ml.game);
        if (ml.classTransformer == null || ml.classTransformer.getClass() != ct) {
            return MlPath.shape("C19: ClassTransformer");
        }
        Object store = read(ml, ml.classTransformer, ct, "transformers", TS);
        ml.pluginHandler = read(ml, ml.classTransformer, ct, "pluginHandler", LPH);
        if (store == null || store.getClass() != ts || ml.pluginHandler == null || ml.pluginHandler.getClass() != lph) {
            return MlPath.shape("C19: TransformStore / LaunchPluginHandler");
        }
        ml.needsSet = (Set<?>) read(ml, store, ts, "classNeedsTransforming", "java.util.Set");
        ml.pluginsOf = getter(ml, lph, "plugins", "java.util.Map");
        ml.plugins = (Map<?, ?>) (Object) ml.pluginsOf.invokeExact(ml.pluginHandler);
        if (ml.needsSet == null || ml.needsSet.getClass() != HashSet.class || ml.plugins == null) {
            return MlPath.shape("C19: classNeedsTransforming / plugins");
        }
        ml.mixinPlugin = ml.plugins.get("mixin");
        Object at = ml.plugins.get("accesstransformer");
        if (at != null && at.getClass().getName().equals(AT_SERVICE)) {
            Field ef = at.getClass().getDeclaredField("engine");
            ml.atEngine = ml.impl.unreflectGetter(ef).invoke(at);
        }
        return modules(ml);
    }

    /** C2 and R4 fix 3, per module of the game layer; the facts P needs (manifest, attributes function, Ad5, Ad7). */
    static Refusal modules(MlPath ml) throws Throwable {
        ClassLoader sjh = ml.mclClass.getClassLoader();
        Class<?> jmr = Handles.type(JMR, sjh);
        Class<?> mdp = Handles.type(MDP, sjh);
        Class<?> jmdp = Handles.type(JMDP, sjh);
        Class<?> jar = Handles.type(JAR, sjh);
        Class<?> jci = Handles.type(JCI, sjh);
        Class<?> ufs = Handles.type(UFS, sjh);
        MethodHandle refJar = ml.impl.findVirtual(jmr, "jar", MethodType.methodType(mdp))
                .asType(MethodType.methodType(Object.class, Object.class));
        MethodHandle manifestOf = ml.impl.findVirtual(mdp, "getManifest", MethodType.methodType(Manifest.class))
                .asType(MethodType.methodType(Object.class, Object.class));
        MethodHandle jarOfProvider = getter(ml, jmdp, "jar", JAR);
        MethodHandle contentsOf = getter(ml, jar, "contents", JCI);
        MethodHandle secureOf = ml.impl.findVirtual(jar, "hasSecurityData", MethodType.methodType(boolean.class))
                .asType(MethodType.methodType(boolean.class, Object.class));
        MethodHandle overridesOf = getter(ml, jci, "nameOverrides", "java.util.Map");
        MethodHandle fsOf = getter(ml, jci, "filesystem", UFS);
        MethodHandle filterOf = getter(ml, ufs, "pathFilter", "cpw.mods.niofs.union.UnionPathFilter");
        MethodHandle basesOf = getter(ml, ufs, "basepaths", "java.util.List");
        ml.verifySignersH = ml.impl.findVirtual(mdp, "verifyAndGetSigners", MethodType.methodType(CodeSigner[].class,
                String.class, byte[].class)).asType(MethodType.methodType(Object.class, Object.class, String.class, byte[].class));
        Set<String> jarJarProviders = new HashSet<String>(java.util.Arrays.asList(JARJAR));
        for (Map.Entry<?, ?> e : ml.resolvedRoots.entrySet()) {
            String name = (String) e.getKey();
            Object ref = e.getValue();
            if (ref == null || ref.getClass() != jmr) {
                return MlPath.shape("C2: module " + name + " is not an SJH JarModuleReference");
            }
            MlPath.Mod mod = new MlPath.Mod(name, (ModuleReference) ref);
            mod.provider = (Object) refJar.invokeExact(ref);
            if (mod.provider != null && mod.provider.getClass() != jmdp) {
                // P3: a module served by another provider than SJH's own Jar: FML 4's mixin_synthetic (SJH VirtualJar, no
                // files), Sinytra Connector's fabric_asm_generated_classes (DummyVirtualJar at file:///~nonexistent) and the
                // boot libraries it re-wraps into the game layer (ModuleLayerMigrator$ModuleDataProviderWrapper). P reads
                // nothing through such a module and never calls its provider; it is not added to ml.mods, so admit() leaves
                // every class of its packages to the game (a package belongs to one module) and jarPaths() skips it
                ml.virtualModules.add(name);
                continue;
            }
            if (mod.provider == null || mod.provider.getClass() != jmdp) {
                return MlPath.shape("C2: module " + name + " is not an SJH Jar (" + (mod.provider == null ? "null"
                        : mod.provider.getClass().getName()) + ")");
            }
            Object j = (Object) jarOfProvider.invokeExact(mod.provider);
            Object contents = j == null || j.getClass() != jar ? null : (Object) contentsOf.invokeExact(j);
            Object fs = contents == null || contents.getClass() != jci ? null : (Object) fsOf.invokeExact(contents);
            if (fs == null || fs.getClass() != ufs) {
                return MlPath.shape("C2: module " + name + " is not a union-filesystem jar");
            }
            if ((Object) filterOf.invokeExact(fs) != null) {
                // P3: Sinytra Connector serves its remapped Fabric mods through filtered union jars. A filter only hides
                // entries, but P must see exactly what the game sees, so the module is left to the game (R4 fix 3's
                // per-module exclusion) instead of refusing the launch
                mod.excluded = "union path filter";
                ml.mods.put(name, mod);
                continue;
            }
            for (Object b : (List<?>) (Object) basesOf.invokeExact(fs)) {
                Path p = (Path) b;
                boolean plain = p.getFileSystem() == FileSystems.getDefault() && Files.isRegularFile(p);
                boolean jij = jarJarProviders.contains(p.getFileSystem().provider().getClass().getName())
                        && !Files.isDirectory(p);
                if (!plain && !jij) {
                    return Refusal.of(Refusal.Kind.LAYOUT, "a development setup (" + name + " is not a jar file)",
                            "C2: base path " + p + " of " + name);
                }
            }
            mod.signed = (boolean) secureOf.invokeExact(j);
            Map<?, ?> over = (Map<?, ?>) (Object) overridesOf.invokeExact(contents);
            if (over != null && !over.isEmpty()) {
                Set<String> mr = new HashSet<String>();
                for (Object k : over.keySet()) {
                    String s = String.valueOf(k);
                    if (s.endsWith(".class")) {
                        mr.add(s.substring(0, s.length() - 6).replace('/', '.'));
                    }
                }
                mod.multiRelease = mr;
            }
            Object man = (Object) manifestOf.invokeExact(mod.provider);
            mod.excluded = manifestShape(man);
            mod.manifest = (Manifest) man;
            mod.attrs = new PackageStep.AttrFn(mod.manifest);
            ml.mods.put(name, mod);
        }
        return componentJars(ml, refJar, jarOfProvider, contentsOf, fsOf, filterOf, basesOf, jmr, jmdp, jar, jci, ufs);
    }

    /**
     * C1 (P3): a component class whose code source is an SJH union URI (BootstrapLauncher's MC-BOOTSTRAP layer) is
     * digested from the jar {@link BuildIds#unionJar} names; this checks that its module's union file system has
     * exactly that one regular jar as its only base path, so the digested file is the one the classes come from (P3:
     * BootstrapLauncher sets a path filter on these jars; a filter only hides entries, so it is allowed here).
     */
    static Refusal componentJars(MlPath ml, MethodHandle refJar, MethodHandle jarOfProvider, MethodHandle contentsOf,
            MethodHandle fsOf, MethodHandle filterOf, MethodHandle basesOf, Class<?> jmr, Class<?> jmdp, Class<?> jar,
            Class<?> jci, Class<?> ufs) throws Throwable {
        String[][] comps = ml.components();
        ClassLoader[] loaders = ml.componentLoaders();
        for (int i = 0; i < comps.length; i++) {
            Class<?> c;
            try {
                c = Class.forName(comps[i][1], false, loaders[i]);
            } catch (ClassNotFoundException | LinkageError e) {
                continue; // BuildIds reports it
            }
            java.security.CodeSource cs = c.getProtectionDomain().getCodeSource();
            if (cs == null || cs.getLocation() == null || !"union".equals(cs.getLocation().getProtocol())) {
                continue;
            }
            Path want = BuildIds.unionJar(cs.getLocation().toString());
            Module m = c.getModule();
            ModuleLayer layer = m.getLayer();
            java.util.Optional<ResolvedModule> rm = !m.isNamed() || layer == null ? java.util.Optional.<ResolvedModule>empty()
                    : layer.configuration().findModule(m.getName());
            Object ref = rm.isPresent() ? rm.get().reference() : null;
            Object prov = ref == null || ref.getClass() != jmr ? null : (Object) refJar.invokeExact(ref);
            Object j = prov == null || prov.getClass() != jmdp ? null : (Object) jarOfProvider.invokeExact(prov);
            Object contents = j == null || j.getClass() != jar ? null : (Object) contentsOf.invokeExact(j);
            Object fs = contents == null || contents.getClass() != jci ? null : (Object) fsOf.invokeExact(contents);
            List<?> bases = fs == null || fs.getClass() != ufs ? null : (List<?>) (Object) basesOf.invokeExact(fs);
            Object filter = fs == null || fs.getClass() != ufs ? null : (Object) filterOf.invokeExact(fs);
            // BootstrapLauncher gives component jars a path filter: it can only hide entries, so every class the module
            // serves still comes from this one jar (P never reads component bytes; this is identification only)
            if (want == null || bases == null || bases.size() != 1 || !want.equals(((Path) bases.get(0)).toAbsolutePath())) {
                return Refusal.of(Refusal.Kind.LAYOUT, "a development environment", "C1: " + comps[i][1] + " from "
                        + cs.getLocation() + " is not one plain SJH jar (want " + want + ", ref " + (ref == null ? null
                        : ref.getClass().getName()) + ", provider " + (prov == null ? null : prov.getClass().getName())
                        + ", jar " + (j == null ? null : j.getClass().getName()) + ", contents " + (contents == null ? null
                        : contents.getClass().getName()) + ", fs " + (fs == null ? null : fs.getClass().getName())
                        + ", bases " + bases + ", filter " + filter + ")");
            }
        }
        return null;
    }

    /**
     * R4 fix 3: null when the module's manifest is the plain JDK object SJH reads the package attributes from (or there
     * is none); otherwise why the module is left to the game.
     */
    static String manifestShape(Object man) {
        if (man == null) {
            return null;
        }
        if (man.getClass() != Manifest.class) {
            return "manifest class " + man.getClass().getName();
        }
        Manifest m = (Manifest) man;
        Attributes main = m.getMainAttributes();
        if (main == null || main.getClass() != Attributes.class) {
            return "main attributes class " + (main == null ? "null" : main.getClass().getName());
        }
        Map<String, Attributes> entries = m.getEntries();
        if (entries.getClass() != HashMap.class) {
            return "manifest entries map " + entries.getClass().getName();
        }
        for (Object a : entries.values()) {
            if (a == null || a.getClass() != Attributes.class) {
                return "entry attributes class " + (a == null ? "null" : a.getClass().getName());
            }
        }
        return null;
    }

    /** The fingerprint's jars: every module's base paths that are regular files on the default file system, sorted. */
    static List<Path> jarPaths(MlPath ml) throws Throwable {
        ClassLoader sjh = ml.mclClass.getClassLoader();
        MethodHandle jarOfProvider = getter(ml, Handles.type(JMDP, sjh), "jar", JAR);
        MethodHandle contentsOf = getter(ml, Handles.type(JAR, sjh), "contents", JCI);
        MethodHandle fsOf = getter(ml, Handles.type(JCI, sjh), "filesystem", UFS);
        MethodHandle basesOf = getter(ml, Handles.type(UFS, sjh), "basepaths", "java.util.List");
        TreeSet<String> sorted = new TreeSet<String>();
        for (MlPath.Mod mod : ml.mods.values()) {
            Object j = (Object) jarOfProvider.invokeExact(mod.provider);
            Object fs = (Object) fsOf.invokeExact((Object) contentsOf.invokeExact(j));
            for (Object b : (List<?>) (Object) basesOf.invokeExact(fs)) {
                Path p = (Path) b;
                if (p.getFileSystem() == FileSystems.getDefault()) {
                    sorted.add(p.toAbsolutePath().toString());
                }
            }
        }
        List<Path> out = new ArrayList<Path>();
        for (String s : sorted) {
            out.add(Paths.get(s));
        }
        return Collections.unmodifiableList(out);
    }

    // ------------------------------------------------------------------ U2, U3, U6

    static Refusal setUp(MlPath ml, Adapter.SetUp s, String[] eval, int listSize) throws Throwable {
        ClassLoader game = ml.game;
        if (!game.isRegisteredAsParallelCapable()) {
            return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's class loader", "C3: not parallel-capable");
        }
        if (Boolean.getBoolean("securejarhandler.debugVerifier")) {
            return Refusal.of(Refusal.Kind.DIAGNOSTIC, "securejarhandler.debugVerifier", "C21");
        }
        Refusal r = c25(ml);
        if (r != null) {
            return r;
        }
        r = c26(ml);
        if (r != null) {
            return r;
        }
        // R4 finding 12.2: the static handles below must not initialise ProtectionDomainHelper on P. The game defined
        // Main through readerToClass, which ran tryDefinePackage for Main's package: SJH's helper is initialised.
        String mainPkg = PackageStep.packageOf(s.main.getName());
        if (s.main.getClassLoader() != game || mainPkg == null || game.getDefinedPackage(mainPkg) == null) {
            return MlPath.shape("U3: the game loader has not defined Main through SJH yet");
        }
        ClassLoader sjh = ml.mclClass.getClassLoader();
        Class<?> pdh = Handles.type(MlPath.PDH, sjh);
        MethodHandle tdp = ml.impl.findStatic(pdh, "tryDefinePackage", MethodType.methodType(Package.class, ClassLoader.class,
                String.class, Manifest.class, Function.class, Function.class)).asType(MethodType.genericMethodType(5));
        MethodHandle tspm = ml.impl.findStatic(pdh, "trySetPackageModule", MethodType.methodType(void.class, Package.class,
                Module.class)).asType(MethodType.methodType(void.class, Object.class, Object.class));
        MethodHandle defPkg = ml.impl.findSpecial(ml.mclClass, "definePackage", MethodType.methodType(Package.class,
                String[].class), ml.mclClass).asType(MethodType.genericMethodType(2));
        ml.pkg = new PackageStep(tdp, tspm);
        ml.defFn = new PackageStep.DefFn(defPkg, game);
        ml.probeLoader = (ClassLoader) ml.impl.findConstructor(ml.mclClass, MethodType.methodType(void.class, String.class,
                Configuration.class, List.class)).invoke("FastBoot prefetch probe", Configuration.empty(),
                Collections.emptyList());
        ml.probeDefFn = new PackageStep.DefFn(defPkg, ml.probeLoader);
        r = asm(ml);
        if (r != null) {
            return r;
        }
        r = plugins(ml, eval, listSize);
        if (r != null) {
            return r;
        }
        witnesses(ml, eval);
        return null;
    }

    /** C25 (R4 fix 3): the exact audited loader classes, no override of the package methods SJH's step calls. */
    static Refusal c25(MlPath ml) throws Throwable {
        if (ml.tclClass != Handles.type(MlPath.LOADER, ml.bootLoader)) {
            return Refusal.of(Refusal.Kind.COMPONENT, "a modified NeoForge class loader", "C25: TCL class identity");
        }
        if (ml.tclClass.getSuperclass() != ml.mclClass || ml.mclClass.getSuperclass() != ClassLoader.class) {
            return Refusal.of(Refusal.Kind.COMPONENT, "a modified NeoForge class loader", "C25: hierarchy");
        }
        for (Class<?> k = ml.tclClass; k != ClassLoader.class; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (!m.getName().equals("definePackage")) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                boolean eight = p.length == 8 && p[7] == URL.class;
                boolean array = p.length == 1 && p[0] == String[].class;
                if (eight || array && k != ml.mclClass || !eight && !array) {
                    return Refusal.of(Refusal.Kind.COMPONENT, "a modified NeoForge class loader", "C25: " + k.getName()
                            + " declares " + m);
                }
            }
        }
        Class<?> pdh = Handles.type(MlPath.PDH, ml.mclClass.getClassLoader());
        Path a = jarOf(pdh);
        if (a == null || !a.equals(jarOf(ml.mclClass))) {
            return Refusal.of(Refusal.Kind.COMPONENT, "a modified SecureJarHandler", "C25: ProtectionDomainHelper's jar " + a);
        }
        return null;
    }

    /** C26: the providers whose {@code getScheme()} runs on P (inside {@code Paths.get(URI)}) are all audited. */
    static Refusal c26(MlPath ml) throws Throwable {
        Class<?> union = Handles.type(UFSP, ml.mclClass.getClassLoader());
        Path jarJarJar = null;
        for (FileSystemProvider p : FileSystemProvider.installedProviders()) {
            Class<?> c = p.getClass();
            Module m = c.getModule();
            boolean jdk = m.isNamed() && m.getLayer() == ModuleLayer.boot()
                    && (m.getName().equals("java.base") || m.getName().equals("jdk.zipfs"));
            boolean jarJar = false;
            if (c.getName().equals(JARJAR[0]) || c.getName().equals(JARJAR[1])) {
                // both from the one JarJarFileSystems jar whose build the allow-list pins (component jarjar-fs)
                Path j = jarOf(c);
                if (jarJarJar == null) {
                    jarJarJar = j;
                }
                jarJar = j != null && j.equals(jarJarJar);
            }
            if (!jdk && c != union && !jarJar) {
                return Refusal.of(Refusal.Kind.COMPONENT, c.getName(), "C26: file-system provider " + c.getName()
                        + " (" + p.getScheme() + ")");
            }
        }
        return null;
    }

    /** Ad9′'s ASM parse: handles from the ASM ModLauncher's ClassTransformer links against; its classes initialised. */
    static Refusal asm(MlPath ml) throws Throwable {
        ClassLoader l = ml.classTransformer.getClass().getClassLoader();
        Class<?> cr = Handles.type("org.objectweb.asm.ClassReader", l);
        Class<?> cv = Handles.type("org.objectweb.asm.ClassVisitor", l);
        Class<?> cn = Handles.type("org.objectweb.asm.tree.ClassNode", l);
        MethodHandle newReader = ml.impl.findConstructor(cr, MethodType.methodType(void.class, byte[].class))
                .asType(MethodType.methodType(Object.class, byte[].class));
        MethodHandle newNode = ml.impl.findConstructor(cn, MethodType.methodType(void.class, int.class))
                .asType(MethodType.methodType(Object.class, int.class));
        MethodHandle accept = ml.impl.findVirtual(cr, "accept", MethodType.methodType(void.class, cv, int.class))
                .asType(MethodType.methodType(void.class, Object.class, Object.class, int.class));
        List<String> names = new ArrayList<String>();
        if (!classesIn(jarOf(cr), "org/objectweb/asm/", names) || !classesIn(jarOf(cn), "org/objectweb/asm/tree/", names)) {
            return Refusal.of(Refusal.Kind.LAYOUT, "ASM is not loaded from a jar", "U4: ASM classes not listable");
        }
        Refusal r = Closure.initialiseClasses(l, names);
        if (r != null) {
            return r;
        }
        ml.ad9 = new Ad9Prime(newReader, newNode, accept);
        return null;
    }

    /** The classes directly in package {@code dir} of a jar (no subpackages, no module-info). */
    static boolean classesIn(Path jar, String dir, List<String> out) {
        return Closure.classesIn(jar, dir, out);
    }

    /** C5, C6, C19, C24 and the Ad6 snapshots. */
    static Refusal plugins(MlPath ml, String[] eval, int listSize) throws Throwable {
        Map<String, Object> extras = new LinkedHashMap<String, Object>();
        StringBuilder summary = new StringBuilder();
        MlPins pins = null;
        Class<?> enumOwner = null;
        for (Map.Entry<?, ?> e : ml.plugins.entrySet()) {
            String name = String.valueOf(e.getKey());
            Object p = e.getValue();
            String expected = null;
            for (String[] a : AUDITED) {
                if (a[0].equals(name)) {
                    expected = a[1];
                }
            }
            if (expected == null) {
                extras.put(name, p);
                continue;
            }
            ClassLoader l = p.getClass().getClassLoader();
            boolean ok = exactly(p, expected, l) || name.equals("mixin") && exactly(p, MIXIN_PLUGIN, l);
            if (ok && name.equals("runtime_enum_extender")) {
                enumOwner = p.getClass();
            }
            if (!ok && name.equals("runtime_enum_extender")) {
                // P3b: a hand-audited replacement (Sinytra Connector's LenientRuntimeEnumExtender), exact builds pinned
                pins = pins == null ? MlPins.load() : pins;
                MlPins.Plugin pin = pins.plugin(name, p.getClass().getName());
                Class<?> sup = p.getClass().getSuperclass();
                Object dist = ml.plugins.get("runtimedistcleaner");
                if (pin != null && pin.model.equals("enum-extender") && sup != null && sup.getName().equals(ENUM_EXTENDER)
                        && dist != null && sup.getClassLoader() == dist.getClass().getClassLoader()
                        && jarOf(sup) != null && jarOf(sup).equals(jarOf(dist.getClass()))) {
                    String label = pins.verify(pin.id, p.getClass(), ml.stateDir);
                    if (label == null) {
                        return Refusal.of(Refusal.Kind.UNKNOWN_BUILD, MlPins.display(pin.id), "C6: " + name + " is "
                                + p.getClass().getName() + " from " + jarOf(p.getClass()) + ", not a pinned build (ml-pins.txt)");
                    }
                    enumOwner = sup;
                    summary.append(summary.length() == 0 ? "" : ", ").append(name).append('=').append(pin.id).append(' ')
                            .append(label);
                    continue;
                }
            }
            if (!ok) {
                return Refusal.of(Refusal.Kind.COMPONENT, "launch plugin " + name, "C6: " + name + " is " + p.getClass().getName());
            }
            summary.append(summary.length() == 0 ? "" : ", ").append(name);
        }
        for (String[] a : AUDITED) {
            if (!ml.plugins.containsKey(a[0]) && !a[0].equals("slf4jfixer")) {
                return Refusal.of(Refusal.Kind.COMPONENT, "launch plugin " + a[0], "C6: " + a[0] + " missing");
            }
        }
        ml.pluginsSize = ml.plugins.size();
        ml.needsSize = ml.needsSet.size();
        Set<String> needs = new HashSet<String>();
        for (Object o : ml.needsSet) {
            needs.add(String.valueOf(o).replace('/', '.'));
        }
        ml.transformTargets = needs;
        // AT (Ad6, R-row: identity and size of the engine's target set)
        Object at = ml.plugins.get("accesstransformer");
        Class<?> engineApi = Handles.type("net.neoforged.accesstransformer.api.AccessTransformerEngine", at.getClass().getClassLoader());
        if (ml.atEngine == null || !engineApi.isInstance(ml.atEngine)) {
            return MlPath.shape("C19: AT engine");
        }
        ml.atTargetsOf = ml.impl.findVirtual(engineApi, "getTargets", MethodType.methodType(Set.class))
                .asType(MethodType.methodType(Object.class, Object.class));
        ml.atSet = (Object) ml.atTargetsOf.invokeExact(ml.atEngine);
        ml.atSize = ((Set<?>) ml.atSet).size();
        Class<?> type = Handles.type("org.objectweb.asm.Type", ml.atEngine.getClass().getClassLoader());
        MethodHandle className = ml.impl.findVirtual(type, "getClassName", MethodType.methodType(String.class));
        Set<String> ats = new HashSet<String>();
        for (Object t : (Collection<?>) ml.atSet) {
            ats.add((String) className.invoke(t));
        }
        ml.atTargets = ats;
        // enum prototypes (static, not final: an identity R-row, R3 #10.4)
        // NeoForge's own class, or the audited NeoForge superclass of a pinned replacement (P3b): its static map
        ml.enumMapOf = staticGetter(ml, enumOwner, "prototypes", "java.util.Map");
        ml.enumMap = (Object) ml.enumMapOf.invokeExact();
        Set<String> protos = new HashSet<String>();
        for (Object k : ((Map<?, ?>) ml.enumMap).keySet()) {
            protos.add(String.valueOf(k).replace('/', '.'));
        }
        ml.enumPrototypes = protos;
        // the dist cleaner runs on the client (Ad9′ assumes dist CLIENT, or none)
        ml.distCleaner = ml.plugins.get("runtimedistcleaner");
        ml.distOf = getter(ml, ml.distCleaner.getClass(), "dist", "java.lang.String");
        ml.dist = (Object) ml.distOf.invokeExact(ml.distCleaner);
        if (ml.dist != null && !"CLIENT".equals(ml.dist)) {
            return Refusal.of(Refusal.Kind.COMPONENT, "dist " + ml.dist, "Ad9′: runtimedistcleaner dist " + ml.dist);
        }
        Refusal r = mixin(ml);
        if (r != null) {
            return r;
        }
        // C6 (P3b): pinned third-party extra plugins with a hand-proved selection (Connector's connector_pre_launch)
        List<String> prefixes = new ArrayList<String>();
        for (java.util.Iterator<Map.Entry<String, Object>> it = extras.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Object> e = it.next();
            pins = pins == null ? MlPins.load() : pins;
            MlPins.Plugin pin = pins.plugin(e.getKey(), e.getValue().getClass().getName());
            if (pin == null || !pin.model.equals("prefix") || pin.arg == null) {
                continue;
            }
            String label = pins.verify(pin.id, e.getValue().getClass(), ml.stateDir);
            if (label == null) {
                return Refusal.of(Refusal.Kind.UNKNOWN_BUILD, MlPins.display(pin.id), "C6: " + e.getKey() + " is "
                        + e.getValue().getClass().getName() + " from " + jarOf(e.getValue().getClass()) + ", not a pinned build");
            }
            prefixes.add(pin.arg);
            summary.append(summary.length() == 0 ? "" : ", ").append(e.getKey()).append('=').append(pin.id).append(' ')
                    .append(label);
            it.remove();
        }
        // C6/C24: extra boot-layer launch plugins (none in the top 600 NeoForge 1.21.x mods)
        ExtraPlugins.Result x = ExtraPlugins.classify(extras, eval, listSize, ml.impl, ml);
        if (x.refusal != null) {
            return x.refusal;
        }
        ml.excludedPrefixes = prefixes.toArray(new String[0]);
        int selected = x.excluded.size();
        for (int i = 0; i < listSize && !prefixes.isEmpty(); i++) {
            for (String px : prefixes) {
                if (eval[i].startsWith(px) && !x.excluded.contains(eval[i])) {
                    selected++;
                    break;
                }
            }
        }
        if (listSize > 0 && selected * 2 > listSize) {
            return Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, "several mods", "C24: launch plugins select " + selected
                    + " of " + listSize + " list entries (more than half)");
        }
        ml.excluded = x.excluded;
        ml.rows = x.rows.toArray(new TierV.Row[0]);
        ml.pluginSummary = summary.toString() + (x.summary.length() == 0 ? "" : ", " + x.summary);
        return null;
    }

    /** C5 (R3 #10.4): the genuine Mixin plugin, its processors exactly [handler, tracker], the tracker's two sets. */
    static Refusal mixin(MlPath ml) throws Throwable {
        Object p = ml.mixinPlugin;
        ClassLoader l = p.getClass().getClassLoader();
        Class<?> legacy = Handles.type(MIXIN_LEGACY, l);
        if (jarOf(legacy) == null || !jarOf(legacy).equals(jarOf(Handles.type(
                "org.spongepowered.asm.mixin.transformer.MixinProcessor", l)))) {
            return Refusal.of(Refusal.Kind.MIXIN, "Mixin's launch plugin is not Mixin's own", "C5: plugin jar");
        }
        Object list = read(ml, p, legacy, "processors", "java.util.List");
        if (list == null || list.getClass() != ArrayList.class) {
            return Refusal.of(Refusal.Kind.MIXIN, "Mixin's processors", "C5: processors " + list);
        }
        List<?> procs = (List<?>) list;
        Object handler;
        Object tracker;
        synchronized (procs) {
            if (procs.size() != 2) {
                return Refusal.of(Refusal.Kind.MIXIN, "Mixin's processors", "C5: " + procs.size() + " processors");
            }
            handler = procs.get(0);
            tracker = procs.get(1);
        }
        if (!exactly(handler, MIXIN_HANDLER, l) || !exactly(tracker, MIXIN_TRACKER, l)) {
            return Refusal.of(Refusal.Kind.MIXIN, "Mixin's processors", "C5: [" + handler + ", " + tracker + "]");
        }
        ml.mixinProcessors = procs;
        ml.mixinProcessorsSize = 2;
        ml.mixinHandler = handler;
        ml.handlerTransformerOf = getter(ml, handler.getClass(), "transformer",
                "org.spongepowered.asm.mixin.transformer.IMixinTransformer");
        ml.mixinTransformer = (Object) ml.handlerTransformerOf.invokeExact(handler);
        if (ml.mixinTransformer == null) {
            return Refusal.of(Refusal.Kind.MIXIN, "no Mixin transformer yet", "C5: handler.transformer null");
        }
        @SuppressWarnings("unchecked")
        Set<String> inv = (Set<String>) read(ml, tracker, tracker.getClass(), "invalidClasses", "java.util.Set");
        @SuppressWarnings("unchecked")
        Set<String> loaded = (Set<String>) read(ml, tracker, tracker.getClass(), "loadedClasses", "java.util.Set");
        if (inv == null || inv.getClass() != HashSet.class || loaded == null || loaded.getClass() != HashSet.class) {
            return Refusal.of(Refusal.Kind.MIXIN, "Mixin's class tracker", "C5: tracker sets");
        }
        ml.invalidClasses = inv;
        ml.loadedClasses = loaded;
        synchronized (inv) {
            ml.invalidSize = inv.size();
        }
        return null;
    }

    /** Ad10′ witness candidates per module: list entries of the module (first 64), and FastBoot's own classes. */
    static void witnesses(MlPath ml, String[] eval) {
        Map<String, List<String>> cand = new HashMap<String, List<String>>();
        List<String> all = new ArrayList<String>();
        Collections.addAll(all, MlPath.OWN_WITNESSES);
        Collections.addAll(all, eval);
        for (String n : all) {
            String p = PackageStep.packageOf(n);
            Object m = p == null ? null : ml.packageLookup.get(p);
            if (m == null) {
                continue;
            }
            String mod = moduleName(m);
            List<String> c = cand.get(mod);
            if (c == null) {
                c = new ArrayList<String>();
                cand.put(mod, c);
            }
            if (c.size() < WITNESS_CANDIDATES) {
                c.add(n);
            }
        }
        for (Map.Entry<String, List<String>> e : cand.entrySet()) {
            MlPath.Mod mod = ml.mods.get(e.getKey());
            if (mod != null) {
                mod.candidates = e.getValue().toArray(new String[0]);
            }
        }
    }
}
