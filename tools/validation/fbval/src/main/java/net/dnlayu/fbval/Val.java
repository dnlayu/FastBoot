package net.dnlayu.fbval;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.gui.screens.Overlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.server.packs.repository.PackRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * FastBoot groundwork validation probe (test harness only, never shipped; inactive unless
 * {@code -Dfbval.out=<file.json>} is set). It observes what the review's in-game validation asks
 * for, independently of FastBoot's own log lines, and can drive and break reloads:
 *
 * <ul>
 *   <li>every {@code LoadingOverlay}: construction (class, fadeIn, built in Minecraft.&lt;init&gt;),
 *       each completion-callback call (result, frame) through a wrapper around its
 *       {@code onFinish} field(s), screen inits after the callback in the same frame, and its
 *       removal (who called setOverlay, ms and frames after the callback);</li>
 *   <li>{@code ResourceLoadStateTracker.finishReload()} calls; every {@code reloadResourcePacks}
 *       future (request time, screen/overlay then, completion or not);</li>
 *   <li>the title screen and in-world milestones (TITLE, IN_WORLD);</li>
 *   <li>injected reload failures ({@code fbval.fail_reloads=1,3}: those client reloads, 1 = startup,
 *       get a listener that throws), forced reloads during / right at / right after the startup
 *       completion, a nested {@code tick()} of the startup overlay from its own callback
 *       ({@code fbval.reenter}, review finding 6), and a step script ({@code fbval.script});</li>
 *   <li>NeoForge: an access-transformer audit of every AT target class (AtAudit).</li>
 * </ul>
 *
 * Writes {@code fbval.out} (JSON) at "quit" and logs one {@code [fbval]} line per event.
 */
public final class Val {
    public static final Logger LOG = LoggerFactory.getLogger("fbval");
    static final String OUT = System.getProperty("fbval.out");
    public static final boolean ACTIVE = OUT != null && !OUT.isBlank();
    static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    static final Set<Integer> FAIL_RELOADS = ints(System.getProperty("fbval.fail_reloads", ""));
    static final int RELOAD_DURING_STARTUP_TICK = Integer.getInteger("fbval.reload_during_startup", -1);
    static final boolean RELOAD_IN_CALLBACK = Boolean.getBoolean("fbval.reload_in_callback");
    static final boolean RELOAD_AFTER_REMOVAL = Boolean.getBoolean("fbval.reload_after_removal");
    static final boolean REENTER = Boolean.getBoolean("fbval.reenter");
    static final String SCRIPT = System.getProperty("fbval.script", "title,wait:40,quit");
    static final String PACK_ID = System.getProperty("fbval.pack_id", "file/fbval-pack.zip");
    static final int MAX_TICKS = Integer.getInteger("fbval.max_ticks", 20 * 600);

    public static volatile String loader = "?";

    static int frame;
    static int ticks;
    static long titleMs = -1;
    static long worldMs = -1;
    static int createReloads;
    static final List<Long> finishReloads = new ArrayList<>();
    static final List<OverlayRec> overlays = new ArrayList<>();
    static final Map<Object, OverlayRec> byOverlay = new IdentityHashMap<>();
    static final List<ReloadRec> reloads = new ArrayList<>();
    static final Map<Object, ReloadRec> byFuture = new IdentityHashMap<>();
    static final List<String> events = new ArrayList<>();
    static final List<String> problems = new ArrayList<>();
    /** AT audit and icon results (written under "checks"). */
    static final Map<String, Object> audit = new LinkedHashMap<>();
    static OverlayRec lastCallback;
    static int inPublicReload;
    static boolean reloadDuringStartupDone;
    static boolean reloadAfterRemovalDone;
    static boolean finished;

    private Val() {
    }

    static long now() {
        return System.currentTimeMillis() - JVM_START;
    }

    static Set<Integer> ints(String csv) {
        Set<Integer> out = new TreeSet<>();
        for (String s : csv.split(",")) {
            if (!s.isBlank()) {
                out.add(Integer.parseInt(s.trim()));
            }
        }
        return out;
    }

    static void event(String text) {
        String line = "t=" + now() + " f=" + frame + " " + text;
        events.add(line);
        LOG.info("[fbval] {}", line);
    }

