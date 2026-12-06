package net.dnlayu.fbprobe;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.locale.Language;
import net.minecraft.server.packs.PackResources;
import net.minecraft.world.level.block.state.BlockState;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Light parity probe (FastBoot 2.0 port, M5). Test harness only, never shipped.
 * Inactive unless {@code -Dfbprobe.out=<file.json>} is set.
 *
 * <p>Once the title screen has been up (no overlay) for {@code fbprobe.delay_ticks}
 * client ticks (default 60) and the sound engine has started (or
 * {@code fbprobe.sound_wait_ticks}, default 600, more ticks have passed), it records a
 * deterministic fingerprint of what FastBoot could affect, writes it as JSON and takes
 * one in-process framebuffer screenshot ({@code <out stem>-title.png}). With
 * {@code fbprobe.exit=true} (default) it then stops the game.
 *
 * <p>Every section is a flat map of strings (or an ordered list), so
 * {@code tools/probe/compare_probe.py} can diff two runs key by key. Game types whose
 * names or signatures change inside a jar's version group (ResourceLocation became
 * Identifier in 1.21.11; the model classes changed in 1.21.5) are only touched as
 * {@code Object} through {@code toString()} or found by field type, so one jar per
 * loader runs on every 1.21.x. On Fabric 1.21.x field names are intermediary names:
 * they are written as the game reports them and only compared within one loader and
 * version.
 */
public final class LightProbe {
    public static final String VERSION = "1";
    private static final String OUT = System.getProperty("fbprobe.out");
    private static final boolean ACTIVE = OUT != null && !OUT.isBlank();
    private static final int DELAY_TICKS = Integer.getInteger("fbprobe.delay_ticks", 60);
    private static final int SOUND_WAIT_TICKS = Integer.getInteger("fbprobe.sound_wait_ticks", 600);
    private static final int TITLE_TIMEOUT_TICKS = Integer.getInteger("fbprobe.title_timeout_ticks", 12_000);
    private static final boolean EXIT = Boolean.parseBoolean(System.getProperty("fbprobe.exit", "true"));
    private static final boolean SHOT = Boolean.parseBoolean(System.getProperty("fbprobe.screenshot", "true"));
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private static final Pattern RESOURCE_KEY = Pattern.compile("^ResourceKey\\[(.+) / (.+)]$");
    private static final Pattern IDENTITY = Pattern.compile("@[0-9a-f]{4,}");
    private static final Pattern LAMBDA = Pattern.compile("\\$\\$Lambda[^\\s,\\]]*");

    /** Set by the loader entry point (NeoForge @Mod constructor / Fabric client initializer). */
    public static volatile LoaderInfo loader = LoaderInfo.UNKNOWN;

    private enum State { WAIT_TITLE, AT_TITLE, SHOT, DONE }

    private static State state = State.WAIT_TITLE;
    private static int ticks;
    private static int titleTicks;
    private static int shotTicks;
    private static long firstTickMs = -1;
    private static long titleMs = -1;
    private static long soundLoadedMs = -1;
    private static long snapshotMs = -1;
    private static Field soundEngineField;
    private static Field soundLoadedField;
    private static volatile String shotMessage;
    private static Path shotFile;

    private static final Map<String, Object> meta = new LinkedHashMap<>();
    private static final Map<String, Object> timing = new LinkedHashMap<>();
    private static final Map<String, String> errors = new TreeMap<>();
    private static final Map<String, Object> sections = new TreeMap<>();
    private static final Map<String, Object> screenshot = new LinkedHashMap<>();

    private LightProbe() {
    }

    private static long now() {
        return System.currentTimeMillis() - JVM_START;
    }

    public static void onInit() {
        if (ACTIVE) {
            System.out.println("[fbprobe] active: out=" + OUT + " loader=" + loader.name());
        }
    }

