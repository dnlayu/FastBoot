// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.List;

/**
 * One loader path (design §5 K, §6 CP, §7 ML). The set-up methods run on M0 (U1-U8), owning nothing; every handle to
 * a loader internal is resolved there by name with exact types, never at compile time (P2-PLAN §1). The P methods
 * only invoke what set-up resolved: no logging, no {@code loadClass} for a list entry, no class initialisation (A11),
 * no lambdas (R4 finding 4).
 *
 * <p>P2b (CP) and P2c (ML) implement this class; P2a ships K and stubs for the other two.
 */
public abstract class Adapter {
    /**
     * Pre-warm count: how often {@link #prewarm} invokes each method handle P can invoke on the main thread.
     * HotSpot customises a method handle invoked through a non-constant invoker on its 128th call
     * ({@code java.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD}: 127 by default, and the JDK rejects any value above
     * 127), spinning and loading a hidden {@code LambdaForm$MH}/{@code $DMH} class on the calling thread. P3 saw that
     * on P, inside phase B too. 160 calls on M0 leave every handle customised before P exists, whatever the setting.
     */
    public static final int PREWARM_ROUNDS = 160;

    /** Admission reason codes a path may return from {@link #admit}; {@link Stats} counts them by code. */
    public static final int OK = 0;
    /** {@link #lastPhaseA} only: an R-row changed; P stops before the step (design §7.6 step 8). */
    public static final int STOP = -1;

    /**
     * Set by {@code Prefetch} before {@link #bind}: logs FastBoot's one friendly line when a path is about to make the
     * JDK print a notice (ML's Unsafe rung, design §7.2.1). Null in tests that don't care. Never called on P.
     */
    public Runnable beforeJdkNotice;

    // ------------------------------------------------------------------ M0

    /** "K", "CP", "ML-a", "ML-b". */
    public abstract String kind();

    /** U1, cheap: binds the game loader and reads what {@link #jars()} needs (the fingerprint). Null or a refusal. */
    public abstract Refusal bind(ClassLoader game) throws Throwable;

    /** The JDK features this path is audited for (C1). */
    public abstract int minFeature();

    public abstract int maxFeature();

    /**
     * U1: the allow-listed components this path's P code runs or relies on, each as {component id, a class of it}.
     * {@link BuildIds} hashes the component's audited entries from the jar that class was loaded from.
     */
    public abstract String[][] components();

    /** The class loader that loaded the components' probe classes (Knot: the app loader). */
    public abstract ClassLoader componentLoader();

    /** Per component (same order as {@link #components()}): the loader its probe class is found through. */
    public ClassLoader[] componentLoaders() {
        ClassLoader[] l = new ClassLoader[components().length];
        java.util.Arrays.fill(l, componentLoader());
        return l;
    }

    /** A full-privilege lookup on {@code target} (K: {@code privateLookupIn}; CP/ML: the privilege route). */
    public abstract MethodHandles.Lookup lookup(Class<?> target) throws ReflectiveOperationException;

    /** U2, U3 and U6 for this path: environment extras, handles with shape checks, loader snapshots, C-checks. */
    public abstract Refusal setUp(SetUp setUp) throws Throwable;

    /**
     * U4: lets the path find FastBoot's probe classes (package {@code probePackage}) before P's own index exists.
     * {@link PLoop#dryRun} then runs phase A + B on them against the real game loader, so every call site P uses is
     * linked on M0, and calls {@link #endDryRun()}.
     */
    public abstract Refusal prepareDryRun(String probePackage) throws Throwable;

    public void endDryRun() {
    }

    /**
     * U4, at the end of the dry run (still in dry-run mode), on M0: invokes every method handle P can invoke
     * {@link #PREWARM_ROUNDS} times, each through an {@code invokeExact} call site with the descriptor P's own site
     * has (ClosureTool rule 7 checks that every P call site's constant-pool entry is in the class's {@code prewarm}),
     * with arguments that change nothing (reads of the probe; defines and package definitions that fail before any
     * state change). So handle customisation and call-site linking happen on M0, never on P. Throws on anything
     * unexpected: set-up turns that into "prefetch off".
     */
    public abstract void prewarm(String probe) throws Throwable;

    /** After P stopped (last P thread): release P-private resources (jar handles). */
    public void close() {
    }

    /** U5: the game's Mixin transformer ({@code IMixinTransformer} implementation). */
    public abstract Object mixinTransformer();

