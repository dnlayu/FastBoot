// FastBoot startup-fade harness: runs the real net.dnlayu.fastboot.StartupFade against
// control-flow models of every overlay shape FastBoot hooks, wired exactly like the mixins
// (constructor RETURN, completion-method HEAD and RETURN). No Minecraft needed.
//
// The models follow the verified LoadingOverlay / NeoForgeLoadingOverlay bytecode shapes:
//   RENDER   vanilla 1.21.1-1.21.8: removal check, then completion, both in render()
//   TICK     vanilla 1.21.9-1.21.11 and 26.1-26.3: completion in tick() (gated by fade-in
//            readiness), removal in render()/extractRenderState()
//   NEO_TICK NeoForge's patch of TICK (fadeOutStart set before the callback; 21.10+, 26.x)
//   NEO_OWN  NeoForgeLoadingOverlay 21.1-21.8: own fadeOutStart, set before the callback, own
//            removal (ProgressMeter.complete, setOverlay(null), DisplayWindow.close)
//
// Boot stands in for Minecraft.<init> (the only place the initial reload and its overlay are built)
// and OverlayBase for net.minecraft.client.gui.screens.Overlay: StartupFade's real stack check
// (builtByGameConstructor) runs against them.
//
// Run: tools/tests/run.sh fade
package net.dnlayu.fastboot;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class FadeHarness {
    enum Shape { RENDER, TICK, NEO_TICK, NEO_OWN }

    static int passed;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAIL: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    /** Stand-in for net.minecraft.client.gui.screens.Overlay. */
    abstract static class OverlayBase {
        abstract void tick();

        abstract void render();
    }

    /** Stand-in for Minecraft's constructor: builds the startup overlay (and may render a frame, like renderFrame(false)). */
    static final class Boot {
        final Object built;

        Boot(Supplier<?> startup, Runnable thenInConstructor) {
            built = startup.get();
            thenInConstructor.run();
        }
    }

    /** The game: clock, current overlay and screen, and vanilla's reload bookkeeping. */
    static final class Game {
        final Shape shape;
        final boolean hooks;
        boolean skipOption = true;
        long clock = 1_000_000L;
        OverlayBase overlay;
        String screen = "LoadingScreen";
        int screenInits;
        int finishReload;
        int successCallbacks;
        int errorCallbacks;
        int selfChecks;
        int vanillaRemovals;
        int neoProgressComplete;
        int neoDisplayClose;
        int readyAfterFrames;
        int screenInitsAtDecision = -1;
        int decisions;
        final List<Overlay> created = new ArrayList<>();

        Game(Shape shape, boolean hooks) {
            this.shape = shape;
            this.hooks = hooks;
        }

        /** Minecraft.<init>: the startup reload, fadeIn = false (NeoForge: its own overlay when NEO_OWN). */
        Overlay startup(CompletableFuture<Void> reload) {
            return boot(reload, startupCallback());
        }

        Consumer<Optional<Throwable>> startupCallback() {
            return failure -> {
                if (failure.isPresent()) {
                    errorCallbacks++;
                    rollback();
                } else {
                    successCallbacks++;
                    finishReload++;
                    screen = "TitleScreen";
                }
            };
        }

        /** The game constructor builds this startup overlay. */
        Overlay boot(CompletableFuture<Void> reload, Consumer<Optional<Throwable>> onFinish) {
            return (Overlay) new Boot(() -> setNew(reload, false, onFinish), () -> { }).built;
        }

        /** Minecraft.reloadResourcePacks(): F3+T, packs, language. Returns the public future. */
        CompletableFuture<Void> reloadResourcePacks(CompletableFuture<Void> reload) {
            CompletableFuture<Void> result = new CompletableFuture<>();
            setNew(reload, true, failure -> {
                if (failure.isPresent()) {
                    errorCallbacks++;
                    rollback();
                    result.completeExceptionally(failure.get());
                } else {
                    successCallbacks++;
                    finishReload++;
                    result.complete(null);
                }
            });
            return result;
        }

        /** Vanilla error path: reload again without the packs, fadeIn = !error = false. */
        void rollback() {
            setNew(CompletableFuture.completedFuture(null), false, f -> finishReload++);
        }

        Overlay setNew(CompletableFuture<Void> reload, boolean fadeIn, Consumer<Optional<Throwable>> onFinish) {
            Overlay o = new Overlay(this, reload, fadeIn, onFinish);
            overlay = o;
            created.add(o);
            return o;
        }

        /** One client frame: tick (20 Hz, here every frame) then render, 16 ms apart. */
        void frame() {
            clock += 16;
            OverlayBase o = overlay;
            if (o != null) {
                o.tick();
            }
            o = overlay;
            if (o != null) {
                o.render();
            }
        }

        int framesUntil(java.util.function.BooleanSupplier done, int max) {
            for (int i = 0; i < max; i++) {
                if (done.getAsBoolean()) {
                    return i;
                }
                frame();
            }
            return -1;
        }
    }

    /** A mod's own startup overlay that is not a LoadingOverlay: no FastBoot hook runs on it (finding 5). */
    static final class CustomOverlay extends OverlayBase {
        final Game game;
        final CompletableFuture<Void> reload;
        final Consumer<Optional<Throwable>> onFinish;
        boolean finished;

        CustomOverlay(Game game, CompletableFuture<Void> reload, Consumer<Optional<Throwable>> onFinish) {
            this.game = game;
            this.reload = reload;
            this.onFinish = onFinish;
        }

        @Override
        void tick() {
        }

        @Override
        void render() {
            if (!finished && reload.isDone()) {
                finished = true;
                if (game.overlay == this) {
                    game.overlay = null;
                }
                onFinish.accept(reload.isCompletedExceptionally() ? Optional.of(new RuntimeException("custom startup failed"))
                        : Optional.empty());
            }
        }
    }

    /** One loading overlay; the fastboot hooks are where the mixins put them. */
    static final class Overlay extends OverlayBase {
        final Game game;
        final CompletableFuture<Void> reload;
        final boolean fadeIn;
        final Consumer<Optional<Throwable>> onFinish;
        long fadeOutStart = -1L;
        long fadeInStart = -1L;
        int framesSeen;
        StartupFade.Overlay fade;

        Overlay(Game game, CompletableFuture<Void> reload, boolean fadeIn, Consumer<Optional<Throwable>> onFinish) {
            this.game = game;
            this.reload = reload;
            this.fadeIn = fadeIn;
            this.onFinish = onFinish;
            if (game.hooks) {
                // LoadingOverlay.<init> RETURN, with the real stack check against Boot / OverlayBase
                fade = StartupFade.onOverlayCreated(fadeIn, Boot.class, OverlayBase.class);
            }
        }

        boolean failed() {
            return reload.isCompletedExceptionally();
        }

        void head() {
            if (game.hooks && fade != null) {
                fade.atHead(fadeOutStart);
            }
        }

        void ret() {
            if (!game.hooks || fade == null) {
                return;
            }
            long now = fadeOutStart;
            if (fade.completedAt(now)) {
                game.decisions++;
                game.screenInitsAtDecision = game.screenInits;
                fadeOutStart = fade.decide(now, game.skipOption, failed(), game.overlay == this);
            }
            if (StartupFade.takeSelfCheckTurn()) {
                game.selfChecks++;
            }
        }

        float fadeOutAnim() {
            return fadeOutStart > -1L ? (game.clock - fadeOutStart) / 1000.0F : -1.0F;
        }

        void complete(boolean neoOrder) {
            if (neoOrder) {
                fadeOutStart = game.clock;
            }
            try {
                if (reload.isCompletedExceptionally()) {
                    reload.join(); // checkExceptions()
                }
                onFinish.accept(Optional.empty());
            } catch (Throwable t) {
                onFinish.accept(Optional.of(t));
            }
            if (!neoOrder) {
                fadeOutStart = game.clock;
            }
            if (game.screen != null) {
                game.screenInits++;
            }
        }

        boolean readyToFadeOut() {
            return ++framesSeen > game.readyAfterFrames;
        }

        @Override
        void tick() {
            if (game.shape != Shape.TICK && game.shape != Shape.NEO_TICK) {
                return; // 1.21.1-1.21.8 overlays have no tick()
            }
            head();
            if (fadeOutStart == -1L && reload.isDone() && readyToFadeOut()) {
                complete(game.shape == Shape.NEO_TICK);
            }
            ret();
        }

        @Override
        void render() {
            head();
            float fade = fadeOutAnim();
            if (fade >= 2.0F) {
                if (game.shape == Shape.NEO_OWN) {
                    game.neoProgressComplete++;
                }
                game.overlay = null;
                game.vanillaRemovals++;
                if (game.shape == Shape.NEO_OWN) {
                    game.neoDisplayClose++;
                }
            }
            if (game.shape == Shape.RENDER || game.shape == Shape.NEO_OWN) {
                if (fadeOutStart == -1L && reload.isDone() && (!fadeIn || readyToFadeOut())) {
                    complete(game.shape == Shape.NEO_OWN);
                }
            }
            ret();
        }
    }

    static Game fresh(Shape shape, boolean hooks) {
        StartupFade.resetForTest();
        return new Game(shape, hooks);
    }

    /** First boot: callback once, screen re-init once, overlay gone the frame after completion. */
    static void firstBoot(Shape shape) {
        Game g = fresh(shape, true);
        CompletableFuture<Void> reload = new CompletableFuture<>();
        Overlay o = g.startup(reload);
        for (int i = 0; i < 10; i++) {
            g.frame();
        }
        check(o.fadeOutStart == -1L && g.successCallbacks == 0, shape + ": nothing completes before the reload is done");
        reload.complete(null);
        int frames = g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        check(frames >= 0 && g.successCallbacks == 1 && g.finishReload == 1 && g.screenInits == 1,
                shape + ": vanilla completion ran once (callback, finishReload, screen re-init)");
        check(o.fade.phase() == StartupFade.Phase.SKIPPED && StartupFade.outcome() == StartupFade.Outcome.SKIPPED,
                shape + ": startup overlay state SKIPPED");
        g.frame();
        check(g.overlay == null && g.vanillaRemovals == 1,
                shape + ": vanilla's own removal branch took it away within one frame of completion");
        if (shape == Shape.NEO_OWN) {
            check(g.neoProgressComplete == 1 && g.neoDisplayClose == 1,
                    shape + ": NeoForge's removal cleanup ran (ProgressMeter.complete, DisplayWindow.close)");
        }
        for (int i = 0; i < 300; i++) {
            g.frame();
        }
        check(g.successCallbacks == 1 && g.screenInits == 1 && g.selfChecks == 1,
                shape + ": no second callback or re-init; self-check ran once");
    }

    /** The same first boot without FastBoot: the overlay stays the full 2 s after completion. */
    static void vanillaReference(Shape shape) {
        Game g = fresh(shape, false);
        CompletableFuture<Void> reload = CompletableFuture.completedFuture(null);
        Overlay o = g.startup(reload);
        g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        long completedAt = o.fadeOutStart;
        g.framesUntil(() -> g.overlay == null, 500);
        check(g.clock - completedAt >= 2000L && g.successCallbacks == 1,
                shape + ": vanilla reference keeps the overlay >= 2000 ms after completion");
    }

    /** Later reloads (F3+T, packs, language) are untouched: full fade, callback once, future completes. */
    static void laterReloadUntouched(Shape shape) {
        Game g = fresh(shape, true);
        Overlay startup = g.startup(CompletableFuture.completedFuture(null));
        g.framesUntil(() -> g.overlay == null, 100);
        check(startup.fade.phase() == StartupFade.Phase.SKIPPED, shape + ": startup skipped first");
        for (boolean fast : new boolean[] {true, false}) {
            CompletableFuture<Void> reload = fast ? CompletableFuture.completedFuture(null) : new CompletableFuture<>();
            int callbacksBefore = g.successCallbacks;
            CompletableFuture<Void> result = g.reloadResourcePacks(reload);
            Overlay later = (Overlay) g.overlay;
            if (!fast) {
                for (int i = 0; i < 20; i++) {
                    g.frame();
                }
                reload.complete(null);
            }
            g.framesUntil(() -> later.fadeOutStart != -1L, 500);
            long completedAt = later.fadeOutStart;
            check(result.isDone() && !result.isCompletedExceptionally() && g.successCallbacks == callbacksBefore + 1,
                    shape + ": " + (fast ? "fast" : "slow") + " later reload: callback once, public future completed");
            g.framesUntil(() -> g.overlay == null, 500);
            check(later.fade.role == StartupFade.Role.OTHER && later.fadeOutStart == completedAt
                            && g.clock - completedAt >= 2000L,
                    shape + ": " + (fast ? "fast" : "slow") + " later reload keeps vanilla's full fade (fadeOutStart untouched)");
        }
    }

    /** A failed startup reload stays vanilla: error callback once, no fade change, rollback overlay untouched. */
    static void failedStartup(Shape shape) {
        Game g = fresh(shape, true);
        CompletableFuture<Void> reload = new CompletableFuture<>();
        reload.completeExceptionally(new RuntimeException("broken model"));
        Overlay o = g.startup(reload);
        g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        long completedAt = o.fadeOutStart;
        check(g.errorCallbacks == 1 && g.successCallbacks == 0, shape + ": failed reload ran vanilla's error callback once");
        check(o.fade.phase() == StartupFade.Phase.LEFT_VANILLA && o.fadeOutStart == completedAt
                        && StartupFade.outcome() == StartupFade.Outcome.RELOAD_FAILED,
                shape + ": failed startup reload left vanilla (fadeOutStart untouched)");
        Overlay rollback = (Overlay) g.overlay;
        check(rollback != o && rollback.fade.role == StartupFade.Role.OTHER, shape + ": rollback overlay is not the startup overlay");
        g.framesUntil(() -> rollback.fadeOutStart != -1L, 50);
        long rollbackDone = rollback.fadeOutStart;
        g.framesUntil(() -> g.overlay == null, 500);
        check(g.clock - rollbackDone >= 2000L, shape + ": rollback reload keeps vanilla's full fade");
    }

    static void optionOff(Shape shape) {
        Game g = fresh(shape, true);
        g.skipOption = false;
        Overlay o = g.startup(CompletableFuture.completedFuture(null));
        g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        long completedAt = o.fadeOutStart;
        g.framesUntil(() -> g.overlay == null, 500);
        check(StartupFade.outcome() == StartupFade.Outcome.OPTION_OFF && g.clock - completedAt >= 2000L
                        && g.selfChecks == 1,
                shape + ": skip_startup_fade=false keeps the vanilla fade (self-check still runs)");
    }

    /** The success callback installs another overlay: the startup one is left alone, the new one too. */
    static void callbackReplacesOverlay(Shape shape) {
        Game g = fresh(shape, true);
        Overlay[] other = new Overlay[1];
        Overlay o = g.boot(CompletableFuture.completedFuture(null),
                f -> other[0] = g.setNew(CompletableFuture.completedFuture(null), true, x -> { }));
        g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        check(StartupFade.outcome() == StartupFade.Outcome.REPLACED && o.fade.phase() == StartupFade.Phase.LEFT_VANILLA
                        && other[0].fade.role == StartupFade.Role.OTHER,
                shape + ": overlay replaced by the callback -> vanilla for both");
    }

    /** A success callback that throws: vanilla also calls the error callback; FastBoot does not change that. */
    static void throwingCallback(Shape shape) {
        Game g = fresh(shape, true);
        int[] calls = new int[2];
        Overlay o = g.boot(CompletableFuture.completedFuture(null), f -> {
            if (f.isEmpty()) {
                calls[0]++;
                throw new IllegalStateException("mod callback bug");
            }
            calls[1]++;
        });
        g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        check(calls[0] == 1 && calls[1] == 1, shape + ": throwing success callback -> vanilla's error callback also ran once");
    }

    /**
     * 2.0 groundwork review, the depth wedge: the startup callback throws on its success attempt AND on vanilla's
     * error re-call, so the exception escapes render/tick (an outer mod or loop catches it, like the frame loop here).
     * The RETURN hook never runs for that call. Later calls must still be counted from 0: with vanilla's order the
     * completion block runs again on the next frame and is detected; with NeoForge's order (timestamp first) the
     * aborted call already completed, which counts for the self-check and keeps the vanilla fade.
     */
    static void escapedException(Shape shape) {
        Game g = fresh(shape, true);
        int[] calls = new int[1];
        Overlay o = g.boot(CompletableFuture.completedFuture(null), f -> {
            if (++calls[0] <= 2) {
                throw new IllegalStateException("mod callback bug (attempt " + calls[0] + ")");
            }
            g.successCallbacks++;
            g.finishReload++;
            g.screen = "TitleScreen";
        });
        int escaped = 0;
        for (int i = 0; i < 400 && g.overlay != null; i++) {
            try {
                g.frame();
            } catch (IllegalStateException e) {
                escaped++;
            }
        }
        boolean neoOrder = shape == Shape.NEO_TICK || shape == Shape.NEO_OWN;
        check(escaped == 1, shape + ": the callback's exception escaped the hooked method once");
        check(g.selfChecks == 1 && g.overlay == null && g.vanillaRemovals == 1,
                shape + ": after the escaped exception the next completion is still seen (self-check ran once, vanilla removed the overlay)");
        if (neoOrder) {
            check(StartupFade.outcome() == StartupFade.Outcome.ABORTED && o.fade.phase() == StartupFade.Phase.LEFT_VANILLA
                            && g.decisions == 0,
                    shape + ": completion inside the aborted call (timestamp first): outcome ABORTED, the vanilla fade is kept");
        } else {
            check(StartupFade.outcome() == StartupFade.Outcome.SKIPPED && o.fade.phase() == StartupFade.Phase.SKIPPED
                            && g.decisions == 1 && g.successCallbacks == 1,
                    shape + ": the completion block ran again on the next frame, was detected and decided once (SKIPPED)");
        }
    }

    /** An exception escaping a nested call is caught inside the outer call: the outer RETURN still decides. */
    static void escapedNested() {
        StartupFade.resetForTest();
        int[] frames = {1};
        StartupFade.Overlay state = StartupFade.onOverlayCreated(false, () -> true, () -> frames[0]);
        state.atHead(-1);          // outermost call (1 frame on the stack)
        frames[0] = 2;
        state.atHead(-1);          // nested call; it throws, its RETURN never runs, the outer call catches it
        frames[0] = 1;
        check(state.completedAt(100_000) && state.decide(100_000, true, false, true) == 98_000,
                "an inner call that exited abnormally inside the outer call: the outer RETURN is the outermost one and decides");
        frames[0] = 1;
        state.atHead(98_000);
        check(!state.completedAt(98_000) && StartupFade.takeSelfCheckTurn(), "the counter is back at 0 on the next frame");
        // and without a stack check (the unit-test constructor) nesting is still the plain counter
        StartupFade.resetForTest();
        StartupFade.Overlay plain = StartupFade.onOverlayCreated(false, () -> true);
        plain.atHead(-1);
        plain.atHead(-1);
        check(!plain.completedAt(100_000) && plain.completedAt(100_000), "counter-only overlays keep the HEAD/RETURN pairing");
        StartupFade.resetForTest();
    }

    /** 26.x fade-in readiness (isReadyToFadeOut) still gates completion; the skip does not shorten it. */
    static void readinessUntouched() {
        for (boolean hooks : new boolean[] {false, true}) {
            Game g = fresh(Shape.TICK, hooks);
            g.readyAfterFrames = 30;
            Overlay o = g.startup(CompletableFuture.completedFuture(null));
            int frames = g.framesUntil(() -> o.fadeOutStart != -1L, 100);
            check(frames == 31, "TICK readiness gate: completion on the same frame with hooks=" + hooks + " (" + frames + ")");
        }
    }

    /** Only the first overlay of the JVM, built without fade-in by the game constructor, is the startup overlay. */
    static void startupIdentity() {
        StartupFade.resetForTest();
        check(StartupFade.onOverlayCreated(false, () -> true).role == StartupFade.Role.STARTUP,
                "first overlay with fadeIn=false, built by the game constructor, is STARTUP");
        check(StartupFade.onOverlayCreated(false, () -> true).role == StartupFade.Role.OTHER, "second overlay with fadeIn=false is OTHER");
        StartupFade.resetForTest();
        check(StartupFade.onOverlayCreated(true, () -> true).role == StartupFade.Role.OTHER
                        && StartupFade.onOverlayCreated(false, () -> true).role == StartupFade.Role.OTHER,
                "a first overlay with fadeIn=true is OTHER and uses up the startup slot");
        StartupFade.resetForTest();
        check(StartupFade.onOverlayCreated(false, () -> false).role == StartupFade.Role.OTHER
                        && StartupFade.onOverlayCreated(false, () -> true).role == StartupFade.Role.OTHER
                        && StartupFade.outcome() == StartupFade.Outcome.NOT_GAME_STARTUP,
                "a first overlay not built by the game constructor is OTHER, uses up the slot, outcome NOT_GAME_STARTUP");
        StartupFade.resetForTest();
        int[] asked = new int[1];
        StartupFade.onOverlayCreated(false, () -> asked[0]++ >= 0);
        StartupFade.onOverlayCreated(false, () -> asked[0]++ >= 0);
        check(asked[0] == 1, "the stack is inspected for the first overlay only");
    }

    /** An overlay whose constructor records the stack check, like the LoadingOverlay.<init> RETURN hook. */
    static final class ProbeOverlay extends OverlayBase {
        final boolean builtByGame = StartupFade.builtByGameConstructor(Boot.class, OverlayBase.class);

        @Override
        void tick() {
        }

        @Override
        void render() {
        }
    }

    static ProbeOverlay buildProbe() {
        return new ProbeOverlay();
    }

    /** builtByGameConstructor itself, on real stacks. */
    static void stackCheck() {
        check(((ProbeOverlay) new Boot(FadeHarness::buildProbe, () -> { }).built).builtByGame,
                "stack check: built by the game constructor -> true");
        check(!buildProbe().builtByGame, "stack check: built after the game constructor -> false");
        ProbeOverlay[] fromRender = new ProbeOverlay[1];
        OverlayBase completing = new OverlayBase() {
            @Override
            void tick() {
            }

            @Override
            void render() {
                fromRender[0] = buildProbe(); // a completion callback building the next overlay
            }
        };
        new Boot(() -> null, completing::render);
        check(!fromRender[0].builtByGame,
                "stack check: built under the game constructor but from inside an overlay's render (a callback) -> false");
    }

    /**
     * Review finding 5: a mod replaces the startup overlay with its own (not a LoadingOverlay, so no
     * FastBoot hook), its reload fails and vanilla's rollback builds the first LoadingOverlay with
     * fadeIn=false. That rollback must stay vanilla, whether the custom overlay finishes in the game
     * loop or already inside the game constructor (renderFrame(false)).
     */
    static void customStartupRollback(Shape shape) {
        for (boolean finishInConstructor : new boolean[] {false, true}) {
            Game g = fresh(shape, true);
            CompletableFuture<Void> reload = new CompletableFuture<>();
            reload.completeExceptionally(new RuntimeException("startup reload failed"));
            CustomOverlay[] custom = new CustomOverlay[1];
            new Boot(() -> {
                custom[0] = new CustomOverlay(g, reload, g.startupCallback());
                g.overlay = custom[0];
                return custom[0];
            }, () -> {
                if (finishInConstructor) {
                    custom[0].render();
                }
            });
            g.framesUntil(() -> !g.created.isEmpty(), 50);
            String where = shape + (finishInConstructor ? " (custom overlay finished inside the game constructor)" : "");
            check(g.errorCallbacks == 1 && g.created.size() == 1, where + ": custom startup failed, vanilla rollback built");
            Overlay rollback = g.created.get(0);
            check(rollback.fade.role == StartupFade.Role.OTHER && StartupFade.outcome() == StartupFade.Outcome.NOT_GAME_STARTUP,
                    where + ": the rollback LoadingOverlay does not take the startup slot");
            g.framesUntil(() -> rollback.fadeOutStart != -1L, 50);
            long done = rollback.fadeOutStart;
            g.framesUntil(() -> g.overlay == null, 500);
            check(rollback.fadeOutStart == done && g.clock - done >= 2000L && g.finishReload == 1,
                    where + ": the successful rollback keeps vanilla's full fade");
        }
    }

    /** A first LoadingOverlay built after the game constructor returned (some mod's) never becomes STARTUP. */
    static void builtOutsideConstructor(Shape shape) {
        Game g = fresh(shape, true);
        Overlay o = g.setNew(CompletableFuture.completedFuture(null), false, g.startupCallback());
        g.framesUntil(() -> o.fadeOutStart != -1L, 50);
        long done = o.fadeOutStart;
        g.framesUntil(() -> g.overlay == null, 500);
        check(o.fade.role == StartupFade.Role.OTHER && g.clock - done >= 2000L,
                shape + ": a first overlay built outside the game constructor keeps the vanilla fade");
    }

    /**
     * Review finding 6: the success callback renders the same overlay again (nested HEAD/RETURN). The
     * decision is taken once, at the outermost RETURN, after the screen re-init; callbacks and screen
     * inits are exactly what the same game does without FastBoot.
     */
    static void reentrantCallback(Shape shape) {
        int[] reference = null;
        for (boolean hooks : new boolean[] {false, true}) {
            Game g = fresh(shape, hooks);
            Overlay[] self = new Overlay[1];
            boolean[] nested = new boolean[1];
            Consumer<Optional<Throwable>> base = g.startupCallback();
            self[0] = g.boot(CompletableFuture.completedFuture(null), f -> {
                base.accept(f);
                if (!nested[0]) {
                    nested[0] = true;
                    self[0].render(); // a callback that forces a render of the same overlay
                    self[0].tick();
                }
            });
            Overlay o = self[0];
            g.framesUntil(() -> o.fadeOutStart != -1L && !g.created.isEmpty(), 50);
            int frames = g.framesUntil(() -> g.overlay == null, 500);
            int[] counts = {g.successCallbacks, g.screenInits, g.finishReload};
            if (!hooks) {
                reference = counts;
                continue;
            }
            check(java.util.Arrays.equals(counts, reference),
                    shape + ": reentrant callback: callbacks/screen inits/finishReload as without FastBoot "
                            + java.util.Arrays.toString(counts));
            check(o.fade.phase() == StartupFade.Phase.SKIPPED && g.decisions == 1 && g.selfChecks == 1,
                    shape + ": reentrant callback: completion recognised once (outermost RETURN), fade skipped, self-check ran");
            check(g.screenInitsAtDecision == reference[1],
                    shape + ": reentrant callback: decided after the outer call's screen re-init");
            check(frames >= 0 && frames <= 1, shape + ": reentrant callback: vanilla removed the overlay within a frame");
        }
    }

    /** The exact state sequence of the review's reproduction (FadeEdgeChecks). */
    static void reviewSequences() {
        StartupFade.resetForTest();
        StartupFade.Overlay rollback = StartupFade.onOverlayCreated(false, () -> false);
        rollback.atHead(-1);
        boolean completed = rollback.completedAt(100_000);
        long moved = rollback.decide(100_000, true, false, true);
        check(rollback.role == StartupFade.Role.OTHER && moved == 100_000,
                "review finding 5 sequence: a rollback overlay not built by the game constructor keeps its timestamp"
                        + " (completed=" + completed + ")");

        StartupFade.resetForTest();
        StartupFade.Overlay state = StartupFade.onOverlayCreated(false, () -> true);
        state.atHead(-1);      // outer completion call
        state.atHead(100_000); // nested render from the callback (NeoForge set the timestamp first)
        boolean inner = state.completedAt(100_000);
        boolean outer = state.completedAt(100_000);
        check(!inner && outer && state.decide(100_000, true, false, true) == 98_000
                        && state.phase() == StartupFade.Phase.SKIPPED && StartupFade.takeSelfCheckTurn(),
                "review finding 6 sequence: nested return ignored, outer return completes, self-check turn taken");
    }

    static void movedBackNeverNegative() {
        check(StartupFade.movedBack(1_000_000L) == 998_000L, "movedBack subtracts 2000 ms");
        check(StartupFade.movedBack(1500L) == 0L && StartupFade.movedBack(0L) == 0L,
                "movedBack never goes below 0 (vanilla draws the fade only while fadeOutStart > -1)");
    }

    /** Groundwork validation finding F1: a game clock younger than 2 s only shortens the fade, and says so. */
    static void youngClockShortened() {
        StartupFade.resetForTest();
        StartupFade.Overlay young = StartupFade.onOverlayCreated(false, () -> true);
        young.atHead(-1);
        check(young.completedAt(1_300L) && young.decide(1_300L, true, false, true) == 0L
                        && young.phase() == StartupFade.Phase.SKIPPED
                        && StartupFade.outcome() == StartupFade.Outcome.SHORTENED,
                "F1: clock 1300 ms at completion: fadeOutStart 0 (shortened to 700 ms), outcome SHORTENED");
        StartupFade.resetForTest();
        StartupFade.Overlay edge = StartupFade.onOverlayCreated(false, () -> true);
        edge.atHead(-1);
        check(edge.completedAt(2_000L) && edge.decide(2_000L, true, false, true) == 0L
                        && StartupFade.outcome() == StartupFade.Outcome.SKIPPED,
                "F1: clock exactly 2000 ms is a full skip (moved back by the whole fade)");
        StartupFade.resetForTest();
    }

    public static void main(String[] args) {
        youngClockShortened();
        for (Shape shape : Shape.values()) {
            vanillaReference(shape);
            firstBoot(shape);
            laterReloadUntouched(shape);
            failedStartup(shape);
            optionOff(shape);
            callbackReplacesOverlay(shape);
            throwingCallback(shape);
            customStartupRollback(shape);
            builtOutsideConstructor(shape);
            reentrantCallback(shape);
            escapedException(shape);
        }
        escapedNested();
        readinessUntouched();
        startupIdentity();
        stackCheck();
        reviewSequences();
        movedBackNeverNegative();
        System.out.println("fade harness: " + passed + " checks passed");
    }
}