    static void problem(String text) {
        problems.add(text);
        event("PROBLEM " + text);
    }

    public static void onInit() {
        if (ACTIVE) {
            event("ACTIVE loader=" + loader + " script=" + SCRIPT + " fail_reloads=" + FAIL_RELOADS + " reenter=" + REENTER
                    + " reload_during_startup=" + RELOAD_DURING_STARTUP_TICK + " reload_in_callback=" + RELOAD_IN_CALLBACK
                    + " reload_after_removal=" + RELOAD_AFTER_REMOVAL);
        }
    }

    // ---- version-specific access ----------------------------------------------------------------

    static Screen screen(Minecraft mc) {
        return /*? if <26.2 {*/mc.screen/*?} else {*//*mc.gui.screen()*//*?}*/;
    }

    static Overlay overlay(Minecraft mc) {
        return /*? if <26.2 {*/mc.getOverlay()/*?} else {*//*mc.gui.overlay()*//*?}*/;
    }

    /** For the mixins: the overlay before setOverlay changes it. */
    public static Overlay currentOverlay(Minecraft mc) {
        return overlay(mc);
    }

    static void setScreen(Minecraft mc, Screen s) {
        /*? if <26.2 {*/mc.setScreen(s);/*?} else {*//*mc.gui.setScreen(s);*//*?}*/
    }

    /** OptionsScreen(Screen, Options) on 1.21.x and 26.2+, (Screen, Options, boolean inGame) on 26.1.x. */
    static Screen optionsScreen(Minecraft mc, Screen parent) {
        try {
            for (java.lang.reflect.Constructor<?> c : OptionsScreen.class.getConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 2) {
                    return (Screen) c.newInstance(parent, mc.options);
                }
                if (p.length == 3 && p[2] == boolean.class) {
                    return (Screen) c.newInstance(parent, mc.options, mc.level != null);
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("OptionsScreen: " + e, e);
        }
        throw new IllegalStateException("no OptionsScreen(Screen, Options[, boolean]) constructor");
    }

    /** The game's own clock (Util.getMillis(); GLFW time since window creation on 1.21.x). Util moved in 26.x. */
    static long gameMillis() {
        /*? if <26.1 {*/
        if (!utilMoved) {
            try {
                return net.minecraft.Util.getMillis();
            } catch (LinkageError e) {
                utilMoved = true; // NeoForge 1.21.11 already has net.minecraft.util.Util (Mojang names)
            }
        }
        /*?}*/
        try {
            if (utilMillis == null) {
                utilMillis = Class.forName("net.minecraft.util.Util").getMethod("getMillis");
            }
            return (long) utilMillis.invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return -1;
        }
    }

    static boolean utilMoved;
    static Method utilMillis;

    static String name(Object o) {
        return o == null ? "null" : o.getClass().getName();
    }

    // ---- overlays -------------------------------------------------------------------------------

    static final class OverlayRec {
        final int id;
        final String cls;
        final boolean fadeIn;
        final boolean builtInGameConstructor;
        final long createdMs = now();
        final int createdFrame = frame;
        final List<String> callbacks = new ArrayList<>();
        long firstCallbackMs = -1;
        int firstCallbackFrame = -1;
        /** Util.getMillis() at the first callback: the game's own clock, GLFW time since window creation on 1.21.x. */
        long gameMillisAtCallback = -1;
        long gameMillisAtRemoval = -1;
        int callbackReturnedFrame = -1;
        int screenInitsAfterCallback;
        int wrappedFields;
        long installedMs = -1;
        long removedMs = -1;
        int removedFrame = -1;
        String removedBy;
        String replacedBy;

        OverlayRec(Object overlay, boolean fadeIn) {
            this.id = overlays.size() + 1;
            this.cls = name(overlay);
            this.fadeIn = fadeIn;
            this.builtInGameConstructor = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(s -> s.anyMatch(f -> f.getDeclaringClass() == Minecraft.class && f.getMethodName().equals("<init>")));
        }

        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("class", cls);
            m.put("fade_in", fadeIn);
            m.put("built_in_game_constructor", builtInGameConstructor);
            m.put("created_ms", createdMs);
            m.put("created_frame", createdFrame);
            m.put("installed_ms", installedMs);
            m.put("wrapped_callback_fields", wrappedFields);
            m.put("callbacks", callbacks);
            m.put("first_callback_ms", firstCallbackMs);
            m.put("first_callback_frame", firstCallbackFrame);
            m.put("game_millis_at_callback", gameMillisAtCallback);
            m.put("game_millis_at_removal", gameMillisAtRemoval);
            m.put("screen_inits_after_callback", screenInitsAfterCallback);
            m.put("removed_ms", removedMs);
            m.put("removed_frame", removedFrame);
            m.put("removed_by", removedBy);
            m.put("replaced_by", replacedBy);
            m.put("ms_callback_to_removal", removedMs >= 0 && firstCallbackMs >= 0 ? removedMs - firstCallbackMs : null);
            m.put("frames_callback_to_removal", removedFrame >= 0 && firstCallbackFrame >= 0 ? removedFrame - firstCallbackFrame : null);
            return m;
        }
    }

