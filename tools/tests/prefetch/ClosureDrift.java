// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedClassLoader;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/**
 * P2-PLAN §5 "closure" (the dynamic half of R4 fix 4): what P's threads ("FastBoot prefetch N"; not the
 * recorder's list writer, which runs after the startup load and defines nothing) actually loaded and
 * initialised in a smoke run, from the run's own JFR file (jdk.ClassLoad + jdk.ClassDefine with the event thread and the
 * defining loader) and its {@code -Xlog:class+init} file (which names the initialising thread).
 *
 * <p>The static closure lists promise that everything P executes was loaded and initialised on M0 at U4. So on a P
 * thread: no class initialisation at all; no FastBoot class loaded lazily (in a game it would go through the game
 * loader's full pipeline); no JDK class loaded in phase B (under L(Y)). Classes defined by the game loader are P's
 * targets. Reported but allowed: java.* supertypes P initiates by design, JDK classes at P's thread exit, and JDK
 * classes the boot loader loads for JDK code P runs outside phase B (e.g. JDK 25's ZipFile perf counter touching
 * jdk.internal.foreign on P's first jar open): no loader code runs and P owns no monitor there.
 *
 * <p>A hidden class spun on P ({@code LambdaForm$MH/$DMH} from method-handle
 * customisation or linkage, {@code $$Lambda} from lambda linkage) is drift in every phase, reported with P's own
 * frames; U4's pre-warm must leave none. A parent-loaded class P initiates through the game loader by design
 * ({@code parentHas} -> {@code initiate}, e.g. gson's {@code TypeToken} on CP/ML) is allowed when it is a
 * {@code jdk.ClassLoad} (the parent defined it before; P only adds the game loader as an initiating loader) and P
 * defined no class of that name.
 *
 * <pre>java ClosureDrift.java &lt;run.jfr&gt; &lt;class-init.log&gt; &lt;label&gt; [expect-customisation]</pre>
 * {@code expect-customisation}: the positive control (KSmoke control): exit 0 only if P's threads spun a customised
 * LambdaForm.
 */
public final class ClosureDrift {
    public static void main(String[] a) throws Exception {
        Path jfr = Path.of(a[0]);
        Path xlog = Path.of(a[1]);
        String label = a[2];
        Map<String, Integer> drift = new TreeMap<>();
        int targets = 0, pEvents = 0;
        boolean sawP = false;
        java.util.Set<String> initiated = new java.util.TreeSet<>(), exitClasses = new java.util.TreeSet<>();
        java.util.Set<String> phaseAJdk = new java.util.TreeSet<>();
        boolean control = a.length > 3 && a[3].equals("expect-customisation");
        int customised = 0;
        List<RecordedEvent> all = RecordingFile.readAllEvents(jfr);
        java.util.Set<String> definedOnP = new java.util.HashSet<>();
        for (RecordedEvent e : all) {
            RecordedThread t = e.getThread();
            if (e.getEventType().getName().equals("jdk.ClassDefine") && t != null && t.getJavaName() != null
                    && t.getJavaName().matches("FastBoot prefetch [0-9]+")) {
                definedOnP.add(((RecordedClass) e.getValue("definedClass")).getName());
            }
        }
        for (RecordedEvent e : all) {
            String type = e.getEventType().getName();
            if (!type.equals("jdk.ClassLoad") && !type.equals("jdk.ClassDefine")) {
                continue;
            }
            RecordedThread t = e.getThread();
            if (t == null || t.getJavaName() == null || !t.getJavaName().matches("FastBoot prefetch [0-9]+")) {
                continue;
            }
            sawP = true;
            pEvents++;
            RecordedClass c = e.getClass(type.equals("jdk.ClassLoad") ? "loadedClass" : "definedClass");
            RecordedClassLoader l = e.getValue("definingClassLoader");
            String loader = l == null || l.getType() == null ? "bootstrap" : l.getType().getName();
            RecordedClassLoader init = type.equals("jdk.ClassLoad") ? e.getValue("initiatingClassLoader") : null;
            String initiating = init == null || init.getType() == null ? "bootstrap" : init.getType().getName();
            if (isJdkOrApp(loader)) {
                StringBuilder sb = new StringBuilder();
                StringBuilder pFrames = new StringBuilder();
                boolean byDesign = false, teardown = false, phaseB = false, customise = false;
                String name = c.getName();
                boolean hidden = name.contains("LambdaForm$") || name.contains("$$Lambda");
                if (e.getStackTrace() != null) {
                    for (var f : e.getStackTrace().getFrames()) {
                        String cls = f.getMethod().getType().getName(), m = f.getMethod().getName();
                        // the design's parent-owned supertype step (Adapter.initiate on a java.* name, or on a class
                        // the parent loader defined before: a ClassLoad only) and P's own thread teardown (after the
                        // loop, nothing held) are expected
                        byDesign |= m.equals("initiate") && cls.startsWith("net.dnlayu.fastboot.prefetch.")
                                && (!loader.endsWith("AppClassLoader")
                                        || type.equals("jdk.ClassLoad") && !definedOnP.contains(name));
                        customise |= cls.equals("java.lang.invoke.MethodHandle") && m.equals("customize");
                        if (cls.startsWith("net.dnlayu.fastboot.prefetch.") && pFrames.length() < 600) {
                            pFrames.append(pFrames.length() > 0 ? " < " : "").append(cls.replaceAll(".*\\.", ""))
                                    .append('.').append(m).append(':').append(f.getLineNumber());
                        }
                        teardown |= cls.equals("java.lang.Thread") && m.equals("exit");
                        // phase B (under L(Y)): the adapter's define-side methods
                        phaseB |= cls.matches("net\\.dnlayu\\.fastboot\\.prefetch\\.(k|cp|ml)\\..*") && PHASE_B.contains(m);
                        if (sb.length() < 400) {
                            sb.append(sb.length() > 0 ? " < " : "").append(cls.replaceAll(".*\\.", "")).append('.').append(m);
                        }
                    }
                }
                if (hidden) {
                    customised += customise ? 1 : 0;
                    drift.merge(type.substring(4) + " hidden class " + name.replaceAll("[.+]0x[0-9a-f]+$", "")
                            + (customise ? " (method-handle customisation)" : " (linkage)") + " at P frames [" + pFrames
                            + "]", 1, Integer::sum);
                    continue;
                }
                if (byDesign) {
                    initiated.add(c.getName());
                    continue;
                }
                if (teardown) {
                    exitClasses.add(c.getName());
                    continue;
                }
                if (!phaseB && !loader.endsWith("AppClassLoader") && sb.indexOf("PLoop.") >= 0) {
                    // a JDK class the boot/platform loader loads for JDK code P runs outside phase B (P owns no monitor;
                    // no Java code of any loader runs): not a hazard, reported (P3's G3 uses the same rule)
                    phaseAJdk.add(c.getName());
                    continue;
                }
                drift.merge(type.substring(4) + " " + c.getName() + " (defined by " + loader + ", initiated by " + initiating + ")"
                        + (sb.length() > 0 ? " at " + sb : ""), 1, Integer::sum);
            } else {
                targets++;
            }
        }
        List<String> inits = new ArrayList<>();
        for (String line : Files.readAllLines(xlog)) {
            if (line.matches(".*by thread \"FastBoot prefetch [0-9]+\".*") && line.contains("Initializing ")) {
                String n = line.replaceAll(".*Initializing '([^']*)'.*", "$1").replace('/', '.');
                if (exitClasses.contains(n)) {
                    continue;
                }
                inits.add(line.substring(line.indexOf("Initializing ")).replaceAll(" \\(0x[0-9a-f]+\\)", ""));
            }
        }
        if (control) {
            if (customised == 0) {
                System.out.println("FAIL: positive control " + label + ": no method-handle customisation on P's threads (the"
                        + " drift check would not see the hazard the pre-warm removes; bulk list too small?)");
                System.exit(1);
            }
            System.out.println("PASS: positive control " + label + ": without the pre-warm the JDK customised " + customised
                    + " method handle(s) on P, and the drift check reports them");
            return;
        }
        if (!sawP) {
            System.out.println("FAIL: closure drift " + label + ": no class event on a P thread at all (recording not on?)");
            System.exit(1);
        }
        if (!drift.isEmpty() || !inits.isEmpty()) {
            System.out.println("FAIL: closure drift " + label + ": P loaded or initialised classes outside its closure:");
            drift.forEach((k, v) -> System.out.println("  " + k + (v > 1 ? " x" + v : "")));
            inits.forEach(s -> System.out.println("  class+init " + s));
            System.exit(1);
        }
        System.out.println("PASS: closure drift " + label + ": P threads: " + pEvents + " class events, all " + targets
                + " defined by the game loader; 0 JDK/FastBoot loads, 0 initialisations (expected: "
                + initiated.size() + " java.* supertypes initiated by design, " + exitClasses.size() + " JDK classes at P's thread exit, "
                + phaseAJdk.size() + " JDK classes loaded outside phase B" + (phaseAJdk.isEmpty() ? "" : " " + phaseAJdk) + ")");
    }

    static final java.util.Set<String> PHASE_B = java.util.Set.of("define", "beforeDefine", "afterDefine", "findLoaded",
            "rowsChanged", "count", "trySetPackageModule");

    static boolean isJdkOrApp(String loader) {
        return loader.equals("bootstrap") || loader.equals("jdk.internal.loader.ClassLoaders$PlatformClassLoader")
                || loader.equals("jdk.internal.loader.ClassLoaders$AppClassLoader");
    }
}
