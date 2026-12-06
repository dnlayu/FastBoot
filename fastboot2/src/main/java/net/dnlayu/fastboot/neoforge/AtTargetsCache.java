// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.neoforge;

import net.dnlayu.fastboot.FastBoot;
import net.dnlayu.fastboot.FastBootConfig;
import net.dnlayu.fastboot.Reflection;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * NeoForge only: memoizes {@code AccessTransformerEngine.getTargets()} for FML's access-transformer
 * class processor.
 *
 * <p><b>The cost.</b> FML 10-12 (NeoForge 21.10, 21.11, 26.1.2, 26.2, 26.3) ask
 * {@code engine.getTargets().contains(type)} in {@code AccessTransformerService.handlesClass} for
 * every class the game loads, and accesstransformers 11.0.2's {@code AccessTransformerList.getTargets()}
 * builds a new {@code HashSet<Type>} of every AT target on each call. NeoForge 21.1-21.5 ask
 * {@code containsClassTarget} or get a cached set (no cost); NeoForge 21.8 (FML 9, ModLauncher) has the
 * cost but loads the library as a named module whose internals cannot be opened, so it is left alone.
 *
 * <p><b>The cache.</b> {@code AccessTransformerList.getTargets()} is a pure function of one object:
 * {@code AccessTransformerFiles.getTargets()}, a {@code Set<String>} that at-parser replaces with a
 * <em>new</em> set at the end of every successful {@code loadAT} (the only writes to that field are
 * the constructor and {@code loadAT}; {@code loadFromPath} / {@code loadFromResource} call
 * {@code loadAT}) and never changes in place. So the cache keys on that set's identity (and size):
 * whatever loads another AT file, through whichever reference to the engine, changes the key and the
 * next call rebuilds. A hit returns the set the original method built for the same key; a miss calls
 * the original method itself. Nothing is reimplemented, so the answer is the original's.
 *
 * <p><b>Fail closed.</b> It installs only when every precondition holds, and otherwise changes nothing:
 * the option is on; Java 25 or older (the install writes FML's final {@code engine} field, which Java
 * 26+ warns about, JEP 500); FML's class-processor pipeline is found; the engine is accesstransformers'
 * own implementation; and the bytes of {@code AccessTransformerList}, {@code AccessTransformerEngineImpl}
 * and {@code AccessTransformerFiles} are exactly the audited 11.0.2 builds. At install it compares two
 * uncached results and the memoized one; for the first {@link #VERIFY_HITS} hits it also recomputes the
 * uncached set and compares. Any mismatch turns the cache off for good (every call goes to the original).
 *
 * <p><b>Threads.</b> Mod-loading workers call it concurrently. The cache entry is an immutable record
 * published through a volatile field; the cached set is fully built before publication and never
 * written afterwards (it is handed out unmodifiable). A racing miss only rebuilds, like the original.
 *
 * <p><b>The hot path.</b> {@code engine.masterList} and {@code masterList.atFiles} are {@code private final}
 * (checked at install; the classes are the audited builds), so the {@code AccessTransformerFiles} object is
 * resolved once at install. Per call the cache only invokes {@code atFiles.getTargets()} (the key) through an
 * exact-typed method handle, and the original {@code getTargets()} (on a miss or a re-check) the same way: no
 * {@code Field.get} or {@code Method.invoke} per class load (2.0 groundwork review). A mod writing those final
 * fields by reflection after startup is outside what FastBoot supports (the design's residual R3).
 *
 * <p><b>Installed is not active.</b> Reading the field back proves only that the field holds the proxy.
 * Code that already holds the original engine, or a JIT that folded the old value of the final field
 * (seen with the non-default {@code -XX:+TrustFinalNonStaticFields}, review finding 3), keeps calling the
 * original, which is still correct but uncached. So the status counts only calls that really reach the
 * cache after installation: "active" once FML's own calls produce hits, "installed, not observed active"
 * until then. Supported: the default HotSpot settings of the JDK 21/25 builds NeoForge runs on.
 */
public final class AtTargetsCache {
    static final String SERVICE = "net.neoforged.fml.common.asm.AccessTransformerService";
    static final String ENGINE_API = "net.neoforged.accesstransformer.api.AccessTransformerEngine";
    static final String ENGINE_IMPL = "net.neoforged.accesstransformer.AccessTransformerEngineImpl";
    static final String LIST = "net.neoforged.accesstransformer.AccessTransformerList";
    static final String FILES = "net.neoforged.accesstransformer.parser.AccessTransformerFiles";
    static final String CLASS_TRANSFORMER = "net.neoforged.fml.classloading.transformation.ClassTransformer";
    static final String PROCESSOR_SET = "net.neoforged.fml.classloading.transformation.ClassProcessorSet";

    /** SHA-256 of the audited class files (accesstransformers 11.0.2, at-parser 11.0.2). */
    static final Map<String, String> AUDITED = Map.of(
            LIST, "7bc4d5e4e78065fef97cbedf12b665a7a0ca59731468b931087e2541c25710b7",
            ENGINE_IMPL, "f3a2a5360596896bbf8df12f52025daa551f13ce76ae00234a47fa8fccba397a",
            FILES, "a8c9c81f7be81b37c3b56582b41c6a1d2552f3948205837ee0d0bb0b7bd533c5");

    /** Cache hits that are also checked against a fresh uncached result. */
    static final int VERIFY_HITS = 64;

    private static final AtomicBoolean ATTEMPTED = new AtomicBoolean();
    private static volatile Cache installed;
    private static volatile String status = "not installed yet";

    private AtTargetsCache() {
    }

    /** For the self-check line. */
    public static String status() {
        Cache c = installed;
        return c == null ? status : c.describe();
    }

    /** Installs at most once per JVM (later calls do nothing). Never throws. */
    public static void installOnce(String when) {
        if (!ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!FastBootConfig.ENABLED) {
                // Groundwork validation finding K1: the kill switch, not the option, turned it off.
                status = "off (fastboot.enabled=false)";
            } else if (!FastBootConfig.atTargetCache()) {
                status = "off (at_target_cache=false)";
            } else {
                Object service = findService(AtTargetsCache.class.getClassLoader());
                status = service == null
                        ? "not applicable (no FML 10+ access-transformer class processor; NeoForge 21.1-21.8)"
                        : install(service, Runtime.version().feature());
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            status = "not applicable (" + t + ")";
        }
        FastBoot.LOGGER.info("FastBoot: access-transformer target cache {} [at {}].", status(), when);
    }

    /** FML's AccessTransformerService, reached from the game class loader; null when absent. */
    static Object findService(ClassLoader start) throws ReflectiveOperationException {
        for (ClassLoader loader = start; loader != null; loader = loader.getParent()) {
            Field transformerField = Reflection.fieldOfType(loader.getClass(), CLASS_TRANSFORMER);
            if (transformerField == null) {
                continue;
            }
            Object transformer = transformerField.get(loader);
            Field setField = transformer == null ? null : Reflection.fieldOfType(transformer.getClass(), PROCESSOR_SET);
            Object set = setField == null ? null : setField.get(transformer);
            Field listField = set == null ? null : Reflection.fieldOfType(set.getClass(), "java.util.List");
            Object list = listField == null ? null : listField.get(set);
            if (list instanceof List<?> processors) {
                for (Object processor : processors) {
                    if (processor != null && processor.getClass().getName().equals(SERVICE)) {
                        return processor;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Wraps the engine of {@code service} (an AccessTransformerService). Returns the status text.
     * Changes nothing unless every check passes; the last step is the one field write.
     */
    static String install(Object service, int javaFeature) throws ReflectiveOperationException {
        if (javaFeature > 25) {
            return "not applicable (Java " + javaFeature + ": final-field writes warn from Java 26)";
        }
        if (!service.getClass().getName().equals(SERVICE)) {
            return "not applicable (unexpected processor " + service.getClass().getName() + ")";
        }
        if (!selectsThroughGetTargets(service.getClass())) {
            return "not applicable (this FML checks access-transformer targets without getTargets(); nothing to cache)";
        }
        Field engineField = Reflection.fieldOfType(service.getClass(), ENGINE_API);
        if (engineField == null) {
            return "not applicable (no single engine field in " + SERVICE + ")";
        }
        Object engine = engineField.get(service);
        if (engine == null || !engine.getClass().getName().equals(ENGINE_IMPL)) {
            return "not applicable (engine is " + (engine == null ? "null" : engine.getClass().getName()) + ")";
        }
        Field listField = Reflection.fieldOfType(engine.getClass(), LIST);
        Object list = listField == null ? null : listField.get(engine);
        Field filesField = list == null ? null : Reflection.fieldOfType(list.getClass(), FILES);
        Object files = filesField == null ? null : filesField.get(list);
        if (files == null) {
            return "not applicable (accesstransformers internals not reachable)";
        }
        if (!Modifier.isFinal(listField.getModifiers()) || !Modifier.isFinal(filesField.getModifiers())) {
            return "not applicable (accesstransformers' masterList/atFiles fields are not final)";
        }
        for (Class<?> c : List.of(list.getClass(), engine.getClass(), files.getClass())) {
            String want = AUDITED.get(c.getName());
            String got = classSha256(c);
            if (want == null || !want.equals(got)) {
                return "not applicable (" + c.getName() + " is not the audited accesstransformers 11.0.2 build)";
            }
        }
        Method filesTargets = files.getClass().getMethod("getTargets");
        Class<?> api = engineField.getType();
        Method getTargets = api.getMethod("getTargets");
        if (filesTargets.getReturnType() != Set.class || getTargets.getReturnType() != Set.class
                || getTargets.getParameterCount() != 0) {
            return "not applicable (unexpected getTargets signatures)";
        }

        MethodHandle keyOf = exact(filesTargets);
        MethodHandle originalOf = exact(getTargets);
        if (keyOf == null || originalOf == null) {
            return "not applicable (getTargets not reachable through a method handle)";
        }
        Cache cache = new Cache(engine, files, keyOf, originalOf);
        String mismatch;
        try {
            mismatch = cache.verifyAtInstall();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            return "not applicable (" + t + ")";
        }
        if (mismatch != null) {
            return "off (startup check failed: " + mismatch + ")";
        }
        Object proxy = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[] {api}, cache);
        cache.resetCounters(); // the status counts only calls that arrive after installation
        engineField.set(service, proxy);
        if (engineField.get(service) != proxy) {
            return "not applicable (engine field did not take the cache)";
        }
        installed = cache;
        return cache.describe();
    }

    /**
     * A {@code (Object) Set} handle for a public no-argument {@code getTargets()}, invoked with {@code invokeExact}.
     * The method's accessible flag is set first (allowed for a public member of an exported package, which is what
     * {@code Method.invoke} needed before), so the lookup's module readability does not matter. Null if unreachable.
     */
    static MethodHandle exact(Method m) {
        try {
            try {
                m.setAccessible(true);
            } catch (RuntimeException e) {
                // not settable: the plain lookup below checks access like Method.invoke would
            }
            return MethodHandles.lookup().unreflect(m).asType(MethodType.methodType(Set.class, Object.class));
        } catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    /**
     * FML 10.0.32-12.0.12 select with {@code engine.getTargets().contains(type)}, the call this cache memoizes. FML
     * 12.0.16 (NeoForge 26.3.0.115+) calls {@code engine.containsClassTarget(type)} instead, a set lookup with nothing
     * to cache: there a proxy would only add a reflective call per class load. True when the service's class file
     * still names {@code getTargets}.
     */
    static boolean selectsThroughGetTargets(Class<?> service) {
        String resource = service.getName().replace('.', '/') + ".class";
        ClassLoader loader = service.getClassLoader();
        try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(resource) : loader.getResourceAsStream(resource)) {
            if (in == null) {
                return false;
            }
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
            return text.contains("getTargets");
        } catch (Exception e) {
            return false;
        }
    }

    static String classSha256(Class<?> c) {
        String resource = c.getName().replace('.', '/') + ".class";
        ClassLoader loader = c.getClassLoader();
        try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(resource) : loader.getResourceAsStream(resource)) {
            if (in == null) {
                return "missing";
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes()));
        } catch (Exception e) {
            return "unreadable";
        }
    }

    /** The memoizing engine wrapper (the InvocationHandler of a proxy implementing the engine API). */
    static final class Cache implements InvocationHandler {
        private record Entry(Object key, int size, Set<?> value) {
        }

        private final Object engine;
        /** {@code engine.masterList.atFiles}: both fields are final, so this is resolved once. */
        private final Object files;
        /** {@code AccessTransformerFiles.getTargets()} as {@code (Object) Set}. */
        private final MethodHandle keyOf;
        /** The original {@code AccessTransformerEngine.getTargets()} as {@code (Object) Set}. */
        private final MethodHandle originalOf;
        private volatile Entry entry;
        private volatile boolean broken;
        private final AtomicInteger verifyLeft = new AtomicInteger(VERIFY_HITS);
        final LongAdder hits = new LongAdder();
        final LongAdder rebuilds = new LongAdder();
        final LongAdder verified = new LongAdder();

        Cache(Object engine, Object files, MethodHandle keyOf, MethodHandle originalOf) {
            this.engine = engine;
            this.files = files;
            this.keyOf = keyOf;
            this.originalOf = originalOf;
        }

        /**
         * "active (...)" once calls through the proxy have produced hits; "installed, not observed active
         * (...)" while none has (just installed, or the callers still use the original engine).
         */
        String describe() {
            if (broken) {
                return "OFF after a mismatch (every call uncached)";
            }
            Entry e = entry;
            long h = hits.sum();
            String counts = (e == null ? "?" : e.size) + " targets; " + h + " hits, " + rebuilds.sum()
                    + " rebuilds, " + verified.sum() + "/" + VERIFY_HITS + " hits re-checked";
            return h > 0 ? "active (" + counts + ")"
                    : "installed, not observed active (" + counts + "; no cache hit since installation)";
        }

        void resetCounters() {
            hits.reset();
            rebuilds.reset();
            verified.reset();
        }

        /** Null if the original is deterministic for the current key and the memoized set equals it. */
        String verifyAtInstall() throws Throwable {
            Object key = key();
            Set<?> first = original();
            Set<?> second = original();
            if (!first.equals(second)) {
                return "two uncached results differ";
            }
            Set<?> memo = targets();
            if (key() != key || !memo.equals(first) || memo.size() != first.size()) {
                return "memoized result differs";
            }
            for (Object type : first) {
                if (!memo.contains(type)) {
                    return "memoized result lacks " + type;
                }
            }
            return null;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "equals":
                        return proxy == args[0];
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "toString":
                        return "FastBoot memoized getTargets() over " + engine;
                    default:
                        break;
                }
            }
            if (!broken && method.getName().equals("getTargets") && method.getParameterCount() == 0) {
                return targets();
            }
            try {
                return method.invoke(engine, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        /** The memoized {@code getTargets()}. */
        Set<?> targets() throws Throwable {
            Object key = key();
            Entry e = entry;
            if (e != null && e.key == key && e.size == ((Set<?>) key).size()) {
                hits.increment();
                if (verifyLeft.get() > 0 && verifyLeft.getAndDecrement() > 0) {
                    Set<?> fresh = original();
                    if (key() == key && !fresh.equals(e.value)) {
                        broken = true;
                        FastBoot.LOGGER.error("FastBoot: access-transformer target cache disagreed with the uncached"
                                + " result ({} vs {} targets); turned off, every call now uncached.",
                                e.value.size(), fresh.size());
                        return fresh;
                    }
                    verified.increment();
                }
                return e.value;
            }
            Set<?> fresh = original();
            rebuilds.increment();
            if (key() == key) {
                Set<?> value = Collections.unmodifiableSet(fresh);
                entry = new Entry(key, ((Set<?>) key).size(), value);
                return value;
            }
            return fresh;
        }

        /** {@code AccessTransformerFiles.getTargets()}: the object the original result is a function of. */
        private Object key() throws Throwable {
            return (Set<?>) keyOf.invokeExact(files);
        }

        private Set<?> original() throws Throwable {
            return (Set<?>) originalOf.invokeExact(engine);
        }
    }
}