    /** LoadingOverlay.<init> RETURN (the runtime class may be a subclass still being constructed). */
    public static void onOverlayCreated(Object overlay, boolean fadeIn) {
        if (!ACTIVE) {
            return;
        }
        OverlayRec rec = new OverlayRec(overlay, fadeIn);
        overlays.add(rec);
        byOverlay.put(overlay, rec);
        event("OVERLAY_NEW id=" + rec.id + " class=" + rec.cls + " fadeIn=" + fadeIn
                + " inGameConstructor=" + rec.builtInGameConstructor + " createReloads=" + createReloads);
    }

    /** setOverlay HEAD (Minecraft below 26.2, Gui from 26.2). */
    public static void onSetOverlay(Minecraft mc, Object old, Object next) {
        if (!ACTIVE || old == next) {
            return;
        }
        OverlayRec gone = old == null ? null : byOverlay.get(old);
        if (gone != null && gone.removedMs < 0) {
            gone.removedMs = now();
            gone.removedFrame = frame;
            gone.gameMillisAtRemoval = gameMillis();
            gone.removedBy = caller();
            gone.replacedBy = next == null ? null : name(next);
            event("OVERLAY_REMOVED id=" + gone.id + " by=" + gone.removedBy + " next=" + gone.replacedBy
                    + " gameMillis=" + gone.gameMillisAtRemoval
                    + " msAfterCallback=" + (gone.firstCallbackMs < 0 ? "none" : gone.removedMs - gone.firstCallbackMs)
                    + " framesAfterCallback=" + (gone.firstCallbackFrame < 0 ? "none" : gone.removedFrame - gone.firstCallbackFrame));
        }
        if (next instanceof LoadingOverlay) {
            OverlayRec rec = byOverlay.get(next);
            if (rec == null) {
                problem("LoadingOverlay installed without a constructor record: " + name(next));
                return;
            }
            rec.installedMs = now();
            rec.wrappedFields = wrapCallbacks(next, rec);
            event("OVERLAY_SET id=" + rec.id + " wrappedCallbackFields=" + rec.wrappedFields);
        }
    }

    /** Who called setOverlay: past fbval's frames and the mixin handler, then past setOverlay itself. */
    static String caller() {
        return StackWalker.getInstance().walk(s -> s
                .dropWhile(f -> f.getClassName().startsWith("net.dnlayu.fbval") || f.getMethodName().contains("fbval$"))
                .skip(1)
                .findFirst().map(f -> f.getClassName() + "." + f.getMethodName()).orElse("?"));
    }

