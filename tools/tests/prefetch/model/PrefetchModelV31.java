// FastBoot prefetch design v3.1 lock model (tools/prefetch-model/v31/model on design/prefetch-2.0-v3.2), copied unchanged
// for the P2-PLAN §5 "model" regression set (tools/tests/run.sh prefetch-model). Not product code.
// Throwaway model for FastBoot prefetch design v3.1 (DESIGN-v3.1.md, section S). Not product code.
// Run: java -cp asm.jar PrefetchModelV31.java <rounds> <seed> [adversary|trackerAdversary] [modes]
//
// v3.1 additions over PrefetchModelV3 (path ML, NeoForge 1.21.1-1.21.8):
//   * the game's load path takes Mixin's ModLauncherClassTracker monitors inside transform, under L(Y), before the
//     define: INVALID (handlesClass: invalidClasses.contains) and TRACKER (processClass: loadedClasses.add). Both
//     holders run nothing else (leaves).
//   * SPLIT_V31: v3 plus P taking INVALID then TRACKER in phase B, under L(Y), immediately before its define - the
//     same write, in the same order and lock context as the game (v3 did the write after the define, holding nothing).
//   * 'trackerAdversary' (negative control for the leaf assumption): a game thread holds TRACKER while loading a
//     class just ahead of main. Real loadedClasses holders never do this; the run shows what the assumption buys.
//
// v3 additions over PrefetchModelV2 (the R2 review's point that the v2 model had no JVM-level up-calls):
//   * "signed" classes (5%): the stock loader verifies them with provider code that takes a monitor PROVQ and, on
//     every 7th, loads another game class while holding it (O6: a mod-replaced "SUN" provider). v2's phase A on
//     P ran that provider code (digest looked up by name); v3's phase A uses the JDK's own verifier: no PROVQ.
//   * "event" classes (2%): defining them runs a Java up-call inside defineClass (JFR eager instrumentation, N3):
//     it takes a monitor JFRQ and loads another game class, under L(Y). v2 admitted them; v3's Ad8 excludes them.
//   * every define takes a leaf monitor CLASSES (ClassLoader.addClass, N4); its holder runs nothing else.
//   * the adversary game thread rotates four schedules: APPENDER, URLQ, PROVQ, JFRQ held while loading ahead.
// New modes: SPLIT_V3 (v3 admission + JDK-only signed path), SPLIT_V3_NO_PREINIT (negative control).
//
// Extends v1's PrefetchModel (tools/prefetch-model/PrefetchModel.java) with the callback paths Sol's review
// found on the real loaders, all reached while the loader holds L(Y) on the stock path:
//   * loader logging into a synchronized appender (monitor APPENDER), every 25th class        (finding 4)
//   * a URL-handler / provider monitor (URLQ) while opening a code source, every 40th class   (finding 5)
//   * frame recomputation for "frame" classes (3%): enters the Mixin-like monitor M (generator)
//     and loads an arbitrary method-body type A, both under L(Y)                             (finding 3)
//   * a cold helper class whose <clinit> loads a game class, on a rare branch (1% of classes) (findings 6, 9)
//   * the Mixin-like transformer M for every class; targeted classes (5%) nested-load nearby classes under M.
// With 'adversary', one more game thread runs Sol's schedules alternately: it holds APPENDER and loads a class (an
// appender or filter that formats with a class load), or holds URLQ and loads a class (a URL handler that does).
// A third game thread ("worker") loads every 3rd class, like NeoForge's mod-construction workers.
//
// Modes:
//   OFF    - no prefetch.
//   NAIVE  - P = Class.forName(n, false, loader) (the oracle).
//   GATED  - v1: a gate in the Mixin reference; P still runs loadClass, so every other callback runs under L(Y).
//   SPLIT  - v2: P never calls loadClass for a list entry. Phase A (nothing held): the loader's own pre-define
//            byte function, which runs the logging / URL / helper callbacks but not M. Admission comes from a
//            snapshot (targeted and processor-selected "frame" classes are never admitted). Every direct supertype
//            must already be in the loader's dictionary (findLoadedClass), else P defines it first (if admitted)
//            or defers. Phase B: synchronized (L(Y)) { if (findLoadedClass(Y) == null) defineClass(Y) } - no
//            callback. The closure (the helper classes) is initialised by the main thread before P starts.
//   SPLIT_NO_PREINIT - SPLIT without the closure pre-initialisation (negative control for the init rule).
// Detection: ThreadMXBean monitor/ownable cycles with exact ring extraction, plus a 15 s no-progress watchdog
// (class-initialisation waits are not monitor cycles). Also reports whether P ever entered M, and samples P
// being BLOCKED while holding a monitor.
import java.lang.management.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.objectweb.asm.*;

