package net.dnlayu.fbval;

import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import javax.imageio.ImageIO;

/**
 * Resolves FastBoot's icon the way the loader's mod list does and decodes it: Fabric
 * {@code ModContainer.getMetadata().getIconPath(64)} + {@code findPath} (what Mod Menu uses); NeoForge
 * {@code IModInfo.getLogoFile()} read from the mod file. Reflection only, so one source runs on every
 * loader version. It proves the metadata, the loader lookup and the image; not the drawing itself.
 */
final class IconCheck {
    private IconCheck() {
    }

    static void run(Map<String, Object> out) {
        try {
            byte[] png = "fabric".equals(Val.loader) ? fabric() : neoforge(out);
            BufferedImage image = ImageIO.read(new java.io.ByteArrayInputStream(png));
            String result = image == null ? "not decodable" : image.getWidth() + "x" + image.getHeight();
            out.put("icon", result);
            Val.event("ICON fastboot " + result + " (" + png.length + " bytes)");
        } catch (Throwable t) {
            out.put("icon", "failed: " + t);
            Val.problem("icon check failed: " + t);
        }
    }

    static byte[] fabric() throws Exception {
        Class<?> loaderClass = Class.forName("net.fabricmc.loader.api.FabricLoader");
        Object loader = loaderClass.getMethod("getInstance").invoke(null);
        Optional<?> container = (Optional<?>) loaderClass.getMethod("getModContainer", String.class).invoke(loader, "fastboot");
        Object mod = container.orElseThrow(() -> new IllegalStateException("no fastboot mod"));
        Class<?> containerApi = Class.forName("net.fabricmc.loader.api.ModContainer");
        Object meta = containerApi.getMethod("getMetadata").invoke(mod);
        Optional<?> icon = (Optional<?>) Class.forName("net.fabricmc.loader.api.metadata.ModMetadata")
                .getMethod("getIconPath", int.class).invoke(meta, 64);
        String path = (String) icon.orElseThrow(() -> new IllegalStateException("fabric.mod.json names no icon"));
        Optional<?> file = (Optional<?>) containerApi.getMethod("findPath", String.class).invoke(mod, path);
        return Files.readAllBytes((Path) file.orElseThrow(() -> new IllegalStateException(path + " not in the mod")));
    }

    static byte[] neoforge(Map<String, Object> out) throws Exception {
        Object modList = Class.forName("net.neoforged.fml.ModList").getMethod("get").invoke(null);
        Object fileInfo = call(modList, "getModFileById", "fastboot");
        Object modInfo = ((java.util.List<?>) call(fileInfo, "getMods")).get(0);
        Optional<?> logo = (Optional<?>) call(modInfo, "getLogoFile");
        String path = (String) logo.orElseThrow(() -> new IllegalStateException("neoforge.mods.toml names no logoFile"));
        out.put("icon_logo_file", path);
        Object modFile = call(fileInfo, "getFile");
        try {
            Path p = (Path) modFile.getClass().getMethod("findResource", String[].class).invoke(modFile, (Object) new String[] {path});
            return Files.readAllBytes(p);
        } catch (NoSuchMethodException e) {
            // FML 10+: the mod file's contents
            Object contents = call(modFile, "getContents");
            try (InputStream in = (InputStream) contents.getClass().getMethod("openFile", String.class).invoke(contents, path)) {
                if (in == null) {
                    throw new IllegalStateException(path + " not in the mod file");
                }
                return in.readAllBytes();
            }
        }
    }

    /** obj.name(args) through the first public class or interface that declares it (module-safe). */
    static Object call(Object obj, String name, Object... args) throws Exception {
        java.util.ArrayDeque<Class<?>> queue = new java.util.ArrayDeque<>();
        queue.add(obj.getClass());
        Exception last = new NoSuchMethodException(obj.getClass().getName() + "." + name);
        while (!queue.isEmpty()) {
            Class<?> c = queue.poll();
            if (java.lang.reflect.Modifier.isPublic(c.getModifiers())) {
                for (Method m : c.getMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                        try {
                            return m.invoke(obj, args);
                        } catch (ReflectiveOperationException | RuntimeException e) {
                            last = e;
                        }
                    }
                }
            }
            queue.addAll(java.util.Arrays.asList(c.getInterfaces()));
            if (c.getSuperclass() != null) {
                queue.add(c.getSuperclass());
            }
        }
        throw last;
    }
}
