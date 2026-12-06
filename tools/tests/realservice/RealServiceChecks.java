// FastBoot access-transformer target cache against FML's REAL AccessTransformerService (the loader jar of
// each NeoForge line the cache is on: FML 10.0.32 / 10.0.36 / 11.0.15 / 11.0.16 / 12.0.12, sha256-pinned in
// tools/tests/run.sh), with the real accesstransformers / at-parser 11.0.2. Adapted from the groundwork
// review's independent checks (review-sol.md finding 2), with publication boundaries:
//
//   - install, then the status is "installed, not observed active" until FML's own handlesClass calls hit;
//   - path and resource loads through the proxy and the raw engine are seen at once;
//   - a rejected load keeps the target set and its exception reaches the caller;
//   - 8 workers x 40 published loads (raw / proxy alternating, every fifth rejected) x 1000 assertions per
//     worker at each boundary: the newly published target and all earlier ones are present, rejected and
//     permanent non-targets never;
//   - a second real service that still holds the raw engine (a stale reference) adds no hits.
//
// Run: tools/tests/run.sh realservice   (needs a JDK 25 for FML 11/12; see run.sh)
package net.dnlayu.fastboot.neoforge;

import net.neoforged.accesstransformer.api.AccessTransformerEngine;
import net.neoforged.fml.common.asm.AccessTransformerService;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import org.objectweb.asm.Type;

import java.io.StringReader;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class RealServiceChecks {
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

    static boolean handles(AccessTransformerService service, String dotted) {
        return service.handlesClass(new ClassProcessor.SelectionContext(type(dotted), false));
    }

    public static void main(String[] args) throws Exception {
        Path resourceDir = Path.of(args[0]); // on the class path: loadATFromResource reads from there
        AccessTransformerEngine raw = AccessTransformerEngine.newEngine();
        raw.loadAT(new StringReader("public t.Base\n"), "base");
        AccessTransformerService service = new AccessTransformerService(raw);
        AccessTransformerService stale = new AccessTransformerService(raw); // keeps the raw engine
        String status = AtTargetsCache.install(service, Runtime.version().feature());
        if (!AtTargetsCache.selectsThroughGetTargets(AccessTransformerService.class)) {
            // FML 12.0.16+: handlesClass calls engine.containsClassTarget(type); the cache stays out of the way
            check(status.startsWith("not applicable (this FML checks access-transformer targets without getTargets()"),
                    "FML without getTargets() in handlesClass: not applicable: " + status);
            Field f = AccessTransformerService.class.getDeclaredField("engine");
            f.setAccessible(true);
            check(f.get(service) == raw, "the service keeps the raw engine");
            check(handles(service, "t.Base") && !handles(service, "t.Missing"), "real handlesClass: target yes, non-target no");
            System.out.println("realservice: " + passed + " checks passed (FML without getTargets(): cache not applicable)");
            return;
        }
        check(status.startsWith("installed, not observed active ("), "real service: installed, not yet active: " + status);
        Field field = AccessTransformerService.class.getDeclaredField("engine");
        field.setAccessible(true);
        AccessTransformerEngine proxy = (AccessTransformerEngine) field.get(service);
        check(proxy != raw && java.lang.reflect.Proxy.isProxyClass(proxy.getClass()), "real service holds the proxy");
        check(handles(service, "t.Base") && !handles(service, "t.Missing"), "real handlesClass: target yes, non-target no");
        check(AtTargetsCache.status().startsWith("active ("), "FML's own handlesClass calls make it active: " + AtTargetsCache.status());

        Path cfg = Files.createTempFile("fastboot-at-", ".cfg");
        try {
            Files.writeString(cfg, "public t.PathTarget\n");
            proxy.loadATFromPath(cfg);
            check(handles(service, "t.PathTarget"), "loadATFromPath through the proxy is seen at once");
        } finally {
            Files.deleteIfExists(cfg);
        }
        Files.writeString(resourceDir.resolve("fastboot-test-resource-at.cfg"), "public t.ResourceTarget\n");
        raw.loadATFromResource("fastboot-test-resource-at.cfg");
        check(handles(service, "t.ResourceTarget"), "loadATFromResource through the raw engine is seen at once");

        var before = raw.getTargets();
        boolean threw = false;
        try {
            proxy.loadAT(new StringReader("public t.Rejected\npublic+f t.Conflict\npublic-f t.Conflict\n"), "conflict");
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw && proxy.getTargets().equals(before) && raw.getTargets().equals(before) && !handles(service, "t.Rejected"),
                "a rejected load through the proxy: exception delegated, target set unchanged");

        int workers = 8;
        int rounds = 40;
        CyclicBarrier barrier = new CyclicBarrier(workers + 1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger assertions = new AtomicInteger();
        Thread[] threads = new Thread[workers];
        for (int i = 0; i < workers; i++) {
            threads[i] = new Thread(() -> {
                try {
                    for (int round = 0; round < rounds; round++) {
                        barrier.await(60, TimeUnit.SECONDS);
                        for (int q = 0; q < 1000; q++) {
                            int earlier = q == 0 ? round : q % (round + 1);
                            boolean rejected = earlier % 5 == 4;
                            if (handles(service, "t.Add" + earlier) == rejected || handles(service, "t.Never" + q)) {
                                throw new AssertionError("stale or wrong answer in round " + round + " for t.Add" + earlier);
                            }
                            assertions.incrementAndGet();
                        }
                        barrier.await(60, TimeUnit.SECONDS);
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    barrier.reset();
                }
            });
            threads[i].start();
        }
        int rejectedLoads = 0;
        try {
            for (int round = 0; round < rounds; round++) {
                AccessTransformerEngine via = round % 2 == 0 ? raw : proxy;
                if (round % 5 == 4) {
                    try {
                        via.loadAT(new StringReader("public t.Add" + round + "\npublic+f t.Clash" + round
                                + "\npublic-f t.Clash" + round + "\n"), "rejected" + round);
                    } catch (IllegalArgumentException expected) {
                        rejectedLoads++;
                    }
                } else {
                    via.loadAT(new StringReader("public t.Add" + round + "\n"), "round" + round);
                }
                barrier.await(60, TimeUnit.SECONDS);
                barrier.await(60, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            failure.compareAndSet(null, e);
        }
        for (Thread t : threads) {
            t.join();
        }
        check(failure.get() == null && rejectedLoads == 8 && assertions.get() == workers * rounds * 1000,
                "8 workers x 40 published loads (raw/proxy, 8 rejected) x 1000 assertions at each boundary"
                        + (failure.get() == null ? "" : ": " + failure.get()));

        String activeBefore = AtTargetsCache.status();
        for (int i = 0; i < 5000; i++) {
            handles(stale, "t.Base");
        }
        check(AtTargetsCache.status().equals(activeBefore),
                "5000 calls through a service that still holds the raw engine add no hits");
        System.out.println("      status: " + AtTargetsCache.status());
        System.out.println("realservice checks: " + passed + " passed");
    }
}
