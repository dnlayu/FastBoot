// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch;

import net.dnlayu.fastboot.BuildInfo;
import net.dnlayu.fastboot.FastBoot;
import net.dnlayu.fastboot.FastBootConfig;
import net.dnlayu.fastboot.prefetch.core.Adapter;
import net.dnlayu.fastboot.prefetch.core.BuildIds;
import net.dnlayu.fastboot.prefetch.core.Closure;
import net.dnlayu.fastboot.prefetch.core.Env;
import net.dnlayu.fastboot.prefetch.core.Fingerprint;
import net.dnlayu.fastboot.prefetch.core.ListStore;
import net.dnlayu.fastboot.prefetch.core.MixinSnapshot;
import net.dnlayu.fastboot.prefetch.core.PLoop;
import net.dnlayu.fastboot.prefetch.core.Recorder;
import net.dnlayu.fastboot.prefetch.core.Refusal;
import net.dnlayu.fastboot.prefetch.core.Stats;
import net.dnlayu.fastboot.prefetch.core.UncleanMarker;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prefetch's set-up on M0 at {@code Main.main} HEAD (design §3.2, §3.6): U0-U8, decided once before P exists.
 * Idempotent; catches everything except {@link VirtualMachineError}: any failure is "prefetch off" plus exactly one
 * plain INFO line (compatibility first), with the detail at DEBUG. The game launches exactly as without prefetch, and
 * the rest of FastBoot (fade, AT cache, icon) is unaffected.
 *
 * <p>The only class in {@code prefetch/**} that logs. It is not on P's static closure (nothing P runs references it).
 */
public final class Prefetch {
    static final String PROBE = "net.dnlayu.fastboot.prefetch.probe.Probe";
    static final String DIR = "fastboot";

    private static final AtomicBoolean ENTERED = new AtomicBoolean();
    private static final AtomicBoolean LOAD_DONE = new AtomicBoolean();
    private static volatile Refusal refusal;
    private static volatile PLoop loop;
    private static volatile Recorder recorder;
    private static volatile String pathKind = "";
    private static volatile long setUpMicros;
    private static volatile long capSeconds;
    private static Path dir;
    private static String fingerprint;
    private static Fingerprint modSet;
    private static ListStore.State state;

    private Prefetch() {
    }

    /** {@code MainHeadMixin}: M0, owning nothing, at the HEAD of {@code net.minecraft.client.main.Main.main}. */
    public static void atMainHead(Class<?> main) {
        if (!ENTERED.compareAndSet(false, true)) {
            return;
        }
        long t0 = System.nanoTime();
        Refusal r;
        try {
            r = setUp(main, t0);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            r = Refusal.of(Refusal.Kind.INTERNAL, t.getClass().getSimpleName(), "set-up: " + t);
        }
        setUpMicros = (System.nanoTime() - t0) / 1000L;
        if (r != null) {
            refusal = r;
            FastBoot.LOGGER.info(r.line());
            FastBoot.LOGGER.debug("FastBoot prefetch off: {} [{}] ({} us)", r.kind, r.detail, setUpMicros);
        }
    }

    private static Refusal setUp(Class<?> main, long mainHead) throws Throwable {
        // ---- U0: config, CPUs
        FastBootConfig.Values cfg = FastBootConfig.get();
        if (!FastBootConfig.prefetch()) {
            return Refusal.of(Refusal.Kind.CONFIG_OFF, "prefetch=false");
        }
        Env env = Env.read();
        if (cfg.prefetchThreads() == 0) {
            return Refusal.of(Refusal.Kind.CONFIG_OFF, "prefetch_threads=0");
        }
        int threads = env.threads(cfg.prefetchThreads());
        if (threads <= 0) {
            return Refusal.of(Refusal.Kind.FEW_CPUS, "", "C11: " + env.cpus + " logical CPUs");
        }
        ClassLoader game = main.getClassLoader();
        Adapter adapter = Adapters.create(game);
        if (adapter == null) {
            return Refusal.of(Refusal.Kind.LOADER, game == null ? "boot" : game.getClass().getName());
        }
        pathKind = adapter.kind();
        // ---- U1 + U2: VM, flags, feature, agents and the JVM-wide checks first (ML's route ladder must never run on
        // a Java version outside 21-25, design §7.2.1 step 0); then the path binds; then component builds
        Refusal r = env.check(adapter.minFeature(), adapter.maxFeature());
        if (r != null) {
            return r;
        }
        adapter.beforeJdkNotice = new FriendlyLine();
        r = adapter.bind(game);
        if (r != null) {
            return r;
        }
        Path gameDir = FastBootConfig.gameDir();
        if (gameDir == null) {
            return Refusal.of(Refusal.Kind.LAYOUT, "no game directory");
        }
        dir = gameDir.resolve(DIR);
        BuildIds ids = BuildIds.load();
        r = ids.check(adapter.components(), adapter.componentLoaders(), dir.resolve("prefetch-builds.txt"));
        if (r != null) {
            return r;
        }
        // ---- U0 (cont.): fingerprint, unclean marker, list or record launch
        modSet = Fingerprint.take(BuildInfo.VERSION, adapter.kind(), adapter.jars(), dir);
        fingerprint = modSet.value();
        int streak = UncleanMarker.streak(dir, fingerprint);
        if (streak >= UncleanMarker.LIMIT) {
            return Refusal.of(Refusal.Kind.UNCLEAN, DIR + "/" + UncleanMarker.FILE, "B8: streak " + streak);
        }
        ListStore list = ListStore.read(dir, fingerprint, adapter.kind());
        state = ListStore.readState(dir);
        if (list == null || state.recordDue(fingerprint, cfg.prefetchRecordEvery())) {
            Recorder rec = new Recorder(adapter, dir, modSet, BuildInfo.VERSION, mainHead);
            r = rec.start();
            if (r != null) {
                return r;
            }
            recorder = rec;
            FastBoot.LOGGER.info("FastBoot: background class loading is recording which classes this mod set loads at"
                    + " startup; it starts with the next launch.");
            FastBoot.LOGGER.debug("FastBoot prefetch record launch: {} (list {}, state {} launches, stale {}, jar ids {},"
                    + " {} computed now)", fingerprint, list == null ? "absent" : "due", state.launchesSinceRecord,
                    state.staleLastReplay, modSet.complete() ? "complete" : "pending", modSet.computedOnM0);
            return null;
        }
        // ---- U2 (path extras), U3 handles, U6 snapshots and checks
        r = adapter.setUp(new Adapter.SetUp(env, game, main, list.names, dir));
        if (r != null) {
            return r;
        }
        // ---- U4: static closure, JDK error classes, dry run on the probe
        r = Closure.initialise(adapter.kind(), adapter.extraJdkClasses());
        if (r != null) {
            return r;
        }
        Class<?> event = Class.forName("jdk.internal.event.Event", false, null);
        Stats dry = new Stats();
        Class<?> probe = PLoop.dryRun(adapter, env, event, PROBE, dry); // + the handle pre-warm (P3b, G3)
        if (probe == null || probe.getClassLoader() != game) {
            return Refusal.of(Refusal.Kind.INTERNAL, "dry run", "U4: probe " + probe);
        }
        // ---- U5: Mixin snapshot (C4)
        MixinSnapshot snap = MixinSnapshot.take(adapter);
        if (snap.refusal != null) {
            return snap.refusal;
        }
        // ---- U7: start P
        long cap = PLoop.capSeconds(cfg.prefetchStopSeconds(), list.reloadDoneMillis);
        capSeconds = cap;
        UncleanMarker.write(dir, fingerprint, streak + 1);
        PLoop p = new PLoop(adapter, snap.replica, list.names, env, new Stats(), event, mainHead + cap * 1_000_000_000L,
                threads);
        loop = p;
        p.start();
        // ---- U8: K on 26.x warms Mojang's jar while P runs (never refuses)
        adapter.afterStart();
        FastBoot.LOGGER.debug("FastBoot prefetch on: path {}, builds {}, list {} classes, {} thread(s), cap {} s,"
                        + " Mixin {} configs / {} targets, handle pre-warm {} us",
                adapter.kind(), ids.found, list.names.length, threads, cap, snap.configs, snap.replica.targetCount(),
                dry.prewarmNanos / 1000L);
        return null;
    }

    /**
     * Render thread, the first overlay completion (from {@code HookSelfCheck.run}): P's "reload done" stop, the
     * recorder's end, the unclean marker cleared, the re-record state updated. File work runs on a daemon thread.
     */
    public static void onStartupLoadDone() {
        if (!LOAD_DONE.compareAndSet(false, true)) {
            return;
        }
        long now = System.nanoTime();
        PLoop p = loop;
        if (p != null) {
            p.requestStop(PLoop.RELOAD_DONE);
            Thread t = new Thread(new StateWriter(p), "FastBoot prefetch state");
            t.setDaemon(true);
            t.start();
        }
        Recorder rec = recorder;
        if (rec != null) {
            rec.finish(now);
        }
    }

    /**
     * ML's Unsafe rung (design §7.2.1): logged on M0 immediately before the call after which the JDK prints its
     * {@code sun.misc.Unsafe} notice, and only when the JDK will print it (C23), so the player reads why.
     */
    static final class FriendlyLine implements Runnable {
        static final String TEXT = "FastBoot: Java may print a warning about \"sun.misc.Unsafe\" next. It is expected and"
                + " harmless: FastBoot uses it once at startup to load game classes in the background. Nothing to report.";

        @Override
        public void run() {
            FastBoot.LOGGER.info(TEXT);
        }
    }

    /** After a replay: clear the unclean marker; count the launch; flag a mostly-stale list for re-recording. */
    static final class StateWriter implements Runnable {
        final PLoop p;

        StateWriter(PLoop p) {
            this.p = p;
        }

        @Override
        public void run() {
            try {
                UncleanMarker.clear(dir);
                Fingerprint m = modSet;
                if (m != null) {
                    m.saveCache(dir); // jars rewritten in place with the same contents (P3 F3): their new times
                }
                ListStore.State s = state;
                if (s == null || !fingerprint.equals(s.fingerprint)) {
                    s = new ListStore.State();
                    s.fingerprint = fingerprint;
                }
                s.launchesSinceRecord++;
                s.staleLastReplay = p.staleCount() * 2 > p.listSize();
                ListStore.writeState(dir, s);
            } catch (Throwable t) {
                FastBoot.LOGGER.debug("FastBoot prefetch: state not written", t);
            }
        }
    }

    /** The prefetch clause of the self-check line (design §3.6). */
    public static String selfCheckClause() {
        Refusal r = refusal;
        if (r != null) {
            return "off (" + r.shortText() + ")";
        }
        if (recorder != null) {
            return "recording this mod set's startup classes (used from the next launch)";
        }
        PLoop p = loop;
        if (p == null) {
            return ENTERED.get() ? "off (set-up did not finish)" : "off (the Main.main hook did not run)";
        }
        Stats s = p.stats;
        return "on (" + pathKind + ", " + s.defined.get() + " defined, " + s.alreadyLoaded.get() + " already loaded, "
                + s.skipped() + " left to the game, " + s.errors.get() + " errors, stop: " + PLoop.stopName(p.stopReason())
                + ", set-up " + (setUpMicros + 500L) / 1000L + " ms, cap " + capSeconds + " s)";
    }
}
