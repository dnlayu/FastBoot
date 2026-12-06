// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot;

import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Skips the 2-second fade-out of the first startup loading overlay, and nothing else.
 * It does not make loading faster: the resource reload is finished before it acts.
 *
 * <p>Rule: FastBoot never removes an overlay itself. Vanilla (or NeoForge) runs its own
 * completion block first: {@code reload.checkExceptions()}, the {@code onFinish} callback
 * (success or error) and the screen re-init, and sets {@code fadeOutStart}. Only after that
 * block has returned does FastBoot move {@code fadeOutStart} back by {@link #FADE_OUT_MILLIS},
 * so the game's own removal branch ({@code (now - fadeOutStart) / 1000 >= 2}) takes the
 * overlay away on its next frame, with all of its own cleanup.
 *
 * <p>One state object per overlay ({@link Overlay}), created in the overlay constructor:
 * <pre>
 *   OTHER                                  every overlay except the startup one: never touched
 *   STARTUP_WAITING --completion--> SKIPPED          fade moved back, vanilla removes it
 *                                \-> LEFT_VANILLA    option off, reload failed, or overlay replaced
 * </pre>
 * <p><b>Which overlay is the startup overlay.</b> It is bound to the game's initial reload, not to
 * "some overlay that does not fade in": the first {@code LoadingOverlay} constructed in the JVM is
 * the startup overlay only if it was built with {@code fadeIn == false} <em>by the game's own
 * constructor</em> ({@code Minecraft.<init>} on the stack, directly or through NeoForge's overlay
 * factory) and <em>not</em> from inside another overlay's {@code render}/{@code tick} (a completion
 * callback). Only {@code Minecraft.<init>} creates the initial reload and builds its overlay there.
 * The first overlay consumes the slot either way, and nothing built after the constructor has
 * returned can qualify, so F3+T, resource-pack, language and server-pack reloads, and the error
 * rollback/recovery overlay, stay {@link Role#OTHER} even when a mod replaced the startup overlay
 * with an overlay of its own (then nothing is accelerated; review finding 5).
 *
 * <p>"Completion ran in this call" is observed, not assumed: the outermost call of the hooked
 * method saw {@code fadeOutStart == -1} at HEAD and {@code != -1} at RETURN. Only the completion
 * block writes {@code fadeOutStart} after the constructor (checked in the bytecode of every claimed
 * version, docs/evidence/groundwork/NOTES.md), and RETURN comes after the callback and the screen
 * re-init. Nested calls of the hooked methods on the same overlay (a callback or screen init that
 * renders the overlay again) are ignored: the decision is taken once, at the RETURN of the
 * outermost call, after the whole completion block (review finding 6). Render thread only, like
 * the methods it is called from.
 *
 * <p><b>Abnormal exits.</b> Mixin has no finally: an exception escaping {@code render}/{@code tick} (a mod
 * or loop catching it further out) skips the RETURN hook. The call counter is therefore only a fast
 * path: whenever it claims nesting (above 0 at HEAD, above 1 at RETURN), it is re-synchronised from the
 * real stack, the number of frames of the hooked methods on {@code Overlay} subclasses
 * ({@link #hookedFramesOnStack}). An abnormal exit can therefore never leave it raised past the next
 * call, and an ordinary frame (no nesting) never walks the stack (2.0 groundwork review, depth wedge).
 *
 * <p>No Minecraft types here, so the logic is unit-tested without the game
 * (tools/tests/fade).
 */
public final class StartupFade {
    /** Vanilla removes the overlay once {@code (now - fadeOutStart) / 1000f >= 2}. */
    public static final long FADE_OUT_MILLIS = 2000L;
    /** The "fade-out not started" value of {@code fadeOutStart}. */
    public static final long NOT_STARTED = -1L;

    public enum Role { STARTUP, OTHER }

    public enum Phase { WAITING, SKIPPED, LEFT_VANILLA }

    /** What happened to the startup overlay, for the log and the self-check. */
    public enum Outcome {
        PENDING("startup overlay not finished yet"),
        SKIPPED("skipped the 2 s fade-out after the first startup load"),
        /**
         * The fade was moved back as far as it goes but the game clock was younger than 2 s at completion,
         * so it is only shortened (groundwork validation finding F1).
         */
        SHORTENED("shortened the 2 s fade-out after the first startup load (the game clock was younger than 2 s)"),
        OPTION_OFF("kept the vanilla fade (skip_startup_fade=false)"),
        RELOAD_FAILED("kept the vanilla fade (the startup reload failed; vanilla's error path ran)"),
        REPLACED("kept the vanilla fade (the completion callback installed another overlay)"),
        NOT_GAME_STARTUP("kept the vanilla fade (the first loading overlay was not the game's own startup overlay)"),
        ABORTED("kept the vanilla fade (an exception escaped the startup overlay's completion block)");

        public final String text;

        Outcome(String text) {
            this.text = text;
        }
    }

    private static final AtomicBoolean FIRST_OVERLAY_SEEN = new AtomicBoolean();
    /**
     * The runtime names of the hooked overlay methods on every node: Mojang names ({@code render}, {@code tick};
     * NeoForge, Fabric 26.x) and Fabric 1.21.x's intermediary names ({@code method_25394} = render,
     * {@code method_74217} = tick). A name of the other naming scheme never matches an overlay method there.
     */
    static final Set<String> HOOKED_METHODS = Set.of("render", "tick", "method_25394", "method_74217");
    private static volatile Outcome outcome = Outcome.PENDING;
    /** Set by the first completion of any overlay; the hook self-check runs once after it. */
    private static volatile boolean anyCompletionSeen;
    private static final AtomicBoolean SELF_CHECK_TAKEN = new AtomicBoolean();

    private StartupFade() {
    }

    /** Implemented by {@code LoadingOverlay} (mixin), so a subclass hook can reach the same state. */
    public interface Holder {
        Overlay fastboot$fadeState();

        /** {@code reload.done().isCompletedExceptionally()}; only called after completion ran. */
        boolean fastboot$reloadFailed();
    }

    /** Per-overlay state; stored in a {@code @Unique} field of the overlay. */
    public static final class Overlay {
        public final Role role;
        private Phase phase = Phase.WAITING;
        /** {@code fadeOutStart} at the HEAD of the outermost running call of a hooked method. */
        private long fadeAtHead = NOT_STARTED;
        /**
         * Hooked-method calls on this overlay that are running now (1 = outermost only), as counted by
         * HEAD/RETURN pairs; never below the true number. Re-synchronised from the stack when it claims nesting.
         */
        private int depth;
        /** The hooked-method frames on the current stack; null: no stack check (unit tests of the counter). */
        private final IntSupplier framesOnStack;

        Overlay(Role role) {
            this(role, null);
        }

        Overlay(Role role, IntSupplier framesOnStack) {
            this.role = role;
            this.framesOnStack = framesOnStack;
        }

        public Phase phase() {
            return phase;
        }

        /**
         * HEAD of a method that may run the completion block. Only the outermost call records
         * {@code fadeOutStart}; a nested call (the overlay rendered again from inside its own
         * completion block) must not overwrite what the outer call saw.
         */
        public void atHead(long fadeOutStart) {
            if (depth > 0 && framesOnStack != null) {
                // Nested (a completion callback renders this overlay again), or an earlier call left
                // without its RETURN (an exception escaped). The stack holds the true number, this call included.
                int enclosing = Math.max(0, framesOnStack.getAsInt() - 1);
                if (enclosing == 0) {
                    outermostAborted(fadeOutStart);
                }
                depth = enclosing;
            }
            depth++;
            if (depth == 1) {
                fadeAtHead = fadeOutStart;
            }
        }

        /**
         * The previous outermost call ended without its RETURN. If {@code fadeOutStart} went from -1 (its HEAD) to
         * set, its completion block ran and an exception escaped it (NeoForge sets the timestamp before the
         * callback): that completion counts for the self-check, and the startup overlay keeps the vanilla fade.
         */
        private void outermostAborted(long fadeOutStart) {
            if (fadeAtHead != NOT_STARTED || fadeOutStart == NOT_STARTED) {
                fadeAtHead = fadeOutStart;
                return;
            }
            fadeAtHead = fadeOutStart;
            anyCompletionSeen = true;
            if (role == Role.STARTUP && phase == Phase.WAITING) {
                phase = Phase.LEFT_VANILLA;
                outcome = Outcome.ABORTED;
                FastBoot.LOGGER.info("FastBoot: first startup load finished; {}.", Outcome.ABORTED.text);
            }
        }

        /**
         * RETURN of the same method. True when the completion block ran in the outermost call
         * ({@code fadeOutStart} went from -1 to a time between its HEAD and its RETURN) and this is
         * the startup overlay still waiting for its decision: then the caller passes the facts to
         * {@link #decide}. Nested returns answer false and leave the observation to the outer call.
         */
        public boolean completedAt(long fadeOutStart) {
            if (depth > 1) {
                int live = framesOnStack == null ? depth : framesOnStack.getAsInt();
                if (live > 1) {
                    depth = live - 1;
                    return false;
                }
                // An inner call exited abnormally inside this one: this RETURN is the outermost one.
            }
            depth = 0;
            boolean completedNow = fadeAtHead == NOT_STARTED && fadeOutStart != NOT_STARTED;
            fadeAtHead = fadeOutStart;
            if (!completedNow) {
                return false;
            }
            anyCompletionSeen = true;
            return role == Role.STARTUP && phase == Phase.WAITING;
        }

        /**
         * The value {@code fadeOutStart} must have after the startup overlay's completion. Called
         * once, only after {@link #completedAt} returned true.
         *
         * @param fadeOutStart the field now (just set by the completion block)
         * @param skipEnabled  the skip_startup_fade option
         * @param reloadFailed {@code reload.done().isCompletedExceptionally()}: exactly what makes
         *                     vanilla's {@code checkExceptions()} throw and its error path run
         * @param stillCurrent the overlay is still the game's current overlay
         */
        public long decide(long fadeOutStart, boolean skipEnabled, boolean reloadFailed, boolean stillCurrent) {
            if (role != Role.STARTUP || phase != Phase.WAITING) {
                return fadeOutStart;
            }
            Outcome result;
            if (!skipEnabled) {
                result = Outcome.OPTION_OFF;
            } else if (reloadFailed) {
                result = Outcome.RELOAD_FAILED;
            } else if (!stillCurrent) {
                result = Outcome.REPLACED;
            } else {
                result = Outcome.SKIPPED;
            }
            phase = result == Outcome.SKIPPED ? Phase.SKIPPED : Phase.LEFT_VANILLA;
            if (result != Outcome.SKIPPED) {
                outcome = result;
                FastBoot.LOGGER.info("FastBoot: first startup load finished; {}.", result.text);
                return fadeOutStart;
            }
            long moved = movedBack(fadeOutStart);
            if (moved == fadeOutStart - FADE_OUT_MILLIS) {
                outcome = Outcome.SKIPPED;
                FastBoot.LOGGER.info("FastBoot: first startup load finished; {}.", Outcome.SKIPPED.text);
            } else {
                // Clamped at 0 (F1): vanilla removes the overlay once its clock reads 2 s.
                outcome = Outcome.SHORTENED;
                FastBoot.LOGGER.info("FastBoot: first startup load finished; shortened the 2 s fade-out to {} ms "
                        + "(the game clock read {} ms at completion, younger than the fade).",
                        FADE_OUT_MILLIS - fadeOutStart, fadeOutStart);
            }
            return moved;
        }
    }

    /**
     * Overlay constructor RETURN. The first {@code LoadingOverlay} of the JVM is the startup overlay
     * if it was built without fade-in by the game's constructor ({@link #builtByGameConstructor}).
     *
     * @param gameClass   {@code Minecraft}
     * @param overlayBase {@code net.minecraft.client.gui.screens.Overlay}
     */
    public static Overlay onOverlayCreated(boolean fadeIn, Class<?> gameClass, Class<?> overlayBase) {
        return onOverlayCreated(fadeIn, () -> builtByGameConstructor(gameClass, overlayBase),
                () -> hookedFramesOnStack(overlayBase));
    }

    /** As above; the stack is only inspected for the first overlay of the JVM. */
    static Overlay onOverlayCreated(boolean fadeIn, BooleanSupplier builtByGameConstructor) {
        return onOverlayCreated(fadeIn, builtByGameConstructor, null);
    }

    /** As above, with the stack check the call counter re-synchronises from ({@link #hookedFramesOnStack}). */
    static Overlay onOverlayCreated(boolean fadeIn, BooleanSupplier builtByGameConstructor, IntSupplier framesOnStack) {
        if (!FIRST_OVERLAY_SEEN.compareAndSet(false, true)) {
            return new Overlay(Role.OTHER, framesOnStack);
        }
        if (!fadeIn && builtByGameConstructor.getAsBoolean()) {
            return new Overlay(Role.STARTUP, framesOnStack);
        }
        outcome = Outcome.NOT_GAME_STARTUP;
        FastBoot.LOGGER.info("FastBoot: the first loading overlay ({}) is not the game's own startup overlay; {}.",
                fadeIn ? "fades in" : "not built by the game's constructor", Outcome.NOT_GAME_STARTUP.text);
        return new Overlay(Role.OTHER, framesOnStack);
    }

    /**
     * The frames on the current thread's stack that are hooked overlay methods: a method named in
     * {@link #HOOKED_METHODS} declared by {@code overlayBase} or a subclass. Called only when the call counter
     * claims nesting, so an ordinary frame never pays for it.
     */
    static int hookedFramesOnStack(Class<?> overlayBase) {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> (int) frames
                .filter(f -> HOOKED_METHODS.contains(f.getMethodName()) && overlayBase.isAssignableFrom(f.getDeclaringClass()))
                .count());
    }

    /**
     * True when the overlay being constructed (the caller is its constructor RETURN hook) is built by
     * the game's constructor itself: walking up the stack past this class and the overlay's own
     * constructor frames, {@code gameClass.<init>} is reached before any frame of an
     * {@code overlayBase} class. An overlay built from inside another overlay's {@code render} or
     * {@code tick} (a completion callback: the error rollback, recovery, or a mod's own startup
     * overlay finishing) has such a frame first; one built after the game constructor returned
     * (every later reload) never reaches {@code gameClass.<init>}.
     */
    static boolean builtByGameConstructor(Class<?> gameClass, Class<?> overlayBase) {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
            boolean pastOwnConstructor = false;
            for (Iterator<StackWalker.StackFrame> it = frames.iterator(); it.hasNext(); ) {
                StackWalker.StackFrame frame = it.next();
                Class<?> owner = frame.getDeclaringClass();
                boolean overlayFrame = overlayBase.isAssignableFrom(owner);
                if (!pastOwnConstructor) {
                    // This class, then the mixin handler and the constructor chain (merged into the overlay classes).
                    if (owner == StartupFade.class || overlayFrame) {
                        continue;
                    }
                    pastOwnConstructor = true;
                }
                if (overlayFrame) {
                    return false;
                }
                if (owner == gameClass && frame.getMethodName().equals("<init>")) {
                    return true;
                }
            }
            return false;
        });
    }

    /**
     * {@code fadeOutStart} moved back by the whole fade. Vanilla and NeoForge draw the fade only
     * while {@code fadeOutStart > -1} and re-run completion only at {@code == -1}, so the result is
     * never negative: with a monotonic clock younger than 2 s the fade is only shortened.
     */
    static long movedBack(long fadeOutStart) {
        return Math.max(0L, fadeOutStart - FADE_OUT_MILLIS);
    }

    public static Outcome outcome() {
        return outcome;
    }

    /** True exactly once, after the first overlay completion of the JVM: time for the hook self-check. */
    public static boolean takeSelfCheckTurn() {
        return anyCompletionSeen && !SELF_CHECK_TAKEN.get() && SELF_CHECK_TAKEN.compareAndSet(false, true);
    }

    /** Test harness only: forget the JVM-wide startup state. */
    static void resetForTest() {
        FIRST_OVERLAY_SEEN.set(false);
        outcome = Outcome.PENDING;
        anyCompletionSeen = false;
        SELF_CHECK_TAKEN.set(false);
    }
}
