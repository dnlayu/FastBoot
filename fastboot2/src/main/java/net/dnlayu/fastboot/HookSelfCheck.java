// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * One startup log line that says whether every release hook is really in the
 * game classes. Tests grep for it:
 *
 * <pre>FastBoot 2.0.0 self-check OK: 4/4 hooks applied [LoadingOverlay.&lt;init&gt;, ...]; ...; prefetch: on (...)</pre>
 *
 * <p>Each hook is checked in the loaded target class itself: Mixin merges a
 * handler into its target under a name ending in {@code $<handler name>}, so a
 * declared method with that suffix proves the hook was woven in. Injection-point
 * drift already fails hard ({@code require = 1}); this line also catches a hook
 * that was never applied at all. It runs once, right after the first loading
 * overlay of the game has finished (StartupFade).
 */
public final class HookSelfCheck {
    record Hook(String label, String targetClass, String handler) {
    }

    private static final String OVERLAY = "net.minecraft.client.gui.screens.LoadingOverlay";
    /** The method(s) whose HEAD/RETURN observe the overlay's completion block. */
    private static final String COMPLETION = /*? if <26.1 {*/"render|tick"/*?} else {*//*"tick"*//*?}*/;

    static final List<Hook> HOOKS = hooks();

    private static volatile boolean done;

    private HookSelfCheck() {
    }

    private static List<Hook> hooks() {
        List<Hook> hooks = new ArrayList<>();
        hooks.add(new Hook("LoadingOverlay.<init>", OVERLAY, "fastboot$onCreated"));
        hooks.add(new Hook("LoadingOverlay." + COMPLETION + " HEAD", OVERLAY, "fastboot$beforeCompletion"));
        hooks.add(new Hook("LoadingOverlay." + COMPLETION + " RETURN", OVERLAY, "fastboot$afterCompletion"));
        // Prefetch's set-up point (design §3.6). require = 0 (R4 finding 11): a failed injection only means prefetch
        // is off, and this line then reads 3/4 (5/6) with the Main hook missing.
        hooks.add(new Hook("Main.main HEAD", "net.minecraft.client.main.Main", "fastboot$mainHead"));
        /*? if neoforge && <26.1 {*/
        String neoOverlay = "net.neoforged.neoforge.client.loading.NeoForgeLoadingOverlay";
        hooks.add(new Hook("NeoForgeLoadingOverlay.render HEAD", neoOverlay, "fastboot$neoBeforeCompletion"));
        hooks.add(new Hook("NeoForgeLoadingOverlay.render RETURN", neoOverlay, "fastboot$neoAfterCompletion"));
        /*?}*/
        return List.copyOf(hooks);
    }

    static String labels() {
        return HOOKS.stream().map(Hook::label).collect(Collectors.joining(", ", "[", "]"));
    }

    /** Logs the self-check line once, at the first overlay completion (also prefetch's "reload done" stop). */
    public static void run() {
        if (done) {
            return;
        }
        done = true;
        net.dnlayu.fastboot.prefetch.Prefetch.onStartupLoadDone();
        List<String> applied = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (Hook hook : HOOKS) {
            (isWoven(hook) ? applied : missing).add(hook.label());
        }
        String details = "completion in " + completionMethod()
                + "; startup fade: " + StartupFade.outcome().text
                /*? if neoforge {*/ + "; AT target cache: " + net.dnlayu.fastboot.neoforge.AtTargetsCache.status()/*?}*/
                /*? if neoforge && <26.1 {*/ + "; NeoForge overlay: " + net.dnlayu.fastboot.neoforge.v121.NeoForgeOverlayFade.describe()/*?}*/
                + "; prefetch: " + net.dnlayu.fastboot.prefetch.Prefetch.selfCheckClause();
        if (missing.isEmpty()) {
            FastBoot.LOGGER.info("FastBoot {} self-check OK: {}/{} hooks applied {}; {}",
                    BuildInfo.VERSION, applied.size(), HOOKS.size(), applied, details);
        } else {
            FastBoot.LOGGER.error("FastBoot {} self-check FAILED: {}/{} hooks applied {}; missing {}; {}",
                    BuildInfo.VERSION, applied.size(), HOOKS.size(), applied, missing, details);
        }
    }

    /**
     * Which {@code LoadingOverlay} method has the completion block in the running game:
     * {@code render} up to 1.21.8, {@code tick()} from 1.21.9 and in 26.x (it declares one then).
     */
    static String completionMethod() {
        try {
            Class<?> overlay = net.minecraft.client.gui.screens.LoadingOverlay.class;
            // Fabric 1.21.x runs on intermediary names: Overlay.tick() is method_74217 there.
            String tick = /*? if fabric && <26.1 {*//*"method_74217"*//*?} else {*/"tick"/*?}*/;
            overlay.getDeclaredMethod(tick);
            return "tick()";
        } catch (NoSuchMethodException e) {
            return "render";
        } catch (Throwable t) {
            FastBoot.LOGGER.warn("FastBoot: self-check could not inspect LoadingOverlay", t);
            return "?";
        }
    }

    private static boolean isWoven(Hook hook) {
        try {
            Class<?> target = /*? if fabric {*//*net.dnlayu.fastboot.fabric.FabricNames.hookTarget(hook.targetClass())*//*?} else {*/Class.forName(hook.targetClass(), false, HookSelfCheck.class.getClassLoader())/*?}*/;
            String suffix = "$" + hook.handler();
            for (Method method : target.getDeclaredMethods()) {
                String name = method.getName();
                if (name.equals(hook.handler()) || name.endsWith(suffix)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            FastBoot.LOGGER.warn("FastBoot: self-check could not inspect {}", hook.targetClass(), t);
            return false;
        }
    }
}
