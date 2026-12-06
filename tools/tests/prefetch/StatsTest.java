// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.fml.classloading.transformation.ClassProcessorSet;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.Type;

/**
 * P2-PLAN §5 "stats" (R3 finding 1, R4 finding 6), ported from the design's StatsDemo32 to drive the product's
 * {@link FmlCounters}: FML's REAL {@code ClassTransformStatistics} and its 25% "suspiciously high" check, with P
 * defining part of the classes. Without replication FML sees only the classes it was asked about and logs an ERROR
 * (the false NeoForge ERROR R3 found); with FastBoot's replication the ratio is the stock one and nothing is logged.
 *
 * <pre>java ... StatsTest &lt;loaded&gt; &lt;selected&gt; &lt;prefetched&gt; &lt;replicate: true|false&gt; &lt;expect: error|clean&gt;</pre>
 * One JVM per case (the counters are static).
 */
public final class StatsTest {
    static final class AtLike implements ClassProcessor {
        final Set<String> sel;

        AtLike(Set<String> s) {
            sel = s;
        }

        @Override
        public ProcessorName name() {
            return new ProcessorName("fbtest", "at_like");
        }

        @Override
        public boolean handlesClass(SelectionContext c) {
            return sel.contains(c.type().getClassName());
        }

        @Override
        public ComputeFlags processClass(TransformationContext c) {
            return ComputeFlags.NO_REWRITE;
        }
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] a) throws Exception {
        PrintStream realErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true));          // before FML's logger exists
        int loaded = Integer.parseInt(a[0]), selected = Integer.parseInt(a[1]), prefetched = Integer.parseInt(a[2]);
        boolean replicate = Boolean.parseBoolean(a[3]);
        boolean expectError = a[4].equals("error");
        Set<String> sel = new HashSet<>();
        for (int i = 0; i < selected; i++) {
            sel.add("c.C" + i);
        }
        ClassProcessorSet set = ClassProcessorSet.of(new AtLike(sel));
        Class<?> st = Class.forName("net.neoforged.fml.classloading.transformation.ClassTransformStatistics");
        Field fp = st.getDeclaredField("POTENTIAL_BY_PROCESSOR");
        fp.setAccessible(true);
        Field fl = st.getDeclaredField("LOADED_CLASS_COUNT");
        fl.setAccessible(true);
        Field fm = ClassProcessorSet.class.getDeclaredField("processors");
        fm.setAccessible(true);
        Map<Object, Integer> potential = (Map<Object, Integer>) fp.get(null);
        ProcessorName frames = (ProcessorName) Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessorIds")
                .getField("COMPUTING_FRAMES").get(null);
        List<Object> names = new ArrayList<>();                        // U6: FML's own keys, minus COMPUTING_FRAMES
        for (Object n : ((Map<Object, ClassProcessor>) fm.get(set)).keySet()) {
            if (!n.equals(frames)) {
                names.add(n);
            }
        }
        FmlCounters counters = new FmlCounters((AtomicInteger) fl.get(null), (ConcurrentHashMap<Object, Integer>) potential,
                names.toArray());
        java.lang.reflect.Method incLoaded = st.getDeclaredMethod("incrementLoadedClasses");
        incLoaded.setAccessible(true);
        int asked = 0;
        for (int i = 0; i < loaded; i++) {
            if (i >= selected && i < selected + prefetched) {             // P defined it: the game's path never ran
                if (replicate) {
                    counters.count();                                     // the product's phase-B replication
                }
                continue;
            }
            incLoaded.invoke(null);                                       // ClassTransformer.transform
            set.transformersFor(Type.getObjectType("c/C" + i), false, null);
            asked++;
        }
        String summary = (String) st.getMethod("getTransformationSummary").invoke(null);
        st.getMethod("checkTransformationBehavior").invoke(null);
        System.err.flush();
        String log = err.toString();
        boolean error = log.contains("suspiciously high");
        String what = String.format("stats: loaded %d, selected %d, P defined %d, replication %s -> FML asked %d, P counted %d, "
                + "LOADED %d, POTENTIAL[at_like] %d: %s", loaded, selected, prefetched, replicate, asked, counters.replicated.get(),
                ((AtomicInteger) fl.get(null)).get(), potential.get(new ProcessorName("fbtest", "at_like")),
                error ? "FML logs its ERROR" : "no ERROR");
        System.setErr(realErr);
        if (error != expectError) {
            System.out.println("FAIL: " + what + " (expected " + a[4] + ")\n" + summary + "\n" + log);
            System.exit(1);
        }
        System.out.println("PASS: " + what);
    }
}