    /** Minecraft.tick TAIL (mixin). */
    public static void tick(Minecraft mc) {
        if (!ACTIVE || state == State.DONE) {
            return;
        }
        long t = now();
        ticks++;
        if (firstTickMs < 0) {
            firstTickMs = t;
        }
        boolean soundLoaded = soundLoaded(mc);
        if (soundLoaded && soundLoadedMs < 0) {
            soundLoadedMs = t;
        }
        switch (state) {
            case WAIT_TITLE -> {
                if (/*? if <26.2 {*/mc.screen/*?} else {*//*mc.gui.screen()*//*?}*/ instanceof TitleScreen && /*? if <26.2 {*/mc.getOverlay()/*?} else {*//*mc.gui.overlay()*//*?}*/ == null) {
                    titleMs = t;
                    state = State.AT_TITLE;
                } else if (ticks > TITLE_TIMEOUT_TICKS) {
                    errors.put("probe", "title screen not reached in " + TITLE_TIMEOUT_TICKS + " ticks");
                    finish(mc, "no-title");
                }
            }
            case AT_TITLE -> {
                titleTicks++;
                if (titleTicks >= DELAY_TICKS && (soundLoaded || titleTicks >= DELAY_TICKS + SOUND_WAIT_TICKS)) {
                    snapshot(mc);
                    write(errors.isEmpty() ? "ok" : "partial");
                    if (SHOT && requestScreenshot(mc)) {
                        state = State.SHOT;
                    } else {
                        finish(mc, null);
                    }
                }
            }
            case SHOT -> {
                shotTicks++;
                if (shotFile != null && Files.isRegularFile(shotFile) && shotMessage != null || shotTicks > 200) {
                    collectScreenshot();
                    finish(mc, null);
                }
            }
            default -> {
            }
        }
    }

    private static void finish(Minecraft mc, String forcedStatus) {
        state = State.DONE;
        String status = forcedStatus != null ? forcedStatus : errors.isEmpty() ? "ok" : "partial";
        write(status);
        System.out.println("[fbprobe] wrote " + OUT + " status=" + status
                + (errors.isEmpty() ? "" : " errors=" + errors.keySet()));
        if (EXIT) {
            mc.stop();
        }
    }

    // ---- snapshot ------------------------------------------------------------

    private static void snapshot(Minecraft mc) {
        snapshotMs = now();
        Map<String, String> mods = new TreeMap<>();
        section("mods", () -> {
            mods.putAll(loader.mods());
            sections.put("mods", mods);
        });
        meta.put("probe_version", VERSION);
        meta.put("loader", loader.name());
        meta.put("minecraft", mods.getOrDefault("minecraft", "?"));
        meta.put("launched_version", safe(mc::getLaunchedVersion));
        meta.put("fastboot_present", mods.containsKey("fastboot"));
        meta.put("fastboot_enabled_property", String.valueOf(System.getProperty("fastboot.enabled")));
        meta.put("java", System.getProperty("java.version"));

        section("screen", () -> {
            Map<String, String> s = new TreeMap<>();
            Screen screen = /*? if <26.2 {*/mc.screen/*?} else {*//*mc.gui.screen()*//*?}*/;
            s.put("class", screen == null ? "none" : screen.getClass().getName());
            s.put("is_title_screen", String.valueOf(screen instanceof TitleScreen));
            s.put("overlay", /*? if <26.2 {*/mc.getOverlay()/*?} else {*//*mc.gui.overlay()*//*?}*/ == null ? "none" : /*? if <26.2 {*/mc.getOverlay()/*?} else {*//*mc.gui.overlay()*//*?}*/.getClass().getName());
            sections.put("screen", s);
        });
        section("sound", () -> sound(mc));
        section("language", () -> language(mc));
        section("packs", () -> packs(mc));
        section("registries", LightProbe::registries);
        section("atlases", () -> atlases(mc));
        section("models", () -> models(mc));

        timing.put("first_tick_ms", firstTickMs);
        timing.put("title_ms", titleMs);
        timing.put("sound_loaded_ms", soundLoadedMs);
        timing.put("snapshot_ms", snapshotMs);
        timing.put("snapshot_duration_ms", now() - snapshotMs);
        timing.put("title_ticks_at_snapshot", titleTicks);
    }

