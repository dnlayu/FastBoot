// FastBoot access-transformer target cache harness. Runs the real
// net.dnlayu.fastboot.neoforge.AtTargetsCache against the real accesstransformers 11.0.2 and
// at-parser 11.0.2 jars (sha256-pinned in tools/tests/run.sh) and a stand-in for FML's
// AccessTransformerService with the same field and calls.
//
// Run: tools/tests/run.sh atcache
package net.dnlayu.fastboot.neoforge;

import net.neoforged.accesstransformer.api.AccessTransformerEngine;
import net.neoforged.fml.classloading.transformation.ClassProcessorSet;
import net.neoforged.fml.classloading.transformation.ClassTransformer;
import net.neoforged.fml.classloading.transformation.TransformingClassLoader;
import net.neoforged.fml.common.asm.AccessTransformerService;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

import java.io.StringReader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class AtCacheHarness {
    static int passed;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAIL: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    static Type type(String dotted) {
        return Type.getObjectType(dotted.replace('.', '/'));
    }

    /** An engine with {@code n} class targets t.C0..t.C(n-1), one field target and one method target. */
    static AccessTransformerEngine engine(int n) throws Exception {
        AccessTransformerEngine engine = AccessTransformerEngine.newEngine();
        StringBuilder at = new StringBuilder("# test AT\n");
        for (int i = 0; i < n; i++) {
            at.append("public t.C").append(i).append('\n');
        }
        at.append("public-f t.Fields secret\n");
        at.append("public t.Methods hidden()V\n");
        engine.loadAT(new StringReader(at.toString()), "base.cfg");
        return engine;
    }

    static Object engineField(AccessTransformerService service) throws Exception {
        Field f = AccessTransformerService.class.getDeclaredField("engine");
        f.setAccessible(true);
        return f.get(service);
    }

    static List<Type> probes(int n) {
        List<Type> probes = new ArrayList<>();
        for (int i = 0; i < n + 50; i++) {
            probes.add(type("t.C" + i));
        }
        probes.add(type("t.Fields"));
        probes.add(type("t.Methods"));
        probes.add(type("t.Missing"));
        probes.add(type("java.lang.Object"));
        probes.add(type("net.minecraft.client.Minecraft"));
        return probes;
    }

    static void installedAndEquivalent() throws Exception {
        AccessTransformerEngine raw = engine(800);
        AccessTransformerService service = new AccessTransformerService(raw);
        String status = AtTargetsCache.install(service, 21);
        check(status.startsWith("installed, not observed active (") && status.contains("0 hits, 0 rebuilds"),
                "installs on the audited 11.0.2 jars; before any call it says installed, not active: " + status);
        Object wrapped = engineField(service);
        check(Proxy.isProxyClass(wrapped.getClass()) && wrapped != raw, "FML's engine field now holds the memoizing proxy");
        for (Type t : probes(800)) {
            if (service.handlesClass(t, false) != raw.getTargets().contains(t)) {
                throw new AssertionError("FAIL: handlesClass differs for " + t);
            }
        }
        check(true, "handlesClass equals the uncached answer for 855 targets and non-targets");
        check(!service.handlesClass(type("t.C1"), true), "empty classes are still not handled (FML's own check)");
        check(((AccessTransformerEngine) wrapped).getTargets().equals(raw.getTargets()),
                "memoized getTargets() equals a fresh uncached getTargets()");
        boolean threw = false;
        try {
            ((AccessTransformerEngine) wrapped).getTargets().clear();
        } catch (UnsupportedOperationException e) {
            threw = true;
        }
        check(threw && service.handlesClass(type("t.C1"), false), "the shared memoized set cannot be modified by a caller");

        // Loading another AT through the raw engine reference (as FMLLoader's local variable could).
        raw.loadAT(new StringReader("public t.Late1\npublic t.C5 extra\n"), "late1.cfg");
        check(service.handlesClass(type("t.Late1"), false), "an AT loaded through the raw engine is seen at once (key changed)");
        // ...and through the proxy.
        ((AccessTransformerEngine) wrapped).loadAT(new StringReader("public t.Late2\n"), "late2.cfg");
        check(service.handlesClass(type("t.Late2"), false) && service.handlesClass(type("t.Late1"), false),
                "an AT loaded through the wrapped engine is seen at once");
        check(((AccessTransformerEngine) wrapped).getTargets().equals(raw.getTargets()), "still equal after two loads");

        // Transformation itself still goes to the original engine.
        ClassNode node = new ClassNode();
        node.name = "t/Fields";
        node.access = Opcodes.ACC_PUBLIC;
        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "secret", "I", null, null));
        check(service.processClass(node, type("t.Fields")) && (node.fields.get(0).access & Opcodes.ACC_PUBLIC) != 0
                        && (node.fields.get(0).access & Opcodes.ACC_FINAL) == 0,
                "transform() is delegated unchanged (field made public, final removed)");
        check(AtTargetsCache.status().startsWith("active (") && !AtTargetsCache.status().contains(" 0 hits"),
                "after real calls through FML's service the status says active, from counted hits");
        System.out.println("      status: " + AtTargetsCache.status());
    }

    /**
     * Review finding 3: the field holds the proxy, but the callers keep the original engine (as code
     * holding an old reference, or a JIT that folded the final field, would). Readback alone must not
     * make the status "active".
     */
    static void bypassedProxyIsNotActive() throws Exception {
        AccessTransformerEngine raw = engine(30);
        AccessTransformerService service = new AccessTransformerService(raw);
        check(engineField(service) == raw, "service starts with the raw engine");
        AccessTransformerService heldOriginal = new AccessTransformerService(raw); // keeps the raw engine
        String status = AtTargetsCache.install(service, 21);
        check(Proxy.isProxyClass(engineField(service).getClass()) && status.startsWith("installed, not observed active ("),
                "installed: the field reads back the proxy, status says not observed active");
        for (int i = 0; i < 10_000; i++) {
            heldOriginal.handlesClass(type("t.C" + (i % 40)), false);
            raw.getTargets();
        }
        check(AtTargetsCache.status().startsWith("installed, not observed active (") && AtTargetsCache.status().contains(" 0 hits"),
                "10k calls that bypass the proxy leave it 'installed, not observed active': " + AtTargetsCache.status());
        service.handlesClass(type("t.C1"), false);
        service.handlesClass(type("t.C2"), false);
        check(AtTargetsCache.status().startsWith("active (") && AtTargetsCache.status().contains(" 2 hits,"),
                "calls through FML's service make it 'active', counting exactly those hits: " + AtTargetsCache.status());
    }

    /**
     * Publication boundaries (review finding 2): after every load returns, all workers must see the new
     * target (and every earlier one), never a permanent non-target, never a target of a rejected load.
     * Loads alternate between the raw engine and the proxy; every fifth load is rejected by at-parser.
     */
    static void publicationBoundaries() throws Exception {
        AccessTransformerEngine raw = engine(10);
        AccessTransformerService service = new AccessTransformerService(raw);
        AtTargetsCache.install(service, 25);
        AccessTransformerEngine proxy = (AccessTransformerEngine) engineField(service);
        int workers = 8;
        int rounds = 40;
        CyclicBarrier barrier = new CyclicBarrier(workers + 1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicInteger checks = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            Thread t = new Thread(() -> {
                try {
                    for (int round = 0; round < rounds; round++) {
                        barrier.await(30, TimeUnit.SECONDS); // load `round` has returned
                        for (int q = 0; q < 1000; q++) {
                            int earlier = q % (round + 1);
                            boolean rejected = earlier % 5 == 4;
                            if (service.handlesClass(type("t.Pub" + earlier), false) == rejected) {
                                throw new AssertionError("round " + round + ": t.Pub" + earlier
                                        + (rejected ? " (rejected load) visible" : " not visible after its load returned"));
                            }
                            if (service.handlesClass(type("t.Never" + q), false)) {
                                throw new AssertionError("round " + round + ": permanent non-target handled");
                            }
                            checks.incrementAndGet();
                        }
                        barrier.await(30, TimeUnit.SECONDS);
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                    barrier.reset();
                }
            });
            threads.add(t);
            t.start();
        }
        int rejectedLoads = 0;
        try {
            for (int round = 0; round < rounds; round++) {
                AccessTransformerEngine via = round % 2 == 0 ? raw : proxy;
                if (round % 5 == 4) {
                    try {
                        via.loadAT(new StringReader("public t.Pub" + round + "\npublic+f t.Clash" + round
                                + "\npublic-f t.Clash" + round + "\n"), "rejected" + round);
                    } catch (IllegalArgumentException expected) {
                        rejectedLoads++;
                    }
                } else {
                    via.loadAT(new StringReader("public t.Pub" + round + "\n"), "pub" + round);
                }
                barrier.await(30, TimeUnit.SECONDS);
                barrier.await(30, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            error.compareAndSet(null, e);
        }
        for (Thread t : threads) {
            t.join();
        }
        check(error.get() == null && rejectedLoads == rounds / 5 && checks.get() == workers * rounds * 1000,
                "8 workers x 40 published loads (raw and proxy, 8 rejected) x 1000 checks at each boundary: new targets"
                        + " seen by every worker, rejected and permanent non-targets never" + (error.get() == null ? "" : ": " + error.get()));
    }

    /**
     * Overlapping stress: readers query while 20 loads run. Valid answers are defined relative to the load
     * boundaries: a target whose load had returned before the query started must be seen; one whose load
     * had not started when the query ended must not; one being loaded during the query may go either way.
     * Loads alternate between the raw engine and the proxy, and rejected loads are mixed in.
     */
    static void concurrentReadersAndLoads() throws Exception {
        AccessTransformerEngine raw = engine(400);
        AccessTransformerService service = new AccessTransformerService(raw);
        check(AtTargetsCache.install(service, 25).startsWith("installed"), "installs for the concurrency test");
        AccessTransformerEngine proxy = (AccessTransformerEngine) engineField(service);
        AtomicInteger started = new AtomicInteger();   // batches whose load has begun
        AtomicInteger published = new AtomicInteger(); // batches whose load has returned
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicInteger mustSee = new AtomicInteger();
        AtomicInteger mustNotSee = new AtomicInteger();
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 8; r++) {
            int seed = r;
            Thread t = new Thread(() -> {
                Random random = new Random(seed);
                try {
                    for (int i = 0; i < 40_000; i++) {
                        int k = random.nextInt(820); // 800-819: never loaded
                        int batch = k < 400 ? -1 : (k - 400) / 20;
                        int before = published.get();
                        boolean got = service.handlesClass(type("t.C" + k), false);
                        int after = started.get();
                        if ((batch < before) && !got) { // also k < 400 (batch -1)
                            throw new AssertionError("t.C" + k + " not handled although its load returned before the query");
                        }
                        if (batch >= after && batch >= 0 && got) {
                            throw new AssertionError("t.C" + k + " handled although its load had not started");
                        }
                        (batch < before ? mustSee : mustNotSee).incrementAndGet();
                        if (service.handlesClass(type("t.Never" + k), false) || service.handlesClass(type("t.Bad" + k), false)) {
                            throw new AssertionError("non-target or rejected target handled");
                        }
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            });
            readers.add(t);
            t.start();
        }
        for (int b = 0; b < 20; b++) {
            StringBuilder at = new StringBuilder();
            for (int k = 400 + 20 * b; k < 420 + 20 * b; k++) {
                at.append("public t.C").append(k).append('\n');
            }
            started.incrementAndGet();
            (b % 2 == 0 ? raw : proxy).loadAT(new StringReader(at.toString()), "batch" + b);
            published.incrementAndGet();
            try {
                (b % 2 == 0 ? proxy : raw).loadAT(new StringReader("public t.Bad" + (400 + 20 * b) + "\npublic+f t.X" + b
                        + "\npublic-f t.X" + b + "\n"), "rejected" + b);
                throw new AssertionError("conflicting AT was accepted");
            } catch (IllegalArgumentException expected) {
                // rejected before anything is committed
            }
        }
        for (Thread t : readers) {
            t.join();
        }
        check(error.get() == null, "8 readers x 40k queries during 20 loads (raw/proxy, each followed by a rejected load):"
                + " every answer valid for its load boundary (" + mustSee.get() + " must-see, " + mustNotSee.get()
                + " either/must-not)" + (error.get() == null ? "" : ": " + error.get()));
        boolean all = true;
        for (int k = 0; k < 800; k++) {
            all &= service.handlesClass(type("t.C" + k), false);
        }
        check(all && !service.handlesClass(type("t.C800"), false), "after the loads every target is seen, no other");
    }

    static void failsClosed() throws Exception {
        AccessTransformerEngine raw = engine(10);
        AccessTransformerService service = new AccessTransformerService(raw);
        String status = AtTargetsCache.install(service, 26);
        check(status.startsWith("not applicable (Java 26") && engineField(service) == raw,
                "Java 26+: not installed, FML's field unchanged");

        AccessTransformerEngine foreign = (AccessTransformerEngine) Proxy.newProxyInstance(
                AccessTransformerEngine.class.getClassLoader(), new Class<?>[] {AccessTransformerEngine.class},
                (p, m, a) -> m.invoke(raw, a));
        AccessTransformerService other = new AccessTransformerService(foreign);
        status = AtTargetsCache.install(other, 21);
        check(status.startsWith("not applicable (engine is") && engineField(other) == foreign,
                "an engine that is not accesstransformers' own: not installed, unchanged");

        check(AtTargetsCache.install(new Object(), 21).startsWith("not applicable (unexpected processor"),
                "a different processor: not applicable");
        check(AtTargetsCache.classSha256(String.class).length() == 64
                        && !AtTargetsCache.AUDITED.containsValue(AtTargetsCache.classSha256(String.class)),
                "class hashing works and an unaudited class does not match");
    }

    /** Someone mutates at-parser's internal set in place (size kept): the re-check catches it. */
    static void inPlaceMutationCaught() throws Exception {
        AccessTransformerEngine raw = engine(50);
        AccessTransformerService service = new AccessTransformerService(raw);
        check(AtTargetsCache.install(service, 21).startsWith("installed"), "installs for the safety-net test");
        check(service.handlesClass(type("t.C7"), false), "t.C7 handled before the mutation");
        Field listField = raw.getClass().getDeclaredField("masterList");
        listField.setAccessible(true);
        Object list = listField.get(raw);
        Field filesField = list.getClass().getDeclaredField("atFiles");
        filesField.setAccessible(true);
        Object files = filesField.get(list);
        @SuppressWarnings("unchecked")
        Set<String> internal = (Set<String>) files.getClass().getMethod("getTargets").invoke(files);
        internal.remove("t.C7");
        internal.add("t.Swapped");
        boolean c7 = service.handlesClass(type("t.C7"), false);
        boolean swapped = service.handlesClass(type("t.Swapped"), false);
        check(!c7 && swapped, "the next hits are re-checked against the uncached result and answer correctly");
        Object wrapped = engineField(service);
        String text = wrapped.toString();
        check(text.contains("memoized"), "proxy toString identifies itself");
    }

    /**
     * 2.0 groundwork review: no reflection per class load. masterList and atFiles are final, so the cache holds the
     * AccessTransformerFiles object resolved at install, and both getTargets() calls go through exact-typed method
     * handles; loads after install are still seen (the key is re-read through the handle on every call).
     */
    static void hotPathResolvedOnce() throws Exception {
        AccessTransformerEngine raw = engine(40);
        AccessTransformerService service = new AccessTransformerService(raw);
        check(AtTargetsCache.install(service, 21).startsWith("installed"), "installs for the hot-path test");
        Field listField = raw.getClass().getDeclaredField("masterList");
        listField.setAccessible(true);
        Object list = listField.get(raw);
        Field filesField = list.getClass().getDeclaredField("atFiles");
        filesField.setAccessible(true);
        check(Modifier.isFinal(listField.getModifiers()) && Modifier.isFinal(filesField.getModifiers()),
                "accesstransformers 11.0.2: masterList and atFiles are final (the install precondition)");
        Object cache = Proxy.getInvocationHandler(engineField(service));
        Field held = cache.getClass().getDeclaredField("files");
        held.setAccessible(true);
        check(held.get(cache) == filesField.get(list), "the cache holds engine.masterList.atFiles, resolved once at install");
        boolean noReflection = true;
        int handles = 0;
        for (Field f : cache.getClass().getDeclaredFields()) {
            if (Field.class.isAssignableFrom(f.getType()) || Method.class.isAssignableFrom(f.getType())) {
                noReflection = false;
            }
            if (f.getType() == MethodHandle.class) {
                f.setAccessible(true);
                if (((MethodHandle) f.get(cache)).type().equals(MethodType.methodType(Set.class, Object.class))) {
                    handles++;
                }
            }
        }
        check(noReflection && handles == 2, "no Field or Method on the hot path; both getTargets() handles are exact (Object) Set");
        boolean all = true;
        for (int i = 0; i < 40; i++) {
            all &= service.handlesClass(type("t.C" + i), false) && service.handlesClass(type("t.C" + i), false);
        }
        check(all && !service.handlesClass(type("t.C40"), false) && AtTargetsCache.status().startsWith("active ("),
                "hits through the handles answer like the original");
        raw.loadAT(new StringReader("public t.Late9\n"), "late9.cfg");
        check(service.handlesClass(type("t.Late9"), false), "an AT loaded after install is still seen (the key is re-read per call)");
    }

    static void findsServiceInLoaderChain() throws Exception {
        AccessTransformerService service = new AccessTransformerService(engine(3));
        List<Object> processors = List.of(new Object(), service, new Object());
        ClassLoader loader = new TransformingClassLoader(new ClassTransformer(new ClassProcessorSet(processors)),
                AtCacheHarness.class.getClassLoader());
        ClassLoader child = new ClassLoader(loader) { };
        check(AtTargetsCache.findService(child) == service, "finds FML's AccessTransformerService from the game class loader");
        check(AtTargetsCache.findService(AtCacheHarness.class.getClassLoader()) == null,
                "no FML 10+ pipeline in the chain: null (NeoForge 21.1-21.8 path)");
    }

    public static void main(String[] args) throws Exception {
        installedAndEquivalent();
        bypassedProxyIsNotActive();
        publicationBoundaries();
        concurrentReadersAndLoads();
        failsClosed();
        inPlaceMutationCaught();
        hotPathResolvedOnce();
        findsServiceInLoaderChain();
        System.out.println("atcache harness: " + passed + " checks passed");
    }
}