public class PrefetchModelV31 {
    static boolean ADVERSARY = false;
    static final ThreadMXBean TMX = ManagementFactory.getThreadMXBean();
    static final ThreadLocal<Boolean> IS_P = ThreadLocal.withInitial(() -> false);
    static final int HELPERS = 5;
    static final long WATCHDOG_NS = Long.getLong("watchdogSeconds", 15) * 1_000_000_000L;

    static void spin(long ns) { long e = System.nanoTime() + ns; while (System.nanoTime() < e) Thread.onSpinWait(); }

    // distinct monitor classes so the hold-and-wait samples name the monitor
    static final class Appender {} static final class UrlHandler {} static final class Provider {}
    static final class JfrUpcall {} static final class AddClassLeaf {} static final class MixinM {}
    static final class TrackerLeaf {} static final class InvalidLeaf {}
    static final class World {
        final int n; final String pkg; final String[] names, superOf; final String[][] ifaces;
        final boolean[] targeted, frame, rare, signed, event; final Map<String, Integer> idx = new HashMap<>();
        final Map<String, byte[]> bytes = new HashMap<>();
        final Object APPENDER = new Appender(), URLQ = new UrlHandler();   // per round: a hung round can't poison the next
        final Object PROVQ = new Provider(), JFRQ = new JfrUpcall(), CLASSES = new AddClassLeaf();
        final Object TRACKER = new TrackerLeaf(), INVALID = new InvalidLeaf();
        World(int n, Random r, String pkg) {
            this.n = n; this.pkg = pkg;
            names = new String[n]; superOf = new String[n]; ifaces = new String[n][];
            targeted = new boolean[n]; frame = new boolean[n]; rare = new boolean[n]; signed = new boolean[n]; event = new boolean[n];
            for (int i = 0; i < n; i++) { names[i] = pkg + ".C" + i; idx.put(names[i], i); }
            List<String> itf = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                boolean isItf = i > 0 && r.nextDouble() < 0.08;
                targeted[i] = r.nextDouble() < 0.05; frame[i] = !targeted[i] && r.nextDouble() < 0.03; rare[i] = r.nextDouble() < 0.01;
                signed[i] = r.nextDouble() < 0.05; event[i] = r.nextDouble() < 0.02;
                if (isItf) { superOf[i] = null; ifaces[i] = new String[0]; itf.add(names[i]); bytes.put(names[i], gen(names[i], null, ifaces[i], true)); continue; }
                superOf[i] = (i > 0 && r.nextDouble() < 0.6) ? names[Math.max(0, i - 1 - r.nextInt(Math.min(i, 40)))] : null;
                if (superOf[i] != null && w_isItf(superOf[i])) superOf[i] = null;
                ifaces[i] = (!itf.isEmpty() && r.nextDouble() < 0.2) ? new String[]{itf.get(r.nextInt(itf.size()))} : new String[0];
                bytes.put(names[i], gen(names[i], superOf[i], ifaces[i], false));
            }
        }
        final Set<String> itfNames = new HashSet<>();
        boolean w_isItf(String s) { return itfNames.contains(s); }
        byte[] gen(String name, String sup, String[] itf, boolean isItf) {
            if (isItf) itfNames.add(name);
            ClassWriter cw = new ClassWriter(0);
            String s = sup == null ? "java/lang/Object" : sup.replace('.', '/');
            String[] is = Arrays.stream(itf).map(x -> x.replace('.', '/')).toArray(String[]::new);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | (isItf ? Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT : 0), name.replace('.', '/'), null, s, is);
            if (!isItf) {
                MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
                mv.visitCode(); mv.visitVarInsn(Opcodes.ALOAD, 0); mv.visitMethodInsn(Opcodes.INVOKESPECIAL, s, "<init>", "()V", false);
                mv.visitInsn(Opcodes.RETURN); mv.visitMaxs(1, 1); mv.visitEnd();
            }
            cw.visitEnd(); return cw.toByteArray();
        }
        String[] supers(int i) {
            List<String> l = new ArrayList<>(); if (superOf[i] != null) l.add(superOf[i]); l.addAll(Arrays.asList(ifaces[i])); return l.toArray(new String[0]);
        }
    }

    /** Helper classes (loader-internal helpers in the real closure). Their <clinit> loads a game class. */
    static final class HelperLoader extends ClassLoader {
        static { registerAsParallelCapable(); }
        final Map<String, byte[]> h = new HashMap<>();
        HelperLoader(String pkg, String[] targets) {
            super(PrefetchModelV31.class.getClassLoader());
            for (int k = 0; k < HELPERS; k++) h.put(pkg + ".H" + k, helper(pkg + ".H" + k, targets[k]));
        }
        static byte[] helper(String name, String target) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            mv.visitCode();
            mv.visitLdcInsn(target);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "PrefetchModelV3", "helperInit", "(Ljava/lang/String;)V", false);
            mv.visitInsn(Opcodes.RETURN); mv.visitMaxs(1, 0); mv.visitEnd(); cw.visitEnd();
            return cw.toByteArray();
        }
        @Override protected Class<?> loadClass(String n, boolean r) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(n)) {
                Class<?> c = findLoadedClass(n);
                if (c != null) return c;
                byte[] b = h.get(n);
                if (b == null) return super.loadClass(n, r);
                return defineClass(n, b, 0, b.length);
            }
        }
    }
    static volatile GameLoader CURRENT;
    public static void helperInit(String target) {
        spin(200_000);
        try { Class.forName(target, false, CURRENT); } catch (Throwable ignored) { }
    }

    static final class GameLoader extends ClassLoader {
        static { registerAsParallelCapable(); }
        final World w; final Object M; final HelperLoader helpers; final Random r;
        final AtomicLong pEnteredM = new AtomicLong();
        volatile boolean gated;           // v1 gate in the Mixin reference
        volatile Set<String> gateDone;
        GameLoader(World w, Object M, HelperLoader helpers, long seed) {
            super(PrefetchModelV31.class.getClassLoader()); this.w = w; this.M = M; this.helpers = helpers; this.r = new Random(seed);
        }
        /** The loader's pre-define byte function (Knot getPreMixinClassBytes / FML getClassBytes). Callbacks inside. */
        byte[] preDefineBytes(String name) {
            int i = w.idx.get(name);
            spin(1_000);                                                    // read bytes
            if (i % 40 == 0) synchronized (w.URLQ) { spin(3_000); }           // URL handler / provider monitor
            if (i % 25 == 0) synchronized (w.APPENDER) { spin(3_000); }       // loader DEBUG line -> appender
            if (w.signed[i]) {
                if (IS_P.get() && V3_P) spin(2_000);                         // v3: JDK verifier, internal Sun digest
                else providerDigest(i);                                      // stock loader / v2 P: provider by name
            }
            if (w.rare[i]) {                                                // cold helper on a rare branch
                try { Class.forName(w.pkg + ".H" + (i % HELPERS), true, helpers); } catch (Throwable ignored) { }
            }
            return w.bytes.get(name);
        }
        void providerDigest(int i) {
            synchronized (w.PROVQ) {
                spin(2_000);
                if (i % 7 == 0) { try { Class.forName(w.names[(i * 31 + 7) % w.n], false, this); } catch (Throwable ignored) { } }
            }
        }
        /** The JVM tail of every define: ClassLoader.addClass (leaf), then the JFR eager-instrumentation up-call. */
        Class<?> jvmDefine(String name, byte[] b) {
            int i = w.idx.get(name);
            synchronized (w.CLASSES) { spin(300); }
            Class<?> c = defineClass(name, b, 0, b.length);
            if (w.event[i]) synchronized (w.JFRQ) {
                spin(2_000);
                try { Class.forName(w.names[(i * 13 + 5) % w.n], false, this); } catch (Throwable ignored) { }
            }
            return c;
        }
        void mixin(String name) {
            int i = w.idx.get(name);
            if (gated && IS_P.get()) {                                       // v1 gate: never enter M on P
                if (w.targeted[i]) throw BackOff.I;
                for (String s : w.supers(i)) if (!gateDone.contains(s)) throw BackOff.I;
                return;
            }
            synchronized (M) {
                if (IS_P.get()) pEnteredM.incrementAndGet();
                spin(2_000);
                if (w.targeted[i]) {
                    for (int k = 0; k < 3; k++) {
                        int j = Math.min(w.n - 1, i + 1 + r.nextInt(30));
                        try { Class.forName(w.names[j], false, this); } catch (Throwable ignored) { }
                    }
                    spin(20_000);
                }
            }
        }
        void frames(String name) {                                           // FML frame recomputation path
            int i = w.idx.get(name);
            if (!w.frame[i]) return;
            if (gated && IS_P.get()) { /* v1's gate is not on this path (Sol finding 3) */ }
            synchronized (M) {                                              // FMLMixinGeneratingClassProcessor
                if (IS_P.get()) pEnteredM.incrementAndGet();
                spin(2_000);
            }
            int a = (i * 7919 + 13) % w.n;                                   // a method-body type A
            try { Class.forName(w.names[a], false, this); } catch (Throwable ignored) { }  // ModLauncher Class.forName fallback
        }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c != null) return c;
                byte[] b = w.bytes.get(name);
                if (b == null) return super.loadClass(name, resolve);
                b = preDefineBytes(name);                                    // stock: callbacks under L(Y)
                synchronized (w.INVALID) { spin(100); }                      // tracker.handlesClass: invalidClasses
                mixin(name);                                                 // stock: M under L(Y)
                frames(name);
                synchronized (w.TRACKER) { spin(200); }                      // tracker.processClass: loadedClasses.add
                c = jvmDefine(name, b);                                      // JVM: supertypes via loadClass
                if (IS_P.get()) DEF_BY_P.incrementAndGet();
                return c;
            }
        }
        // ---- v2 phase-B primitives (Knot: getClassLoadingLockFwd / findLoadedClassFwd / defineClassFwd) ----
        Object lockFwd(String n) { return getClassLoadingLock(n); }
        Class<?> findLoadedFwd(String n) { return findLoadedClass(n); }
        Class<?> defineFwd(String n, byte[] b) { return jvmDefine(n, b); }
    }
    static final AtomicLong DEF_BY_P = new AtomicLong();

    static final class BackOff extends RuntimeException { static final BackOff I = new BackOff(); BackOff() { super(null, null, false, false); } }

    enum Mode { OFF, NAIVE, GATED, SPLIT, SPLIT_NO_PREINIT, SPLIT_V3, SPLIT_V3_NO_PREINIT, SPLIT_V31 }
    static boolean TRACKER_ADV = false; static volatile boolean V31_P;
    static volatile boolean V3_P;
    record Result(boolean dl, boolean pInCycle, boolean watchdog, long pEnteredM, String cycle) {}
    static final Map<String, Integer> HOLD_AND_WAIT = new ConcurrentSkipListMap<>();
    static final Set<Long> OLD = ConcurrentHashMap.newKeySet();

    static Result round(Mode mode, long seed, int n) throws Exception {
        Random r = new Random(seed);
        String pkg = "m" + Long.toHexString(seed & 0xffffff) + mode.ordinal();
        World w = new World(n, r, pkg);
        String[] ht = new String[HELPERS];
        for (int k = 0; k < HELPERS; k++) ht[k] = w.names[r.nextInt(n)];
        HelperLoader hl = new HelperLoader(pkg, ht);
        GameLoader loader = new GameLoader(w, new MixinM(), hl, seed ^ 0x5DEECE66DL);
        CURRENT = loader;
        Set<String> done = ConcurrentHashMap.newKeySet();
        loader.gated = mode == Mode.GATED; loader.gateDone = done;
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> game = new ArrayList<>();
        AtomicInteger mainCursor = new AtomicInteger();
        V3_P = mode == Mode.SPLIT_V3 || mode == Mode.SPLIT_V3_NO_PREINIT || mode == Mode.SPLIT_V31;
        V31_P = mode == Mode.SPLIT_V31;
        if (mode == Mode.SPLIT || mode == Mode.SPLIT_V3 || mode == Mode.SPLIT_V31) {                    // closure pre-initialised at Main HEAD,
            for (int k = 0; k < HELPERS; k++) try { Class.forName(pkg + ".H" + k, true, hl); } catch (Throwable ignored) { }
        }                                                                     // before P (and here before the other threads)
        game.add(new Thread(() -> {
            for (int i = 0; i < n; i++) { mainCursor.set(i); try { Class.forName(w.names[i], false, loader); } catch (Throwable ignored) { } spin(15_000); }
        }, "main"));
        game.add(new Thread(() -> { for (int i = 1; i < n; i += 3) { try { Class.forName(w.names[i], false, loader); } catch (Throwable ignored) { } spin(25_000); } }, "worker"));
        if (ADVERSARY) {
            // one adversary game thread, alternating Sol's two schedules: hold the appender monitor (or the URL-handler
            // monitor) and load a class just ahead of main, i.e. where P is working. One thread, so the two adversary
            // schedules cannot deadlock each other; the game's own hazard (adversary vs main/worker) remains.
            game.add(new Thread(() -> {
                Random ar = new Random(seed + 99);
                int k = 0;
                while (!stop.get() && mainCursor.get() < n - 1) {
                    int j = Math.min(n - 1, mainCursor.get() + 60 + ar.nextInt(140));
                    Object q = TRACKER_ADV ? w.TRACKER : switch (k++ & 3) { case 0 -> w.APPENDER; case 1 -> w.URLQ; case 2 -> w.PROVQ; default -> w.JFRQ; };
                    synchronized (q) { try { Class.forName(w.names[j], false, loader); } catch (Throwable ignored) { } }
                    spin(30_000);
                }
            }, "adversary-game"));
        }
        List<Thread> pf = new ArrayList<>();
        AtomicInteger cursor = new AtomicInteger();
        for (int t = 0; t < (mode == Mode.OFF ? 0 : 2); t++) {
            pf.add(new Thread(() -> {
                IS_P.set(true);
                if (mode == Mode.NAIVE || mode == Mode.GATED) {
                    int i;
                    ArrayDeque<Integer> deferred = new ArrayDeque<>();
                    while (!stop.get() && ((i = cursor.getAndIncrement()) < n || !deferred.isEmpty())) {
                        if (i >= n) { i = deferred.poll(); spin(20_000); }
                        try { Class.forName(w.names[i], false, loader); done.add(w.names[i]); }
                        catch (Throwable e) { if (mode == Mode.GATED && deferred.size() < n) deferred.add(i); }
                        if (mode == Mode.GATED && deferred.size() > 200) deferred.poll();
                    }
                } else {
                    split(w, loader, cursor, stop, V3_P);
                }
            }, "prefetch-" + t));
        }
        for (Thread t : pf) { t.setDaemon(true); t.start(); }
        for (Thread t : game) { t.setDaemon(true); t.start(); }
        long[] pIds = pf.stream().mapToLong(Thread::threadId).toArray();
        long last = System.nanoTime(); int lastCur = -1;
        String cycle = null; boolean dl = false, pIn = false, wd = false;
        while (game.get(0).isAlive() || game.get(1).isAlive()) {
            long[] all = TMX.findDeadlockedThreads();
            long[] ids = all == null ? null : Arrays.stream(all).filter(x -> !OLD.contains(x)).toArray();
            if (ids != null && ids.length > 0) {
                for (long x : ids) OLD.add(x);
                Map<Long, ThreadInfo> by = new HashMap<>();
                for (ThreadInfo ti : TMX.getThreadInfo(ids)) by.put(ti.getThreadId(), ti);
                long cur = ids[0]; Set<Long> seen = new LinkedHashSet<>();
                while (by.containsKey(cur) && seen.add(cur)) cur = by.get(cur).getLockOwnerId();
                List<String> ring = new ArrayList<>(); boolean in = false;
                for (long x : seen) { in |= x == cur; if (in) { ThreadInfo ti = by.get(x); ring.add(ti.getThreadName() + " waits " + ti.getLockName().replaceAll("@.*", "").replaceAll(".*\\$", "") + " held by " + ti.getLockOwnerName()); } }
                pIn = ring.stream().anyMatch(x -> x.startsWith("prefetch"));
                dl = true; cycle = String.join("; ", ring); break;
            }
            int c = mainCursor.get();
            if (c != lastCur) { lastCur = c; last = System.nanoTime(); }
            else if (System.nanoTime() - last > WATCHDOG_NS) {
                dl = true; wd = true;
                StringBuilder sb = new StringBuilder("no progress " + WATCHDOG_NS / 1_000_000_000L + " s:");
                for (Thread t : game) if (t.isAlive()) sb.append(' ').append(t.getName()).append('=').append(t.getState());
                Set<Long> pSet = new HashSet<>(); for (long x : pIds) pSet.add(x);
                for (Thread t : pf) if (t.isAlive()) sb.append(' ').append(t.getName()).append('=').append(t.getState());
                for (ThreadInfo ti : TMX.getThreadInfo(TMX.getAllThreadIds(), true, true)) {
                    if (ti == null) continue;
                    if (pSet.contains(ti.getLockOwnerId())) { pIn = true; sb.append(" [").append(ti.getThreadName()).append(" waits ").append(ti.getLockName().replaceAll("@.*", "")).append(" owned by ").append(ti.getLockOwnerName()).append(']'); }
                }
                cycle = sb.toString(); break;
            }
            for (ThreadInfo ti : TMX.getThreadInfo(pIds, true, false))
                if (ti != null && ti.getThreadState() == Thread.State.BLOCKED && ti.getLockedMonitors().length > 0)
                    HOLD_AND_WAIT.merge(mode + ": P BLOCKED on " + ti.getLockInfo().getClassName().replaceAll(".*\\$", "") + " holding " + Arrays.stream(ti.getLockedMonitors()).map(m -> m.getClassName().replaceAll(".*\\$", "").replace("java.lang.Object", "L(name)")).sorted().toList(), 1, Integer::sum);
            Thread.sleep(1);
        }
        stop.set(true);
        return new Result(dl, pIn, wd, loader.pEnteredM.get(), cycle);
    }
    static volatile CountDownLatch PSTART = new CountDownLatch(0);

    /** v2: phase A outside any lock, admission from the snapshot, supertypes first, phase B with no callback. */
    static void split(World w, GameLoader l, AtomicInteger cursor, AtomicBoolean stop, boolean v3) {
        ArrayDeque<Integer> deferred = new ArrayDeque<>();
        while (!stop.get()) {
            int i = cursor.getAndIncrement();
            if (i >= w.n) { if (deferred.isEmpty()) return; i = deferred.poll(); spin(20_000); }
            if (!splitOne(w, l, i, 0, v3)) { if (deferred.size() < w.n) deferred.add(i); }
        }
    }
    static boolean admitted(World w, int i, boolean v3) {                   // snapshot: Mixin + processors
        return !w.targeted[i] && !w.frame[i] && !(v3 && w.event[i]);       // v3 Ad8: no jdk.internal.event.Event subclass
    }
    static boolean splitOne(World w, GameLoader l, int i, int depth, boolean v3) {
        String y = w.names[i];
        if (l.findLoadedFwd(y) != null) return true;
        if (!admitted(w, i, v3) || depth > 64) return false;
        for (String s : w.supers(i)) {                                      // every direct supertype in the dictionary
            if (l.findLoadedFwd(s) == null && !splitOne(w, l, w.idx.get(s), depth + 1, v3)) return false;
        }
        byte[] b = l.preDefineBytes(y);                                    // phase A: nothing held
        synchronized (l.lockFwd(y)) {                                       // phase B
            if (l.findLoadedFwd(y) == null) {
                if (V31_P) {                                                // v3.1 ML: the game's own tracker reads/write,
                    synchronized (w.INVALID) { spin(100); }                 // same order, under L(Y), before the define
                    synchronized (w.TRACKER) { spin(200); }
                }
                l.defineFwd(y, b); DEF_BY_P.incrementAndGet();
            }
        }
        return true;
    }

    public static void main(String[] a) throws Exception {
        int rounds = a.length > 0 ? Integer.parseInt(a[0]) : 20;
        long seed0 = a.length > 1 ? Long.parseLong(a[1]) : 1;
        ADVERSARY = a.length > 2 && (a[2].equals("adversary") || a[2].equals("trackerAdversary"));
        TRACKER_ADV = a.length > 2 && a[2].equals("trackerAdversary");
        List<Mode> modes = a.length > 3 ? Arrays.stream(a[3].split(",")).map(Mode::valueOf).toList() : List.of(Mode.values());
        int n = 3000;
        System.out.println("java " + Runtime.version() + "; game threads: main + worker" + (ADVERSARY ? (TRACKER_ADV ? " + adversary-game holding TRACKER" : " + adversary-game") : "") + "; classes/round " + n + "; prefetch threads 2");
        for (Mode mode : modes) {
            int dl = 0, pIn = 0, wd = 0; long enteredM = 0; String first = null, firstP = null;
            DEF_BY_P.set(0); long t0 = System.nanoTime();
            for (int r = 0; r < rounds; r++) {
                Result res = round(mode, seed0 * 1_000_003L + r, n);
                if (res.dl()) { dl++; if (first == null) first = res.cycle(); }
                if (res.pInCycle()) { pIn++; if (firstP == null) firstP = res.cycle(); }
                if (res.watchdog()) wd++;
                enteredM += res.pEnteredM();
            }
            System.out.printf("%s: hung rounds %d/%d (watchdog %d); rounds with P in the cycle %d; P entered M %d; classes defined by P %d of %d; %.1f s%n",
                    mode, dl, rounds, wd, pIn, enteredM, DEF_BY_P.get(), (long) rounds * n, (System.nanoTime() - t0) / 1e9);
            if (firstP != null) System.out.println("  first cycle with P: " + firstP);
            else if (first != null) System.out.println("  first cycle (game threads only): " + first);
        }
        System.out.println("P BLOCKED while holding a monitor (1 ms samples): " + (HOLD_AND_WAIT.isEmpty() ? "none" : HOLD_AND_WAIT));
        System.exit(0);
    }
}
