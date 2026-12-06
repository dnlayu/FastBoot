package net.dnlayu.benchagent;

import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Startup timing harness for the Fabric benchmark (port of the NeoForge visual
 * agent's JoinTimer; test harness only, never shipped). Inactive unless
 * {@code -Dbenchagent.out=<file.json>} is set. All times are ms since JVM start.
 *
 * <ul>
 *   <li>{@code title_ms}: first client tick (Minecraft.tick TAIL) on which the
 *       title screen is the active screen and no overlay covers it. Fabric has no
 *       early loading window: until then the window shows vanilla's Mojang
 *       loading overlay.</li>
 *   <li>{@code in_world_ms}: first tick with a level and player and no screen.</li>
 *   <li>{@code playable_ms}: the last growth of the rendered-section count before
 *       the compile queue is empty and the count holds for 3 s (60 ticks); same rule
 *       as the NeoForge agent. With Sodium these vanilla methods report Sodium's
 *       renderer state.</li>
 *   <li>{@code sound_*}: SoundEngine.loadLibrary start/end and whether the device
 *       opened, and the first sound handed to an open engine.</li>
 * </ul>
 *
 * Modes ({@code -Dbenchagent.mode}): {@code join} (default) opens
 * {@code -Dbenchagent.world} at the title, waits for playable, takes the
 * screenshot {@code <out>-world.png} 2 s later and stops the game. {@code title}
 * stays at the title for {@code -Dbenchagent.title_hold_ms} (default 12000),
 * takes {@code <out>-title.png} 3 s after the title, and stops.
 */
public final class BenchAgent implements ClientModInitializer {
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private static final String OUT = System.getProperty("benchagent.out");
    private static final String MODE = System.getProperty("benchagent.mode", "join");
    private static final String WORLD = System.getProperty("benchagent.world", "");
    private static final long TITLE_HOLD_MS = Long.getLong("benchagent.title_hold_ms", 12_000L);
    private static final long TIMEOUT_MS = Long.getLong("benchagent.timeout_ms", 600_000L);
    private static final boolean ACTIVE = OUT != null && !OUT.isBlank();

    private static long initMs = -1;
    private static long firstTickMs = -1;
    private static long titleMs = -1;
    private static long joinStartMs = -1;
    private static long inWorldMs = -1;
    private static long playableMs = -1;
    private static long lastGrowthMs = -1;
    private static int lastSections = -1;
    private static int stableTicks;
    private static long shotDueMs = -1;
    private static String shotPath;
    private static long finishDueMs = -1;
    private static boolean done;

    private static volatile long soundLoadStartMs = -1;
    private static volatile long soundLoadEndMs = -1;
    private static volatile int soundLoadCount;
    private static volatile boolean soundLoaded;
    private static volatile long soundFirstPlayMs = -1;
    private static volatile String soundFirstPlay = "";

    private static long now() {
        return System.currentTimeMillis() - JVM_START;
    }

    @Override
    public void onInitializeClient() {
        initMs = now();
        if (ACTIVE) {
            System.out.println("[benchagent] active: mode=" + MODE + " out=" + OUT);
        }
    }

    public static void onSoundLoadStart() {
        if (soundLoadStartMs < 0) {
            soundLoadStartMs = now();
        }
    }

    public static void onSoundLoadEnd(boolean loaded) {
        soundLoadCount++;
        if (soundLoadEndMs < 0) {
            soundLoadEndMs = now();
            soundLoaded = loaded;
        }
    }

    public static void onSoundPlay(String id) {
        if (soundFirstPlayMs < 0) {
            soundFirstPlayMs = now();
            soundFirstPlay = id;
        }
    }

    public static void tick(Minecraft mc) {
        if (!ACTIVE || done) {
            return;
        }
        long t = now();
        if (firstTickMs < 0) {
            firstTickMs = t;
        }
        if (shotDueMs >= 0 && t >= shotDueMs) {
            shotDueMs = -1;
            screenshot(mc, shotPath);
        }
        if (finishDueMs >= 0) {
            if (t >= finishDueMs) {
                finish(mc, "ok");
            }
            return;
        }
        boolean titleReady = mc.screen instanceof TitleScreen && mc.getOverlay() == null;
        if (titleMs < 0) {
            if (titleReady) {
                titleMs = t;
                if ("title".equals(MODE)) {
                    shotPath = OUT.replaceAll("\\.json$", "") + "-title.png";
                    shotDueMs = t + 3_000L;
                    finishDueMs = t + Math.max(TITLE_HOLD_MS, 4_000L);
                } else {
                    joinStartMs = t;
                    try {
                        mc.createWorldOpenFlows().openWorld(WORLD, () -> mc.setScreen(new TitleScreen()));
                    } catch (Throwable e) {
                        System.err.println("[benchagent] join failed: " + e);
                        finish(mc, "join_failed");
                    }
                }
            }
            return;
        }
        if (t - titleMs > TIMEOUT_MS) {
            finish(mc, "timeout");
            return;
        }
        boolean inWorld = mc.level != null && mc.player != null && mc.screen == null;
        if (!inWorld) {
            return;
        }
        if (inWorldMs < 0) {
            inWorldMs = t;
        }
        int sections = mc.levelRenderer.countRenderedSections();
        if (sections != lastSections) {
            lastSections = sections;
            lastGrowthMs = t;
            stableTicks = 0;
        }
        if (mc.levelRenderer.hasRenderedAllSections() && sections > 0) {
            if (++stableTicks >= 60 && playableMs < 0) {
                playableMs = lastGrowthMs;
                shotPath = OUT.replaceAll("\\.json$", "") + "-world.png";
                shotDueMs = t + 2_000L;
                finishDueMs = t + 3_000L;
            }
        } else {
            stableTicks = 0;
        }
    }

    private static void screenshot(Minecraft mc, String path) {
        try (NativeImage image = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
            image.writeToFile(Path.of(path));
        } catch (Throwable e) {
            System.err.println("[benchagent] screenshot failed: " + e);
        }
    }

    /** Sodium's renderer has no section manager without a level, so only ask in a world. */
    private static int sectionsOrMinusOne(Minecraft mc) {
        try {
            return mc.level == null || mc.levelRenderer == null ? -1 : mc.levelRenderer.countRenderedSections();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static void finish(Minecraft mc, String status) {
        done = true;
        String json = String.format(
                "{\"status\":\"%s\",\"mode\":\"%s\",\"level\":\"%s\",\"init_ms\":%d,\"first_tick_ms\":%d,"
                        + "\"title_ms\":%d,\"join_start_ms\":%d,\"in_world_ms\":%d,\"playable_ms\":%d,"
                        + "\"rendered_sections\":%d,\"sound_load_start_ms\":%d,\"sound_load_end_ms\":%d,"
                        + "\"sound_loaded\":%s,\"sound_load_count\":%d,\"sound_first_play_ms\":%d,"
                        + "\"sound_first_play\":\"%s\",\"finished_ms\":%d}%n",
                status, MODE, WORLD, initMs, firstTickMs, titleMs, joinStartMs, inWorldMs, playableMs,
                sectionsOrMinusOne(mc),
                soundLoadStartMs, soundLoadEndMs, soundLoaded, soundLoadCount, soundFirstPlayMs,
                soundFirstPlay.replace("\"", "'"), now());
        try {
            Path out = Path.of(OUT).toAbsolutePath();
            Files.createDirectories(out.getParent());
            Files.writeString(out, json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.err.println("[benchagent] write failed: " + e);
        }
        System.out.println("[benchagent] " + json.trim());
        mc.stop();
    }
}
