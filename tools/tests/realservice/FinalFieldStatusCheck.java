// Review finding 3, against FML's real AccessTransformerService (adapted from the review's FinalWriteCheck):
// the service object is reachable from a static final field and its handlesClass is JIT-compiled before
// the cache is installed. Under the default HotSpot settings the compiled code sees the reflective field
// write and FML's calls reach the cache. With the non-default -XX:+TrustFinalNonStaticFields the JIT may
// keep using the original engine; the status must then say "installed, not observed active", never
// "active". Every answer must be right either way.
//
//   FinalFieldStatusCheck default      requires "active (...)" with exactly CALLS hits
//   FinalFieldStatusCheck trust-final  requires the status to match the hits actually counted
//
// Run: tools/tests/run.sh realservice
package net.dnlayu.fastboot.neoforge;

import net.neoforged.accesstransformer.api.AccessTransformerEngine;
import net.neoforged.fml.common.asm.AccessTransformerService;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import org.objectweb.asm.Type;

import java.io.StringReader;

public final class FinalFieldStatusCheck {
    static final int CALLS = 150_000;
    static final AccessTransformerEngine RAW = AccessTransformerEngine.newEngine();
    static final AccessTransformerService SERVICE = new AccessTransformerService(RAW);
    static final ClassProcessor.SelectionContext CONTEXT =
            new ClassProcessor.SelectionContext(Type.getObjectType("t/Base"), false);

    static int call() {
        return SERVICE.handlesClass(CONTEXT) ? 1 : 0;
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "default";
        RAW.loadAT(new StringReader("public t.Base\n"), "base");
        int answers = 0;
        for (int i = 0; i < CALLS; i++) {
            answers += call();
        }
        String installed = AtTargetsCache.install(SERVICE, Runtime.version().feature());
        if (!AtTargetsCache.selectsThroughGetTargets(SERVICE.getClass())) {
            if (!installed.startsWith("not applicable (this FML checks access-transformer targets without getTargets()")) {
                throw new AssertionError("FAIL: install status " + installed);
            }
            System.out.println("PASS: [" + mode + "] FML without getTargets() in handlesClass: cache not applicable");
            return;
        }
        if (!installed.startsWith("installed, not observed active (")) {
            throw new AssertionError("FAIL: install status " + installed);
        }
        for (int i = 0; i < CALLS; i++) {
            answers += call();
        }
        String status = AtTargetsCache.status();
        System.out.println("[" + mode + "] after " + CALLS + " warmed calls: " + status);
        if (answers != 2 * CALLS) {
            throw new AssertionError("FAIL: wrong AT answers: " + answers + " of " + 2 * CALLS);
        }
        boolean active = status.startsWith("active (");
        boolean noHits = status.contains(" 0 hits,");
        if (active == noHits) {
            throw new AssertionError("FAIL: status contradicts the counted hits: " + status);
        }
        if (mode.equals("default") && !(active && status.contains(" " + CALLS + " hits,"))) {
            throw new AssertionError("FAIL: default JVM settings: FML's calls must reach the cache: " + status);
        }
        System.out.println("PASS: [" + mode + "] answers correct; status " + (active ? "active" : "installed, not observed active")
                + " matches the hits counted");
    }
}