    /** U8 (after P started): K on 26.x warms Mojang's jar. Never refuses the launch. */
    public void afterStart() {
    }

    /** Fingerprint inputs (the jars the game loader reads), in loader order. */
    public abstract List<Path> jars();

    /**
     * Recorder filter (v2 §8 item 2, A8): true when the stack of a {@code jdk.ClassDefine} event shows this loader's
     * own define frame. {@code frames} are "class.method" strings, innermost first.
     */
    public abstract boolean isOwnDefine(List<String> frames);

    /** U4: JDK classes this path's P code needs initialised beyond {@code Closure.JDK_CLASSES} (ML: the package classes). */
    public String[] extraJdkClasses() {
        return null;
    }

    /** The game loader's runtime class name (the recorder keeps only its defines). */
    public abstract String gameLoaderClassName();

    /** Recorder, off the critical path: the jar index of a recorded class (K: Knot's URL order), or -1. */
    public int recordedJarIndex(String name) {
        return -1;
    }

    /** Recorder: the recorded class comes from a signed jar. */
    public boolean recordedSigned(String name) {
        return false;
    }

    // ------------------------------------------------------------------ P

    public abstract Class<?> findLoaded(String name) throws Throwable;

    public abstract Object loadingLock(String name) throws Throwable;

    /** Path admission by name and location (Ad1, Ad5, Ad6, Ad7). {@link #OK} or a {@link Stats} reason code. */
    public abstract int admit(String name) throws Throwable;

    /**
     * Step 1, cheap and before phase A (design §3.3): a path deferral that must hold before any byte is read (K on
     * 26.x: Mojang's entries wait for the verified handle published at U8). Null, or a gate starting with
     * {@link PLoop#GATE}.
     */
    public String earlyGate(String name) throws Throwable {
        return null;
    }

    /** Phase A: the final bytes the game's path would define, or null when the entry is gone. */
    public abstract byte[] finalBytes(String name) throws Throwable;

    /** Phase A, after the parse: path rules on the bytes (ML: Ad9', SJH's signer record). {@link #OK} or a reason code. */
    public int phaseA(String name, byte[] bytes, ClassFile cf) throws Throwable {
        return OK;
    }

    /** CP/ML: S is a parent-loader type the parent already loaded (P initiates it through the game loader). */
    public boolean parentHas(String name) throws Throwable {
        return false;
    }

    /** Initiates a {@code java.*} or parent-loaded supertype through the game loader (no define, no init). */
    public abstract void initiate(String name) throws Throwable;

    /** A path deferral after phase A's checks (K: Knot's metadata entry; ML: Ad10' PD witness), or null. */
    public String deferGate(String name, ClassFile cf) throws Throwable {
        return null;
    }

    public boolean gateReady(String gate) throws Throwable {
        return false;
    }

    /**
     * ML only, the last step of phase A (the package step, §7.10). Nothing that can stop P sits after it. {@link #OK},
     * a reason code (skip Y), or {@link #STOP} (an R-row changed: stop P, as phase B would).
     */
    public int lastPhaseA(String name, ClassFile cf) throws Throwable {
        return OK;
    }

    /** R-rows: lock-free reads; true when a watched loader/Mixin state changed (P stops before the define). */
    public abstract boolean rowsChanged() throws Throwable;

    /** Phase B under L(Y), right before the define (ML tracker check and write). False = skip Y. */
    public boolean beforeDefine(String name) throws Throwable {
        return true;
    }

    /** Phase B: the path's JDK define. */
    public abstract Class<?> define(String name, byte[] bytes) throws Throwable;

    /** Phase B after the define (ML: trySetPackageModule; CP: FML's counters). */
    public void afterDefine(String name, Class<?> defined) throws Throwable {
    }

    /** What set-up hands to {@link #setUp}. */
    public static final class SetUp {
        public final Env env;
        public final ClassLoader game;
        public final Class<?> main;
        /** The recorded list (names), for path checks that look at list entries (C14 warm-up entry, tiers). */
        public final String[] list;
        /** {@code <gameDir>/fastboot} for set-up caches (ML's pinned third-party builds), or null (no cache). */
        public final java.nio.file.Path dir;

        public SetUp(Env env, ClassLoader game, Class<?> main, String[] list) {
            this(env, game, main, list, null);
        }

        public SetUp(Env env, ClassLoader game, Class<?> main, String[] list, java.nio.file.Path dir) {
            this.env = env;
            this.game = game;
            this.main = main;
            this.list = list;
            this.dir = dir;
        }
    }
}
