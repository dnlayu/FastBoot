// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P's loop (design §3.3). For each list entry Y in recorded order, with deferred entries retried every 20 ms:
 * cheap checks with no lock; phase A with no lock (final bytes, FastBoot's own parse, Ad11/Ad12, path rules,
 * supertypes first to depth 64, Ad8, path deferrals, ML's package step last); phase B under L(Y) (R-rows,
 * {@code findLoadedClass}, the path's JDK define). Any exception: count it, skip Y, never retry. P never logs.
 *
 * <p>Stop at the first of: the startup reload done (render thread), the time cap after {@code Main} HEAD, the list
 * and the deferred queue both empty, a {@link VirtualMachineError}, 50 errors, an R-row change. P stops between
 * classes only, never inside phase B (and never between ML's package step and phase B).
 *
 * <p>R4 finding 4: this class and everything it references are on FastBoot's static P-closure, initialised on M0 at
 * U4; no lambdas or {@code invokedynamic}; catch handlers sit outside {@code synchronized (L(Y))}.
 */
public final class PLoop implements Runnable {
    /** Path gates start with this character (never part of a binary name); anything else is a supertype name. */
    public static final char GATE = '\u0001';
    public static final int MAX_DEPTH = 64;
    public static final int MAX_ERRORS = 50;
    static final long SCAN_NANOS = 20_000_000L;
    /** Time cap: auto = clamp(1.5 x recorded reload done, 120 s, 600 s). */
    public static final long CAP_FLOOR_SECONDS = 120;
    public static final long CAP_CEILING_SECONDS = 600;

    public static final int RUNNING = 0;
    public static final int RELOAD_DONE = 1;
    public static final int TIME_CAP = 2;
    public static final int LIST_DONE = 3;
    public static final int VM_ERROR = 4;
    public static final int ERRORS = 5;
    public static final int R_ROW = 6;
    public static final int FAILED = 7;
    static final String[] STOP_NAMES = {"running", "reload done", "time cap", "list done", "VM error", "50 errors",
            "loader state changed", "internal error"};

    private final Adapter adapter;
    private final MixinReplica mixin;
    private final String[] list;
    private final Env env;
    public final Stats stats;
    private final Class<?> eventClass;
    private final long deadlineNanos;
    private final int threads;
    private final AtomicInteger cursor = new AtomicInteger();
    private final AtomicInteger started = new AtomicInteger();
    private final AtomicInteger live = new AtomicInteger();
    private final AtomicInteger stop = new AtomicInteger(RUNNING);
    private final AtomicLong nextScan = new AtomicLong();
    private final ConcurrentHashMap<String, Integer> admission = new ConcurrentHashMap<String, Integer>();
    /** P-private monitor over the deferral state below. */
    private final Object deferLock = new Object();
    private final HashMap<String, IntBag> waiting = new HashMap<String, IntBag>();
    private final ArrayDeque<Integer> ready = new ArrayDeque<Integer>();
    private int waitingCount;
    private volatile boolean mainPassDone;
    private volatile long finishedNanos;

    /** A growable int list (no boxing per deferred entry). */
    static final class IntBag {
        int[] items = new int[4];
        int size;

        void add(int v) {
            if (size == items.length) {
                int[] n = new int[size * 2];
                System.arraycopy(items, 0, n, 0, size);
                items = n;
            }
            items[size++] = v;
        }
    }

    public PLoop(Adapter adapter, MixinReplica mixin, String[] list, Env env, Stats stats, Class<?> eventClass,
            long deadlineNanos, int threads) {
        this.adapter = adapter;
        this.mixin = mixin;
        this.list = list;
        this.env = env;
        this.stats = stats;
        this.eventClass = eventClass;
        this.deadlineNanos = deadlineNanos;
        this.threads = threads;
    }

    /**
     * The time cap after {@code Main} HEAD: {@code configured} seconds when set (prefetch_stop_seconds), else auto =
     * 1.5 x the record launch's reload-done time, at least 120 s and at most 600 s. The floor keeps the design's
     * liveness backstop; the scaling keeps the gain on slow machines and big packs, where the startup load itself
     * takes minutes; the ceiling bounds a list recorded on an outlier launch.
     */
    public static long capSeconds(int configured, long recordedReloadDoneMillis) {
        if (configured > 0) {
            return configured;
        }
        long scaled = recordedReloadDoneMillis > 0 ? (recordedReloadDoneMillis * 3L / 2L + 999L) / 1000L : 0L;
        return Math.max(CAP_FLOOR_SECONDS, Math.min(CAP_CEILING_SECONDS, scaled));
    }

    /** M0 at U7: starts the first P thread (it prepares the NH rule, then starts the others). */
    public void start() {
        live.incrementAndGet();
        startThread(0);
    }

    private void startThread(int id) {
        Thread t = new Thread(this, "FastBoot prefetch ".concat(Integer.toString(id)));
        t.setDaemon(true);
        t.setContextClassLoader(ClassLoader.getPlatformClassLoader());
        t.start();
    }

    /** Render thread (reload done) or anyone: stop at the next class boundary. The first reason wins. */
    public void requestStop(int reason) {
        stop.compareAndSet(RUNNING, reason);
    }

    public int stopReason() {
        return stop.get();
    }

    public static String stopName(int reason) {
        return reason >= 0 && reason < STOP_NAMES.length ? STOP_NAMES[reason] : "?";
    }

    /** True once every P thread has left the loop. */
    public boolean finished() {
        return finishedNanos != 0;
    }

    public int listSize() {
        return list.length;
    }

    /** Entries still waiting on a gate (DEBUG and the re-record rule). */
    public int stillDeferred() {
        synchronized (deferLock) {
            return waitingCount;
        }
    }

    @Override
    public void run() {
        int id = started.getAndIncrement();
        try {
            if (id == 0) {
                prepareNestHosts();
                for (int i = 1; i < threads; i++) {
                    live.incrementAndGet();
                    startThread(i);
                }
            }
            loop();
        } catch (VirtualMachineError e) {
            requestStop(VM_ERROR);
        } catch (Throwable t) {
            requestStop(FAILED);
            noteError(null, t);
        } finally {
            if (live.decrementAndGet() == 0) {
                finishedNanos = System.nanoTime() | 1L;
                try {
                    adapter.close();
                } catch (Throwable ignored) {
                    // P never logs; the handles are read-only
                }
            }
        }
    }

    /** NH rule part 2 (v2 §5.3): the NestHost attribute of every Mixin target, read on P before the loop. */
    private void prepareNestHosts() {
        Set<String> nh = new HashSet<String>(mixin.potentialNestHosts);
        for (String t : mixin.targetArray()) {
            if (stop.get() != RUNNING) {
                return;
            }
            try {
                byte[] b = adapter.finalBytes(t);
                if (b != null) {
                    ClassFile cf = ClassFile.parse(b, true);
                    if (cf.ok && cf.nestHost != null) {
                        nh.add(cf.nestHost);
                    }
                }
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable e) {
                // a target without readable bytes contributes its name prefixes only
            }
        }
        mixin.potentialNestHosts = Collections.unmodifiableSet(nh);
    }

    private void loop() throws InterruptedException {
        while (stop.get() == RUNNING) {
            if (System.nanoTime() - deadlineNanos > 0) {
                requestStop(TIME_CAP);
                break;
            }
            maybeScan();
            int i = next();
            if (i < 0) {
                synchronized (deferLock) {
                    if (mainPassDone && waitingCount == 0 && ready.isEmpty()) {
                        requestStop(LIST_DONE);
                        break;
                    }
                }
                Thread.sleep(5L);
                continue;
            }
            String gate = process(list[i], 0, true);
            if (gate != null) {
                defer(i, gate);
            }
            if (stats.errors.get() >= MAX_ERRORS) {
                requestStop(ERRORS);
            }
        }
    }

    private int next() {
        synchronized (deferLock) {
            Integer r = ready.poll();
            if (r != null) {
                return r.intValue();
            }
        }
        if (cursor.get() < list.length) {
            int i = cursor.getAndIncrement();
            if (i < list.length) {
                return i;
            }
        }
        mainPassDone = true;
        return -1;
    }

    private void defer(int i, String gate) {
        stats.deferrals.incrementAndGet();
        synchronized (deferLock) {
            IntBag bag = waiting.get(gate);
            if (bag == null) {
                bag = new IntBag();
                waiting.put(gate, bag);
            }
            bag.add(i);
            waitingCount++;
        }
    }

    /** Every 20 ms, one P thread re-checks the gates (outside the deferral monitor) and releases what opened. */
    private void maybeScan() {
        long now = System.nanoTime();
        long due = nextScan.get();
        if (now - due < 0 || !nextScan.compareAndSet(due, now + SCAN_NANOS)) {
            return;
        }
        List<String> gates;
        synchronized (deferLock) {
            if (waiting.isEmpty()) {
                return;
            }
            gates = new ArrayList<String>(waiting.keySet());
        }
        List<String> open = new ArrayList<String>();
        for (String g : gates) {
            boolean ok;
            try {
                ok = g.charAt(0) == GATE ? adapter.gateReady(g) : adapter.findLoaded(g) != null;
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable t) {
                ok = false;
            }
            if (ok) {
                open.add(g);
            }
        }
        if (open.isEmpty()) {
            return;
        }
        int released = 0;
        synchronized (deferLock) {
            for (String g : open) {
                IntBag bag = waiting.remove(g);
                if (bag == null) {
                    continue;
                }
                for (int k = 0; k < bag.size; k++) {
                    ready.add(Integer.valueOf(bag.items[k]));
                }
                waitingCount -= bag.size;
                released += bag.size;
            }
        }
        stats.released.addAndGet(released);
    }

    /** Cheap admission (§3.4 name rules: Ad4, Ad2, Ad3, then the path's Ad1/Ad5/Ad6/Ad7), cached per name. */
    int admitted(String n) {
        Integer cached = admission.get(n);
        if (cached != null) {
            return cached.intValue();
        }
        int r;
        if (MixinReplica.isSynthetic(n)) {
            r = Stats.SKIP_SYNTHETIC;
        } else if (mixin.couldTransform(n)) {
            r = Stats.SKIP_MIXIN;
        } else if (mixin.isPotentialNestHost(n)) {
            r = Stats.SKIP_NEST_HOST;
        } else {
            try {
                r = adapter.admit(n);
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable t) {
                r = Stats.SKIP_OTHER;
            }
        }
        admission.put(n, Integer.valueOf(r));
        return r;
    }

    /**
     * Phases A and B for one entry. Returns null when done (defined, already loaded, or skipped for good), or the
     * gate to defer on (a supertype name, or a path gate starting with {@link #GATE}).
     */
    String process(String n, int depth, boolean top) {
        try {
            if (adapter.findLoaded(n) != null) {
                stats.alreadyLoaded.incrementAndGet();
                return null;
            }
            int r = admitted(n);
            if (r != Adapter.OK) {
                stats.skip(r);
                return null;
            }
            if (top) {
                stats.admitted.incrementAndGet();
            }
            String early = adapter.earlyGate(n);
            if (early != null) {
                return early;
            }
            // ---- phase A: no lock held (other than P-private monitors)
            byte[] b = adapter.finalBytes(n);
            if (b == null || b.length == 0) {
                stats.skip(Stats.SKIP_NO_BYTES);
                return null;
            }
            ClassFile cf = ClassFile.parse(b, false);
            if (!cf.ok || !n.equals(cf.name)) {
                stats.skip(Stats.SKIP_UNPARSABLE);
                return null;
            }
            if (!cf.passesAd11()) {
                stats.skip(Stats.SKIP_AD11);
                return null;
            }
            if (!cf.passesAd12(env.latestMajor, env.preview)) {
                stats.skip(Stats.SKIP_AD12);
                return null;
            }
            r = adapter.phaseA(n, b, cf);
            if (r != Adapter.OK) {
                stats.skip(r);
                return null;
            }
            String[] supers = cf.supertypes();
            for (String s : supers) {
                if (adapter.findLoaded(s) != null) {
                    continue;
                }
                if (s.startsWith("java.") || adapter.parentHas(s)) {
                    adapter.initiate(s);
                    stats.initiated.incrementAndGet();
                    continue;
                }
                if (depth < MAX_DEPTH && admitted(s) == Adapter.OK) {
                    String g = process(s, depth + 1, false);
                    if (g != null) {
                        return g;
                    }
                    if (adapter.findLoaded(s) != null) {
                        stats.superFirst.incrementAndGet();
                        continue;
                    }
                }
                return s;
            }
            if (cf.superName != null) {
                Class<?> sc = adapter.findLoaded(cf.superName);
                if (sc != null && eventClass.isAssignableFrom(sc)) {
                    stats.skip(Stats.SKIP_EVENT);
                    return null;
                }
            }
            String gate = adapter.deferGate(n, cf);
            if (gate != null) {
                return gate;
            }
            r = adapter.lastPhaseA(n, cf);
            if (r == Adapter.STOP) {
                requestStop(R_ROW);
                return null;
            }
            if (r != Adapter.OK) {
                stats.skip(r);
                return null;
            }
            // ---- phase B: under L(Y); only JDK findLoadedClass + define (+ the path's leaf operations)
            Object lock = adapter.loadingLock(n);
            synchronized (lock) {
                if (adapter.rowsChanged()) {
                    requestStop(R_ROW);
                    return null;
                }
                if (adapter.findLoaded(n) != null) {
                    stats.alreadyLoaded.incrementAndGet();
                    return null;
                }
                if (!adapter.beforeDefine(n)) {
                    stats.skip(Stats.SKIP_INVALID);
                    return null;
                }
                Class<?> c = adapter.define(n, b);
                adapter.afterDefine(n, c);
            }
            stats.defined.incrementAndGet();
            return null;
        } catch (VirtualMachineError e) {
            requestStop(VM_ERROR);
            return null;
        } catch (Throwable t) {
            stats.errors.incrementAndGet();
            noteError(n, t);
            return null;
        }
    }

    private void noteError(String n, Throwable t) {
        if (stats.firstError == null) {
            stats.firstError = t.getClass().getName() + (n == null ? "" : " at ".concat(n));
        }
    }

    /**
     * U4 dry run on M0: phase A + B on FastBoot's probe classes, through the same code P runs, with an empty Mixin
     * replica. Links every call site of {@link #process} and the adapter on M0. Returns the defined probe class or
     * null.
     */
    public static Class<?> dryRun(Adapter adapter, Env env, Class<?> eventClass, String probe, Stats stats)
            throws Throwable {
        MixinReplica empty = new MixinReplica(new HashSet<String>(), new String[0], new HashSet<String>(),
                new HashSet<String>(), new HashSet<String>());
        PLoop p = new PLoop(adapter, empty, new String[] {probe}, env, stats, eventClass, Long.MAX_VALUE, 1);
        int dot = probe.lastIndexOf('.');
        Refusal r = adapter.prepareDryRun(probe.substring(0, dot));
        if (r != null) {
            return null;
        }
        try {
            String gate = p.process(probe, 0, true);
            // link the deferral paths too (a never-ready path gate, one scan, the queue)
            p.defer(0, String.valueOf(GATE));
            p.maybeScan();
            p.next();
            p.stillDeferred();
            Class<?> defined = gate == null ? adapter.findLoaded(probe) : null;
            if (defined != null) {
                // P3b (G3): every handle P can invoke, customised and its call sites linked here, on M0
                long t0 = System.nanoTime();
                adapter.prewarm(probe);
                stats.prewarmNanos = System.nanoTime() - t0;
            }
            return defined;
        } finally {
            adapter.endDryRun();
        }
    }

    /** For the re-record rule: entries P could not use because they are gone or broken (v1 B1). */
    public int staleCount() {
        return stats.skips.get(Stats.SKIP_NOT_IN_LOADER) + stats.skips.get(Stats.SKIP_NO_BYTES)
                + stats.skips.get(Stats.SKIP_UNPARSABLE) + (int) stats.errors.get();
    }

    public Map<String, Object> debug() {
        Map<String, Object> m = new HashMap<String, Object>();
        m.put("cursor", Integer.valueOf(Math.min(cursor.get(), list.length)));
        m.put("deferred", Integer.valueOf(stillDeferred()));
        return m;
    }
}