    /**
     * Wraps every non-null {@code Consumer} instance field of the overlay (vanilla's onFinish, and
     * NeoForgeLoadingOverlay's own on NeoForge 21.1-21.8) in a counting wrapper. Reflection, because the
     * NeoForge field exists only in some versions.
     */
    @SuppressWarnings("unchecked")
    static int wrapCallbacks(Object overlay, OverlayRec rec) {
        int n = 0;
        for (Class<?> c = overlay.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType() != Consumer.class) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object current = f.get(overlay);
                    if (current == null || current instanceof Wrapped) {
                        continue;
                    }
                    f.set(overlay, new Wrapped((Consumer<Optional<Throwable>>) current, rec, overlay));
                    n++;
                } catch (ReflectiveOperationException | RuntimeException e) {
                    problem("cannot wrap " + c.getName() + "." + f.getName() + ": " + e);
                }
            }
        }
        return n;
    }

    /** The counting wrapper around an overlay's completion callback. */
    static final class Wrapped implements Consumer<Optional<Throwable>> {
        final Consumer<Optional<Throwable>> inner;
        final OverlayRec rec;
        final Object overlay;

        Wrapped(Consumer<Optional<Throwable>> inner, OverlayRec rec, Object overlay) {
            this.inner = inner;
            this.rec = rec;
            this.overlay = overlay;
        }

        @Override
        public void accept(Optional<Throwable> result) {
            String what = result.isPresent() ? "error:" + result.get().getClass().getSimpleName() : "ok";
            rec.callbacks.add("t=" + now() + " f=" + frame + " " + what);
            if (rec.firstCallbackMs < 0) {
                rec.firstCallbackMs = now();
                rec.firstCallbackFrame = frame;
                rec.gameMillisAtCallback = gameMillis();
            }
            event("CALLBACK id=" + rec.id + " n=" + rec.callbacks.size() + " result=" + what + " gameMillis="
                    + gameMillis());
            try {
                inner.accept(result);
            } finally {
                rec.callbackReturnedFrame = frame;
                lastCallback = rec;
                event("CALLBACK_END id=" + rec.id);
            }
            if (rec.id == 1 && result.isEmpty()) {
                if (REENTER) {
                    reenter(overlay, rec);
                }
                if (RELOAD_IN_CALLBACK) {
                    requestReload(Minecraft.getInstance(), "in-startup-callback");
                }
            }
        }
    }

    static boolean reentered;

    /** Review finding 6: the callback ticks the same overlay again (tick-completion versions only), once. */
    static void reenter(Object overlay, OverlayRec rec) {
        if (reentered) {
            return;
        }
        reentered = true;
        for (String n : new String[] {"tick", "method_74217"}) {
            try {
                Method m = overlay.getClass().getMethod(n);
                event("REENTER id=" + rec.id + " calling nested " + n + "()");
                m.invoke(overlay);
                event("REENTER_DONE id=" + rec.id);
                return;
            } catch (NoSuchMethodException e) {
                // try the next name
            } catch (ReflectiveOperationException | RuntimeException e) {
                problem("nested tick failed: " + e);
                return;
            }
        }
        event("REENTER_SKIPPED id=" + rec.id + " (no Overlay.tick() in this version: render-completion line)");
    }

    /** Screen.init HEAD. */
    public static void onScreenInit(Object screen) {
        if (!ACTIVE) {
            return;
        }
        OverlayRec rec = lastCallback;
        if (rec != null && rec.callbackReturnedFrame == frame) {
            rec.screenInitsAfterCallback++;
            event("SCREEN_INIT_AFTER_CALLBACK id=" + rec.id + " screen=" + name(screen));
        }
    }

    // ---- reloads --------------------------------------------------------------------------------

    static final class ReloadRec {
        final int k;
        final String api;
        final String why;
        final long requestMs = now();
        final int requestFrame = frame;
        final String screenAtRequest;
        final String overlayAtRequest;
        long doneMs = -1;
        String result = "pending";

        ReloadRec(int k, String api, String why, Minecraft mc) {
            this.k = k;
            this.api = api;
            this.why = why;
            this.screenAtRequest = name(screen(mc));
            this.overlayAtRequest = name(overlay(mc));
        }

        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("k", k);
            m.put("api", api);
            m.put("why", why);
            m.put("request_ms", requestMs);
            m.put("request_frame", requestFrame);
            m.put("screen_at_request", screenAtRequest);
            m.put("overlay_at_request", overlayAtRequest);
            m.put("done_ms", doneMs);
            m.put("result", result);
            return m;
        }
    }

    static String pendingWhy;

    public static void onPublicReloadHead() {
        inPublicReload++;
    }

    /** reloadResourcePacks() RETURN (public) or reloadResourcePacks(boolean, cookie) RETURN when not inside the public one. */
    public static void onReloadReturned(Minecraft mc, CompletableFuture<?> future, boolean publicApi) {
        if (publicApi) {
            inPublicReload = Math.max(0, inPublicReload - 1);
        }
        if (!ACTIVE || future == null || (!publicApi && inPublicReload > 0)) {
            return;
        }
        ReloadRec existing = byFuture.get(future);
        if (existing != null) {
            event("RELOAD_REQUEST_SAME_FUTURE k=" + existing.k + " api=" + (publicApi ? "public" : "internal"));
            return;
        }
        String why = pendingWhy != null ? pendingWhy : publicApi ? "other" : "internal (recovery)";
        pendingWhy = null;
        ReloadRec rec = new ReloadRec(reloads.size() + 1, publicApi ? "public" : "internal", why, mc);
        reloads.add(rec);
        byFuture.put(future, rec);
        event("RELOAD_REQUEST k=" + rec.k + " api=" + rec.api + " why=" + why + " screen=" + rec.screenAtRequest
                + " overlay=" + rec.overlayAtRequest + " queued=" + (rec.overlayAtRequest.contains("LoadingOverlay")));
        future.whenComplete((v, t) -> {
            rec.doneMs = now();
            rec.result = t == null ? "ok" : "exception:" + t.getClass().getSimpleName();
            event("RELOAD_DONE k=" + rec.k + " result=" + rec.result + " ms=" + (rec.doneMs - rec.requestMs));
        });
    }

    static CompletableFuture<?> requestReload(Minecraft mc, String why) {
        pendingWhy = why;
        CompletableFuture<?> f = mc.reloadResourcePacks();
        pendingWhy = null;
        return f;
    }

    /** ResourceLoadStateTracker.finishReload() HEAD. */
    public static void onFinishReload() {
        if (ACTIVE) {
            finishReloads.add(now());
            event("FINISH_RELOAD n=" + finishReloads.size());
        }
    }

    /** ReloadableResourceManager.createReload HEAD: numbers the client reloads; the first one registers the failure listener. */
    public static void onCreateReload(Object manager) {
        if (!ACTIVE) {
            return;
        }
        createReloads++;
        event("CREATE_RELOAD n=" + createReloads + (FAIL_RELOADS.contains(createReloads) ? " (will fail: injected)" : ""));
        if (createReloads == 1 && !FAIL_RELOADS.isEmpty()) {
            FailingListener.register(manager);
        }
    }

    // ---- ticks and the script -------------------------------------------------------------------

    /** Minecraft.runTick HEAD: one frame. */
    public static void onFrame() {
        frame++;
    }

    static int step;
    static boolean stepStarted;
    static int stepStartTick;
    static CompletableFuture<?> stepFuture;
    static int reloadsAtStepStart;

    /** Minecraft.tick TAIL. */
    public static void tick(Minecraft mc) {
        if (!ACTIVE || finished) {
            return;
        }
        ticks++;
        Screen screen = screen(mc);
        Overlay overlay = overlay(mc);
        if (titleMs < 0 && screen instanceof TitleScreen && overlay == null) {
            titleMs = now();
            event("TITLE");
        }
        if (worldMs < 0 && mc.level != null && mc.player != null && overlay == null && screen == null) {
            worldMs = now();
            event("IN_WORLD");
        }
        OverlayRec startup = overlays.isEmpty() ? null : overlays.get(0);
        if (RELOAD_DURING_STARTUP_TICK >= 0 && !reloadDuringStartupDone && ticks >= RELOAD_DURING_STARTUP_TICK
                && startup != null && startup.firstCallbackMs < 0) {
            reloadDuringStartupDone = true;
            requestReload(mc, "during-startup-load");
        }
        if (RELOAD_AFTER_REMOVAL && !reloadAfterRemovalDone && startup != null && startup.removedMs >= 0) {
            reloadAfterRemovalDone = true;
            requestReload(mc, "right-after-startup-removal");
        }
        if (ticks > MAX_TICKS) {
            problem("max ticks reached at step " + step);
            quit(mc);
            return;
        }
        runScript(mc, screen, overlay);
    }

    static void runScript(Minecraft mc, Screen screen, Overlay overlay) {
        String[] steps = SCRIPT.split(",");
        if (step >= steps.length) {
            return;
        }
        String s = steps[step].trim();
        boolean first = !stepStarted;
        if (first) {
            stepStarted = true;
            stepStartTick = ticks;
        }
        int age = ticks - stepStartTick;
        boolean done;
        int timeout = 20 * 60;
        try {
            if (s.equals("title")) {
                done = titleMs >= 0;
                timeout = 20 * 400;
            } else if (s.equals("world")) {
                done = worldMs >= 0;
                timeout = 20 * 400;
            } else if (s.startsWith("wait:")) {
                done = age >= Integer.parseInt(s.substring(5));
            } else if (s.equals("reload")) {
                if (first) {
                    stepFuture = requestReload(mc, "script reload (F3+T) on " + name(screen));
                }
                done = !first && stepFuture.isDone() && overlay == null;
            } else if (s.equals("options")) {
                setScreen(mc, optionsScreen(mc, screen));
                done = true;
            } else if (s.equals("title_screen")) {
                setScreen(mc, new TitleScreen());
                done = true;
            } else if (s.startsWith("lang:")) {
                if (first) {
                    String code = s.substring(5);
                    mc.getLanguageManager().setSelected(code);
                    mc.options.languageCode = code;
                    stepFuture = requestReload(mc, "language " + code);
                    mc.options.save();
                }
                done = !first && stepFuture.isDone() && overlay == null;
            } else if (s.equals("pack:on") || s.equals("pack:off")) {
                if (first) {
                    PackRepository repo = mc.getResourcePackRepository();
                    repo.reload();
                    boolean changed = s.endsWith("on") ? repo.addPack(PACK_ID) : repo.removePack(PACK_ID);
                    reloadsAtStepStart = reloads.size();
                    pendingWhy = "resource pack " + s.substring(5) + " (" + PACK_ID + ", changed=" + changed + ")";
                    mc.options.updateResourcePacks(repo);
                    pendingWhy = null;
                    if (!changed) {
                        problem("pack step " + s + " changed nothing (pack " + PACK_ID + " not available?)");
                    }
                }
                done = !first && overlay == null && reloads.size() > reloadsAtStepStart
                        && reloads.get(reloads.size() - 1).doneMs >= 0;
                if (!first && age > 40 && reloads.size() == reloadsAtStepStart) {
                    done = true;
                }
            } else if (s.equals("waitreloads")) {
                done = overlay == null && reloads.stream().allMatch(r -> r.doneMs >= 0);
                timeout = 20 * 120;
            } else if (s.equals("icon")) {
                IconCheck.run(audit);
                done = true;
            } else if (s.equals("reload_nowait")) {
                requestReload(mc, "script reload (F3+T, not awaited) on " + name(screen));
                done = true;
            } else if (s.equals("audit")) {
                AtAudit.run(mc, audit);
                done = true;
            } else if (s.equals("quit")) {
                quit(mc);
                return;
            } else {
                problem("unknown script step " + s);
                done = true;
            }
        } catch (RuntimeException | LinkageError e) {
            problem("step " + s + " threw " + e);
            done = true;
        }
        if (!done && age > timeout) {
            problem("step " + s + " timed out after " + age + " ticks");
            done = true;
        }
        if (done) {
            event("STEP_DONE " + s + " ticks=" + age);
            step++;
            stepStarted = false;
            stepFuture = null;
        }
    }

    static void quit(Minecraft mc) {
        finished = true;
        write();
        event("QUIT");
        mc.stop();
    }

    static void write() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fbval", 1);
        out.put("loader", loader);
        out.put("script", SCRIPT);
        out.put("fail_reloads", new ArrayList<>(FAIL_RELOADS));
        out.put("reenter", REENTER);
        out.put("fastboot_enabled_property", String.valueOf(System.getProperty("fastboot.enabled")));
        out.put("title_ms", titleMs);
        out.put("world_ms", worldMs);
        out.put("frames", frame);
        out.put("ticks", ticks);
        out.put("create_reloads", createReloads);
        out.put("finish_reloads", finishReloads);
        List<Object> o = new ArrayList<>();
        overlays.forEach(r -> o.add(r.json()));
        out.put("overlays", o);
        List<Object> r = new ArrayList<>();
        reloads.forEach(x -> r.add(x.json()));
        out.put("reloads", r);
        out.put("problems", problems);
        out.put("checks", audit);
        out.put("events", events);
        try {
            Path p = Path.of(OUT);
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            Json.write(p, out);
        } catch (Exception e) {
            LOG.error("[fbval] could not write {}", OUT, e);
        }
    }
}
