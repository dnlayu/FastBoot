// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * FastBoot's switches.
 *
 * <ul>
 *   <li>{@code -Dfastboot.enabled=false} (JVM property only, read once): applies no mixin and
 *       installs nothing, so the game stays class-for-class vanilla.</li>
 *   <li>{@code config/fastboot.properties}, written with its defaults and comments on first start.
 *       A JVM property {@code -Dfastboot.<key>=true|false} overrides the file.</li>
 * </ul>
 */
public final class FastBootConfig {
    /**
     * Kill switch: {@code -Dfastboot.enabled=false} applies no mixin at all. Only {@code true}/{@code false}
     * (any case) count; anything else ({@code 1}, {@code yes}, a typo) keeps FastBoot enabled, with one warning.
     */
    public static final boolean ENABLED = enabledProperty(System.getProperty("fastboot.enabled"));

    public static final String FILE_NAME = "fastboot.properties";
    public static final String SKIP_STARTUP_FADE = "skip_startup_fade";
    public static final String AT_TARGET_CACHE = "at_target_cache";
    public static final String PREFETCH = "prefetch";
    public static final String PREFETCH_THREADS = "prefetch_threads";
    public static final String PREFETCH_RECORD_EVERY = "prefetch_record_every";
    public static final String PREFETCH_STOP_SECONDS = "prefetch_stop_seconds";
    /** "auto" for the numeric prefetch keys. */
    public static final int AUTO = -1;

    /** Written when the file does not exist. Each comment says honestly what the option does. */
    static final String DEFAULT_FILE = String.join("\n",
            "# FastBoot settings. Delete this file to get the defaults back.",
            "# A JVM argument -Dfastboot.<key>=true|false overrides a value here.",
            "",
            "# Skips the 2-second fade-out after the first startup load; does not make loading faster.",
            "# Only the first loading screen after starting the game is affected. Reloads later on",
            "# (F3+T, resource packs, language, server resource packs) keep the vanilla fade.",
            SKIP_STARTUP_FADE + "=true",
            "",
            "# NeoForge only: caches NeoForge's list of access-transformer target classes instead of",
            "# rebuilding it for every class the game loads. Never changes which classes are transformed;",
            "# turns itself off where NeoForge does not have this cost, or when its startup check fails.",
            AT_TARGET_CACHE + "=true",
            "",
            "# Loads game classes in the background while Minecraft starts, on spare processor threads.",
            "# It checks your setup once at startup and switches itself off (with one line in the log) whenever",
            "# it can't be sure it is safe, for example with a Java agent or an unusual setup. It never stops the",
            "# game from starting and doesn't change how any mod is loaded. The first launch after a mod change",
            "# records which classes load at startup; the launches after it use that record.",
            PREFETCH + "=true",
            "# Background threads: auto (none below 4 processor threads, 1 below 8, else 2), or 0, 1, 2.",
            PREFETCH_THREADS + "=auto",
            "# Record the startup classes again every Nth launch (0 = only after a mod change).",
            PREFETCH_RECORD_EVERY + "=20",
            "# Stop background loading at the latest this many seconds after the game starts. auto = 120, or",
            "# 1.5 times the recorded startup time when that is longer (at most 600).",
            PREFETCH_STOP_SECONDS + "=auto",
            "");

    private static volatile Values values;

    private FastBootConfig() {
    }

    /** The parsed options. The numeric prefetch keys use {@link #AUTO} for "auto". */
    public record Values(boolean skipStartupFade, boolean atTargetCache, boolean prefetch, int prefetchThreads,
            int prefetchRecordEvery, int prefetchStopSeconds) {
        static final Values DEFAULTS = new Values(true, true, true, AUTO, 20, AUTO);
    }

    public static boolean skipStartupFade() {
        return ENABLED && get().skipStartupFade();
    }

    public static boolean atTargetCache() {
        return ENABLED && get().atTargetCache();
    }

    public static boolean prefetch() {
        return ENABLED && get().prefetch();
    }

