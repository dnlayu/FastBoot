// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import net.dnlayu.fastboot.prefetch.core.Handles;
import net.dnlayu.fastboot.prefetch.core.MixinReplica;
import net.dnlayu.fastboot.prefetch.core.Pins;
import net.dnlayu.fastboot.prefetch.core.Refusal;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * U6 on CP (design §6.2, §6.4, §4): every {@code sortedProcessors} entry is classified into exactly one tier, and the
 * frozen state P's admission reads is snapshotted.
 * <ul>
 *   <li><b>B</b>: FML's built-ins, by exact class name and FML's own loader (the FML jar is allow-listed by hash, C1):
 *       the access-transformer service (C20: the audited engine, or FastBoot's own memoizing proxy over it), the enum
 *       extender (its prototypes), the simple-processors group, the Mixin processors (C5) and the computing-frames
 *       marker. The dev-only dist cleaner refuses.</li>
 *   <li><b>S</b>: FML's sealed simple-processor family by {@code Class} identity; the memo read from FML's DECLARED
 *       field (never a field the runtime class declares, R6); a null memo refuses. NeoForge's own coremods are tier S
 *       and must be an audited nested jar whose memoized union equals its census (C18).</li>
 *   <li><b>A</b>: an exact-build pin (JustEnoughCharacters, {@link TierA}).</li>
 *   <li><b>V</b>: the strict verifier ({@link TierV}).</li>
 * </ul>
 * Rule N (C27) for every non-built-in processor (tiers S, A, V), except NeoForge's own pinned coremods, whose audited
 * {@code name()} builds a constant name from final String fields. Then every tier-V/A processor is evaluated through
 * the SPI call for every list entry (C24), and FML's counters are set up for P ({@link FmlCounters}).
 */
final class Tiers {
    static final String SPI = "net.neoforged.neoforgespi.transformation.ClassProcessor";
    static final String CTX = "net.neoforged.neoforgespi.transformation.ClassProcessor$SelectionContext";
    static final String PNAME = "net.neoforged.neoforgespi.transformation.ProcessorName";
    static final String IDS = "net.neoforged.neoforgespi.transformation.ClassProcessorIds";
    static final String SIMPLE_CLASS = "net.neoforged.neoforgespi.transformation.SimpleClassProcessor";
    static final String SIMPLE_METHOD = "net.neoforged.neoforgespi.transformation.SimpleMethodProcessor";
    static final String SIMPLE_FIELD = "net.neoforged.neoforgespi.transformation.SimpleFieldProcessor";
    static final String STATS = "net.neoforged.fml.classloading.transformation.ClassTransformStatistics";
    static final String AT_SERVICE = "net.neoforged.fml.common.asm.AccessTransformerService";
    static final String ENUM_EXTENDER = "net.neoforged.fml.common.asm.enumextension.RuntimeEnumExtender";
    static final String SIMPLE_GROUP = "net.neoforged.fml.common.asm.SimpleProcessorsGroup";
    static final String MIXIN = "net.neoforged.fml.loading.mixin.FMLMixinClassProcessor";
    static final String MIXIN_GEN = "net.neoforged.fml.loading.mixin.FMLMixinGeneratingClassProcessor";
    static final String FRAMES_MARKER = "net.neoforged.fml.classloading.transformation.ClassProcessorSet$Builder$1";
    static final String DIST_CLEANER = "net.neoforged.fml.loading.NeoForgeDevDistCleaner";
    static final String ENGINE_IMPL = "net.neoforged.accesstransformer.AccessTransformerEngineImpl";
    static final String AT_LIST = "net.neoforged.accesstransformer.AccessTransformerList";
    static final String AT_FILES = "net.neoforged.accesstransformer.parser.AccessTransformerFiles";
    static final String AT_CACHE = "net.dnlayu.fastboot.neoforge.AtTargetsCache$Cache";
    static final String SYNTHETIC_REGISTRY = "org.spongepowered.asm.mixin.transformer.SyntheticClassRegistry";
    static final String FML_LOADER = "net.neoforged.fml.loading.FMLLoader";
    static final String GUARDIAN = "net.neoforged.fml.loading.ClassLoadingGuardian";
    static final String NF_COREMODS = "neoforge-coremods";
    static final String NF_COREMODS_PACKAGE = "net.neoforged.neoforge.coremods.";

    private Tiers() {
    }

    /** U1 (bind): the processors whose objects the component check and the Mixin snapshot need. */
    static Refusal bindProcessors(CpPath cp) throws Throwable {
        MethodHandles.Lookup impl = cp.impl;
        for (Object p : (List<?>) cp.sortedProcessors) {
            Class<?> c = p.getClass();
            if (c.getClassLoader() != cp.fmlLoader) {
                continue;
            }
            if (c.getName().equals(MIXIN)) {
                if (cp.mixinProcessor != null) {
                    return Refusal.of(Refusal.Kind.MIXIN, "two FML Mixin processors", "C5: duplicate " + MIXIN);
                }
                cp.mixinProcessor = p;
                cp.mixinTransformer = read(impl, p, "transformer");
            } else if (c.getName().equals(AT_SERVICE)) {
                cp.atServiceProcessor = p;
                Object engine = read(impl, p, "engine");
                cp.atEngine = engine;
                Object underlying = engine;
                if (engine != null && Proxy.isProxyClass(engine.getClass())) {
                    Object h = Proxy.getInvocationHandler(engine);
                    // C20: FastBoot's own AT target cache (the groundwork), by name and FastBoot's own loader
                    if (h == null || !h.getClass().getName().equals(AT_CACHE)
                            || h.getClass().getClassLoader() != CpPath.class.getClassLoader()) {
                        return Refusal.of(Refusal.Kind.COMPONENT, "a replaced access-transformer engine",
                                "C20: engine proxy handler " + (h == null ? "null" : h.getClass().getName()));
                    }
                    underlying = read(impl, h, "engine");
                    Object files = read(impl, h, "files");
                    cp.atFiles = files;
                }
                if (underlying == null || !underlying.getClass().getName().equals(ENGINE_IMPL)) {
                    return Refusal.of(Refusal.Kind.COMPONENT, "a replaced access-transformer engine",
                            "C20: engine is " + (underlying == null ? "null" : underlying.getClass().getName()));
                }
                cp.atEngineImpl = underlying;
                Object list = read(impl, underlying, "masterList");
                if (list == null || !list.getClass().getName().equals(AT_LIST)) {
                    return CpPath.shape("AT masterList " + list);
                }
                Object files = read(impl, list, "atFiles");
                if (files == null || !files.getClass().getName().equals(AT_FILES)
                        || cp.atFiles != null && cp.atFiles != files) {
                    return CpPath.shape("AT atFiles " + files);
                }
                cp.atFiles = files;
            }
        }
        if (cp.mixinTransformer == null) {
            return Refusal.of(Refusal.Kind.MIXIN, "no FML Mixin processor", "C5: " + MIXIN + " not in sortedProcessors");
        }
        if (cp.atEngineImpl == null) {
            return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's access transformers", "C20: no " + AT_SERVICE);
        }
        return null;
    }

    /** U6. {@code eval} = the list entries plus FastBoot's probe classes; {@code listSize} = the list's own length. */
    static Refusal setUp(CpPath cp, String[] eval, int listSize) throws Throwable {
        MethodHandles.Lookup impl = cp.impl;
        ClassLoader fml = cp.fmlLoader;
        Class<?> spi = Handles.type(SPI, fml);
        Class<?> pname = Handles.type(PNAME, fml);
        Class<?> simpleClass = Handles.type(SIMPLE_CLASS, fml);
        Class<?> simpleMethod = Handles.type(SIMPLE_METHOD, fml);
        Class<?> simpleField = Handles.type(SIMPLE_FIELD, fml);
        Object frames = impl.findStaticGetter(Handles.type(IDS, fml), "COMPUTING_FRAMES", pname).invoke();
        if (frames == null || frames.getClass() != pname) {
            return CpPath.shape("COMPUTING_FRAMES");
        }
        // ---- C8: FML's class-loading guardian, if installed, lets the game loader through
        Refusal r = guardian(cp, impl);
        if (r != null) {
            return r;
        }
        // ---- statistics (U3 handles): exact classes
        Class<?> stats = Handles.type(STATS, fml);
        Object potential = impl.findStaticGetter(stats, "POTENTIAL_BY_PROCESSOR", Map.class).invoke();
        Object loaded = impl.findStaticGetter(stats, "LOADED_CLASS_COUNT", AtomicInteger.class).invoke();
        if (potential == null || potential.getClass() != ConcurrentHashMap.class || loaded == null
                || loaded.getClass() != AtomicInteger.class) {
            return CpPath.shape("ClassTransformStatistics counters");
        }
        Class<?> psClass = cp.processorSet.getClass();
        // FML 10/11: Map; FML 12: SequencedMap (both an unmodifiable view over FML's LinkedHashMap)
        java.lang.reflect.Field pf = Handles.field(psClass, "processors");
        if (!Map.class.isAssignableFrom(pf.getType())) {
            return CpPath.shape("ClassProcessorSet.processors is " + pf.getType().getName());
        }
        Map<?, ?> byName = (Map<?, ?>) impl.unreflectGetter(pf).invoke(cp.processorSet);
        Set<?> generated = (Set<?>) impl.findGetter(psClass, "generatedPackages", Set.class).invoke(cp.processorSet);
        List<?> sorted = (List<?>) cp.sortedProcessors;
        if (byName.size() != sorted.size()) {
            return CpPath.shape("processors map and sortedProcessors differ in size");
        }
        Set<String> gen = new HashSet<String>();
        for (Object g : generated) {
            gen.add((String) g);
        }
        // ---- classify
        List<Object> names = new ArrayList<Object>();
        List<Object> sProcs = new ArrayList<Object>();
        List<MethodHandle> sGetters = new ArrayList<MethodHandle>();
        List<Object> sMemos = new ArrayList<Object>();
        Set<String> sUnion = new HashSet<String>();
        List<Object> vaProcs = new ArrayList<Object>();
        List<TierV.Row> rows = new ArrayList<TierV.Row>();
        List<Object> aSets = new ArrayList<Object>();
        List<Object> nfCoremods = new ArrayList<Object>();
        Set<String> nfUnion = new HashSet<String>();
        Pins pins = Pins.load();
        StringBuilder summary = new StringBuilder();
        MethodHandle scGetter = impl.findGetter(simpleClass, "targets", AtomicReference.class)
                .asType(MethodType.methodType(Object.class, Object.class));
        MethodHandle smGetter = impl.findGetter(simpleMethod, "targetsByClass", AtomicReference.class)
                .asType(MethodType.methodType(Object.class, Object.class));
        MethodHandle sfGetter = impl.findGetter(simpleField, "targetsByClass", AtomicReference.class)
                .asType(MethodType.methodType(Object.class, Object.class));
        for (Object p : sorted) {
            Class<?> c = p.getClass();
            String cn = c.getName();
            // FML's own key for this processor (the very ProcessorName object FML counts under)
            Object key = null;
            for (Map.Entry<?, ?> e : byName.entrySet()) {
                if (e.getValue() == p) {
                    key = e.getKey();
                }
            }
            if (key == null || key.getClass() != pname) {
                return CpPath.shape("no ProcessorName key for " + cn);
            }
            if (!key.equals(frames)) {
                names.add(key);
            }
            String tier;
            if (c.getClassLoader() == fml && builtIn(cn)) {
                if (cn.equals(DIST_CLEANER)) {
                    return Refusal.of(Refusal.Kind.LAYOUT, "a development environment", "C6: " + DIST_CLEANER);
                }
                tier = "B";
            } else if (simpleClass.isInstance(p) || simpleMethod.isInstance(p) || simpleField.isInstance(p)) {
                MethodHandle g = simpleClass.isInstance(p) ? scGetter : simpleMethod.isInstance(p) ? smGetter : sfGetter;
                Object memo = ((AtomicReference<?>) (Object) g.invokeExact(p)).get();
                if (memo == null) {
                    return Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, jarName(c), "C6 tier S: memo of " + cn + " not computed");
                }
                Collection<?> targets = memo instanceof Map ? ((Map<?, ?>) memo).keySet() : (Collection<?>) memo;
                for (Object t : targets) {
                    sUnion.add((String) t);
                }
                sProcs.add(p);
                sGetters.add(g);
                sMemos.add(memo);
                if (cn.startsWith(NF_COREMODS_PACKAGE)) {
                    nfCoremods.add(p);
                    for (Object t : targets) {
                        nfUnion.add((String) t);
                    }
                }
                tier = "S";
            } else if (cn.equals(pins.coremodClass(TierA.JECH))) {
                try {
                    String set = TierA.checkJech(p, pins, cp);
                    Object t = TierA.read(cp, p, "targets");
                    aSets.add(t);
                    rows.add(instanceRow(impl, p, "targets"));
                    tier = "A:" + set;
                } catch (TierV.Reject e) {
                    return Refusal.of(Refusal.Kind.UNKNOWN_BUILD, "JustEnoughCharacters", "C6 tier A: " + e.getMessage());
                }
                vaProcs.add(p);
            } else {
                TierV.Result v = TierV.verify(p, TierV.CP, cp);
                if (v.refusal != null) {
                    return Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, jarName(c), "C6 tier V: " + cn + ": " + v.refusal);
                }
                rows.addAll(v.rows);
                vaProcs.add(p);
                tier = "V";
            }
            // C27: rule N for every processor that is not FML's own or NeoForge's own pinned coremods (C18 below)
            if (!tier.equals("B") && !cn.startsWith(NF_COREMODS_PACKAGE)) {
                String n = TierV.ruleN(p, pname, cp);
                if (n != null) {
                    return Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, jarName(c), "C27 rule N: " + cn + ": " + n);
                }
            }
            summary.append(summary.length() == 0 ? "" : ", ").append(key).append('=').append(tier);
        }
        // ---- C18: NeoForge's own coremods: an audited nested jar, its memoized union = its census
        r = neoForgeCoremods(cp, pins, nfCoremods, nfUnion);
        if (r != null) {
            return r;
        }
        // ---- C20 / AT snapshot (§6.4): the underlying engine's targets, cross-checked with the proxy's memo
        r = accessTransformers(cp, impl);
        if (r != null) {
            return r;
        }
        // ---- enum prototypes (static, not final: an R-row)
        Class<?> enumClass = Handles.type(ENUM_EXTENDER, fml);
        cp.enumMapOf = impl.findStaticGetter(enumClass, "prototypes", Map.class).asType(MethodType.methodType(Object.class));
        cp.enumMap = (Object) cp.enumMapOf.invokeExact();
        Set<String> protos = new HashSet<String>();
        for (Object k : ((Map<?, ?>) cp.enumMap).keySet()) {
            protos.add(((String) k).replace('/', '.'));
        }
        // ---- C5: the Mixin processor's tracker and synthetic registry
        Object tracker = read(impl, cp.mixinProcessor, "classTracker");
        Object invalid = read(impl, tracker, "invalidClasses");
        if (!(invalid instanceof Set) || !invalid.getClass().getName().equals("java.util.Collections$SetFromMap")) {
            return CpPath.shape("FMLClassTracker.invalidClasses " + invalid);
        }
        Object registry = read(impl, cp.mixinProcessor, "registry");
        if (registry != null) {
            if (!registry.getClass().getName().equals(SYNTHETIC_REGISTRY)) {
                return Refusal.of(Refusal.Kind.MIXIN, "an unknown Mixin synthetic-class registry", "C5: " + registry.getClass());
            }
            Map<?, ?> classes = (Map<?, ?>) read(impl, registry, "classes");
            for (Object k : classes.keySet()) {
                String n = String.valueOf(k).replace('/', '.');
                if (!MixinReplica.isSynthetic(n)) {
                    return Refusal.of(Refusal.Kind.MIXIN, "a Mixin synthetic class outside the synthetic package", "C5: " + n);
                }
            }
        }
        // ---- C24: evaluate every tier-V/A processor through the SPI call for every list entry (and the probe)
        Set<String> excluded = new HashSet<String>();
        if (!vaProcs.isEmpty()) {
            Class<?> ctx = Handles.type(CTX, spi.getClassLoader());
            Class<?> type = ctx.getRecordComponents()[0].getType();
            MethodHandle typeOf = impl.findStatic(type, "getObjectType", MethodType.methodType(type, String.class));
            MethodHandle ctxNew = impl.findConstructor(ctx, MethodType.methodType(void.class, type, boolean.class));
            MethodHandle handles = impl.findVirtual(spi, "handlesClass", MethodType.methodType(boolean.class, ctx));
            for (String y : eval) {
                Object c = ctxNew.invoke(typeOf.invoke(y.replace('.', '/')), false);
                for (Object p : vaProcs) {
                    boolean sel;
                    try {
                        sel = (boolean) handles.invoke(p, c);
                    } catch (VirtualMachineError e) {
                        throw e;
                    } catch (Throwable t) {
                        sel = true; // an exception for an entry excludes it (C24)
                    }
                    if (sel) {
                        excluded.add(y);
                    }
                }
            }
            if (excluded.size() * 2 > listSize && listSize > 0) {
                return Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, "several mods", "C24: tier V/A processors select "
                        + excluded.size() + " of " + listSize + " list entries (more than half)");
            }
        }
        // ---- publish (read-only from here on; P starts after U7, a happens-before edge)
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<Object, Integer> pot = (ConcurrentHashMap<Object, Integer>) potential;
        cp.counters = new FmlCounters((AtomicInteger) loaded, pot, names.toArray());
        cp.tierS = sUnion;
        cp.excluded = excluded;
        cp.enumPrototypes = protos;
        cp.generatedPackages = gen;
        cp.invalidClasses = (Set<?>) invalid;
        cp.sProcs = sProcs.toArray();
        cp.sGetters = sGetters.toArray(new MethodHandle[0]);
        cp.sMemos = sMemos.toArray();
        cp.rows = rows.toArray(new TierV.Row[0]);
        cp.aSets = aSets.toArray();
        cp.aSizes = new int[aSets.size()];
        for (int i = 0; i < aSets.size(); i++) {
            cp.aSizes[i] = ((Set<?>) aSets.get(i)).size();
        }
        cp.tiers = summary.toString();
        return null;
    }

    static boolean builtIn(String cn) {
        return cn.equals(AT_SERVICE) || cn.equals(ENUM_EXTENDER) || cn.equals(SIMPLE_GROUP) || cn.equals(MIXIN)
                || cn.equals(MIXIN_GEN) || cn.equals(FRAMES_MARKER) || cn.equals(DIST_CLEANER);
    }

    /** C18 (design §6.2.6): NeoForge's own coremods are an audited nested jar whose memoized union is its census. */
    static Refusal neoForgeCoremods(CpPath cp, Pins pins, List<Object> procs, Set<String> union) throws Throwable {
        if (procs.isEmpty()) {
            return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's coremods", "C18: no NeoForge coremod processor");
        }
        Class<?> first = procs.get(0).getClass();
        for (Object p : procs) {
            if (p.getClass().getClassLoader() != first.getClassLoader()) {
                return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's coremods", "C18: coremods from two loaders");
            }
        }
        Map<String, String> entries = TierA.jarEntries(first, ".json");
        String set = entries == null ? null : pins.matchEntries(NF_COREMODS, entries);
        if (set == null) {
            return Refusal.of(Refusal.Kind.UNKNOWN_BUILD, "NeoForge",
                    "C18: NeoForge's coremods jar is not an audited build" + (entries == null ? " (unreadable)" : ""));
        }
        Set<String> census = pins.targets(NF_COREMODS, set);
        if (census == null || !census.equals(union)) {
            return Refusal.of(Refusal.Kind.UNKNOWN_BUILD, "NeoForge", "C18: memoized targets " + union.size()
                    + " differ from the census of set " + set + " (" + (census == null ? 0 : census.size()) + ")");
        }
        return null;
    }

    /** C20 and the AT snapshot (design §6.4). */
    static Refusal accessTransformers(CpPath cp, MethodHandles.Lookup impl) throws Throwable {
        Class<?> engineClass = cp.atEngineImpl.getClass();
        Set<?> targets = (Set<?>) impl.findVirtual(engineClass, "getTargets", MethodType.methodType(Set.class))
                .invoke(cp.atEngineImpl);
        Set<String> names = new HashSet<String>();
        MethodHandle className = null;
        for (Object t : targets) {
            if (className == null) {
                className = impl.findVirtual(t.getClass(), "getClassName", MethodType.methodType(String.class));
            }
            names.add((String) className.invoke(t));
        }
        if (cp.atEngine != cp.atEngineImpl) {
            // FastBoot's memoizing proxy: its getTargets() (the AT engine API) must equal the underlying engine's
            Class<?> api = cp.atEngine.getClass().getInterfaces()[0];
            Set<?> memo = (Set<?>) impl.findVirtual(api, "getTargets", MethodType.methodType(Set.class)).invoke(cp.atEngine);
            if (!memo.equals(targets)) {
                return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's access transformers",
                        "C20: the AT cache's targets differ from the engine's (" + memo.size() + " vs " + targets.size() + ")");
            }
        }
        Class<?> files = cp.atFiles.getClass();
        cp.atFilesTargetsOf = impl.findGetter(files, "targetedClassCache", Set.class)
                .asType(MethodType.methodType(Object.class, Object.class));
        cp.atFilesTargets = (Object) cp.atFilesTargetsOf.invokeExact(cp.atFiles);
        if (!(cp.atFilesTargets instanceof Set)) {
            return CpPath.shape("AccessTransformerFiles.targetedClassCache " + cp.atFilesTargets);
        }
        cp.atFilesSize = ((Set<?>) cp.atFilesTargets).size();
        // FML 10.0.32-12.0.12 select with engine.getTargets().contains(type) (Types made from these names), 12.0.16
        // with engine.containsClassTarget(type), i.e. targetedClassCache.contains(type.getClassName()): one set.
        Set<String> cache = new HashSet<String>();
        for (Object o : (Set<?>) cp.atFilesTargets) {
            cache.add((String) o);
        }
        if (!cache.equals(names)) {
            return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's access transformers",
                    "C20: engine targets and the parsed target names differ (" + names.size() + " vs " + cache.size() + ")");
        }
        cp.atTargets = names;
        return null;
    }

    /** C8: FML's class-loading guardian (only with instrumentation) must let the game loader through. */
    static Refusal guardian(CpPath cp, MethodHandles.Lookup impl) throws Throwable {
        Class<?> loaderClass = Handles.type(FML_LOADER, cp.fmlLoader);
        AtomicReference<?> current = (AtomicReference<?>) impl.findStaticGetter(loaderClass, "current",
                AtomicReference.class).invoke();
        Object loader = current == null ? null : current.get();
        if (loader == null) {
            return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's loader", "C8: FMLLoader.current is null");
        }
        List<?> owned = (List<?>) impl.findGetter(loaderClass, "ownedResources", List.class).invoke(loader);
        for (Object o : owned.toArray()) {
            if (o != null && o.getClass().getName().equals(GUARDIAN)) {
                Object allowed = read(impl, o, "allowedClassLoader");
                Object uninstalled = read(impl, o, "uninstalled");
                if (allowed != cp.game && !Boolean.TRUE.equals(uninstalled)) {
                    return Refusal.of(Refusal.Kind.COMPONENT, "NeoForge's class-loading guardian",
                            "C8: guardian allows " + allowed);
                }
            }
        }
        return null;
    }

    static TierV.Row instanceRow(MethodHandles.Lookup impl, Object p, String field) throws Throwable {
        for (Class<?> k = p.getClass(); k != null; k = k.getSuperclass()) {
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                if (f.getName().equals(field) && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    MethodHandle g = impl.unreflectGetter(f).asType(MethodType.methodType(Object.class, Object.class));
                    return new TierV.Row(g, p, (Object) g.invokeExact(p), false);
                }
            }
        }
        throw new NoSuchFieldException(field);
    }

    /** A declared field (any class in the hierarchy) through the trusted lookup. */
    static Object read(MethodHandles.Lookup impl, Object o, String name) throws Throwable {
        java.lang.reflect.Field f = Handles.field(o.getClass(), name);
        return impl.unreflectGetter(f).invoke(o);
    }

    /** The jar (or module) a processor class comes from, for the one refusal line. */
    static String jarName(Class<?> c) {
        try {
            CodeSource cs = c.getProtectionDomain().getCodeSource();
            URL u = cs == null ? null : cs.getLocation();
            if (u != null) {
                String s = u.getPath();
                if (s.endsWith("/")) {
                    s = s.substring(0, s.length() - 1);
                }
                int slash = s.lastIndexOf('/');
                String n = slash >= 0 ? s.substring(slash + 1) : s;
                if (!n.isEmpty()) {
                    return n;
                }
            }
        } catch (RuntimeException e) {
            // fall through
        }
        return c.getModule().isNamed() ? c.getModule().getName() : c.getName();
    }
}