    private interface Body {
        void run() throws Exception;
    }

    private static void section(String name, Body body) {
        try {
            body.run();
        } catch (Throwable e) {
            errors.put(name, e.toString());
        }
    }

    private static String safe(java.util.function.Supplier<String> s) {
        try {
            return s.get();
        } catch (Throwable e) {
            return "error " + e;
        }
    }

    // ---- sound ---------------------------------------------------------------

    private static boolean soundLoaded(Minecraft mc) {
        try {
            SoundManager sm = mc.getSoundManager();
            if (soundEngineField == null) {
                soundEngineField = field(sm.getClass(), f -> SoundEngine.class.isAssignableFrom(f.getType()));
                soundLoadedField = field(SoundEngine.class, f -> f.getType() == boolean.class);
            }
            Object engine = soundEngineField.get(sm);
            return engine != null && soundLoadedField.getBoolean(engine);
        } catch (Throwable e) {
            return false;
        }
    }

    private static void sound(Minecraft mc) throws Exception {
        Map<String, String> engine = new TreeMap<>();
        engine.put("engine_loaded", String.valueOf(soundLoaded(mc)));
        engine.put("engine_loaded_field", soundLoadedField == null ? "?" : soundLoadedField.getName());
        SoundManager sm = mc.getSoundManager();
        Map<?, ?> registry = mapField(sm, v -> v instanceof WeighedSoundEvents);
        Map<String, String> events = new TreeMap<>();
        Field listField = null;
        for (Map.Entry<?, ?> e : new ArrayList<>(registry.entrySet())) {
            Object value = e.getValue();
            if (listField == null) {
                listField = field(value.getClass(), f -> List.class.isAssignableFrom(f.getType()));
            }
            List<?> list = (List<?>) listField.get(value);
            List<String> parts = new ArrayList<>();
            for (Object o : list) {
                parts.add(clean(String.valueOf(o)));
            }
            parts.sort(null);
            events.put(String.valueOf(e.getKey()), "n=" + parts.size() + " h=" + Fnv.of(String.join("\n", parts)).hex8());
        }
        engine.put("events", Integer.toString(events.size()));
        sections.put("sound", engine);
        sections.put("sound_events", events);
    }

    // ---- language ------------------------------------------------------------