    /** The game directory (prefetch keeps its list in {@code <gameDir>/fastboot}); null if the loader can't say. */
    public static Path gameDir() {
        try {
            return /*? if fabric {*//*net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir()*//*?} else {*/net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()/*?}*/;
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** Loads the file once (creating it with the defaults when absent). Never throws. */
    public static Values get() {
        Values v = values;
        if (v == null) {
            synchronized (FastBootConfig.class) {
                v = values;
                if (v == null) {
                    v = load(configDir());
                    values = v;
                }
            }
        }
        return v;
    }

    static Values load(Path dir) {
        Properties file = new Properties();
        if (dir != null) {
            Path path = dir.resolve(FILE_NAME);
            try {
                if (Files.isRegularFile(path)) {
                    try (Reader in = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                        file.load(in);
                    }
                } else {
                    Files.createDirectories(dir);
                    try (Writer out = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                        out.write(DEFAULT_FILE);
                    }
                }
            } catch (IOException | RuntimeException e) {
                FastBoot.LOGGER.warn("FastBoot: could not read or write {}; using the defaults.", path, e);
                file.clear();
            }
        }
        return new Values(
                flag(file, SKIP_STARTUP_FADE, Values.DEFAULTS.skipStartupFade()),
                flag(file, AT_TARGET_CACHE, Values.DEFAULTS.atTargetCache()),
                flag(file, PREFETCH, Values.DEFAULTS.prefetch()),
                number(file, PREFETCH_THREADS, Values.DEFAULTS.prefetchThreads(), 0, 2),
                number(file, PREFETCH_RECORD_EVERY, Values.DEFAULTS.prefetchRecordEvery(), 0, 1_000_000),
                number(file, PREFETCH_STOP_SECONDS, Values.DEFAULTS.prefetchStopSeconds(), 10, 3600));
    }

    /** A number in [min, max] or "auto" ({@link #AUTO}); anything else falls back with one WARN, like a bad flag. */
    private static int number(Properties file, String key, int fallback, int min, int max) {
        String raw = System.getProperty("fastboot." + key);
        String source = "-Dfastboot." + key;
        if (raw == null) {
            raw = file.getProperty(key);
            source = FILE_NAME;
        }
        if (raw == null) {
            return fallback;
        }
        String value = raw.trim();
        if (value.equalsIgnoreCase("auto")) {
            return AUTO;
        }
        try {
            int n = Integer.parseInt(value);
            if (n >= min && n <= max) {
                return n;
            }
        } catch (NumberFormatException e) {
            // falls through to the warning
        }
        FastBoot.LOGGER.warn("FastBoot: {} {}={} is not auto or a number from {} to {}; using {}.", source, key, raw,
                min, max, fallback == AUTO ? "auto" : Integer.toString(fallback));
        return fallback;
    }

    /**
     * {@code -Dfastboot.enabled}: absent or {@code true} (any case, trimmed) = enabled, {@code false} = the kill
     * switch. Any other value keeps the default (enabled) and logs one warning, like a bad option in the file
     * (2.0 groundwork review: {@code Boolean.parseBoolean} read every typo as "disabled").
     */
    static boolean enabledProperty(String raw) {
        if (raw == null) {
            return true;
        }
        String value = raw.trim();
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        try {
            FastBoot.LOGGER.warn("FastBoot: -Dfastboot.enabled={} is not true or false; FastBoot stays enabled.", raw);
        } catch (RuntimeException | LinkageError e) {
            // no logger this early: still enabled, as documented
        }
        return true;
    }

    private static boolean flag(Properties file, String key, boolean fallback) {
        String raw = System.getProperty("fastboot." + key);
        String source = "-Dfastboot." + key;
        if (raw == null) {
            raw = file.getProperty(key);
            source = FILE_NAME;
        }
        if (raw == null) {
            return fallback;
        }
        String value = raw.trim();
        if (value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(value);
        }
        FastBoot.LOGGER.warn("FastBoot: {} {}={} is not true/false; using {}.", source, key, raw, fallback);
        return fallback;
    }

    /** The loader's config directory; null (defaults, no file) if the loader cannot say. */
    private static Path configDir() {
        try {
            return /*? if fabric {*//*net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()*//*?} else {*/net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get()/*?}*/;
        } catch (RuntimeException | LinkageError e) {
            FastBoot.LOGGER.warn("FastBoot: no config directory; using the defaults.", e);
            return null;
        }
    }
}