    private static void language(Minecraft mc) throws Exception {
        Map<String, String> s = new TreeMap<>();
        var lm = mc.getLanguageManager();
        s.put("selected", lm.getSelected());
        Map<String, String> languages = new TreeMap<>();
        for (Map.Entry<?, ?> e : lm.getLanguages().entrySet()) {
            languages.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
        Language lang = Language.getInstance();
        s.put("instance_class", lang.getClass().getName());
        Map<?, ?> storage = largestMapField(lang, k -> k instanceof String);
        Map<String, String> keys = new TreeMap<>();
        for (Map.Entry<?, ?> e : new ArrayList<>(storage.entrySet())) {
            keys.put(String.valueOf(e.getKey()), Fnv.of(String.valueOf(e.getValue())).hex8());
        }
        s.put("available", Integer.toString(languages.size()));
        s.put("keys", Integer.toString(keys.size()));
        sections.put("language", s);
        sections.put("languages", languages);
        sections.put("language_keys", keys);
    }

    // ---- packs ---------------------------------------------------------------

    private static void packs(Minecraft mc) {
        List<String> selected = new ArrayList<>();
        for (Object id : mc.getResourcePackRepository().getSelectedIds()) {
            selected.add(String.valueOf(id));
        }
        List<String> loaded = new ArrayList<>();
        mc.getResourceManager().listPacks().forEach((PackResources p) -> loaded.add(p.packId()));
        sections.put("packs_selected", selected);
        sections.put("packs_loaded", loaded);
    }

    // ---- registries ----------------------------------------------------------

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void registries() {
        Map<String, String> summary = new TreeMap<>();
        for (Map.Entry<?, ?> re : new ArrayList<>(BuiltInRegistries.REGISTRY.entrySet())) {
            String name = location(re.getKey());
            Registry registry = (Registry) re.getValue();
            Map<String, String> entries = new TreeMap<>();
            for (Object o : new ArrayList<>(registry.entrySet())) {
                Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
                entries.put(location(e.getKey()), Integer.toString(registry.getId(e.getValue())));
            }
            summary.put(name, "size=" + registry.size() + " h=" + Fnv.ofMap(entries).hex8());
            sections.put("registry/" + name, entries);
        }
        sections.put("registries", summary);
    }

    // ---- atlases -------------------------------------------------------------

    private static void atlases(Minecraft mc) throws Exception {
        Map<?, ?> byPath = mapField(mc.getTextureManager(), v -> v instanceof AbstractTexture);
        Map<String, String> summary = new TreeMap<>();
        for (Map.Entry<?, ?> e : new ArrayList<>(byPath.entrySet())) {
            if (!(e.getValue() instanceof TextureAtlas atlas)) {
                continue;
            }
            String name = String.valueOf(e.getKey());
            Map<?, ?> sprites = mapField(atlas, v -> v instanceof TextureAtlasSprite);
            Map<String, String> entries = new TreeMap<>();
            for (Map.Entry<?, ?> s : new ArrayList<>(sprites.entrySet())) {
                TextureAtlasSprite sprite = (TextureAtlasSprite) s.getValue();
                entries.put(String.valueOf(s.getKey()), sprite.getX() + "," + sprite.getY() + " "
                        + sprite.contents().width() + "x" + sprite.contents().height());
            }
            summary.put(name, intFields(atlas) + " sprites=" + entries.size() + " h=" + Fnv.ofMap(entries).hex8());
            sections.put("atlas/" + name, entries);
        }
        if (summary.isEmpty()) {
            throw new IllegalStateException("no TextureAtlas registered in the TextureManager");
        }
        sections.put("atlases", summary);
    }

    // ---- models --------------------------------------------------------------

    /**
     * Every map held by the ModelManager (1.21.1: bakedRegistry; 1.21.11: bakedItemStackModels,
     * itemProperties, ...) and the block-state to model map of the BlockModelShaper: key set and
     * model class per key. Geometry is the full probe's job (visual agent, NeoForge 1.21.1).
     */
    private static void models(Minecraft mc) throws Exception {
        Map<String, String> summary = new TreeMap<>();
        Object manager = mc.getModelManager();
        for (Field f : instanceFields(manager.getClass())) {
            if (!Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            f.setAccessible(true);
            Object value = f.get(manager);
            if (value instanceof Map<?, ?> map) {
                String name = "ModelManager." + f.getName();
                Map<String, String> entries = describeMap(map);
                summary.put(name, "size=" + entries.size() + " h=" + Fnv.ofMap(entries).hex8());
                sections.put("model_map/" + name, entries);
            }
        }
        // Block state -> model: the largest map keyed by BlockState held by the ModelManager or by
        // one of its fields (1.21.x: BlockModelShaper.modelByStateCache). Found by key type, so it
        // needs no accessor that moved (Minecraft.getBlockRenderer() is gone in 26.1).
        String where = null;
        Map<?, ?> byState = null;
        List<Object> owners = new ArrayList<>();
        owners.add(manager);
        for (Field f : instanceFields(manager.getClass())) {
            if (!f.getType().isPrimitive() && !Map.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                Object v = f.get(manager);
                if (v != null && v.getClass().getName().startsWith("net.minecraft")) {
                    owners.add(v);
                }
            }
        }
        for (Object owner : owners) {
            for (Field f : instanceFields(owner.getClass())) {
                if (!Map.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                f.setAccessible(true);
                if (f.get(owner) instanceof Map<?, ?> m && !m.isEmpty()
                        && new ArrayList<>(m.keySet()).stream().allMatch(k -> k instanceof BlockState)
                        && (byState == null || m.size() > byState.size())) {
                    byState = m;
                    where = owner.getClass().getName() + "." + f.getName();
                }
            }
        }
        if (byState == null) {
            throw new IllegalStateException("no BlockState-keyed model map in ModelManager or its fields");
        }
        Map<String, String> entries = describeMap(byState);
        summary.put("block_models", "size=" + entries.size() + " h=" + Fnv.ofMap(entries).hex8() + " in " + where);
        sections.put("block_models", entries);
        sections.put("models", summary);
    }

    private static Map<String, String> describeMap(Map<?, ?> map) {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<?, ?> e : new ArrayList<>(map.entrySet())) {
            Object v = e.getValue();
            out.put(canonical(String.valueOf(e.getKey())), v == null ? "null" : clean(v.getClass().getName()));
        }
        return out;
    }

    // ---- screenshot ----------------------------------------------------------

    /** Screenshot.grab(File, String, RenderTarget, [int,] Consumer), found by parameter types. */
    private static boolean requestScreenshot(Minecraft mc) {
        try {
            File dir = mc.gameDirectory;
            String name = "fbprobe-title.png";
            shotFile = dir.toPath().resolve("screenshots").resolve(name);
            Files.deleteIfExists(shotFile);
            Object target = /*? if <26.2 {*/mc.getMainRenderTarget()/*?} else {*//*mc.gameRenderer.mainRenderTarget()*//*?}*/;
            Consumer<Object> done = msg -> shotMessage = String.valueOf(msg);
            for (Method m : net.minecraft.client.Screenshot.class.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (!Modifier.isStatic(m.getModifiers()) || !Modifier.isPublic(m.getModifiers())) {
                    continue;
                }
                if (p.length == 4 && p[0] == File.class && p[1] == String.class
                        && p[2].isInstance(target) && p[3] == Consumer.class) {
                    m.invoke(null, dir, name, target, done);
                } else if (p.length == 5 && p[0] == File.class && p[1] == String.class
                        && p[2].isInstance(target) && p[3] == int.class && p[4] == Consumer.class) {
                    m.invoke(null, dir, name, target, 1, done);
                } else {
                    continue;
                }
                screenshot.put("method", Arrays.toString(p));
                timing.put("screenshot_request_ms", now());
                return true;
            }
            errors.put("screenshot", "no Screenshot.grab(File, String, RenderTarget, [int,] Consumer)");
        } catch (Throwable e) {
            errors.put("screenshot", e.toString());
        }
        return false;
    }

    private static void collectScreenshot() {
        try {
            if (shotFile == null || !Files.isRegularFile(shotFile)) {
                errors.put("screenshot", "file not written after " + shotTicks + " ticks: " + shotFile);
                return;
            }
            Path out = Path.of(OUT.replaceAll("\\.json$", "") + "-title.png");
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.move(shotFile, out, StandardCopyOption.REPLACE_EXISTING);
            screenshot.put("file", out.getFileName().toString());
            screenshot.put("bytes", Files.size(out));
            timing.put("screenshot_ms", now());
        } catch (Throwable e) {
            errors.put("screenshot", e.toString());
        }
    }

    // ---- reflection helpers ----------------------------------------------------

    private static List<Field> instanceFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** The only instance field of cls (or its superclasses) that matches; fails if none or several. */
    private static Field field(Class<?> cls, Predicate<Field> test) {
        List<Field> hits = new ArrayList<>();
        for (Field f : instanceFields(cls)) {
            if (test.test(f)) {
                hits.add(f);
            }
        }
        if (hits.size() != 1) {
            throw new IllegalStateException(cls.getName() + ": " + hits.size() + " matching fields " + hits);
        }
        hits.get(0).setAccessible(true);
        return hits.get(0);
    }

    /** The instance Map field of owner whose (non-empty) values match; fails if none or several. */
    private static Map<?, ?> mapField(Object owner, Predicate<Object> valueTest) throws IllegalAccessException {
        List<Map<?, ?>> hits = new ArrayList<>();
        for (Field f : instanceFields(owner.getClass())) {
            if (!Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            f.setAccessible(true);
            Object v = f.get(owner);
            if (v instanceof Map<?, ?> m && !m.isEmpty()) {
                Collection<?> values = new ArrayList<>(m.values());
                if (values.stream().allMatch(valueTest)) {
                    hits.add(m);
                }
            }
        }
        if (hits.size() != 1) {
            throw new IllegalStateException(owner.getClass().getName() + ": " + hits.size() + " matching map fields");
        }
        return hits.get(0);
    }

    /** The largest instance Map field of owner whose keys match. */
    private static Map<?, ?> largestMapField(Object owner, Predicate<Object> keyTest) throws IllegalAccessException {
        Map<?, ?> best = null;
        for (Field f : instanceFields(owner.getClass())) {
            if (!Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            f.setAccessible(true);
            Object v = f.get(owner);
            if (v instanceof Map<?, ?> m && !m.isEmpty() && new ArrayList<>(m.keySet()).stream().allMatch(keyTest)
                    && (best == null || m.size() > best.size())) {
                best = m;
            }
        }
        if (best == null) {
            throw new IllegalStateException(owner.getClass().getName() + ": no non-empty map field");
        }
        return best;
    }

    /**
     * "name=value" of every int instance field the owner's own class declares (atlas width, height,
     * mip levels; names per loader). Superclass fields are left out on purpose: AbstractTexture.id
     * (1.21.1-1.21.4) is the OpenGL texture name, handed out in a different order every run.
     */
    private static String intFields(Object owner) throws IllegalAccessException {
        List<String> out = new ArrayList<>();
        for (Field f : owner.getClass().getDeclaredFields()) {
            if (f.getType() == int.class && !Modifier.isStatic(f.getModifiers())) {
                f.setAccessible(true);
                out.add(f.getName() + "=" + f.getInt(owner));
            }
        }
        return String.join(" ", out);
    }

    // ---- strings -------------------------------------------------------------

    /** "ResourceKey[minecraft:root / minecraft:block]" -> "minecraft:block". */
    static String location(Object resourceKey) {
        String s = String.valueOf(resourceKey);
        Matcher m = RESOURCE_KEY.matcher(s);
        return m.matches() ? m.group(2) : s;
    }

    /** Drops identity hashes and lambda class suffixes, which differ per run. */
    static String clean(String s) {
        return LAMBDA.matcher(IDENTITY.matcher(s).replaceAll("@")).replaceAll("\\$\\$Lambda");
    }

    /** Sorts variant properties ("a#x=1,b=2" and "Block{a}[x=1,b=2]"): their order can follow per-run maps. */
    static String canonical(String key) {
        String s = clean(key);
        int hash = s.indexOf('#');
        if (hash >= 0 && s.indexOf('[') < 0) {
            return s.substring(0, hash + 1) + sortProps(s.substring(hash + 1));
        }
        int open = s.indexOf('[');
        if (open >= 0 && s.endsWith("]")) {
            return s.substring(0, open + 1) + sortProps(s.substring(open + 1, s.length() - 1)) + "]";
        }
        return s;
    }

    private static String sortProps(String props) {
        String[] parts = props.split(",");
        Arrays.sort(parts);
        return String.join(",", parts);
    }

    // ---- output ----------------------------------------------------------------

    private static void write(String status) {
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("format", "fbprobe/" + VERSION);
            root.put("status", status);
            root.put("meta", meta);
            root.put("timing", timing);
            root.put("errors", errors);
            root.put("screenshot", screenshot);
            root.put("sections", sections);
            Path out = Path.of(OUT);
            if (out.toAbsolutePath().getParent() != null) {
                Files.createDirectories(out.toAbsolutePath().getParent());
            }
            Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
            Json.write(tmp, root);
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable e) {
            System.err.println("[fbprobe] write failed: " + e);
        }
    }
}
